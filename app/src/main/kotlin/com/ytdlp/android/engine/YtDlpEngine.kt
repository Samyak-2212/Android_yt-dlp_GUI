package com.ytdlp.android.engine

import android.content.Context
import android.os.Looper
import com.chaquo.python.PyObject
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import com.ytdlp.android.data.model.DownloadProgress
import com.ytdlp.android.data.model.ExtractInfoResponse
import com.ytdlp.android.data.model.VideoInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class BridgeCancelResult(
    val status: String = "not_found",
    val ffmpeg_owner: Boolean = false
)

@Serializable
private data class BridgeAvailableResponse(
    val available: Boolean = false,
    val version: String = ""
)

@Serializable
private data class BridgeReloadResponse(
    val status: String = "error",
    val version: String = "",
    val error: String? = null
)

@Serializable
private data class BridgeCleanupResponse(
    val status: String = "error",
    val task_id: String = ""
)

@Serializable
private data class BridgeSubtitlesResponse(
    val status: String = "error",
    val manual: List<String> = emptyList(),
    val automatic: List<String> = emptyList(),
    val error: String? = null
)

class YtDlpEngine private constructor(
    private val platformFactory: () -> AndroidPlatform
) {
    constructor(context: Context) : this(createPlatformFactory(context))

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    private val pyLock = Any()

    @Volatile
    private var cachedVersion: String? = null

    private fun getBridge(): PyObject {
        val python = synchronized(pyLock) {
            if (!Python.isStarted()) {
                Python.start(platformFactory())
            }
            Python.getInstance()
        }
        return python.getModule("ytdlp_bridge")
    }

    suspend fun extractInfo(url: String): Result<VideoInfo> = withContext(Dispatchers.IO) {
        try {
            val responseJson = getBridge().callAttr("extract_info", url).toString()
            val response = json.decodeFromString<ExtractInfoResponse>(responseJson)
            if (response.status == "ok") {
                Result.success(response.toVideoInfo())
            } else {
                Result.failure(Exception(response.error ?: "Failed to extract video info"))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun getAvailableSubtitles(url: String): Result<List<String>> = withContext(Dispatchers.IO) {
        try {
            val responseJson = getBridge().callAttr("get_available_subtitles", url).toString()
            val response = json.decodeFromString<BridgeSubtitlesResponse>(responseJson)
            if (response.status == "ok") {
                val langs = linkedSetOf<String>()
                response.manual.map { it.trim() }.filter { it.isNotEmpty() }.forEach { langs.add(it) }
                response.automatic.map { it.trim() }.filter { it.isNotEmpty() }.forEach { langs.add(it) }
                Result.success(langs.toList())
            } else {
                Result.failure(Exception(response.error ?: "Failed to fetch subtitles"))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun download(
        taskId: String,
        url: String,
        optionsJson: String,
        ffmpegPath: String? = null
    ): Result<String> = withContext(Dispatchers.IO) {
        try {
            val resultJson = getBridge().callAttr("download", taskId, url, optionsJson, ffmpegPath).toString()
            Result.success(resultJson)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun getProgress(taskId: String): DownloadProgress = withContext(Dispatchers.IO) {
        try {
            val progressJson = getBridge().callAttr("get_progress", taskId).toString()
            json.decodeFromString<DownloadProgress>(progressJson)
        } catch (_: Exception) {
            DownloadProgress(status = "error")
        }
    }

    suspend fun cancelDownload(taskId: String): BridgeCancelResult = withContext(Dispatchers.IO) {
        try {
            val cancelJson = getBridge().callAttr("cancel_download", taskId).toString()
            json.decodeFromString<BridgeCancelResult>(cancelJson)
        } catch (_: Exception) {
            BridgeCancelResult(status = "not_found", ffmpeg_owner = false)
        }
    }

    suspend fun isFfmpegOwner(taskId: String): Boolean = withContext(Dispatchers.IO) {
        try {
            getBridge().callAttr("is_ffmpeg_owner", taskId).toBoolean()
        } catch (_: Exception) {
            false
        }
    }

    suspend fun cleanupTask(taskId: String): Boolean = withContext(Dispatchers.IO) {
        try {
            val cleanupJson = getBridge().callAttr("cleanup_task", taskId).toString()
            val response = json.decodeFromString<BridgeCleanupResponse>(cleanupJson)
            response.status == "ok"
        } catch (_: Exception) {
            false
        }
    }

    suspend fun isAvailable(): Boolean = withContext(Dispatchers.IO) {
        try {
            val availJson = getBridge().callAttr("is_available").toString()
            val response = json.decodeFromString<BridgeAvailableResponse>(availJson)
            if (response.version.isNotBlank()) {
                cachedVersion = response.version
            }
            response.available
        } catch (_: Exception) {
            false
        }
    }

    suspend fun checkAvailable(): Boolean = isAvailable()

    @Deprecated("Use getYtDlpVersionAsync()", ReplaceWith("getYtDlpVersionAsync()"))
    fun getYtDlpVersion(): String {
        cachedVersion?.takeIf { it.isNotBlank() }?.let { return it }
        if (!Python.isStarted() && Looper.myLooper() == Looper.getMainLooper()) {
            return "Loading..."
        }
        return queryAndCacheVersion()
    }

    suspend fun getYtDlpVersionAsync(): String = withContext(Dispatchers.IO) {
        cachedVersion?.takeIf { it.isNotBlank() }?.let { return@withContext it }
        queryAndCacheVersion()
    }

    private fun queryAndCacheVersion(): String {
        return try {
            val version = getBridge().callAttr("get_version").toString().trim()
            if (version.isNotBlank() && version != "Not installed" && version != "Unknown") {
                cachedVersion = version
                version
            } else {
                version.ifBlank { "Unknown" }
            }
        } catch (_: Exception) {
            "Unknown"
        }
    }

    suspend fun reloadEngine(): Result<String> = withContext(Dispatchers.IO) {
        try {
            val res = getBridge().callAttr("reload_ytdlp").toString()
            val response = json.decodeFromString<BridgeReloadResponse>(res)
            if (response.status == "ok") {
                val version = response.version.trim().ifBlank { queryAndCacheVersion() }
                if (version.isNotBlank() && version != "Unknown" && version != "Not installed") {
                    cachedVersion = version
                }
                Result.success(version)
            } else {
                Result.failure(Exception(response.error ?: "Failed to reload yt-dlp"))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    companion object {
        @Volatile
        private var instance: YtDlpEngine? = null

        private fun createPlatformFactory(context: Context): () -> AndroidPlatform {
            val appContext = context.applicationContext ?: context
            return { AndroidPlatform(appContext) }
        }

        fun getInstance(context: Context): YtDlpEngine {
            return instance ?: synchronized(this) {
                instance ?: YtDlpEngine(context.applicationContext).also { instance = it }
            }
        }
    }
}
