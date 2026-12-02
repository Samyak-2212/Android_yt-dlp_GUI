package com.ytdlp.android.ui.download

import android.app.Application
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.ytdlp.android.data.model.DownloadStatus
import com.ytdlp.android.data.model.DownloadTask
import com.ytdlp.android.data.model.SubtitleConfig
import com.ytdlp.android.data.model.VideoCodec
import com.ytdlp.android.data.model.VideoInfo
import com.ytdlp.android.data.model.VideoQuality
import com.ytdlp.android.data.preferences.PreferencesManager
import com.ytdlp.android.data.repository.DownloadRepository
import com.ytdlp.android.engine.YtDlpEngine
import com.ytdlp.android.service.DownloadService
import com.ytdlp.android.util.CodecSupportChecker
import com.ytdlp.android.util.CodecSupportInfo
import com.ytdlp.android.util.SubtitleParser
import com.ytdlp.android.util.UrlExtractor
import com.ytdlp.android.util.hasLegacyWritePermission
import com.ytdlp.android.util.hasPersistedSafGrant
import com.ytdlp.android.util.isAppPrivateDirectory
import com.ytdlp.android.util.resolveTreeUriToPath
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

data class DownloadSnackbarEvent(
    val message: String,
    val actionLabel: String? = null,
    val clipboardUrl: String? = null
)

class DownloadViewModel(application: Application) : AndroidViewModel(application) {

    private val engine = YtDlpEngine.getInstance(application)
    private val repository = DownloadRepository.getInstance(application)
    private val preferencesManager = PreferencesManager(application)

    val activeTasks: StateFlow<List<DownloadTask>> = repository.activeTasks

