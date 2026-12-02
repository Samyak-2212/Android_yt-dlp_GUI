package com.ytdlp.android.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.BrightnessMedium
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Gavel
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.LightMode
import androidx.compose.material.icons.filled.NewReleases
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.ytdlp.android.BuildConfig
import com.ytdlp.android.data.model.VideoCodec
import com.ytdlp.android.data.model.VideoQuality
import com.ytdlp.android.ui.download.components.SaveLocationPicker
import com.ytdlp.android.ui.theme.AccentGreen
import com.ytdlp.android.util.SubtitleParser
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    modifier: Modifier = Modifier,
    viewModel: SettingsViewModel = viewModel()
) {
    val themeMode by viewModel.themeMode.collectAsStateWithLifecycle()
    val defaultQuality by viewModel.defaultQuality.collectAsStateWithLifecycle()
    val defaultVideoCodec by viewModel.defaultVideoCodec.collectAsStateWithLifecycle()
    val codecSupport by viewModel.codecSupport.collectAsStateWithLifecycle()
    val defaultCustomFormat by viewModel.defaultCustomFormat.collectAsStateWithLifecycle()
    val maxConcurrent by viewModel.maxConcurrentDownloads.collectAsStateWithLifecycle()
    val defaultOutputDir by viewModel.defaultOutputDir.collectAsStateWithLifecycle()
    val defaultOutputUri by viewModel.defaultOutputUri.collectAsStateWithLifecycle()
    val recentPaths by viewModel.recentPaths.collectAsStateWithLifecycle()
    val defaultEmbedSubtitles by viewModel.defaultEmbedSubtitles.collectAsStateWithLifecycle()
    val defaultSubtitleLang by viewModel.defaultSubtitleLang.collectAsStateWithLifecycle()
    val defaultAutoSubtitles by viewModel.defaultAutoSubtitles.collectAsStateWithLifecycle()
    val defaultDownloadLyrics by viewModel.defaultDownloadLyrics.collectAsStateWithLifecycle()

    val ytDlpUpdateState by viewModel.ytDlpUpdateState.collectAsStateWithLifecycle()
    val isUpdatingYtDlp by viewModel.isUpdatingYtDlp.collectAsStateWithLifecycle()
    val ytDlpUpdateProgress by viewModel.ytDlpUpdateProgress.collectAsStateWithLifecycle()
    val installedYtDlpVersion by viewModel.installedYtDlpVersion.collectAsStateWithLifecycle()
    val isFfmpegReady by viewModel.isFfmpegReadyFlow.collectAsStateWithLifecycle()
    val ffmpegVersion by viewModel.ffmpegVersion.collectAsStateWithLifecycle()
    val appUpdateState by viewModel.appUpdateState.collectAsStateWithLifecycle()
    val isDownloadingAppUpdate by viewModel.isDownloadingAppUpdate.collectAsStateWithLifecycle()
    val appDownloadProgress by viewModel.appDownloadProgress.collectAsStateWithLifecycle()

    var qualityDropdownExpanded by remember { mutableStateOf(false) }
    var codecDropdownExpanded by remember { mutableStateOf(false) }
    val snackbarHostState = remember { SnackbarHostState() }
    val coroutineScope = rememberCoroutineScope()
    val focusManager = LocalFocusManager.current
    val uriHandler = LocalUriHandler.current

    val openUrl: (String) -> Unit = { url ->
        try {
            uriHandler.openUri(url)
        } catch (_: Exception) {
            coroutineScope.launch {
                snackbarHostState.currentSnackbarData?.dismiss()
                snackbarHostState.showSnackbar("Unable to open link")
            }
        }
    }

    var customFormatDraft by remember { mutableStateOf(defaultCustomFormat) }
    var isCustomFormatFocused by remember { mutableStateOf(false) }
    var hasUserEditedCustomFormat by remember { mutableStateOf(false) }
    val latestCustomFormatDraft by rememberUpdatedState(customFormatDraft)
    val latestDefaultCustomFormat by rememberUpdatedState(defaultCustomFormat)
    val latestHasUserEditedCustomFormat by rememberUpdatedState(hasUserEditedCustomFormat)

    var subtitleLangDraft by remember { mutableStateOf(defaultSubtitleLang) }
    var isSubtitleLangFocused by remember { mutableStateOf(false) }
    var hasUserEditedSubtitleLang by remember { mutableStateOf(false) }
    val latestSubtitleLangDraft by rememberUpdatedState(subtitleLangDraft)
    val latestDefaultSubtitleLang by rememberUpdatedState(defaultSubtitleLang)
    val latestHasUserEditedSubtitleLang by rememberUpdatedState(hasUserEditedSubtitleLang)

    var concurrentSliderValue by remember(maxConcurrent) {
        mutableFloatStateOf(maxConcurrent.toFloat())
    }

    LaunchedEffect(Unit) {
        viewModel.refreshFfmpegStatus()
    }

    LaunchedEffect(Unit) {
        viewModel.snackbarEvent.collect { message ->
            snackbarHostState.currentSnackbarData?.dismiss()
            snackbarHostState.showSnackbar(message)
        }
    }

    LaunchedEffect(defaultCustomFormat, hasUserEditedCustomFormat) {
        if (!hasUserEditedCustomFormat && customFormatDraft != defaultCustomFormat) {
            customFormatDraft = defaultCustomFormat
        }
    }

    LaunchedEffect(customFormatDraft, defaultCustomFormat, hasUserEditedCustomFormat) {
        if (!hasUserEditedCustomFormat) return@LaunchedEffect
        if (customFormatDraft == defaultCustomFormat) {
            hasUserEditedCustomFormat = false
            return@LaunchedEffect
        }
        delay(400)
        viewModel.setDefaultCustomFormat(customFormatDraft)
    }

    LaunchedEffect(defaultSubtitleLang, hasUserEditedSubtitleLang) {
        if (!hasUserEditedSubtitleLang && subtitleLangDraft != defaultSubtitleLang) {
            subtitleLangDraft = defaultSubtitleLang
        }
    }

    LaunchedEffect(subtitleLangDraft, defaultSubtitleLang, hasUserEditedSubtitleLang) {
        if (!hasUserEditedSubtitleLang) return@LaunchedEffect
        if (subtitleLangDraft == defaultSubtitleLang) {
            hasUserEditedSubtitleLang = false
            return@LaunchedEffect
        }
        val normalizedDraft = SubtitleParser.formatLanguages(SubtitleParser.resolveOnCommit(subtitleLangDraft))
        if (subtitleLangDraft.isNotBlank() && normalizedDraft != defaultSubtitleLang) {
            delay(500)
            viewModel.setDefaultSubtitleLang(subtitleLangDraft)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            if (latestHasUserEditedCustomFormat && latestCustomFormatDraft != latestDefaultCustomFormat) {
                viewModel.setDefaultCustomFormat(latestCustomFormatDraft)
            }
            if (latestHasUserEditedSubtitleLang && latestSubtitleLangDraft != latestDefaultSubtitleLang) {
                viewModel.setDefaultSubtitleLang(latestSubtitleLangDraft)
            }
        }
    }

    Box(modifier = modifier.fillMaxSize()) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
        item { Spacer(modifier = Modifier.height(4.dp)) }

        // Section: Appearance
        item {
            Text(
                text = "Appearance",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.primary
            )
        }

        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(14.dp)) {
                    Text(
                        text = "App Theme",
                        style = MaterialTheme.typography.titleSmall
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        FilterChip(
                            selected = themeMode == "LIGHT",
                            onClick = { viewModel.setThemeMode("LIGHT") },
                            label = { Text("Light") },
                            leadingIcon = { Icon(Icons.Default.LightMode, contentDescription = null) }
                        )
                        FilterChip(
                            selected = themeMode == "DARK",
                            onClick = { viewModel.setThemeMode("DARK") },
                            label = { Text("Dark") },
                            leadingIcon = { Icon(Icons.Default.DarkMode, contentDescription = null) }
                        )
                        FilterChip(
                            selected = themeMode == "SYSTEM",
                            onClick = { viewModel.setThemeMode("SYSTEM") },
                            label = { Text("System") },
                            leadingIcon = { Icon(Icons.Default.BrightnessMedium, contentDescription = null) }
                        )
                    }
                }
            }
        }

        // Section: Download Defaults
        item {
            Text(
                text = "Download Defaults",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.primary
            )
        }

        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(14.dp)) {
                    Text(
                        text = "Default Video Quality",
                        style = MaterialTheme.typography.titleSmall
                    )
                    Spacer(modifier = Modifier.height(8.dp))

                    ExposedDropdownMenuBox(
                        expanded = qualityDropdownExpanded,
                        onExpandedChange = { qualityDropdownExpanded = it }
                    ) {
                        OutlinedTextField(
                            value = defaultQuality.label,
                            onValueChange = {},
                            readOnly = true,
                            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = qualityDropdownExpanded) },
                            modifier = Modifier
                                .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable)
                                .fillMaxWidth()
                        )
                        ExposedDropdownMenu(
                            expanded = qualityDropdownExpanded,
                            onDismissRequest = { qualityDropdownExpanded = false }
                        ) {
                            VideoQuality.entries.forEach { quality ->
                                DropdownMenuItem(
                                    text = { Text(quality.label) },
                                    onClick = {
                                        viewModel.setDefaultQuality(quality)
                                        qualityDropdownExpanded = false
                                    }
                                )
                            }
                        }
                    }

                    if (defaultQuality == VideoQuality.CUSTOM) {
                        Spacer(modifier = Modifier.height(8.dp))
                        OutlinedTextField(
                            value = customFormatDraft,
                            onValueChange = {
                                customFormatDraft = it
                                hasUserEditedCustomFormat = true
                            },
                            label = { Text("Custom yt-dlp Format String") },
                            placeholder = { Text("e.g. bv*[height<=1080]+ba/b") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                            keyboardActions = KeyboardActions(
                                onDone = {
                                    if (hasUserEditedCustomFormat && customFormatDraft != defaultCustomFormat) {
                                        viewModel.setDefaultCustomFormat(customFormatDraft)
                                    }
                                    focusManager.clearFocus()
                                }
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .onFocusChanged { focusState ->
                                    if (isCustomFormatFocused && !focusState.isFocused &&
                                        hasUserEditedCustomFormat && customFormatDraft != defaultCustomFormat
                                    ) {
                                        viewModel.setDefaultCustomFormat(customFormatDraft)
                                    }
                                    isCustomFormatFocused = focusState.isFocused
                                }
                        )
                    }

                    Spacer(modifier = Modifier.height(16.dp))

                    Text(
                        text = "Default Video Codec",
                        style = MaterialTheme.typography.titleSmall
                    )
                    Spacer(modifier = Modifier.height(8.dp))

                    val selectedCodecSupport = codecSupport[defaultVideoCodec]
                    ExposedDropdownMenuBox(
                        expanded = codecDropdownExpanded,
                        onExpandedChange = { codecDropdownExpanded = it }
                    ) {
                        val displayLabel = if (selectedCodecSupport != null && !selectedCodecSupport.isSupported) {
                            "${defaultVideoCodec.label} (Unsupported)"
                        } else {
                            defaultVideoCodec.label
                        }
                        OutlinedTextField(
                            value = displayLabel,
                            onValueChange = {},
                            readOnly = true,
                            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = codecDropdownExpanded) },
                            modifier = Modifier
                                .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable)
                                .fillMaxWidth()
                        )
                        ExposedDropdownMenu(
                            expanded = codecDropdownExpanded,
                            onDismissRequest = { codecDropdownExpanded = false }
                        ) {
                            VideoCodec.entries.forEach { codec ->
                                val info = codecSupport[codec]
                                val itemText = when {
                                    codec == VideoCodec.AUTO -> codec.label
                                    info == null -> codec.label
                                    info.isSupported -> "${codec.label} · Supported"
                                    else -> "${codec.label} · Unsupported"
                                }
                                DropdownMenuItem(
                                    text = { Text(itemText) },
                                    onClick = {
                                        viewModel.setDefaultVideoCodec(codec)
                                        codecDropdownExpanded = false
                                    }
                                )
                            }
                        }
                    }

                    if (selectedCodecSupport != null && !selectedCodecSupport.isSupported) {
                        Spacer(modifier = Modifier.height(8.dp))
                        Card(
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.errorContainer
                            ),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Warning,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onErrorContainer,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = "${defaultVideoCodec.shortLabel} is not supported by this device's video decoders. Downloads are allowed, but playback may fail or play audio only.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onErrorContainer
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(16.dp))

                    Text(
                        text = "Max Concurrent Downloads: ${concurrentSliderValue.roundToInt()}",
                        style = MaterialTheme.typography.titleSmall
                    )
                    Slider(
                        value = concurrentSliderValue,
                        onValueChange = { concurrentSliderValue = it.roundToInt().toFloat() },
                        onValueChangeFinished = {
                            viewModel.setMaxConcurrentDownloads(concurrentSliderValue.roundToInt().coerceIn(1, 5))
                        },
                        valueRange = 1f..5f,
                        steps = 3,
                        modifier = Modifier.fillMaxWidth()
                    )

                    Spacer(modifier = Modifier.height(12.dp))
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    Spacer(modifier = Modifier.height(12.dp))

                    Text(
                        text = "Subtitles & Lyrics Defaults",
                        style = MaterialTheme.typography.titleSmall
                    )
                    Spacer(modifier = Modifier.height(8.dp))

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = "Embed Subtitles by Default",
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f)
                        )
                        Switch(
                            checked = defaultEmbedSubtitles,
                            onCheckedChange = { viewModel.setDefaultEmbedSubtitles(it) }
                        )
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = "Include Auto-Generated Captions",
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f)
                        )
                        Switch(
                            checked = defaultAutoSubtitles,
                            onCheckedChange = { viewModel.setDefaultAutoSubtitles(it) }
                        )
                    }

                    Spacer(modifier = Modifier.height(8.dp))

                    OutlinedTextField(
                        value = subtitleLangDraft,
                        onValueChange = {
                            subtitleLangDraft = it
                            hasUserEditedSubtitleLang = true
                        },
                        label = { Text("Default Subtitle Languages") },
                        placeholder = { Text("e.g. en, es, fr") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(
                            onDone = {
                                if (hasUserEditedSubtitleLang) {
                                    val normalized = SubtitleParser.formatLanguages(
                                        SubtitleParser.resolveOnCommit(subtitleLangDraft)
                                    )
                                    subtitleLangDraft = normalized
                                    viewModel.setDefaultSubtitleLang(normalized)
                                    if (normalized == defaultSubtitleLang) {
                                        hasUserEditedSubtitleLang = false
                                    }
                                }
                                focusManager.clearFocus()
                            }
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .onFocusChanged { focusState ->
                                if (isSubtitleLangFocused && !focusState.isFocused && hasUserEditedSubtitleLang) {
                                    val normalized = SubtitleParser.formatLanguages(
                                        SubtitleParser.resolveOnCommit(subtitleLangDraft)
                                    )
                                    subtitleLangDraft = normalized
                                    viewModel.setDefaultSubtitleLang(normalized)
                                    if (normalized == defaultSubtitleLang) {
                                        hasUserEditedSubtitleLang = false
                                    }
                                }
                                isSubtitleLangFocused = focusState.isFocused
                            }
                    )

                    Spacer(modifier = Modifier.height(8.dp))

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = "Download Lyrics by Default",
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f)
                        )
                        Switch(
                            checked = defaultDownloadLyrics,
                            onCheckedChange = { viewModel.setDefaultDownloadLyrics(it) }
                        )
                    }

                    Spacer(modifier = Modifier.height(12.dp))
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    Spacer(modifier = Modifier.height(12.dp))

                    SaveLocationPicker(
                        currentPath = defaultOutputDir,
                        currentUri = defaultOutputUri,
                        recentPaths = recentPaths,
                        onPathSelected = { path, uri ->
                            viewModel.setDefaultOutputLocation(path, uri?.toString().orEmpty())
                        },
                        onResetToPublicDownloads = { viewModel.resetOutputLocation() },
                        onSelectAppPrivateStorage = { viewModel.setAppPrivateStorage() }
                    )
                }
            }
        }

        // Section: Engines & Updates
        item {
            Text(
                text = "Engines & Updates",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.primary
            )
        }

        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(14.dp)) {
                    // yt-dlp version & check
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(text = "yt-dlp Engine", style = MaterialTheme.typography.titleSmall)
                            Text(
                                text = "Installed version: $installedYtDlpVersion",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }

                        OutlinedButton(
                            onClick = { viewModel.checkForYtDlpUpdate() },
                            enabled = !isUpdatingYtDlp && ytDlpUpdateState !is UpdateCheckState.Checking
                        ) {
                            Icon(Icons.Default.Refresh, contentDescription = null)
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Check")
                        }
                    }

                    when (val state = ytDlpUpdateState) {
                        is UpdateCheckState.Checking -> {
                            Spacer(modifier = Modifier.height(8.dp))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                CircularProgressIndicator(modifier = Modifier.width(16.dp).height(16.dp))
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("Checking GitHub for updates...", style = MaterialTheme.typography.bodySmall)
                            }
                        }
                        is UpdateCheckState.Success -> {
                            Spacer(modifier = Modifier.height(8.dp))
                            if (state.data.hasUpdate) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = "Update available: ${state.data.latestVersion}",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.primary,
                                            fontWeight = FontWeight.Bold
                                        )
                                    }

                                    Button(
                                        onClick = { viewModel.downloadAndApplyYtDlpUpdate(state.data.downloadUrl) },
                                        enabled = !isUpdatingYtDlp
                                    ) {
                                        Icon(
                                            Icons.Default.Download,
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp)
                                        )
                                        Spacer(modifier = Modifier.width(4.dp))
                                        Text("Update")
                                    }
                                }

                                if (isUpdatingYtDlp) {
                                    Spacer(modifier = Modifier.height(8.dp))
                                    if (ytDlpUpdateProgress > 0f) {
                                        val clampedProgress = ytDlpUpdateProgress.coerceIn(0f, 1f)
                                        LinearProgressIndicator(
                                            progress = { clampedProgress },
                                            modifier = Modifier.fillMaxWidth()
                                        )
                                        Spacer(modifier = Modifier.height(4.dp))
                                        Text(
                                            text = "Downloading & applying: ${(clampedProgress * 100).toInt()}%",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    } else {
                                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                                        Spacer(modifier = Modifier.height(4.dp))
                                        Text(
                                            text = "Downloading & applying update...",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                            } else {
                                Text(
                                    text = "yt-dlp is up to date!",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = AccentGreen
                                )
                            }
                        }
                        is UpdateCheckState.Error -> {
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = "Error: ${state.message}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                        else -> {}
                    }

                    Spacer(modifier = Modifier.height(16.dp))

                    // FFmpeg status
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(text = "FFmpeg Post-Processor", style = MaterialTheme.typography.titleSmall)
                            Text(
                                text = if (isFfmpegReady) ffmpegVersion else "Not loaded",
                                style = MaterialTheme.typography.bodySmall,
                                color = if (isFfmpegReady) AccentGreen else MaterialTheme.colorScheme.error
                            )
                        }

                        if (isFfmpegReady) {
                            Icon(Icons.Default.CheckCircle, contentDescription = null, tint = AccentGreen)
                        }
                    }

                    Spacer(modifier = Modifier.height(16.dp))

                    // App self-update
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(text = "App Version", style = MaterialTheme.typography.titleSmall)
                            Text(
                                text = "${com.ytdlp.android.updater.VersionSystem.formatDisplay(BuildConfig.VERSION_NAME)} (Build ${BuildConfig.VERSION_CODE})",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }

                        OutlinedButton(
                            onClick = { viewModel.checkForAppUpdate() },
                            enabled = !isDownloadingAppUpdate && appUpdateState !is UpdateCheckState.Checking
                        ) {
                            Icon(Icons.Default.SystemUpdate, contentDescription = null)
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Check Update")
                        }
                    }

                    when (val state = appUpdateState) {
                        is UpdateCheckState.Checking -> {
                            Spacer(modifier = Modifier.height(8.dp))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                CircularProgressIndicator(modifier = Modifier.width(16.dp).height(16.dp))
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("Checking for new APK...", style = MaterialTheme.typography.bodySmall)
                            }
                        }
                        is UpdateCheckState.Success -> {
                            Spacer(modifier = Modifier.height(8.dp))
                            if (state.data.isNewer) {
                                Column {
                                    Text(
                                        text = "New release found: ${com.ytdlp.android.updater.VersionSystem.formatDisplay(state.data.tagName)}",
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = FontWeight.Bold,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                    Spacer(modifier = Modifier.height(8.dp))
                                    if (isDownloadingAppUpdate) {
                                        if (appDownloadProgress > 0f) {
                                            val clampedProgress = appDownloadProgress.coerceIn(0f, 1f)
                                            LinearProgressIndicator(
                                                progress = { clampedProgress },
                                                modifier = Modifier.fillMaxWidth()
                                            )
                                            Spacer(modifier = Modifier.height(4.dp))
                                            Text(
                                                text = "Downloading APK: ${(clampedProgress * 100).toInt()}%",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        } else {
                                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                                            Spacer(modifier = Modifier.height(4.dp))
                                            Text(
                                                text = "Downloading APK...",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                    } else if (state.data.apkUrl.isNotBlank()) {
                                        Button(onClick = { viewModel.downloadAndInstallAppUpdate(state.data.apkUrl) }) {
                                            Text("Download & Install APK")
                                        }
                                    } else if (state.data.releaseUrl.isNotBlank()) {
                                        Text(
                                            text = "No APK asset attached to this release.",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                        Spacer(modifier = Modifier.height(6.dp))
                                        OutlinedButton(onClick = { openUrl(state.data.releaseUrl) }) {
                                            Icon(Icons.AutoMirrored.Filled.OpenInNew, contentDescription = null)
                                            Spacer(modifier = Modifier.width(4.dp))
                                            Text("Open Release Page")
                                        }
                                    } else {
                                        Text(
                                            text = "No APK download URL available.",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.error
                                        )
                                    }
                                }
                            } else {
                                Text(
                                    text = "App is on the latest version!",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = AccentGreen
                                )
                            }
                        }
                        is UpdateCheckState.Error -> {
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = "Error: ${state.message}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                        else -> {}
                    }
                }
            }
        }

        // Section: About
        item {
            Text(
                text = "About",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.primary
            )
        }

        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(14.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Info, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        Spacer(modifier = Modifier.width(8.dp))
                        Column {
                            Text(
                                text = "YT-DLP Android GUI",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = "${com.ytdlp.android.updater.VersionSystem.formatDisplay(BuildConfig.VERSION_NAME)} • GPL-3.0 License",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = "A native Material 3 interface for yt-dlp running on-device via embedded Python (Chaquopy) and in-process FFmpeg 9.1 JNI shared libraries.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    Spacer(modifier = Modifier.height(12.dp))
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    Spacer(modifier = Modifier.height(4.dp))

                    AboutLinkRow(
                        icon = Icons.Default.Code,
                        title = "GitHub Repository",
                        subtitle = "Samyak-2212/Android_yt-dlp_GUI",
                        onClick = { openUrl("https://github.com/Samyak-2212/Android_yt-dlp_GUI") }
                    )
                    AboutLinkRow(
                        icon = Icons.Default.NewReleases,
                        title = "App Releases",
                        subtitle = "Download APKs & changelogs",
                        onClick = { openUrl("https://github.com/Samyak-2212/Android_yt-dlp_GUI/releases") }
                    )
                    AboutLinkRow(
                        icon = Icons.Default.BugReport,
                        title = "Report an Issue",
                        subtitle = "Bug reports & feature requests",
                        onClick = { openUrl("https://github.com/Samyak-2212/Android_yt-dlp_GUI/issues") }
                    )
                    AboutLinkRow(
                        icon = Icons.Default.Terminal,
                        title = "FFmpeg 9.1 JNI Backend",
                        subtitle = "Samyak-2212/ffmpeg_yt-dlp_gui",
                        onClick = { openUrl("https://github.com/Samyak-2212/ffmpeg_yt-dlp_gui") }
                    )
                    AboutLinkRow(
                        icon = Icons.Default.Download,
                        title = "yt-dlp Project",
                        subtitle = "github.com/yt-dlp/yt-dlp",
                        onClick = { openUrl("https://github.com/yt-dlp/yt-dlp") }
                    )
                    AboutLinkRow(
                        icon = Icons.Default.Settings,
                        title = "Chaquopy Python Runtime",
                        subtitle = "chaquo.com/chaquopy",
                        onClick = { openUrl("https://chaquo.com/chaquopy/") }
                    )
                    AboutLinkRow(
                        icon = Icons.Default.Gavel,
                        title = "Open-Source License (GPL-3.0)",
                        subtitle = "View LICENSE on GitHub",
                        onClick = { openUrl("https://github.com/Samyak-2212/Android_yt-dlp_GUI/blob/main/LICENSE") }
                    )
                }
            }
        }

        item { Spacer(modifier = Modifier.height(16.dp)) }
    }

        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(16.dp)
        )
    }
}

@Composable
private fun AboutLinkRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    onClick: () -> Unit
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 8.dp, horizontal = 4.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(20.dp)
        )
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Icon(
            imageVector = Icons.AutoMirrored.Filled.OpenInNew,
            contentDescription = "Open link",
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(18.dp)
        )
    }
}
