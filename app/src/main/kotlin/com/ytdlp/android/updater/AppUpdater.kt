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

        private data class ParsedVersion(
            val core: List<Int>,
            val qualifierRank: Int,
            val qualifierTokens: List<String>
        )

        private fun tokenizeQualifier(raw: String): List<String> {
            if (raw.isBlank()) return emptyList()
            val tokens = mutableListOf<String>()
            val current = StringBuilder()
            var lastWasDigit: Boolean? = null
            for (ch in raw.lowercase()) {
                if (ch == '.' || ch == '-' || ch == '_') {
                    if (current.isNotEmpty()) {
                        tokens.add(current.toString())
                        current.clear()
                    }
                    lastWasDigit = null
                } else {
                    val isDigit = ch.isDigit()
                    if (lastWasDigit != null && lastWasDigit != isDigit && current.isNotEmpty()) {
                        tokens.add(current.toString())
                        current.clear()
                    }
                    current.append(ch)
                    lastWasDigit = isDigit
                }
            }
            if (current.isNotEmpty()) {
                tokens.add(current.toString())
            }
            return tokens
        }

        private fun parseVersion(raw: String): ParsedVersion {
            val cleaned = raw.trim()
                .removePrefix("v")
                .removePrefix("V")
                .substringBefore("+")
                .trim()
            if (cleaned.isEmpty()) {
                return ParsedVersion(emptyList(), 0, emptyList())
            }

            val hyphenIdx = cleaned.indexOf('-')
            val baseStr = if (hyphenIdx >= 0) cleaned.substring(0, hyphenIdx) else cleaned
            val hyphenQualifier = if (hyphenIdx >= 0) cleaned.substring(hyphenIdx + 1) else ""

            val baseParts = baseStr.split('.')
            val core = mutableListOf<Int>()
            val trailingDotParts = mutableListOf<String>()
            var hitNonNumeric = false
            for (part in baseParts) {
                val num = if (!hitNonNumeric) part.toIntOrNull() else null
                if (num != null) {
                    core.add(num)
                } else if (part.isNotBlank()) {
                    hitNonNumeric = true
                    trailingDotParts.add(part)
                }
            }

            val qualifierRaw = listOfNotNull(
                trailingDotParts.takeIf { it.isNotEmpty() }?.joinToString("."),
                hyphenQualifier.takeIf { it.isNotBlank() }
            ).joinToString(".")

            val tokens = tokenizeQualifier(qualifierRaw)
            if (tokens.isEmpty()) {
                return ParsedVersion(core, 0, emptyList())
            }

            val first = tokens.first()
            val rank = when (first) {
                "dev" -> -4
                "a", "alpha" -> -3
                "b", "beta" -> -2
                "rc" -> -1
                "post" -> 1
                else -> -1
            }
            val restTokens = if (first in setOf("dev", "a", "alpha", "b", "beta", "rc", "post")) {
                tokens.drop(1)
            } else {
                tokens
            }
            return ParsedVersion(core, rank, restTokens)
        }

        internal fun isVersionNewer(latest: String, current: String): Boolean {
            val l = parseVersion(latest)
            if (l.core.isEmpty()) return false
            val c = parseVersion(current)
            if (c.core.isEmpty()) return true

            val maxCore = maxOf(l.core.size, c.core.size)
            for (i in 0 until maxCore) {
                val lv = l.core.getOrElse(i) { 0 }
                val cv = c.core.getOrElse(i) { 0 }
                if (lv != cv) return lv > cv
            }

            if (l.qualifierRank != c.qualifierRank) {
                return l.qualifierRank > c.qualifierRank
            }

            val maxTokens = maxOf(l.qualifierTokens.size, c.qualifierTokens.size)
            for (i in 0 until maxTokens) {
                val lt = l.qualifierTokens.getOrNull(i)
                val ct = c.qualifierTokens.getOrNull(i)
                if (lt == ct) continue
                val li = lt?.toIntOrNull()
                val ci = ct?.toIntOrNull()
                return when {
                    li != null && ci != null -> li > ci
                    lt == null && ci != null -> 0 > ci
                    li != null && ct == null -> li > 0
                    lt == null -> false
                    ct == null -> true
                    else -> lt > ct
                }
            }
            return false
        }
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

                val releaseTag = release.tag_name.trim().removePrefix("v").removePrefix("V")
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