    val recentPaths: StateFlow<Set<String>> = preferencesManager.recentPaths
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptySet())

    private val _url = MutableStateFlow("")
    val url: StateFlow<String> = _url.asStateFlow()

    private val _videoInfo = MutableStateFlow<VideoInfo?>(null)
    val videoInfo: StateFlow<VideoInfo?> = _videoInfo.asStateFlow()

    private val _isExtracting = MutableStateFlow(false)
    val isExtracting: StateFlow<Boolean> = _isExtracting.asStateFlow()

    private val _selectedQuality = MutableStateFlow(VideoQuality.P720)
    val selectedQuality: StateFlow<VideoQuality> = _selectedQuality.asStateFlow()

    private val _defaultCodec = MutableStateFlow(VideoCodec.AUTO)
    val defaultCodec: StateFlow<VideoCodec> = _defaultCodec.asStateFlow()

    private val _selectedCodec = MutableStateFlow(VideoCodec.AUTO)
    val selectedCodec: StateFlow<VideoCodec> = _selectedCodec.asStateFlow()

    private val _codecOverrideEnabled = MutableStateFlow(false)
    val codecOverrideEnabled: StateFlow<Boolean> = _codecOverrideEnabled.asStateFlow()

    private val _codecSupport = MutableStateFlow<Map<VideoCodec, CodecSupportInfo>>(emptyMap())
    val codecSupport: StateFlow<Map<VideoCodec, CodecSupportInfo>> = _codecSupport.asStateFlow()

    private val _customFormat = MutableStateFlow("")
    val customFormat: StateFlow<String> = _customFormat.asStateFlow()

    private val _subtitleConfig = MutableStateFlow(SubtitleConfig())
    val subtitleConfig: StateFlow<SubtitleConfig> = _subtitleConfig.asStateFlow()

    private val _downloadLyrics = MutableStateFlow(false)
    val downloadLyrics: StateFlow<Boolean> = _downloadLyrics.asStateFlow()

    private val _outputDir = MutableStateFlow("")
    val outputDir: StateFlow<String> = _outputDir.asStateFlow()

    private val _outputUri = MutableStateFlow("")
    val outputUri: StateFlow<String> = _outputUri.asStateFlow()

    private val _snackbarChannel = Channel<DownloadSnackbarEvent>(Channel.BUFFERED)
    val snackbarEvent = _snackbarChannel.receiveAsFlow()

    private var hasCheckedClipboardThisSession = false

    private var qualityEditedInSession = false
    private var customFormatEditedInSession = false
    private var subtitleEditedInSession = false
    private var lyricsEditedInSession = false

    private var lastAppliedDefaultQuality: VideoQuality? = null
    private var lastAppliedDefaultCustomFormat: String? = null
    private var lastAppliedDefaultSubtitleTuple: Triple<Boolean, String, Boolean>? = null
    private var lastAppliedDefaultLyrics: Boolean? = null

    private var extractJob: Job? = null

    init {
        viewModelScope.launch(Dispatchers.Default) {
            _codecSupport.value = CodecSupportChecker.checkAllCodecs()
        }

        viewModelScope.launch {
            preferencesManager.defaultVideoCodec.collect { defaultCodec ->
                _defaultCodec.value = defaultCodec
                if (!_codecOverrideEnabled.value) {
                    _selectedCodec.value = defaultCodec
                }
            }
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
            _outputDir.value = recovered.outputDir
            _outputUri.value = recovered.outputUri
            if (recovered.wasRecovered) {
                _snackbarChannel.send(
                    DownloadSnackbarEvent(
                        message = recovered.reason
                            ?: "Saved folder was unavailable; reset to Public Downloads"
                    )
                )
            }

            launch {
                combine(
                    preferencesManager.defaultOutputDir,
                    preferencesManager.defaultOutputUri
                ) { dir, uri -> dir to uri }.collect { (dir, uri) ->
                    _outputDir.value = dir
                    _outputUri.value = uri
                }
            }
        }

        viewModelScope.launch {
            preferencesManager.defaultQuality.collect { defaultQuality ->
                if (!qualityEditedInSession || lastAppliedDefaultQuality != defaultQuality) {
                    _selectedQuality.value = defaultQuality
                    lastAppliedDefaultQuality = defaultQuality
                    qualityEditedInSession = false
                }
            }
        }

        viewModelScope.launch {
            preferencesManager.defaultCustomFormat.collect { defaultFormat ->
                if (!customFormatEditedInSession || lastAppliedDefaultCustomFormat != defaultFormat) {
                    _customFormat.value = defaultFormat
                    lastAppliedDefaultCustomFormat = defaultFormat
                    customFormatEditedInSession = false
                }
            }
        }

        viewModelScope.launch {
            combine(
                preferencesManager.defaultEmbedSubtitles,
                preferencesManager.defaultSubtitleLang,
                preferencesManager.defaultAutoSubtitles
            ) { embed, lang, autoSubs ->
                Triple(embed, lang, autoSubs)
            }.collect { tuple ->
                if (!subtitleEditedInSession || lastAppliedDefaultSubtitleTuple != tuple) {
                    val (embed, lang, autoSubs) = tuple
                    _subtitleConfig.value = _subtitleConfig.value.copy(
                        embedInVideo = embed,
                        languages = SubtitleParser.resolveOnCommit(lang),
                        includeAutoGenerated = autoSubs
                    )
                    lastAppliedDefaultSubtitleTuple = tuple
                    subtitleEditedInSession = false
                }
            }
        }

        viewModelScope.launch {
            preferencesManager.defaultDownloadLyrics.collect { defaultLyrics ->
                if (!lyricsEditedInSession || lastAppliedDefaultLyrics != defaultLyrics) {
                    _downloadLyrics.value = defaultLyrics
                    lastAppliedDefaultLyrics = defaultLyrics
                    lyricsEditedInSession = false
                }
            }
        }
    }

    fun onUrlChanged(newUrl: String) {
        _url.value = newUrl
        extractJob?.cancel()
        _isExtracting.value = false
        val trimmed = newUrl.trim()
        if (UrlExtractor.isValidHttpUrl(trimmed)) {
            extractJob = viewModelScope.launch {
                delay(600)
                fetchVideoInfoInternal(trimmed)
            }
        } else {
            _videoInfo.value = null
        }
    }

    fun fetchVideoInfo(urlToFetch: String = _url.value) {
        val trimmed = urlToFetch.trim()
        extractJob?.cancel()
        if (!UrlExtractor.isValidHttpUrl(trimmed)) {
            _isExtracting.value = false
            _videoInfo.value = null
            viewModelScope.launch {
                _snackbarChannel.send(
                    DownloadSnackbarEvent("Please enter a valid http:// or https:// URL")
                )
            }
            return
        }
        extractJob = viewModelScope.launch {
            fetchVideoInfoInternal(trimmed)
        }
    }

    private suspend fun fetchVideoInfoInternal(urlToFetch: String) {
        val trimmed = urlToFetch.trim()
        if (!UrlExtractor.isValidHttpUrl(trimmed)) {
            _isExtracting.value = false
            _videoInfo.value = null
            return
        }
        _isExtracting.value = true
        try {
            val result = engine.extractInfo(trimmed)
            if (_url.value.trim() != trimmed) {
                return
            }
            result.onSuccess { info ->
                _videoInfo.value = info
            }.onFailure { err ->
                _videoInfo.value = null
                _snackbarChannel.send(
                    DownloadSnackbarEvent("Could not fetch info: ${err.message ?: "Unknown error"}")
                )
            }
        } catch (e: CancellationException) {
            throw e
        } finally {
            if (_url.value.trim() == trimmed) {
                _isExtracting.value = false
            }
        }
    }

    fun onQualitySelected(quality: VideoQuality) {
        qualityEditedInSession = true
        _selectedQuality.value = quality
    }

    fun onCustomFormatChanged(format: String) {
        customFormatEditedInSession = true
        _customFormat.value = format
    }

    fun onSubtitleConfigChanged(config: SubtitleConfig) {
        subtitleEditedInSession = true
        _subtitleConfig.value = config
    }

    fun onLyricsToggleChanged(enabled: Boolean) {
        lyricsEditedInSession = true
        _downloadLyrics.value = enabled
    }

    fun onPathSelected(path: String, uri: Uri?) {
        viewModelScope.launch {
            val app = getApplication<Application>()
            if (uri != null) {
                val uriStr = uri.toString()
                val hasGrant = withContext(Dispatchers.IO) {
                    hasPersistedSafGrant(app, uriStr)
                }
                if (!hasGrant) {
                    _snackbarChannel.send(
                        DownloadSnackbarEvent("Selected folder is not writable or permission was not granted.")
                    )
                    return@launch
                }
                val cleanPath = path.trim()
                    .takeIf { it.isNotEmpty() && !it.startsWith("/tree/") && !it.startsWith("content://") }
                    ?: resolveTreeUriToPath(uri)
                _outputDir.value = cleanPath
                _outputUri.value = uriStr
                preferencesManager.setDefaultOutputLocation(cleanPath, uriStr)
                return@launch
            }

            val trimmedPath = path.trim()
            if (trimmedPath.isEmpty()) {
                resetToPublicDownloads()
                return@launch
            }

            if (isAppPrivateDirectory(app, trimmedPath)) {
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
                    val uriStr = matchingTreeUri.toString()
                    _outputDir.value = trimmedPath
                    _outputUri.value = uriStr
                    preferencesManager.setDefaultOutputLocation(trimmedPath, uriStr)
                } else {
                    _snackbarChannel.send(
                        DownloadSnackbarEvent("Folder access expired — tap Choose Folder to re-select")
                    )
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
                    _outputDir.value = trimmedPath
                    _outputUri.value = ""
                    preferencesManager.setDefaultOutputLocation(trimmedPath, "")
                } else {
                    _snackbarChannel.send(
                        DownloadSnackbarEvent("Storage permission required or folder is not writable.")
                    )
                }
            }
        }
    }

    fun onCodecOverrideToggled(enabled: Boolean) {
        _codecOverrideEnabled.value = enabled
        if (!enabled) {
            _selectedCodec.value = _defaultCodec.value
        }
    }

    fun onCodecSelected(codec: VideoCodec) {
        _selectedCodec.value = codec
    }

    fun resetToPublicDownloads() {
        viewModelScope.launch {
            _outputDir.value = ""
            _outputUri.value = ""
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
            _outputDir.value = targetPath
            _outputUri.value = ""
            preferencesManager.setDefaultOutputLocation(targetPath, "")
        }
    }

    fun startDownload() {
        val targetUrl = _url.value.trim()
        if (!UrlExtractor.isValidHttpUrl(targetUrl)) {
            viewModelScope.launch {
                _snackbarChannel.send(
                    DownloadSnackbarEvent("Please enter a valid http:// or https:// URL")
                )
            }
            return
        }

        val quality = _selectedQuality.value
        val resolvedCustomFormat = if (quality == VideoQuality.CUSTOM) {
            _customFormat.value.trim()
        } else {
            ""
        }
        if (quality == VideoQuality.CUSTOM && resolvedCustomFormat.isEmpty()) {
            viewModelScope.launch {
                _snackbarChannel.send(
                    DownloadSnackbarEvent("Please enter a custom yt-dlp format string")
                )
            }
            return
        }

        extractJob?.cancel()
        _isExtracting.value = false

        val currentSubConfig = _subtitleConfig.value
        val effectiveSubConfig = if (currentSubConfig.languages.isEmpty()) {
            currentSubConfig.copy(languages = listOf("en"))
        } else {
            currentSubConfig
        }

        val effectiveCodec = if (_codecOverrideEnabled.value) _selectedCodec.value else _defaultCodec.value
        val title = _videoInfo.value?.title?.takeIf { it.isNotBlank() } ?: "Download"
        val task = DownloadTask(
            id = UUID.randomUUID().toString(),
            url = targetUrl,
            title = title,
            quality = quality,
            codec = effectiveCodec,
            customFormat = resolvedCustomFormat,
            subtitleConfig = effectiveSubConfig,
            downloadLyrics = _downloadLyrics.value,
            outputDir = _outputDir.value,
            outputUri = _outputUri.value,
            status = DownloadStatus.PENDING
        )

        repository.addTask(task)
        DownloadService.startDownload(getApplication(), task)

        _url.value = ""
        _videoInfo.value = null

        viewModelScope.launch {
            _snackbarChannel.send(DownloadSnackbarEvent("Download started for: $title"))
        }
    }

    fun cancelTask(taskId: String) {
        DownloadService.cancelDownload(getApplication(), taskId)
    }

    fun dismissTask(taskId: String) {
        repository.removeActiveTask(taskId)
    }

    fun checkClipboardForUrl() {
        if (hasCheckedClipboardThisSession || _url.value.isNotBlank()) return
        hasCheckedClipboardThisSession = true
        try {
            val app = getApplication<Application>()
            val clipboard = app.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
            val clip = clipboard.primaryClip ?: return
            if (clip.itemCount > 0) {
                val rawText = clip.getItemAt(0)?.coerceToText(app)?.toString()?.trim().orEmpty()
                val foundUrl = UrlExtractor.findUrlInText(rawText)
                if (foundUrl != null && foundUrl != _url.value.trim()) {
                    viewModelScope.launch {
                        _snackbarChannel.send(
                            DownloadSnackbarEvent(
                                message = "Found link on clipboard",
                                actionLabel = "Paste",
                                clipboardUrl = foundUrl
                            )
                        )
                    }
                }
            }
        } catch (_: Exception) {}
    }

    fun reportUiError(message: String) {
        viewModelScope.launch {
            _snackbarChannel.send(DownloadSnackbarEvent(message))
        }
    }
}
