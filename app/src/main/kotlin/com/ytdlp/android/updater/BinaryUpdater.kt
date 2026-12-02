package com.ytdlp.android.updater

import android.content.Context
import com.ytdlp.ffmpeg.FFmpegBridge
import com.ytdlp.ffmpeg.FFmpegLoader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile

@Serializable
data class GitHubRelease(
    val tag_name: String = "",
    val name: String = "",
    val body: String = "",
    val html_url: String = "",
    val assets: List<GitHubAsset> = emptyList()
)

@Serializable
data class GitHubAsset(
    val name: String = "",
    val browser_download_url: String = "",
    val size: Long = 0
)

data class UpdateInfo(
    val currentVersion: String,
    val latestVersion: String,
    val hasUpdate: Boolean,
    val downloadUrl: String = "",
    val changelog: String = ""
)

class BinaryUpdater internal constructor(
    private val filesDir: File,
    private val cacheDir: File = filesDir,
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val latestReleaseUrl: String = DEFAULT_YTDLP_LATEST_URL
) {
    constructor(
        context: Context,
        httpClient: OkHttpClient = defaultHttpClient()
    ) : this(
        filesDir = context.filesDir,
        cacheDir = context.cacheDir,
        httpClient = httpClient
    )

    private val json = Json { ignoreUnknownKeys = true }
    val ffmpegLoader = FFmpegLoader(filesDir, cacheDir, httpClient)

    fun isFfmpegReady(): Boolean {
        if (!FFmpegBridge.isAvailable() && ffmpegLoader.isReady()) {
            try {
                ffmpegLoader.loadFromFilesDir()
            } catch (_: Throwable) {}
        }
        return FFmpegBridge.isAvailable()
    }

    fun getFfmpegPath(): String {
        return if (FFmpegBridge.isAvailable()) {
            "jni"
        } else {
            ""
        }
    }

    suspend fun checkYtDlpUpdate(currentVersion: String): Result<UpdateInfo> = withContext(Dispatchers.IO) {
        try {
            val request = Request.Builder()
                .url(latestReleaseUrl)
                .header("User-Agent", "YT-DLP-Android")
                .build()

            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return@withContext Result.failure(Exception("GitHub API returned ${response.code}"))
                }

                val body = response.body?.string() ?: return@withContext Result.failure(Exception("Empty response"))
                val release = json.decodeFromString<GitHubRelease>(body)
                val latestVersion = release.tag_name.trim().removePrefix("v").removePrefix("V")
                val dlUrl = release.assets.find { it.name == "yt-dlp" }?.browser_download_url
                    ?: "https://github.com/yt-dlp/yt-dlp/releases/download/$latestVersion/yt-dlp"

                val normalizedCurrent = currentVersion.trim()
                val isUnknownCurrent = normalizedCurrent.isEmpty() ||
                    normalizedCurrent == "Not installed" ||
                    normalizedCurrent == "Unknown" ||
                    normalizedCurrent == "Loading..."
                val hasUpdate = latestVersion.isNotBlank() &&
                    (isUnknownCurrent || AppUpdater.isVersionNewer(latestVersion, normalizedCurrent))
                Result.success(
                    UpdateInfo(
                        currentVersion = currentVersion,
                        latestVersion = latestVersion,
                        hasUpdate = hasUpdate,
                        downloadUrl = dlUrl,
                        changelog = release.body
                    )
                )
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun downloadYtDlpUpdate(
        downloadUrl: String,
        onProgress: (Float) -> Unit
    ): Result<File> = withContext(Dispatchers.IO) {
        if (downloadUrl.isBlank() ||
            (!downloadUrl.startsWith("http://", ignoreCase = true) &&
                !downloadUrl.startsWith("https://", ignoreCase = true))
        ) {
            return@withContext Result.failure(IllegalArgumentException("Invalid yt-dlp download URL"))
        }

        val updatesDir = File(filesDir, "updates").apply { mkdirs() }
        val tempFile = File(updatesDir, "yt-dlp.zip.tmp")
        val targetFile = File(updatesDir, "yt-dlp.zip")
        val backupFile = File(updatesDir, "yt-dlp.zip.bak")
        tempFile.delete()

        try {
            val request = Request.Builder()
                .url(downloadUrl)
                .header("User-Agent", "YT-DLP-Android")
                .build()

            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return@withContext Result.failure(Exception("Download failed with HTTP ${response.code}"))
                }

                val body = response.body ?: return@withContext Result.failure(Exception("Empty body in download response"))
                val totalBytes = body.contentLength()
                var totalRead = 0L

                tempFile.outputStream().use { output ->
                    body.byteStream().use { input ->
                        val buffer = ByteArray(8192)
                        var bytesRead: Int
                        while (input.read(buffer).also { bytesRead = it } != -1) {
                            output.write(buffer, 0, bytesRead)
                            totalRead += bytesRead
                            if (totalBytes > 0) {
                                onProgress(totalRead.toFloat() / totalBytes.toFloat())
                            }
                        }
                    }
                }

                if (totalRead <= 0L || (totalBytes > 0L && totalRead != totalBytes)) {
                    return@withContext Result.failure(
                        IOException("Incomplete yt-dlp download ($totalRead / $totalBytes bytes)")
                    )
                }
            }

            if (!validateYtDlpArchive(tempFile)) {
                return@withContext Result.failure(
                    IOException("Downloaded file is not a valid yt-dlp archive")
                )
            }

            var backedUp = false
            if (targetFile.exists()) {
                if (backupFile.exists()) {
                    backupFile.setWritable(true)
                    backupFile.delete()
                }
                targetFile.setWritable(true)
                if (!targetFile.renameTo(backupFile)) {
                    targetFile.copyTo(backupFile, overwrite = true)
                    targetFile.delete()
                }
                backedUp = backupFile.exists()
            }

            val moved = try {
                tempFile.renameTo(targetFile) || run {
                    tempFile.copyTo(targetFile, overwrite = true)
                    tempFile.delete()
                    targetFile.exists()
                }
            } catch (e: IOException) {
                if (backedUp) {
                    runCatching {
                        if (targetFile.exists()) {
                            targetFile.setWritable(true)
                            targetFile.delete()
                        }
                        if (!targetFile.exists()) {
                            restoreBackup(backupFile, targetFile)
                        }
                    }
                }
                throw e
            }
            if (!moved || !targetFile.exists()) {
                if (backedUp) {
                    if (targetFile.exists()) {
                        targetFile.setWritable(true)
                        targetFile.delete()
                    }
                    restoreBackup(backupFile, targetFile)
                }
                return@withContext Result.failure(IOException("Failed to install updated yt-dlp archive"))
            }

            // Android 14+ (API 34) requires dynamically loaded code to be marked read-only
            targetFile.setReadable(true, true)
            targetFile.setWritable(false, false)
            targetFile.setReadOnly()

            Result.success(targetFile)
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            tempFile.delete()
        }
    }

    /**
     * Roll back a failed yt-dlp update to the previous backup (if any) or remove the broken update
     * so Chaquopy falls back to the bundled yt-dlp package.
     */
    fun rollbackYtDlpUpdate(): Boolean {
        return try {
            val updatesDir = File(filesDir, "updates")
            val targetFile = File(updatesDir, "yt-dlp.zip")
            val backupFile = File(updatesDir, "yt-dlp.zip.bak")
            if (targetFile.exists()) {
                targetFile.setWritable(true)
                if (!targetFile.delete()) {
                    return false
                }
            }
            if (backupFile.exists()) {
                restoreBackup(backupFile, targetFile)
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun restoreBackup(backupFile: File, targetFile: File) {
        backupFile.setWritable(true)
        if (!backupFile.renameTo(targetFile)) {
            backupFile.copyTo(targetFile, overwrite = true)
            backupFile.delete()
        }
        if (targetFile.exists()) {
            targetFile.setReadable(true, true)
            targetFile.setWritable(false, false)
            targetFile.setReadOnly()
        }
    }

    suspend fun downloadFfmpeg(onProgress: (Float) -> Unit): Result<Boolean> = withContext(Dispatchers.IO) {
        if (FFmpegBridge.isAvailable()) {
            onProgress(1.0f)
            return@withContext Result.success(true)
        }

        val dlResult = ffmpegLoader.downloadLibraries { downloaded, total ->
            if (total > 0) {
                onProgress(downloaded.toFloat() / total.toFloat())
            }
        }

        if (dlResult.isSuccess) {
            try {
                ffmpegLoader.loadFromFilesDir()
                Result.success(true)
            } catch (e: Throwable) {
                Result.failure(e)
            }
        } else {
            Result.failure(dlResult.exceptionOrNull() ?: Exception("Failed to download FFmpeg libraries"))
        }
    }

    companion object {
        private const val DEFAULT_YTDLP_LATEST_URL =
            "https://api.github.com/repos/yt-dlp/yt-dlp/releases/latest"

        private fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .build()

        @Volatile
        private var instance: BinaryUpdater? = null

        fun getInstance(context: Context): BinaryUpdater {
            return instance ?: synchronized(this) {
                instance ?: BinaryUpdater(context.applicationContext).also { instance = it }
            }
        }

        /**
         * Validates a yt-dlp zipapp/zip archive using ZipFile (which handles shebang preambles
         * by reading the central directory from EOF) and verifies `yt_dlp/__init__.py` exists
         * without any path-traversal entries.
         */
        internal fun validateYtDlpArchive(archiveFile: File): Boolean {
            if (!archiveFile.exists() || archiveFile.length() <= 0L) return false
            return try {
                ZipFile(archiveFile).use { zip ->
                    var hasInit = false
                    val entries = zip.entries()
                    while (entries.hasMoreElements()) {
                        val entry = entries.nextElement()
                        val normalized = entry.name.replace('\\', '/')
                        if (normalized.startsWith("/") ||
                            Regex("^[A-Za-z]:.*").matches(normalized) ||
                            normalized.split('/').any { it == ".." }
                        ) {
                            return false
                        }
                        if (!entry.isDirectory && normalized == "yt_dlp/__init__.py") {
                            hasInit = true
                        }
                    }
                    hasInit
                }
            } catch (_: Exception) {
                false
            }
        }
    }
}
