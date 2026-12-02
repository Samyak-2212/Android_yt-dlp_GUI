package com.ytdlp.android.ui.download.components

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Link
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.ytdlp.android.util.UrlExtractor

@Composable
fun UrlInputBar(
    url: String,
    onUrlChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    isError: Boolean = false,
    supportingText: String? = null
) {
    val context = LocalContext.current

    OutlinedTextField(
        value = url,
        onValueChange = onUrlChange,
        label = { Text("Video or Audio URL") },
        placeholder = { Text("Paste YouTube or media link here") },
        leadingIcon = {
            Icon(Icons.Default.Link, contentDescription = "Link")
        },
        trailingIcon = {
            if (url.isNotEmpty()) {
                IconButton(onClick = { onUrlChange("") }) {
                    Icon(Icons.Default.Clear, contentDescription = "Clear")
                }
            } else {
                IconButton(onClick = {
                    try {
                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        val clip = clipboard?.primaryClip
                        if (clip != null && clip.itemCount > 0) {
                            val pasteText = clip.getItemAt(0)?.coerceToText(context)?.toString()?.trim().orEmpty()
                            val extracted = UrlExtractor.findUrlInText(pasteText) ?: pasteText
                            if (extracted.isNotBlank()) {
                                onUrlChange(extracted)
                            }
                        }
                    } catch (_: Exception) {}
                }) {
                    Icon(Icons.Default.ContentPaste, contentDescription = "Paste from clipboard")
                }
            }
        },
        isError = isError,
        supportingText = if (!supportingText.isNullOrBlank()) {
            { Text(supportingText) }
        } else {
            null
        },
        singleLine = true,
        modifier = modifier.fillMaxWidth()
    )
}
