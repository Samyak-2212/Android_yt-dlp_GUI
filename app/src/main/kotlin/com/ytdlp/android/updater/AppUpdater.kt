package com.ytdlp.android.updater

import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import com.ytdlp.android.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit

data class AppUpdateInfo(
    val tagName: String,
    val apkUrl: String,
    val changelog: String,
    val isNewer: Boolean,
    val releaseUrl: String = ""
)

class AppUpdater internal constructor(
    private val cacheDir: File,
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val currentVersion: String = BuildConfig.VERSION_NAME,
    private val latestReleaseUrl: String = DEFAULT_LATEST_RELEASE_URL,
    private val canInstallPackages: () -> Boolean = { true },
    private val launchInstall: (File) -> Unit = {},
    private val appContext: Context? = null
) {
    constructor(
        context: Context,
        httpClient: OkHttpClient = defaultHttpClient()
    ) : this(
        cacheDir = context.cacheDir,
        httpClient = httpClient,
        currentVersion = BuildConfig.VERSION_NAME,
        latestReleaseUrl = DEFAULT_LATEST_RELEASE_URL,
        canInstallPackages = {
            Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
                context.packageManager.canRequestPackageInstalls()
        },
        launchInstall = { apkFile ->
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apkFile
            )
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(installIntent)
        },
        appContext = context.applicationContext
    )

    private val json = Json { ignoreUnknownKeys = true }

    companion object {
        const val REPO_OWNER = "Samyak-2212"
        const val REPO_NAME = "Android_yt-dlp_GUI"
        private const val DEFAULT_LATEST_RELEASE_URL =
            "https://api.github.com/repos/$REPO_OWNER/$REPO_NAME/releases/latest"

        private fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .build()

        @Volatile
        private var instance: AppUpdater? = null

        fun getInstance(context: Context): AppUpdater {
            return instance ?: synchronized(this) {
                instance ?: AppUpdater(context.applicationContext).also { instance = it }
            }
        }

        internal fun isVersionNewer(latest: String, current: String): Boolean =
            VersionSystem.isNewer(latest, current)
    }

    suspend fun checkForUpdate(): Result<AppUpdateInfo> = withContext(Dispatchers.IO) {
        try {
            val request = Request.Builder()
                .url(latestReleaseUrl)
                .header("User-Agent", "YT-DLP-Android")
                .build()

            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return@withContext Result.failure(Exception("GitHub API returned ${response.code}"))
                }

                val body = response.body?.string() ?: return@withContext Result.failure(Exception("Empty body"))
                val release = json.decodeFromString<GitHubRelease>(body)

                val releaseTag = VersionSystem.normalize(release.tag_name)
                val isNewer = isVersionNewer(releaseTag, currentVersion)

                val apkAsset = release.assets.find {
                    it.name.endsWith(".apk", ignoreCase = true) && it.browser_download_url.isNotBlank()
                }
                val downloadUrl = apkAsset?.browser_download_url ?: ""

                Result.success(
                    AppUpdateInfo(
                        tagName = releaseTag,
                        apkUrl = downloadUrl,
                        changelog = release.body,
                        isNewer = isNewer,
                        releaseUrl = release.html_url
                    )
                )
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun downloadApk(downloadUrl: String, onProgress: (Float) -> Unit): Result<File> = withContext(Dispatchers.IO) {
        if (downloadUrl.isBlank() ||
            (!downloadUrl.startsWith("http://", ignoreCase = true) &&
                !downloadUrl.startsWith("https://", ignoreCase = true))
        ) {
            return@withContext Result.failure(IllegalArgumentException("No APK download URL available"))
        }

        val tempFile = File(cacheDir, "update.apk.tmp")
        val updateFile = File(cacheDir, "update.apk")
        tempFile.delete()

        try {
            val request = Request.Builder()
                .url(downloadUrl)
                .header("User-Agent", "YT-DLP-Android")
                .build()

            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return@withContext Result.failure(Exception("HTTP ${response.code}"))
                }

                val body = response.body ?: return@withContext Result.failure(Exception("Empty body"))
                val totalBytes = body.contentLength()
                var bytesCopied = 0L

                body.byteStream().use { input ->
                    FileOutputStream(tempFile).use { output ->
                        val buffer = ByteArray(8 * 1024)
                        var read: Int
                        while (input.read(buffer).also { read = it } >= 0) {
                            output.write(buffer, 0, read)
                            bytesCopied += read
                            if (totalBytes > 0) {
                                onProgress(bytesCopied.toFloat() / totalBytes.toFloat())
                            }
                        }
                    }
                }

                if (bytesCopied <= 0L || (totalBytes > 0L && bytesCopied != totalBytes) || tempFile.length() <= 0L) {
                    return@withContext Result.failure(
                        IOException("Incomplete APK download ($bytesCopied / $totalBytes bytes)")
                    )
                }
            }

            if (updateFile.exists()) {
                updateFile.setWritable(true)
                updateFile.delete()
            }
            if (!tempFile.renameTo(updateFile)) {
                tempFile.copyTo(updateFile, overwrite = true)
                tempFile.delete()
            }
            if (!updateFile.exists() || updateFile.length() <= 0L) {
                return@withContext Result.failure(IOException("Failed to finalize downloaded APK"))
            }

            Result.success(updateFile)
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            tempFile.delete()
        }
    }

    fun installApk(apkFile: File): Result<Unit> {
        return try {
            if (!canInstallPackages()) {
                val ctx = appContext
                if (ctx != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    val permIntent = Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        "package:${ctx.packageName}".toUri()
                    ).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    ctx.startActivity(permIntent)
                }
                return Result.failure(
                    SecurityException("Please allow installing unknown apps and retry the update.")
                )
            }
            if (!apkFile.exists() || apkFile.length() <= 0L) {
                return Result.failure(IOException("APK file not found or empty: ${apkFile.absolutePath}"))
            }
            launchInstall(apkFile)
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
}
