package com.ytdlp.android.ui.download.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.VideoSettings
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.ytdlp.android.data.model.VideoCodec
import com.ytdlp.android.util.CodecSupportInfo

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CodecSelector(
    overrideEnabled: Boolean,
    onOverrideToggle: (Boolean) -> Unit,
    selectedCodec: VideoCodec,
    defaultCodec: VideoCodec,
    onCodecSelected: (VideoCodec) -> Unit,
    codecSupport: Map<VideoCodec, CodecSupportInfo>,
    modifier: Modifier = Modifier
) {
    val effectiveCodec = if (overrideEnabled) selectedCodec else defaultCodec
    val effectiveSupport = codecSupport[effectiveCodec]
    val showUnsupportedWarning = effectiveSupport != null && !effectiveSupport.isSupported

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)),
        modifier = modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = Icons.Default.VideoSettings,
                        contentDescription = "Video Codec",
                        tint = MaterialTheme.colorScheme.primary
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Column {
                        Text(
                            text = "Custom Video Codec",
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Text(
                            text = if (overrideEnabled) {
                                "Selected: ${selectedCodec.label}"
                            } else {
                                "Using default: ${defaultCodec.label}"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                Switch(
                    checked = overrideEnabled,
                    onCheckedChange = onOverrideToggle
                )
            }

            AnimatedVisibility(visible = overrideEnabled) {
                Column(modifier = Modifier.padding(top = 8.dp)) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        VideoCodec.entries.forEach { codec ->
                            val support = codecSupport[codec]
                            val isUnsupported = support != null && !support.isSupported
                            val isSelected = selectedCodec == codec

                            FilterChip(
                                selected = isSelected,
                                onClick = { onCodecSelected(codec) },
                                label = { Text(codec.shortLabel) },
                                leadingIcon = if (isUnsupported) {
                                    {
                                        Icon(
                                            imageVector = Icons.Default.Warning,
                                            contentDescription = "Unsupported",
                                            modifier = Modifier.size(16.dp)
                                        )
                                    }
                                } else {
                                    null
                                },
                                colors = if (isUnsupported && isSelected) {
                                    FilterChipDefaults.filterChipColors(
                                        selectedContainerColor = MaterialTheme.colorScheme.errorContainer,
                                        selectedLabelColor = MaterialTheme.colorScheme.onErrorContainer,
                                        selectedLeadingIconColor = MaterialTheme.colorScheme.onErrorContainer
                                    )
                                } else {
                                    FilterChipDefaults.filterChipColors()
                                }
                            )
                        }
                    }
                }
            }

            if (showUnsupportedWarning) {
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
                            contentDescription = "Unsupported codec warning",
                            tint = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "${effectiveCodec.label} is not supported by this device's video decoders. Download is allowed, but playback may fail or play audio only.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer
                        )
                    }
                }
            }
        }
    }
}
