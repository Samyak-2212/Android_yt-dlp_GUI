package com.ytdlp.android.service

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import com.ytdlp.android.MainActivity
import com.ytdlp.android.YtDlpApp
import com.ytdlp.android.data.model.DownloadStatus
import com.ytdlp.android.data.model.DownloadTask
import com.ytdlp.android.data.model.VideoQuality
import com.ytdlp.android.data.preferences.PreferencesManager
import com.ytdlp.android.data.repository.DownloadRepository
import com.ytdlp.android.engine.YtDlpEngine
import com.ytdlp.android.updater.BinaryUpdater
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

enum class StorageExportRoute {
    SAF_DOCUMENT_TREE,
    APP_PRIVATE_POSIX,
    MEDIA_STORE_DOWNLOADS,
    PUBLIC_DOWNLOADS_POSIX,
    APP_PRIVATE_DOWNLOADS_FALLBACK
}

sealed class StorageExportPlan {
    data class Ready(
        val route: StorageExportRoute,
        val targetDir: String = "",
        val targetUri: String = ""
    ) : StorageExportPlan()

    data class InvalidSafGrant(
        val outputUri: String,
        val reason: String
    ) : StorageExportPlan()
}

fun interface StorageExporter {
    suspend fun exportArtifacts(
        stagingDir: File,
        task: DownloadTask,
        plan: StorageExportPlan.Ready
    ): Result<String>
}

@Serializable
data class BridgeDownloadResult(
    val status: String = "error",
    val task_id: String = "",
    val filename: String = "",
    val title: String = "",
    val returncode: Int = -1,
    val error: String? = null
)

@Serializable
data class DownloadBridgeOptions(
    val output_dir: String = ".",
    val audio_only: Boolean = false,
    val download_lyrics: Boolean = false,
    val write_subtitles: Boolean = false,
    val embed_subtitles: Boolean = false,
    val download_separate_file: Boolean = false,
    val subtitle_langs: List<String> = emptyList(),
    val subtitle_format: String = "srt",
    val auto_subtitles: Boolean = false,
    val format: String = "",
    val audio_format: String = "m4a",
    val audio_quality: String = "192",
    val merge_format: String = "mp4"
)

private class DownloadCancelledSignal : Exception("Download cancelled")

class DownloadService : Service() {

    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val activeJobs = ConcurrentHashMap<String, Job>()
    private val cancelledTaskIds = ConcurrentHashMap.newKeySet<String>()
    private val runningDownloads = AtomicInteger(0)
    private val concurrencyMutex = Mutex()
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    @Volatile
    private var lastStartId: Int = -1

    @Volatile
    private var lastForegroundText: String = "Starting download..."

    @Volatile
    private var lastForegroundProgress: Int = 0

    private lateinit var engine: YtDlpEngine
    private lateinit var repository: DownloadRepository
    private lateinit var binaryUpdater: BinaryUpdater
    private lateinit var preferencesManager: PreferencesManager
    private lateinit var notificationManager: NotificationManager

    override fun onCreate() {
        super.onCreate()
        engine = YtDlpEngine.getInstance(applicationContext)
        repository = DownloadRepository.getInstance(applicationContext)
        binaryUpdater = BinaryUpdater.getInstance(applicationContext)
        preferencesManager = PreferencesManager(applicationContext)
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        when (intent?.action) {
            ACTION_START_DOWNLOAD -> {
                ensureForegroundStarted()
                val taskJson = intent.getStringExtra(EXTRA_TASK_JSON)
                val task = if (taskJson != null) {
                    runCatching { json.decodeFromString<DownloadTask>(taskJson) }.getOrNull()
                } else {
                    null
                }
                if (task == null) {
                    runCatching { Log.e(TAG, "Missing or invalid EXTRA_TASK_JSON in ACTION_START_DOWNLOAD") }
                    stopIfIdle()
                } else {
                    launchDownloadTask(task)
                }
            }
            ACTION_CANCEL_DOWNLOAD -> {
                val taskId = intent.getStringExtra(EXTRA_TASK_ID)
                if (taskId != null) {
                    cancelDownloadTask(taskId)
                } else {
                    stopIfIdle()
                }
            }
            else -> {
                stopIfIdle()
            }
        }
        return START_NOT_STICKY
    }

    private fun ensureForegroundStarted() {
        if (activeJobs.isEmpty()) {
            lastForegroundText = "Starting download..."
            lastForegroundProgress = 0
        }
        val fgType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else {
            0
        }
        ServiceCompat.startForeground(
            this,
            FOREGROUND_NOTIFICATION_ID,
            buildForegroundNotification(lastForegroundText, lastForegroundProgress),
            fgType
        )
    }

