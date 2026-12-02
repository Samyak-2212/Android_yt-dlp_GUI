package com.ytdlp.android.ui.download.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.FileOpen
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ytdlp.android.data.model.DownloadStatus
import com.ytdlp.android.data.model.DownloadTask
import com.ytdlp.android.ui.theme.AccentGreen
import com.ytdlp.android.util.doesMediaTargetExist
import com.ytdlp.android.util.openMediaTarget
import com.ytdlp.android.util.shareMediaTarget
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale

@Composable
fun DownloadItemCard(
    task: DownloadTask,
    onCancel: (String) -> Unit,
    onDismiss: (String) -> Unit,
    modifier: Modifier = Modifier,
    onError: (String) -> Unit = {}
) {
    val context = LocalContext.current

    val targetExists by produceState(
        initialValue = false,
        key1 = task.status,
        key2 = task.filePath
    ) {
        value = if (task.status == DownloadStatus.COMPLETE && task.filePath.isNotBlank()) {
            withContext(Dispatchers.IO) {
                doesMediaTargetExist(context, task.filePath)
            }
        } else {
            false
        }
    }

    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant
        ),
        modifier = modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            // Title & Status
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = if (task.title.isNotBlank()) task.title else task.url,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )

                Spacer(modifier = Modifier.width(8.dp))

                when (task.status) {
                    DownloadStatus.COMPLETE -> {
                        Icon(
                            imageVector = Icons.Default.CheckCircle,
                            contentDescription = "Completed",
                            tint = AccentGreen
                        )
                    }
                    DownloadStatus.ERROR -> {
                        Icon(
                            imageVector = Icons.Default.Error,
                            contentDescription = "Error",
                            tint = MaterialTheme.colorScheme.error
                        )
                    }
                    else -> {}
                }
            }

            Spacer(modifier = Modifier.height(4.dp))

            // Badges row
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                SuggestionChip(
                    onClick = {},
                    label = { Text(task.quality.label) }
                )
                SuggestionChip(
                    onClick = {},
                    label = { Text(task.status.name) }
                )
            }

            Spacer(modifier = Modifier.height(8.dp))

            // Progress Bar (for downloading / extracting / merging)
            if (task.status == DownloadStatus.DOWNLOADING ||
                task.status == DownloadStatus.EXTRACTING_INFO ||
                task.status == DownloadStatus.MERGING
            ) {
                if (task.status == DownloadStatus.DOWNLOADING && task.progress > 0f) {
                    LinearProgressIndicator(
                        progress = { task.progress.coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth()
                    )
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }

                Spacer(modifier = Modifier.height(6.dp))

                // Stats row
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    val percent = (task.progress.coerceIn(0f, 1f) * 100).toInt()
                    Text(
                        text = "$percent%",
                        style = MaterialTheme.typography.bodySmall
                    )

                    if (task.speed.isFinite() && task.speed > 0.0) {
                        val kb = task.speed / 1024.0
                        val speedStr = if (kb >= 1024.0) {
                            String.format(Locale.US, "%.1f MB/s", kb / 1024.0)
                        } else {
                            String.format(Locale.US, "%.0f KB/s", kb)
                        }
                        Text(
                            text = speedStr,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }

                    if (task.eta > 0) {
                        val hours = task.eta / 3600
                        val min = (task.eta % 3600) / 60
                        val sec = task.eta % 60
                        val etaText = if (hours > 0) {
                            String.format(Locale.US, "ETA: %02d:%02d:%02d", hours, min, sec)
                        } else {
                            String.format(Locale.US, "ETA: %02d:%02d", min, sec)
                        }
                        Text(
                            text = etaText,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            }

            // Error message
            if (task.status == DownloadStatus.ERROR && !task.error.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = task.error,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }

            // Action row
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (task.status == DownloadStatus.DOWNLOADING ||
                    task.status == DownloadStatus.PENDING ||
                    task.status == DownloadStatus.EXTRACTING_INFO ||
                    task.status == DownloadStatus.MERGING
                ) {
                    OutlinedButton(
                        onClick = { onCancel(task.id) },
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error)
                    ) {
                        Icon(Icons.Default.Cancel, contentDescription = null)
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Cancel")
                    }
                } else if (task.status == DownloadStatus.COMPLETE && task.filePath.isNotBlank()) {
                    if (targetExists) {
                        IconButton(onClick = {
                            shareMediaTarget(context, task.filePath, task.quality.isAudioOnly())
                                .onFailure { err ->
                                    onError(err.message ?: "Unable to share file")
                                }
                        }) {
                            Icon(Icons.Default.Share, contentDescription = "Share")
                        }

                        OutlinedButton(onClick = {
                            openMediaTarget(context, task.filePath, task.quality.isAudioOnly())
                                .onFailure { err ->
                                    onError(err.message ?: "Unable to open file")
                                }
                        }) {
                            Icon(Icons.Default.FileOpen, contentDescription = null)
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Open")
                        }
                    }
                    IconButton(onClick = { onDismiss(task.id) }) {
                        Icon(Icons.Default.Close, contentDescription = "Dismiss")
                    }
                } else if (task.status == DownloadStatus.COMPLETE || task.status == DownloadStatus.ERROR || task.status == DownloadStatus.CANCELLED) {
                    IconButton(onClick = { onDismiss(task.id) }) {
                        Icon(Icons.Default.Close, contentDescription = "Dismiss")
                    }
                }
            }
        }
    }
}
