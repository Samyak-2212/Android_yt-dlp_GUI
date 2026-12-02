package com.ytdlp.ffmpeg

import android.content.Context
import android.os.Build
import android.os.Process
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.util.zip.ZipInputStream

/**
 * FFmpegLoader — Runtime download and dynamic loading of FFmpeg shared libraries (Approach A).
 *
 * Provides dynamic downloading from GitHub releases and loading via System.load().
 * Strictly enforces read-only file permissions (file.setReadOnly()) as mandated by Android 14+ (API 34)
 * for dynamically loaded code.
 */
class FFmpegLoader internal constructor(
    private val filesDir: File,
    private val cacheDir: File,
    private val httpClient: OkHttpClient = OkHttpClient(),
    private val releasesBaseUrl: String = RELEASES_BASE,
    private val abiProvider: () -> String = {
        selectAbi(
            is64Bit = Process.is64Bit(),
            supported64BitAbis = Build.SUPPORTED_64_BIT_ABIS,
            supported32BitAbis = Build.SUPPORTED_32_BIT_ABIS,
            supportedAbis = Build.SUPPORTED_ABIS
        )
    }
) {
    constructor(
        context: Context,
        httpClient: OkHttpClient = OkHttpClient()
    ) : this(
        filesDir = context.filesDir,
        cacheDir = context.cacheDir,
        httpClient = httpClient
    )

    private val libDir = File(filesDir, "ffmpeg_libs")

    companion object {
        private const val TAG = "FFmpegLoader"

        // GitHub Releases base URL
        private const val RELEASES_BASE =
            "https://github.com/Samyak-2212/ffmpeg_yt-dlp_gui/releases/download/v9.1"

        // Strict dependency order for loading
        val LIBRARY_LOAD_ORDER = listOf(
            "avutil",
            "swresample",
            "swscale",
            "avcodec",
            "avformat",
            "avfilter",
            "ffmpeg_jni"
        )

        private const val MIN_SO_SIZE_BYTES = 64 * 1024L

        private val SUPPORTED_64_BIT_TARGETS = setOf("arm64-v8a", "x86_64")

        internal fun selectAbi(
            is64Bit: Boolean,
            supported64BitAbis: Array<String>,
            supported32BitAbis: Array<String>,
            supportedAbis: Array<String>
        ): String {
            return if (is64Bit) {
                val candidates = if (supported64BitAbis.isNotEmpty()) supported64BitAbis else supportedAbis
                candidates.firstOrNull { it in SUPPORTED_64_BIT_TARGETS } ?: "arm64-v8a"
            } else {
                // Only armeabi-v7a is distributed for 32-bit processes
                "armeabi-v7a"
            }
        }
    }

    /**
     * Returns true if all FFmpeg .so files are present in the private files dir
     * and valid.
     */
    fun isReady(): Boolean {
        return LIBRARY_LOAD_ORDER.all { lib ->
            val f = File(libDir, "lib$lib.so")
            f.exists() && f.length() >= MIN_SO_SIZE_BYTES
        }
    }

    fun getLibDir(): File = libDir

    /**
     * Load FFmpeg .so files from the private files directory.
     * Enforces read-only permissions and loads in dependency order.
     */
    @Synchronized
    fun loadFromFilesDir() {
        if (FFmpegBridge.isAvailable()) return
        libDir.mkdirs()
        for (lib in LIBRARY_LOAD_ORDER) {
            val file = File(libDir, "lib$lib.so")
            if (!file.exists() || file.length() < MIN_SO_SIZE_BYTES) {
                throw UnsatisfiedLinkError("FFmpeg library missing or invalid: ${file.absolutePath}")
            }
            // Android 14+ requirement: must be read-only before dynamic loading
            makeReadOnly(file)
            runCatching { Log.d(TAG, "Loading native library via System.load: ${file.absolutePath}") }
            System.load(file.absolutePath)
        }
        runCatching { Log.i(TAG, "All FFmpeg libraries loaded successfully from ${libDir.absolutePath}") }
        if (!FFmpegBridge.init(fromJniLibs = false)) {
            throw UnsatisfiedLinkError("FFmpeg JNI verification failed for ${libDir.absolutePath}")
        }
    }

    /**
     * Download FFmpeg .so files for the current device ABI from GitHub Releases.
     */
    suspend fun downloadLibraries(
        onProgress: (Long, Long) -> Unit = { _, _ -> }
    ): Result<Unit> = withContext(Dispatchers.IO) {
        val abi = abiProvider()
        val zipName = "ffmpeg-android-9.1-$abi.zip"
        val url = "${releasesBaseUrl.trimEnd('/')}/$zipName"
        val tempZip = File(cacheDir, zipName)
        val stagingDir = File(cacheDir, "ffmpeg_extract_tmp")

        try {
            runCatching { Log.i(TAG, "Downloading FFmpeg libraries for ABI $abi from $url") }

            val request = Request.Builder()
                .url(url)
                .header("User-Agent", "YtDlpAndroid/1.0 FFmpegLoader")
                .build()

            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return@withContext Result.failure(
                        Exception("HTTP ${response.code} downloading $url")
                    )
                }

                val body = response.body
                    ?: return@withContext Result.failure(Exception("Empty response body"))

                val total = body.contentLength()
                var downloaded = 0L

                body.byteStream().use { input ->
                    tempZip.outputStream().use { output ->
                        val buffer = ByteArray(8192)
                        var read: Int
                        while (input.read(buffer).also { read = it } >= 0) {
                            output.write(buffer, 0, read)
                            downloaded += read
                            onProgress(downloaded, total)
                        }
                    }
                }

                if (downloaded <= 0L || (total > 0L && downloaded != total)) {
                    return@withContext Result.failure(
                        IOException("Incomplete FFmpeg archive download ($downloaded / $total bytes)")
                    )
                }
            }

            // Stage extraction into clean temp directory before replacing libDir
            stagingDir.deleteRecursively()
            if (!stagingDir.mkdirs() && !stagingDir.isDirectory) {
                return@withContext Result.failure(
                    IOException("Failed to create staging directory: ${stagingDir.absolutePath}")
                )
            }
            extractZip(tempZip, stagingDir)

            // Validate all 7 .so libraries in staging directory
            val stagedFiles = LIBRARY_LOAD_ORDER.map { lib ->
                val staged = File(stagingDir, "lib$lib.so")
                if (!staged.exists() || staged.length() < MIN_SO_SIZE_BYTES) {
                    return@withContext Result.failure(
                        Exception("lib$lib.so missing or corrupted after extraction")
                    )
                }
                lib to staged
            }

            if (!libDir.exists() && !libDir.mkdirs()) {
                return@withContext Result.failure(
                    IOException("Failed to create FFmpeg lib directory: ${libDir.absolutePath}")
                )
            }

            // Atomically replace libraries in libDir and enforce read-only
            for ((lib, staged) in stagedFiles) {
                val dest = File(libDir, "lib$lib.so")
                if (dest.exists()) {
                    dest.setWritable(true)
                    if (!dest.delete()) {
                        throw IOException("Failed to remove existing library: ${dest.absolutePath}")
                    }
                }
                if (!staged.renameTo(dest)) {
                    staged.copyTo(dest, overwrite = true)
                    staged.delete()
                }
                makeReadOnly(dest)
            }

            runCatching { Log.i(TAG, "FFmpeg libraries ready at ${libDir.absolutePath}") }
            Result.success(Unit)
        } catch (e: Exception) {
            runCatching { Log.e(TAG, "Download failed", e) }
            Result.failure(e)
        } finally {
            tempZip.delete()
            stagingDir.deleteRecursively()
        }
    }

    /**
     * Mark file strictly read-only for Android 14+ (API 34) dynamic code loading.
     */
    private fun makeReadOnly(file: File) {
        file.setReadable(true, true)
        file.setWritable(false, false)
        file.setReadOnly()
    }

    internal fun extractZip(zipFile: File, destDir: File) {
        val destCanonical = destDir.canonicalFile
        val destPrefix = destCanonical.path.let {
            if (it.endsWith(File.separator)) it else it + File.separator
        }

        ZipInputStream(zipFile.inputStream().buffered()).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (!entry.isDirectory) {
                    val rawName = entry.name
                    val normalizedName = rawName.replace('\\', '/')
                    if (normalizedName.startsWith("/") ||
                        Regex("^[A-Za-z]:.*").matches(normalizedName) ||
                        normalizedName.split('/').any { it == ".." }
                    ) {
                        throw SecurityException("Zip path traversal detected: $rawName")
                    }
                    val fileName = normalizedName.substringAfterLast('/')
                    if (fileName.isBlank() || fileName == ".") {
                        throw SecurityException("Invalid zip entry name: $rawName")
                    }
                    val outFile = File(destCanonical, fileName)
                    if (!outFile.canonicalFile.path.startsWith(destPrefix)) {
                        throw SecurityException("Zip entry escapes target directory: $rawName")
                    }
                    outFile.parentFile?.mkdirs()
                    if (outFile.exists()) {
                        outFile.setWritable(true)
                        if (!outFile.delete()) {
                            throw IOException("Failed to overwrite read-only file: ${outFile.absolutePath}")
                        }
                    }
                    outFile.outputStream().use { out ->
                        zis.copyTo(out)
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
    }
}