    private fun stopIfIdle() {
        mainHandler.post {
            if (activeJobs.isEmpty()) {
                ServiceCompat.stopForeground(this@DownloadService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                val currentStartId = lastStartId
                if (currentStartId >= 0) {
                    stopSelfResult(currentStartId)
                } else {
                    stopSelf()
                }
            }
        }
    }

    private fun isTaskCancelled(taskId: String): Boolean {
        return cancelledTaskIds.contains(taskId) ||
            repository.getTaskById(taskId)?.status == DownloadStatus.CANCELLED
    }

    private fun launchDownloadTask(task: DownloadTask) {
        if (activeJobs.containsKey(task.id)) return
        if (isTaskCancelled(task.id)) {
            cancelledTaskIds.remove(task.id)
            stopIfIdle()
            return
        }

        val job = serviceScope.launch(start = CoroutineStart.LAZY) {
            var slotAcquired = false
            val safeStageId = task.id.replace(Regex("[^A-Za-z0-9._-]"), "_")
                .ifBlank { "task" }
                .let { if (it == "." || it == "..") "task" else it }
            val stagingDir = File(cacheDir, "ytdlp_staging/$safeStageId")
            var latestTask = task.copy(status = DownloadStatus.DOWNLOADING)

            try {
                while (!isTaskCancelled(task.id)) {
                    val acquired = concurrencyMutex.withLock {
                        val max = preferencesManager.maxConcurrentDownloads.first().coerceIn(1, 5)
                        if (runningDownloads.get() < max) {
                            runningDownloads.incrementAndGet()
                            true
                        } else {
                            false
                        }
                    }
                    if (acquired) {
                        slotAcquired = true
                        break
                    }
                    delay(250)
                }

                if (isTaskCancelled(task.id)) {
                    repository.updateTask(latestTask.copy(status = DownloadStatus.CANCELLED))
                    return@launch
                }

                val plan = resolveExportPlan(
                    sdkInt = Build.VERSION.SDK_INT,
                    outputUri = task.outputUri,
                    outputDir = task.outputDir,
                    hasWritePermission = hasWriteStoragePermission(),
                    hasPersistedSafGrant = hasPersistedSafPermission(task.outputUri),
                    isAppPrivateDir = isAppPrivatePath(task.outputDir)
                )

                if (plan is StorageExportPlan.InvalidSafGrant) {
                    val failedTask = latestTask.copy(
                        status = DownloadStatus.ERROR,
                        error = plan.reason
                    )
                    repository.updateTask(failedTask)
                    showFinishedNotification(failedTask, success = false)
                    return@launch
                }

                if (isTaskCancelled(task.id)) {
                    repository.updateTask(latestTask.copy(status = DownloadStatus.CANCELLED))
                    return@launch
                }

                repository.updateTask(latestTask)

                if (stagingDir.exists()) {
                    runCatching { stagingDir.deleteRecursively() }
                }

                val ffmpegAvailable = binaryUpdater.isFfmpegReady()
                val ffmpegPath = binaryUpdater.getFfmpegPath()
                val bridgeOptions = buildBridgeOptions(
                    task = task,
                    ffmpegAvailable = ffmpegAvailable,
                    stagingDir = stagingDir.absolutePath
                )
                val optionsJson = json.encodeToString(bridgeOptions)

                val exporter = StorageExporter { dir, exportTask, readyPlan ->
                    exportArtifactsToDestination(dir, exportTask, readyPlan)
                }

                val exportResult = executeStagedExport(
                    task = latestTask,
                    stagingDir = stagingDir,
                    plan = plan,
                    exporter = exporter,
                    runBridge = { activeStagingDir ->
                        val progressJob = launch {
                            while (isActive) {
                                delay(600)
                                if (isTaskCancelled(task.id)) break
                                val prog = engine.getProgress(task.id)
                                val nextStatus = mapProgressStatus(latestTask.status, prog.status)
                                if (nextStatus == DownloadStatus.MERGING) {
                                    latestTask = latestTask.copy(
                                        status = DownloadStatus.MERGING,
                                        progress = 1.0f,
                                        title = prog.title.ifBlank { latestTask.title },
                                        downloadedBytes = maxOf(
                                            latestTask.downloadedBytes,
                                            prog.downloaded_bytes.coerceAtLeast(0L)
                                        ),
                                        totalBytes = maxOf(
                                            latestTask.totalBytes,
                                            prog.total_bytes.coerceAtLeast(0L)
                                        ),
                                        filePath = prog.filename.ifBlank { latestTask.filePath }
                                    )
                                    if (!isTaskCancelled(task.id)) {
                                        repository.updateTask(latestTask)
                                        updateNotification(
                                            "Processing: ${latestTask.title.ifEmpty { "Media" }}",
                                            100
                                        )
                                    }
                                } else if (
                                    prog.status == "downloading" ||
                                    prog.status == "starting" ||
                                    prog.downloaded_bytes > 0
                                ) {
                                    latestTask = latestTask.copy(
                                        status = nextStatus,
                                        progress = prog.progressFraction,
                                        speed = prog.speed,
                                        eta = prog.eta,
                                        title = prog.title.ifBlank { latestTask.title },
                                        downloadedBytes = maxOf(
                                            latestTask.downloadedBytes,
                                            prog.downloaded_bytes.coerceAtLeast(0L)
                                        ),
                                        totalBytes = maxOf(
                                            latestTask.totalBytes,
                                            prog.total_bytes.coerceAtLeast(0L)
                                        ),
                                        filePath = prog.filename.ifBlank { latestTask.filePath }
                                    )
                                    if (!isTaskCancelled(task.id)) {
                                        repository.updateTask(latestTask)
                                        updateNotification(
                                            "Downloading: ${latestTask.title.ifEmpty { "Media" }}",
                                            prog.progressPercent
                                        )
                                    }
                                }
                            }
                        }

                        val bridgeCallResult = engine.download(task.id, task.url, optionsJson, ffmpegPath)
                        progressJob.cancelAndJoin()

                        val resJson = bridgeCallResult.getOrElse { err ->
                            return@executeStagedExport Result.failure(err)
                        }
                        runCatching { Log.i(TAG, "Download result for ${task.id}: $resJson") }

                        val parsed = parseBridgeResult(resJson)
                        val finalProg = engine.getProgress(task.id)

                        val resolvedTitle = parsed.title.ifBlank {
                            finalProg.title.ifBlank { latestTask.title }
                        }
                        val resolvedStagedPath = parsed.filename.ifBlank {
                            finalProg.filename.ifBlank { latestTask.filePath }
                        }
                        latestTask = latestTask.copy(
                            title = resolvedTitle,
                            downloadedBytes = maxOf(
                                latestTask.downloadedBytes,
                                finalProg.downloaded_bytes.coerceAtLeast(0L)
                            ),
                            totalBytes = maxOf(
                                latestTask.totalBytes,
                                finalProg.total_bytes.coerceAtLeast(0L)
                            ),
                            filePath = resolvedStagedPath
                        )

                        if (isTaskCancelled(task.id) || parsed.status == "cancelled") {
                            return@executeStagedExport Result.failure(DownloadCancelledSignal())
                        }
                        if (parsed.status != "complete") {
                            return@executeStagedExport Result.failure(
                                IllegalStateException(parsed.error ?: "Download failed")
                            )
                        }

                        val primaryStagedFile = selectArtifactsForExport(activeStagingDir, latestTask).firstOrNull()
                            ?: return@executeStagedExport Result.failure(
                                IOException("No output media file produced in staging directory")
                            )
                        latestTask = latestTask.copy(filePath = primaryStagedFile.absolutePath)
                        Result.success(primaryStagedFile.absolutePath)
                    }
                )

                val failure = exportResult.exceptionOrNull()
                when {
                    isTaskCancelled(task.id) || failure is DownloadCancelledSignal -> {
                        repository.updateTask(latestTask.copy(status = DownloadStatus.CANCELLED))
                    }
                    exportResult.isSuccess -> {
                        val exportedLocation = exportResult.getOrThrow()
                        val completedTask = latestTask.copy(
                            status = DownloadStatus.COMPLETE,
                            progress = 1.0f,
                            filePath = exportedLocation,
                            error = null
                        )
                        repository.updateTask(completedTask)
                        showFinishedNotification(completedTask, success = true)
                    }
                    else -> {
                        val errMsg = failure?.message ?: "Download failed"
                        val failedTask = latestTask.copy(
                            status = DownloadStatus.ERROR,
                            error = errMsg
                        )
                        repository.updateTask(failedTask)
                        showFinishedNotification(failedTask, success = false)
                    }
                }
            } catch (e: Exception) {
                if (isTaskCancelled(task.id) || e is DownloadCancelledSignal) {
                    repository.updateTask(latestTask.copy(status = DownloadStatus.CANCELLED))
                } else {
                    val failedTask = latestTask.copy(
                        status = DownloadStatus.ERROR,
                        error = e.message ?: "Download failed"
                    )
                    repository.updateTask(failedTask)
                    showFinishedNotification(failedTask, success = false)
                }
            } finally {
                withContext(NonCancellable) {
                    if (slotAcquired) {
                        runningDownloads.decrementAndGet()
                    }
                    runCatching { engine.cleanupTask(task.id) }
                    runCatching { stagingDir.deleteRecursively() }
                    cancelledTaskIds.remove(task.id)
                    activeJobs.remove(task.id)
                    stopIfIdle()
                }
            }
        }

        activeJobs[task.id] = job
        job.start()
    }

    private fun cancelDownloadTask(taskId: String) {
        val existingTask = repository.getTaskById(taskId)
        val isAlreadyTerminal = existingTask != null && (
            existingTask.status == DownloadStatus.COMPLETE ||
                existingTask.status == DownloadStatus.ERROR ||
                existingTask.status == DownloadStatus.CANCELLED
            )
        if (!isAlreadyTerminal) {
            cancelledTaskIds.add(taskId)
        }

        if (existingTask != null && !isAlreadyTerminal) {
            repository.updateTask(existingTask.copy(status = DownloadStatus.CANCELLED))
        }

        val activeJob = activeJobs[taskId]
        if (activeJob == null) {
            stopIfIdle()
            return
        }

        serviceScope.launch {
            runCatching { engine.cancelDownload(taskId) }
        }
    }

    private fun hasWriteStoragePermission(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) return true
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.WRITE_EXTERNAL_STORAGE
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun hasPersistedSafPermission(uriStr: String): Boolean {
        if (uriStr.isBlank() || !uriStr.startsWith("content://")) return false
        val treeUri = runCatching { uriStr.toUri() }.getOrNull() ?: return false
        val hasGrant = contentResolver.persistedUriPermissions.any { perm ->
            perm.uri == treeUri && perm.isWritePermission
        }
        if (!hasGrant) return false
        val doc = DocumentFile.fromTreeUri(this, treeUri) ?: return false
        return doc.exists() && doc.isDirectory && doc.canWrite()
    }

    private fun isAppPrivatePath(path: String): Boolean {
        if (path.isBlank()) return false
        val canonicalTarget = runCatching { File(path).canonicalPath }.getOrDefault(path)
        val appRoots = buildList {
            add(filesDir)
            add(cacheDir)
            getExternalFilesDir(null)?.let { add(it) }
            externalCacheDir?.let { add(it) }
        }.mapNotNull { runCatching { it.canonicalPath }.getOrNull() }
        return appRoots.any { root ->
            canonicalTarget == root || canonicalTarget.startsWith("$root${File.separator}")
        }
    }

    private fun selectArtifactsForExport(stagingDir: File, task: DownloadTask): List<File> {
        val candidates = stagingDir.listFiles()
            ?.filter { it.isFile && !isTempDownloadFile(it.name) }
            .orEmpty()
        if (candidates.isEmpty()) return emptyList()

        val taskFileName = task.filePath.takeIf { it.isNotBlank() }?.let { File(it).name }
        val primary = candidates.find { taskFileName != null && it.name == taskFileName }
            ?: candidates.filterNot { isSubtitleFile(it.name) }.maxByOrNull { it.length() }
            ?: candidates.maxByOrNull { it.length() }
            ?: return emptyList()

        val secondary = candidates
            .filter { it.absolutePath != primary.absolutePath }
            .sortedBy { it.name }
        return listOf(primary) + secondary
    }

    private fun isTempDownloadFile(fileName: String): Boolean {
        val lower = fileName.lowercase(Locale.US)
        return lower.endsWith(".part") ||
            lower.endsWith(".ytdl") ||
            lower.endsWith(".tmp") ||
            lower.endsWith(".temp") ||
            lower.contains(".part-frag")
    }

    private fun isSubtitleFile(fileName: String): Boolean {
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.US)
        return ext in SUBTITLE_EXTENSIONS
    }

