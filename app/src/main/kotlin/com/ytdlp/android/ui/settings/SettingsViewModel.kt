package com.ytdlp.android.ui.settings

import android.app.Application
import android.os.Build
import android.os.Environment
import androidx.core.net.toUri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.ytdlp.android.data.model.VideoCodec
import com.ytdlp.android.data.model.VideoQuality
import com.ytdlp.android.data.preferences.PreferencesManager
import com.ytdlp.android.engine.YtDlpEngine
import com.ytdlp.android.updater.AppUpdateInfo
import com.ytdlp.android.updater.AppUpdater
import com.ytdlp.android.updater.BinaryUpdater
import com.ytdlp.android.updater.UpdateInfo
import com.ytdlp.android.util.CodecSupportChecker
import com.ytdlp.android.util.CodecSupportInfo
import com.ytdlp.android.util.SubtitleParser
import com.ytdlp.android.util.hasLegacyWritePermission
import com.ytdlp.android.util.hasPersistedSafGrant
import com.ytdlp.android.util.isAppPrivateDirectory
import com.ytdlp.android.util.resolveTreeUriToPath
import com.ytdlp.ffmpeg.FFmpegBridge
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

sealed class UpdateCheckState<out T> {
    object Idle : UpdateCheckState<Nothing>()
    object Checking : UpdateCheckState<Nothing>()
    data class Success<T>(val data: T) : UpdateCheckState<T>()
    data class Error(val message: String) : UpdateCheckState<Nothing>()
}

class SettingsViewModel(application: Application) : AndroidViewModel(application) {

    private val preferencesManager = PreferencesManager(application)
    private val binaryUpdater = BinaryUpdater.getInstance(application)
    private val appUpdater = AppUpdater.getInstance(application)
    private val engine = YtDlpEngine.getInstance(application)

    val themeMode: StateFlow<String> = preferencesManager.themeMode
        .stateIn(viewModelScope, SharingStarted.Eagerly, "SYSTEM")

