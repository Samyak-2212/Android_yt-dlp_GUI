package com.ytdlp.android.ui.download.components

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.InputChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ytdlp.android.util.isAppPrivateDirectory
import com.ytdlp.android.util.resolveLocationDisplayLabel
import com.ytdlp.android.util.resolveTreeUriToPath

@Composable
fun SaveLocationPicker(
    currentPath: String,
    currentUri: String,
    recentPaths: Set<String>,
    onPathSelected: (String, Uri?) -> Unit,
    onResetToPublicDownloads: () -> Unit,
    onSelectAppPrivateStorage: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            try {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            } catch (_: SecurityException) {
            } catch (_: Exception) {}
            val path = resolveTreeUriToPath(uri)
            onPathSelected(path, uri)
        }
    }

    val isPublicDownloadsSelected = currentPath.isBlank() && currentUri.isBlank()
    val isAppStorageSelected = currentUri.isBlank() && isAppPrivateDirectory(context, currentPath)
    val isSafFolderSelected = currentUri.isNotBlank()
    val locationLabel = resolveLocationDisplayLabel(context, currentPath, currentUri)

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)),
        modifier = modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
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
                        imageVector = Icons.Default.Folder,
                        contentDescription = "Folder",
                        tint = MaterialTheme.colorScheme.primary
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Column {
                        Text(
                            text = "Save Location",
                            style = MaterialTheme.typography.titleSmall
                        )
                        Text(
                            text = locationLabel,
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                OutlinedButton(
                    onClick = { launcher.launch(null) }
                ) {
                    Icon(Icons.Default.FolderOpen, contentDescription = null)
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Change")
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                FilterChip(
                    selected = isPublicDownloadsSelected,
                    onClick = onResetToPublicDownloads,
                    label = { Text("Public Downloads") }
                )
                FilterChip(
                    selected = isAppStorageSelected,
                    onClick = onSelectAppPrivateStorage,
                    label = { Text("App Storage") }
                )
                FilterChip(
                    selected = isSafFolderSelected,
                    onClick = { launcher.launch(null) },
                    label = { Text("Choose Folder") }
                )
            }

            val displayRecentPaths = recentPaths.filter {
                it.isNotBlank() && !it.startsWith("/tree/") && !it.startsWith("content://")
            }
            if (displayRecentPaths.isNotEmpty()) {
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = "Recent folders:",
                    style = MaterialTheme.typography.labelSmall
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    displayRecentPaths.forEach { path ->
                        val display = path.split("/").lastOrNull { it.isNotBlank() } ?: path
                        InputChip(
                            selected = (path == currentPath),
                            onClick = { onPathSelected(path, null) },
                            label = { Text(display) }
                        )
                    }
                }
            }
        }
    }
}
