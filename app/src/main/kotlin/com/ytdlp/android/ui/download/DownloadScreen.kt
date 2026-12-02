package com.ytdlp.android.ui.download

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.ytdlp.android.data.model.VideoQuality
import com.ytdlp.android.ui.download.components.CodecSelector
import com.ytdlp.android.ui.download.components.DownloadItemCard
import com.ytdlp.android.ui.download.components.LyricsToggle
import com.ytdlp.android.ui.download.components.QualityDropdown
import com.ytdlp.android.ui.download.components.SaveLocationPicker
import com.ytdlp.android.ui.download.components.SubtitleOptions
import com.ytdlp.android.ui.download.components.UrlInputBar
import com.ytdlp.android.util.UrlExtractor
import java.util.Locale

@Composable
fun DownloadScreen(
    modifier: Modifier = Modifier,
    initialUrl: String? = null,
    initialUrlTrigger: Long = 0L,
    onInitialUrlConsumed: () -> Unit = {},
    viewModel: DownloadViewModel = viewModel()
) {
    val url by viewModel.url.collectAsStateWithLifecycle()
    val videoInfo by viewModel.videoInfo.collectAsStateWithLifecycle()
    val isExtracting by viewModel.isExtracting.collectAsStateWithLifecycle()
    val selectedQuality by viewModel.selectedQuality.collectAsStateWithLifecycle()
    val defaultCodec by viewModel.defaultCodec.collectAsStateWithLifecycle()
    val selectedCodec by viewModel.selectedCodec.collectAsStateWithLifecycle()
    val codecOverrideEnabled by viewModel.codecOverrideEnabled.collectAsStateWithLifecycle()
    val codecSupport by viewModel.codecSupport.collectAsStateWithLifecycle()
    val customFormat by viewModel.customFormat.collectAsStateWithLifecycle()
    val subtitleConfig by viewModel.subtitleConfig.collectAsStateWithLifecycle()
    val downloadLyrics by viewModel.downloadLyrics.collectAsStateWithLifecycle()
    val outputDir by viewModel.outputDir.collectAsStateWithLifecycle()
    val outputUri by viewModel.outputUri.collectAsStateWithLifecycle()
    val recentPaths by viewModel.recentPaths.collectAsStateWithLifecycle()
    val activeTasks by viewModel.activeTasks.collectAsStateWithLifecycle()

    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(initialUrl, initialUrlTrigger) {
        if (!initialUrl.isNullOrBlank()) {
            val extracted = UrlExtractor.findUrlInText(initialUrl) ?: initialUrl.trim()
            viewModel.onUrlChanged(extracted)
            onInitialUrlConsumed()
        } else {
            viewModel.checkClipboardForUrl()
        }
    }

    LaunchedEffect(Unit) {
        viewModel.snackbarEvent.collect { event ->
            val result = snackbarHostState.showSnackbar(
                message = event.message,
                actionLabel = event.actionLabel,
                withDismissAction = event.actionLabel != null,
                duration = if (event.actionLabel != null) SnackbarDuration.Long else SnackbarDuration.Short
            )
            if (result == SnackbarResult.ActionPerformed && !event.clipboardUrl.isNullOrBlank()) {
                viewModel.onUrlChanged(event.clipboardUrl)
            }
        }
    }

    val isUrlInvalid = url.isNotBlank() && !UrlExtractor.isValidHttpUrl(url.trim())
    val isCustomFormatError = selectedQuality == VideoQuality.CUSTOM && customFormat.isBlank()

    Box(modifier = modifier.fillMaxSize()) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item { Spacer(modifier = Modifier.height(4.dp)) }

            // URL Input
            item {
                UrlInputBar(
                    url = url,
                    onUrlChange = { viewModel.onUrlChanged(it) },
                    isError = isUrlInvalid,
                    supportingText = if (isUrlInvalid) "Enter a valid http:// or https:// URL" else null
                )
            }

            // Video metadata preview card
            if (isExtracting) {
                item {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 8.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        CircularProgressIndicator(modifier = Modifier.padding(end = 8.dp))
                        Text("Fetching video details...", style = MaterialTheme.typography.bodyMedium)
                    }
                }
            } else if (videoInfo != null) {
                item {
                    val info = videoInfo!!
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.4f)
                        ),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = info.title,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = "Uploader: ${info.uploader}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                if (info.duration > 0) {
                                    val hours = info.duration / 3600
                                    val minutes = (info.duration % 3600) / 60
                                    val seconds = info.duration % 60
                                    val durationText = if (hours > 0) {
                                        String.format(Locale.US, "Duration: %02d:%02d:%02d", hours, minutes, seconds)
                                    } else {
                                        String.format(Locale.US, "Duration: %02d:%02d", minutes, seconds)
                                    }
                                    Text(
                                        text = durationText,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }

                            IconButton(
                                onClick = { viewModel.fetchVideoInfo() },
                                enabled = !isExtracting && UrlExtractor.isValidHttpUrl(url.trim())
                            ) {
                                Icon(Icons.Default.Refresh, contentDescription = "Refresh info")
                            }
                        }
                    }
                }
            }

            // Quality Selection
            item {
                QualityDropdown(
                    selectedQuality = selectedQuality,
                    onQualitySelected = { viewModel.onQualitySelected(it) },
                    customFormat = customFormat,
                    onCustomFormatChange = { viewModel.onCustomFormatChanged(it) },
                    isCustomFormatError = isCustomFormatError
                )
            }

            // Video Codec Toggle & Unsupported Codec Warning
            if (!selectedQuality.isAudioOnly() && selectedQuality != VideoQuality.CUSTOM) {
                item {
                    CodecSelector(
                        overrideEnabled = codecOverrideEnabled,
                        onOverrideToggle = { viewModel.onCodecOverrideToggled(it) },
                        selectedCodec = selectedCodec,
                        defaultCodec = defaultCodec,
                        onCodecSelected = { viewModel.onCodecSelected(it) },
                        codecSupport = codecSupport
                    )
                }
            }

            // Subtitles Configuration
            item {
                SubtitleOptions(
                    config = subtitleConfig,
                    onConfigChange = { viewModel.onSubtitleConfigChanged(it) },
                    availableSubtitles = videoInfo?.subtitles.orEmpty(),
                    availableAutoSubtitles = videoInfo?.autoSubtitles.orEmpty()
                )
            }

            // Lyrics Toggle
            item {
                LyricsToggle(
                    enabled = downloadLyrics,
                    onEnabledChange = { viewModel.onLyricsToggleChanged(it) }
                )
            }

            // Save Location Picker
            item {
                SaveLocationPicker(
                    currentPath = outputDir,
                    currentUri = outputUri,
                    recentPaths = recentPaths,
                    onPathSelected = { path, uri -> viewModel.onPathSelected(path, uri) },
                    onResetToPublicDownloads = { viewModel.resetToPublicDownloads() },
                    onSelectAppPrivateStorage = { viewModel.setAppPrivateStorage() }
                )
            }

            // Start Download Button
            item {
                Button(
                    onClick = { viewModel.startDownload() },
                    enabled = url.isNotBlank(),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp)
                ) {
                    Icon(Icons.Default.Download, contentDescription = null)
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = if (selectedQuality.isAudioOnly()) "Download Audio" else "Download Video",
                        style = MaterialTheme.typography.titleSmall
                    )
                }
            }

            // Active Downloads Header
            if (activeTasks.isNotEmpty()) {
                item {
                    Spacer(modifier = Modifier.height(10.dp))
                    Text(
                        text = "Active Downloads (${activeTasks.size})",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                }

                // Active Downloads List
                items(activeTasks, key = { it.id }) { task ->
                    DownloadItemCard(
                        task = task,
                        onCancel = { viewModel.cancelTask(it) },
                        onDismiss = { viewModel.dismissTask(it) },
                        onError = { msg -> viewModel.reportUiError(msg) }
                    )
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