    val defaultQuality: StateFlow<VideoQuality> = preferencesManager.defaultQuality
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), VideoQuality.P720)

    val defaultVideoCodec: StateFlow<VideoCodec> = preferencesManager.defaultVideoCodec
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), VideoCodec.AUTO)

    private val _codecSupport = MutableStateFlow<Map<VideoCodec, CodecSupportInfo>>(emptyMap())
    val codecSupport: StateFlow<Map<VideoCodec, CodecSupportInfo>> = _codecSupport.asStateFlow()

    val defaultCustomFormat: StateFlow<String> = preferencesManager.defaultCustomFormat
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), "")

    val maxConcurrentDownloads: StateFlow<Int> = preferencesManager.maxConcurrentDownloads
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 2)

    val defaultOutputDir: StateFlow<String> = preferencesManager.defaultOutputDir
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), "")

    val defaultOutputUri: StateFlow<String> = preferencesManager.defaultOutputUri
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), "")

    val recentPaths: StateFlow<Set<String>> = preferencesManager.recentPaths
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptySet())

    val defaultEmbedSubtitles: StateFlow<Boolean> = preferencesManager.defaultEmbedSubtitles
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), true)

    val defaultSubtitleLang: StateFlow<String> = preferencesManager.defaultSubtitleLang
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), "en")

    val defaultAutoSubtitles: StateFlow<Boolean> = preferencesManager.defaultAutoSubtitles
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), true)

    val defaultDownloadLyrics: StateFlow<Boolean> = preferencesManager.defaultDownloadLyrics
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    val isSetupCompleteState: StateFlow<Boolean?> = preferencesManager.isSetupComplete
        .map<Boolean, Boolean?> { it }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val isSetupComplete: StateFlow<Boolean> = isSetupCompleteState
        .map { it == true }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    private val _ytDlpUpdateState = MutableStateFlow<UpdateCheckState<UpdateInfo>>(UpdateCheckState.Idle)
    val ytDlpUpdateState: StateFlow<UpdateCheckState<UpdateInfo>> = _ytDlpUpdateState.asStateFlow()

    private val _isUpdatingYtDlp = MutableStateFlow(false)
    val isUpdatingYtDlp: StateFlow<Boolean> = _isUpdatingYtDlp.asStateFlow()

    private val _ytDlpUpdateProgress = MutableStateFlow(0f)
    val ytDlpUpdateProgress: StateFlow<Float> = _ytDlpUpdateProgress.asStateFlow()

    private val _installedYtDlpVersion = MutableStateFlow("Loading...")
    val installedYtDlpVersion: StateFlow<String> = _installedYtDlpVersion.asStateFlow()

    private val _isFfmpegReadyFlow = MutableStateFlow(false)
    val isFfmpegReadyFlow: StateFlow<Boolean> = _isFfmpegReadyFlow.asStateFlow()

    private val _ffmpegVersion = MutableStateFlow("Checking...")
    val ffmpegVersion: StateFlow<String> = _ffmpegVersion.asStateFlow()

    private val _appUpdateState = MutableStateFlow<UpdateCheckState<AppUpdateInfo>>(UpdateCheckState.Idle)
    val appUpdateState: StateFlow<UpdateCheckState<AppUpdateInfo>> = _appUpdateState.asStateFlow()

    private val _isDownloadingAppUpdate = MutableStateFlow(false)
    val isDownloadingAppUpdate: StateFlow<Boolean> = _isDownloadingAppUpdate.asStateFlow()

    private val _appDownloadProgress = MutableStateFlow(0f)
    val appDownloadProgress: StateFlow<Float> = _appDownloadProgress.asStateFlow()

    private val _snackbarChannel = Channel<String>(Channel.BUFFERED)
    val snackbarEvent = _snackbarChannel.receiveAsFlow()

    init {
        refreshInstalledYtDlpVersion()
        refreshFfmpegStatus()
        viewModelScope.launch(Dispatchers.Default) {
            _codecSupport.value = CodecSupportChecker.checkAllCodecs()
        }
        viewModelScope.launch {
            val app = getApplication<Application>()
            val recovered = withContext(Dispatchers.IO) {
                preferencesManager.sanitizeAndRecoverOutputLocation(
                    sdkInt = Build.VERSION.SDK_INT,
                    hasPersistedSafGrant = { uri -> hasPersistedSafGrant(app, uri) },
                    isAppPrivateDir = { path -> isAppPrivateDirectory(app, path) }
                )
            }
            if (recovered.wasRecovered) {
                _snackbarChannel.send(
                    recovered.reason ?: "Saved folder was unavailable; reset to Public Downloads"
                )
            }
        }
    }

    fun refreshInstalledYtDlpVersion() {
        viewModelScope.launch {
            _installedYtDlpVersion.value = engine.getYtDlpVersionAsync()
        }
    }

    fun refreshFfmpegStatus() {
        viewModelScope.launch {
            val (ready, version) = withContext(Dispatchers.IO) {
                val isReady = binaryUpdater.isFfmpegReady()
                val ver = if (isReady) FFmpegBridge.getFFmpegVersion() else "Not loaded"
                isReady to ver
            }
            _isFfmpegReadyFlow.value = ready
            _ffmpegVersion.value = version
        }
    }

    fun setThemeMode(mode: String) {
        viewModelScope.launch {
            preferencesManager.setThemeMode(mode)
        }
    }

    fun setDefaultQuality(quality: VideoQuality) {
        viewModelScope.launch {
            preferencesManager.setDefaultQuality(quality)
        }
    }

    fun setDefaultVideoCodec(codec: VideoCodec) {
        viewModelScope.launch {
            preferencesManager.setDefaultVideoCodec(codec)
        }
    }

    fun setDefaultCustomFormat(format: String) {
        viewModelScope.launch {
            preferencesManager.setDefaultCustomFormat(format)
        }
    }

    fun setMaxConcurrentDownloads(max: Int) {
        viewModelScope.launch {
            preferencesManager.setMaxConcurrentDownloads(max.coerceIn(1, 5))
        }
    }

    fun setDefaultEmbedSubtitles(enabled: Boolean) {
        viewModelScope.launch {
            preferencesManager.setDefaultEmbedSubtitles(enabled)
        }
    }

    fun setDefaultAutoSubtitles(enabled: Boolean) {
        viewModelScope.launch {
            preferencesManager.setDefaultAutoSubtitles(enabled)
        }
    }

    fun setDefaultDownloadLyrics(enabled: Boolean) {
        viewModelScope.launch {
            preferencesManager.setDefaultDownloadLyrics(enabled)
        }
    }

    fun setDefaultSubtitleLang(lang: String) {
        val normalized = SubtitleParser.formatLanguages(SubtitleParser.resolveOnCommit(lang))
        viewModelScope.launch {
            preferencesManager.setDefaultSubtitleLang(normalized)
        }
    }

    fun setDefaultOutputLocation(path: String, uri: String = "") {
        viewModelScope.launch {
            val app = getApplication<Application>()
            val trimmedUri = uri.trim()
            if (trimmedUri.isNotEmpty()) {
                val hasGrant = withContext(Dispatchers.IO) {
                    hasPersistedSafGrant(app, trimmedUri)
                }
                if (!hasGrant) {
                    _snackbarChannel.send("Selected folder is not writable or permission was not granted.")
                    return@launch
                }
                val cleanPath = path.trim()
                    .takeIf { it.isNotEmpty() && !it.startsWith("/tree/") && !it.startsWith("content://") }
                    ?: runCatching { resolveTreeUriToPath(trimmedUri.toUri()) }.getOrDefault("")
                preferencesManager.setDefaultOutputLocation(cleanPath, trimmedUri)
                return@launch
            }

            val trimmedPath = path.trim()
            if (trimmedPath.isEmpty()) {
                resetOutputLocation()
                return@launch
            }

            val isAppPrivate = withContext(Dispatchers.IO) {
                isAppPrivateDirectory(app, trimmedPath)
            }
            if (isAppPrivate) {
                setAppPrivateStorage(trimmedPath)
                return@launch
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val matchingTreeUri = withContext(Dispatchers.IO) {
                    app.contentResolver.persistedUriPermissions
                        .firstOrNull { perm ->
                            perm.isWritePermission &&
                                resolveTreeUriToPath(perm.uri) == trimmedPath &&
                                hasPersistedSafGrant(app, perm.uri.toString())
                        }
                        ?.uri
                }
                if (matchingTreeUri != null) {
                    preferencesManager.setDefaultOutputLocation(trimmedPath, matchingTreeUri.toString())
                } else {
                    _snackbarChannel.send("Folder access expired — tap Choose Folder to re-select")
                }
            } else {
                val canWriteLegacy = withContext(Dispatchers.IO) {
                    if (!hasLegacyWritePermission(app)) return@withContext false
                    if (trimmedPath.startsWith("/tree/") || trimmedPath.startsWith("content://")) {
                        return@withContext false
                    }
                    val dir = File(trimmedPath)
                    (dir.exists() || dir.mkdirs()) && dir.isDirectory && dir.canWrite()
                }
                if (canWriteLegacy) {
                    preferencesManager.setDefaultOutputLocation(trimmedPath, "")
                } else {
                    _snackbarChannel.send("Storage permission required or folder is not writable.")
                }
            }
        }
    }

    fun resetOutputLocation() {
        viewModelScope.launch {
            preferencesManager.resetOutputLocation()
        }
    }

    fun setAppPrivateStorage(customDir: String? = null) {
        viewModelScope.launch {
            val app = getApplication<Application>()
            val targetPath = withContext(Dispatchers.IO) {
                val dir = customDir?.trim()?.takeIf { it.isNotEmpty() }?.let { File(it) }
                    ?: app.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
                    ?: File(app.filesDir, "Downloads")
                if (!dir.exists()) {
                    dir.mkdirs()
                }
                dir.absolutePath
            }
            preferencesManager.setDefaultOutputLocation(targetPath, "")
        }
    }

    fun markSetupComplete() {
        viewModelScope.launch {
            preferencesManager.setSetupComplete(true)
        }
    }

    fun isFfmpegReady(): Boolean {
        return binaryUpdater.isFfmpegReady()
    }

    fun checkForYtDlpUpdate() {
        if (_ytDlpUpdateState.value is UpdateCheckState.Checking || _isUpdatingYtDlp.value) return
        _ytDlpUpdateState.value = UpdateCheckState.Checking
        viewModelScope.launch {
            try {
                val current = engine.getYtDlpVersionAsync()
                _installedYtDlpVersion.value = current
                val result = binaryUpdater.checkYtDlpUpdate(current)
                result.onSuccess { info ->
                    _ytDlpUpdateState.value = UpdateCheckState.Success(info)
                }.onFailure { err ->
                    _ytDlpUpdateState.value = UpdateCheckState.Error(err.message ?: "Failed to check for updates")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _ytDlpUpdateState.value = UpdateCheckState.Error(e.message ?: "Failed to check for updates")
            }
        }
    }

    fun downloadAndApplyYtDlpUpdate(downloadUrl: String) {
        if (_isUpdatingYtDlp.value || _ytDlpUpdateState.value is UpdateCheckState.Checking) return
        if (downloadUrl.isBlank()) {
            _ytDlpUpdateState.value = UpdateCheckState.Error("No yt-dlp download URL available")
            return
        }
        _isUpdatingYtDlp.value = true
        _ytDlpUpdateProgress.value = 0f
        viewModelScope.launch {
            try {
                val result = binaryUpdater.downloadYtDlpUpdate(downloadUrl) { progress ->
                    _ytDlpUpdateProgress.value = progress.coerceIn(0f, 1f)
                }
                if (result.isSuccess) {
                    val reloadRes = engine.reloadEngine()
                    if (reloadRes.isSuccess) {
                        val updatedVersion = reloadRes.getOrNull()?.takeIf { it.isNotBlank() }
                            ?: engine.getYtDlpVersionAsync()
                        _installedYtDlpVersion.value = updatedVersion
                        _ytDlpUpdateState.value = UpdateCheckState.Success(
                            UpdateInfo(
                                currentVersion = updatedVersion,
                                latestVersion = updatedVersion,
                                hasUpdate = false
                            )
                        )
                    } else {
                        val rolledBack = withContext(Dispatchers.IO) {
                            binaryUpdater.rollbackYtDlpUpdate()
                        }
                        val reloadErr = reloadRes.exceptionOrNull()?.message ?: "Failed to reload updated yt-dlp"
                        val rollbackSuffix = if (rolledBack) {
                            " (rolled back to previous version)"
                        } else {
                            " (rollback failed)"
                        }
                        _ytDlpUpdateState.value = UpdateCheckState.Error("$reloadErr$rollbackSuffix")
                    }
                } else {
                    _ytDlpUpdateState.value = UpdateCheckState.Error(
                        result.exceptionOrNull()?.message ?: "Failed to update yt-dlp"
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _ytDlpUpdateState.value = UpdateCheckState.Error(e.message ?: "Failed to update yt-dlp")
            } finally {
                _isUpdatingYtDlp.value = false
            }
        }
    }

    fun checkForAppUpdate() {
        if (_appUpdateState.value is UpdateCheckState.Checking || _isDownloadingAppUpdate.value) return
        _appUpdateState.value = UpdateCheckState.Checking
        viewModelScope.launch {
            try {
                val result: Result<AppUpdateInfo> = appUpdater.checkForUpdate()
                result.onSuccess { info: AppUpdateInfo ->
                    _appUpdateState.value = UpdateCheckState.Success(info)
                }.onFailure { err ->
                    _appUpdateState.value = UpdateCheckState.Error(err.message ?: "Failed to check for updates")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _appUpdateState.value = UpdateCheckState.Error(e.message ?: "Failed to check for updates")
            }
        }
    }

    fun downloadAndInstallAppUpdate(apkUrl: String) {
        if (_isDownloadingAppUpdate.value || _appUpdateState.value is UpdateCheckState.Checking) return
        if (apkUrl.isBlank()) {
            _appUpdateState.value = UpdateCheckState.Error("No APK download URL available")
            return
        }
        _isDownloadingAppUpdate.value = true
        _appDownloadProgress.value = 0f
        viewModelScope.launch {
            try {
                val result: Result<File> = appUpdater.downloadApk(apkUrl) { progress: Float ->
                    _appDownloadProgress.value = progress.coerceIn(0f, 1f)
                }
                result.onSuccess { file: File ->
                    appUpdater.installApk(file).onFailure { err ->
                        _snackbarChannel.send(err.message ?: "Failed to launch APK installer")
                    }
                }.onFailure { err ->
                    _appUpdateState.value = UpdateCheckState.Error(err.message ?: "Failed to download APK")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _appUpdateState.value = UpdateCheckState.Error(e.message ?: "Failed to download APK")
            } finally {
                _isDownloadingAppUpdate.value = false
            }
        }
    }
}