    private fun exportArtifactsToDestination(
        stagingDir: File,
        task: DownloadTask,
        plan: StorageExportPlan.Ready
    ): Result<String> {
        val artifacts = selectArtifactsForExport(stagingDir, task)
        if (artifacts.isEmpty()) {
            return Result.failure(IOException("No exportable files found in staging directory"))
        }

        return try {
            val primaryLocation = when (plan.route) {
                StorageExportRoute.SAF_DOCUMENT_TREE -> exportToSafTree(artifacts, plan.targetUri)
                StorageExportRoute.MEDIA_STORE_DOWNLOADS -> {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        exportToMediaStoreDownloads(artifacts)
                    } else {
                        exportToPosixDir(
                            artifacts = artifacts,
                            destDir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
                                ?: File(filesDir, "Downloads"),
                            triggerMediaScan = false
                        )
                    }
                }
                StorageExportRoute.PUBLIC_DOWNLOADS_POSIX -> {
                    val destDir = plan.targetDir.takeIf { it.isNotBlank() }?.let { File(it) }
                        ?: legacyPublicDownloadsDir()
                    exportToPosixDir(artifacts, destDir, triggerMediaScan = true)
                }
                StorageExportRoute.APP_PRIVATE_POSIX -> {
                    exportToPosixDir(artifacts, File(plan.targetDir), triggerMediaScan = false)
                }
                StorageExportRoute.APP_PRIVATE_DOWNLOADS_FALLBACK -> {
                    val fallbackDir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
                        ?: File(filesDir, "Downloads")
                    exportToPosixDir(artifacts, fallbackDir, triggerMediaScan = false)
                }
            }
            Result.success(primaryLocation)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun exportToSafTree(artifacts: List<File>, targetUriStr: String): String {
        val treeUri = targetUriStr.toUri()
        val hasGrant = contentResolver.persistedUriPermissions.any { perm ->
            perm.uri == treeUri && perm.isWritePermission
        }
        if (!hasGrant) {
            throw SecurityException("Persisted SAF write permission was revoked")
        }

        val treeDoc = DocumentFile.fromTreeUri(this, treeUri)
            ?: throw IOException("Unable to access SAF folder")
        if (!treeDoc.exists() || !treeDoc.isDirectory || !treeDoc.canWrite()) {
            throw IOException("Selected SAF folder is not writable")
        }

        var primaryUri: String? = null
        for ((index, src) in artifacts.withIndex()) {
            val mime = resolveSafMimeType(src.name)
            val displayName = uniqueSafDisplayName(treeDoc, src.name)
            val doc = treeDoc.createFile(mime, displayName)
                ?: throw IOException("Failed to create file in SAF folder: $displayName")
            try {
                contentResolver.openOutputStream(doc.uri, "w")?.use { out ->
                    src.inputStream().use { input ->
                        input.copyTo(out)
                    }
                    out.flush()
                } ?: throw IOException("Failed to open SAF output stream for $displayName")
                if (index == 0) {
                    primaryUri = doc.uri.toString()
                }
            } catch (e: Exception) {
                runCatching { doc.delete() }
                throw e
            }
        }
        return primaryUri ?: throw IOException("Primary SAF artifact export failed")
    }

    private fun uniqueSafDisplayName(treeDoc: DocumentFile, originalName: String): String {
        if (treeDoc.findFile(originalName) == null) return originalName
        val dotIndex = originalName.lastIndexOf('.')
        val base = if (dotIndex > 0) originalName.substring(0, dotIndex) else originalName
        val ext = if (dotIndex > 0) originalName.substring(dotIndex) else ""
        var counter = 1
        while (counter < 1000) {
            val candidate = "$base ($counter)$ext"
            if (treeDoc.findFile(candidate) == null) return candidate
            counter++
        }
        return "${System.currentTimeMillis()}_$originalName"
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun exportToMediaStoreDownloads(artifacts: List<File>): String {
        var primaryUri: String? = null
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI

        for ((index, src) in artifacts.withIndex()) {
            val preferredMime = resolveExportMimeType(src.name)
            val itemUri = insertMediaStoreDownload(collection, src.name, preferredMime)
                ?: insertMediaStoreDownload(collection, src.name, "application/octet-stream")
                ?: throw IOException("MediaStore insert returned null for ${src.name}")

            try {
                contentResolver.openOutputStream(itemUri, "w")?.use { out ->
                    src.inputStream().use { input ->
                        input.copyTo(out)
                    }
                    out.flush()
                } ?: throw IOException("Failed to open MediaStore output stream for ${src.name}")

                val publishValues = ContentValues().apply {
                    put(MediaStore.Downloads.IS_PENDING, 0)
                }
                contentResolver.update(itemUri, publishValues, null, null)

                if (index == 0) {
                    primaryUri = itemUri.toString()
                }
            } catch (e: Exception) {
                runCatching { contentResolver.delete(itemUri, null, null) }
                throw e
            }
        }

        return primaryUri ?: throw IOException("Primary MediaStore artifact export failed")
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun insertMediaStoreDownload(
        collection: android.net.Uri,
        displayName: String,
        mimeType: String
    ): android.net.Uri? {
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, displayName)
            put(MediaStore.Downloads.MIME_TYPE, mimeType)
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        return runCatching { contentResolver.insert(collection, values) }.getOrNull()
    }

    private fun exportToPosixDir(
        artifacts: List<File>,
        destDir: File,
        triggerMediaScan: Boolean
    ): String {
        if (!destDir.exists() && !destDir.mkdirs()) {
            throw IOException("Failed to create destination directory: ${destDir.absolutePath}")
        }
        if (!destDir.isDirectory || !destDir.canWrite()) {
            throw IOException("Destination directory is not writable: ${destDir.absolutePath}")
        }

        val exportedPaths = mutableListOf<String>()
        for (src in artifacts) {
            val dest = uniquePosixDestFile(destDir, src.name)
            try {
                src.inputStream().use { input ->
                    dest.outputStream().use { output ->
                        input.copyTo(output)
                        output.flush()
                    }
                }
                if (!dest.exists() || dest.length() != src.length()) {
                    throw IOException("Exported file verification failed: ${dest.name}")
                }
                exportedPaths.add(dest.absolutePath)
            } catch (e: Exception) {
                runCatching { dest.delete() }
                throw e
            }
        }

        if (triggerMediaScan && exportedPaths.isNotEmpty()) {
            runCatching {
                // Use applicationContext so MediaScannerConnection does not leak a ServiceConnection
                // when DownloadService stops immediately after export completes.
                MediaScannerConnection.scanFile(applicationContext, exportedPaths.toTypedArray(), null, null)
            }
        }

        return exportedPaths.firstOrNull()
            ?: throw IOException("No files were exported to ${destDir.absolutePath}")
    }

    private fun uniquePosixDestFile(destDir: File, originalName: String): File {
        val initial = File(destDir, originalName)
        if (!initial.exists()) return initial
        val dotIndex = originalName.lastIndexOf('.')
        val base = if (dotIndex > 0) originalName.substring(0, dotIndex) else originalName
        val ext = if (dotIndex > 0) originalName.substring(dotIndex) else ""
        var counter = 1
        while (counter < 1000) {
            val candidate = File(destDir, "$base ($counter)$ext")
            if (!candidate.exists()) return candidate
            counter++
        }
        return File(destDir, "${System.currentTimeMillis()}_$originalName")
    }

    @Suppress("DEPRECATION")
    private fun legacyPublicDownloadsDir(): File {
        return Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
    }

    private fun resolveSafMimeType(fileName: String): String {
        if (isSubtitleFile(fileName)) {
            return "application/octet-stream"
        }
        return resolveExportMimeType(fileName)
    }

    private fun resolveExportMimeType(fileName: String): String {
        return when (fileName.substringAfterLast('.', "").lowercase(Locale.US)) {
            "mp4", "m4v" -> "video/mp4"
            "webm" -> "video/webm"
            "mkv" -> "video/x-matroska"
            "mov" -> "video/quicktime"
            "avi" -> "video/x-msvideo"
            "m4a" -> "audio/mp4"
            "mp3" -> "audio/mpeg"
            "opus" -> "audio/opus"
            "ogg", "oga" -> "audio/ogg"
            "flac" -> "audio/flac"
            "wav" -> "audio/wav"
            "aac" -> "audio/aac"
            "srt" -> "application/x-subrip"
            "vtt" -> "text/vtt"
            "ass", "ssa", "lrc" -> "text/plain"
            else -> "application/octet-stream"
        }
    }

    private fun buildForegroundNotification(contentText: String, progress: Int): Notification {
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, YtDlpApp.CHANNEL_DOWNLOADS)
            .setContentTitle("YT-DLP Active Download")
            .setContentText(contentText)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, progress, progress <= 0)
            .build()
    }

    private fun updateNotification(contentText: String, progress: Int) {
        lastForegroundText = contentText
        lastForegroundProgress = progress
        try {
            notificationManager.notify(
                FOREGROUND_NOTIFICATION_ID,
                buildForegroundNotification(contentText, progress)
            )
        } catch (_: SecurityException) {}
    }

    private fun showFinishedNotification(task: DownloadTask, success: Boolean) {
        val notifId = finishedNotificationId(task.id)
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            notifId,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notif = NotificationCompat.Builder(this, YtDlpApp.CHANNEL_DOWNLOADS)
            .setContentTitle(if (success) "Download Complete" else "Download Failed")
            .setContentText(
                if (success) {
                    task.title.ifEmpty { "File saved successfully" }
                } else {
                    task.error ?: "An error occurred"
                }
            )
            .setSmallIcon(
                if (success) android.R.drawable.stat_sys_download_done else android.R.drawable.stat_notify_error
            )
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .build()

        try {
            notificationManager.notify(notifId, notif)
        } catch (_: SecurityException) {}
    }

    override fun onDestroy() {
        super.onDestroy()
        activeJobs.values.forEach { it.cancel() }
        activeJobs.clear()
        serviceScope.cancel()
    }

    companion object {
        private const val TAG = "DownloadService"
        const val ACTION_START_DOWNLOAD = "com.ytdlp.android.START_DOWNLOAD"
        const val ACTION_CANCEL_DOWNLOAD = "com.ytdlp.android.CANCEL_DOWNLOAD"
        const val EXTRA_TASK_JSON = "extra_task_json"
        const val EXTRA_TASK_ID = "extra_task_id"
        internal const val FOREGROUND_NOTIFICATION_ID = 1001

        private val SUBTITLE_EXTENSIONS = setOf("srt", "vtt", "ass", "ssa", "lrc", "ttml", "sub", "sbv")
        private val bridgeJson = Json {
            ignoreUnknownKeys = true
            isLenient = true
            coerceInputValues = true
        }

        fun startDownload(context: Context, task: DownloadTask) {
            val intent = Intent(context, DownloadService::class.java).apply {
                action = ACTION_START_DOWNLOAD
                putExtra(EXTRA_TASK_JSON, Json.encodeToString(task))
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun cancelDownload(context: Context, taskId: String) {
            val intent = Intent(context, DownloadService::class.java).apply {
                action = ACTION_CANCEL_DOWNLOAD
                putExtra(EXTRA_TASK_ID, taskId)
            }
            try {
                context.startService(intent)
            } catch (_: Exception) {}
        }

        internal fun buildBridgeOptions(
            task: DownloadTask,
            ffmpegAvailable: Boolean,
            stagingDir: String = ""
        ): DownloadBridgeOptions {
            val resolvedOutputDir = stagingDir.ifBlank { task.outputDir.ifBlank { "." } }
            val isAudioOnly = task.quality.isAudioOnly()
            val formatSpec = when {
                task.quality == VideoQuality.CUSTOM -> task.customFormat.trim()
                isAudioOnly -> task.quality.formatSpec
                else -> task.quality.formatSpecFor(task.codec)
            }
            val subsEnabled = task.subtitleConfig.enabled
            val embedSubs = subsEnabled && task.subtitleConfig.embedInVideo && !isAudioOnly && ffmpegAvailable
            val separateSubs = subsEnabled && task.subtitleConfig.downloadSeparateFile
            val writeSubs = embedSubs || separateSubs
            val autoSubs = writeSubs && task.subtitleConfig.includeAutoGenerated
            val subLangs = task.subtitleConfig.languages
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .ifEmpty { listOf("en") }
            val subFormat = task.subtitleConfig.format.trim().ifBlank { "srt/vtt/ass/best" }

            return DownloadBridgeOptions(
                output_dir = resolvedOutputDir,
                audio_only = isAudioOnly,
                download_lyrics = task.downloadLyrics,
                write_subtitles = writeSubs,
                embed_subtitles = embedSubs,
                download_separate_file = separateSubs,
                subtitle_langs = subLangs,
                subtitle_format = subFormat,
                auto_subtitles = autoSubs,
                format = formatSpec,
                audio_format = "m4a",
                audio_quality = "192",
                merge_format = "mp4"
            )
        }

        internal fun parseBridgeResult(rawJson: String): BridgeDownloadResult {
            if (rawJson.isBlank()) {
                return BridgeDownloadResult(status = "error", error = "Empty bridge response")
            }
            val decoded = try {
                bridgeJson.decodeFromString<BridgeDownloadResult>(rawJson)
            } catch (e: Exception) {
                return BridgeDownloadResult(
                    status = "error",
                    error = "Invalid bridge JSON response: ${e.message ?: "parse error"}"
                )
            }
            return when (decoded.status.lowercase(Locale.US)) {
                "complete" -> {
                    if (decoded.returncode == 0) {
                        decoded.copy(status = "complete")
                    } else {
                        decoded.copy(
                            status = "error",
                            error = decoded.error?.takeIf { it.isNotBlank() }
                                ?: "yt-dlp exited with code ${decoded.returncode}"
                        )
                    }
                }
                "cancelled" -> decoded.copy(status = "cancelled")
                "error" -> decoded.copy(
                    status = "error",
                    error = decoded.error?.takeIf { it.isNotBlank() } ?: "Download failed"
                )
                else -> decoded.copy(
                    status = "error",
                    error = decoded.error?.takeIf { it.isNotBlank() }
                        ?: "Unexpected bridge status: ${decoded.status}"
                )
            }
        }

        internal fun mapProgressStatus(
            currentStatus: DownloadStatus,
            bridgeStatus: String
        ): DownloadStatus {
            if (currentStatus == DownloadStatus.COMPLETE ||
                currentStatus == DownloadStatus.ERROR ||
                currentStatus == DownloadStatus.CANCELLED
            ) {
                return currentStatus
            }
            if (currentStatus == DownloadStatus.MERGING) {
                return DownloadStatus.MERGING
            }
            return when (bridgeStatus.lowercase(Locale.US)) {
                "finished", "postprocessing" -> DownloadStatus.MERGING
                "starting", "downloading" -> DownloadStatus.DOWNLOADING
                else -> currentStatus
            }
        }

        internal fun finishedNotificationId(taskId: String): Int {
            val positive = taskId.hashCode() and 0x7fffffff
            return 2000 + (positive % 1_000_000)
        }

        internal fun resolveExportPlan(
            sdkInt: Int,
            outputUri: String,
            outputDir: String,
            hasWritePermission: Boolean,
            hasPersistedSafGrant: Boolean,
            isAppPrivateDir: Boolean
        ): StorageExportPlan {
            val cleanUri = outputUri.trim()
            val cleanDir = outputDir.trim()

            if (cleanUri.isNotEmpty()) {
                return if (cleanUri.startsWith("content://") && hasPersistedSafGrant) {
                    StorageExportPlan.Ready(
                        route = StorageExportRoute.SAF_DOCUMENT_TREE,
                        targetDir = cleanDir,
                        targetUri = cleanUri
                    )
                } else {
                    StorageExportPlan.InvalidSafGrant(
                        outputUri = cleanUri,
                        reason = "Folder permission was revoked or is no longer valid. Please re-select the folder or switch back to Public Downloads."
                    )
                }
            }

            if (isAppPrivateDir && cleanDir.isNotEmpty()) {
                return StorageExportPlan.Ready(
                    route = StorageExportRoute.APP_PRIVATE_POSIX,
                    targetDir = cleanDir
                )
            }

            if (sdkInt >= 29) {
                return StorageExportPlan.Ready(route = StorageExportRoute.MEDIA_STORE_DOWNLOADS)
            }

            if (hasWritePermission) {
                val safePosixDir = cleanDir.takeIf {
                    it.isNotEmpty() && !it.startsWith("/tree/") && !it.startsWith("content://")
                } ?: ""
                return StorageExportPlan.Ready(
                    route = StorageExportRoute.PUBLIC_DOWNLOADS_POSIX,
                    targetDir = safePosixDir
                )
            }

            return StorageExportPlan.Ready(route = StorageExportRoute.APP_PRIVATE_DOWNLOADS_FALLBACK)
        }

        internal suspend fun executeStagedExport(
            task: DownloadTask,
            stagingDir: File,
            plan: StorageExportPlan,
            exporter: StorageExporter,
            runBridge: suspend (File) -> Result<String>
        ): Result<String> {
            return try {
                when (plan) {
                    is StorageExportPlan.InvalidSafGrant -> {
                        Result.failure(IllegalStateException(plan.reason))
                    }
                    is StorageExportPlan.Ready -> {
                        if (!stagingDir.exists() && !stagingDir.mkdirs()) {
                            return Result.failure(IOException("Failed to create staging directory"))
                        }
                        val bridgeResult = runBridge(stagingDir)
                        if (bridgeResult.isFailure) {
                            bridgeResult
                        } else {
                            val primaryPath = bridgeResult.getOrNull().orEmpty()
                            val taskForExport = if (primaryPath.isNotBlank()) {
                                task.copy(filePath = primaryPath)
                            } else {
                                task
                            }
                            exporter.exportArtifacts(stagingDir, taskForExport, plan)
                        }
                    }
                }
            } finally {
                runCatching { stagingDir.deleteRecursively() }
            }
        }
    }
}
