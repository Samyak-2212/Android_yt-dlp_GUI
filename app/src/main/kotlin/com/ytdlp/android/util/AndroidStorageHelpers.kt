package com.ytdlp.android.util

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import java.io.File

fun hasPersistedSafGrant(context: Context, uriStr: String): Boolean {
    val trimmed = uriStr.trim()
    if (trimmed.isEmpty() || !trimmed.startsWith("content://", ignoreCase = true)) {
        return false
    }
    val treeUri = runCatching { trimmed.toUri() }.getOrNull() ?: return false
    val hasGrant = runCatching {
        context.contentResolver.persistedUriPermissions.any { perm ->
            perm.uri == treeUri && perm.isWritePermission
        }
    }.getOrDefault(false)
    if (!hasGrant) return false

    val treeDoc = runCatching { DocumentFile.fromTreeUri(context, treeUri) }.getOrNull() ?: return false
    return runCatching { treeDoc.exists() && treeDoc.isDirectory && treeDoc.canWrite() }.getOrDefault(false)
}

fun isAppPrivateDirectory(context: Context, path: String): Boolean {
    val trimmed = path.trim()
    if (trimmed.isEmpty()) return false
    val canonicalTarget = runCatching { File(trimmed).canonicalPath }.getOrDefault(trimmed)
    val appRoots = buildList {
        add(context.filesDir)
        add(context.cacheDir)
        context.getExternalFilesDir(null)?.let { add(it) }
        context.externalCacheDir?.let { add(it) }
    }.mapNotNull { runCatching { it.canonicalPath }.getOrNull() }

    return appRoots.any { root ->
        canonicalTarget == root || canonicalTarget.startsWith("$root${File.separator}")
    }
}

fun hasLegacyWritePermission(context: Context): Boolean {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) return true
    return ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.WRITE_EXTERNAL_STORAGE
    ) == PackageManager.PERMISSION_GRANTED
}

fun resolveTreeUriToPath(uri: Uri): String {
    val docId = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull().orEmpty()
    if (uri.authority == "com.android.externalstorage.documents" && docId.isNotBlank()) {
        val parts = docId.split(":", limit = 2)
        if (parts.size == 2 && parts[0].equals("primary", ignoreCase = true)) {
            @Suppress("DEPRECATION")
            val base = Environment.getExternalStorageDirectory()
            return if (parts[1].isBlank()) base.absolutePath else File(base, parts[1]).absolutePath
        }
        return ""
    }

    if (uri.authority == "com.android.providers.downloads.documents" && docId.isNotBlank()) {
        if (docId.startsWith("raw:")) {
            return docId.removePrefix("raw:")
        }
        return ""
    }

    return ""
}

fun resolveLocationDisplayLabel(
    context: Context,
    currentPath: String,
    currentUri: String
): String {
    val trimmedUri = currentUri.trim()
    val trimmedPath = currentPath.trim()

    if (trimmedUri.isNotEmpty()) {
        val uri = runCatching { trimmedUri.toUri() }.getOrNull()
        if (uri != null) {
            val docId = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull().orEmpty()
            when (uri.authority) {
                "com.android.externalstorage.documents" -> {
                    val parts = docId.split(":", limit = 2)
                    if (parts.size == 2) {
                        val volume = parts[0]
                        val subPath = parts[1].trimStart('/')
                        return if (volume.equals("primary", ignoreCase = true)) {
                            if (subPath.isBlank()) "Internal Storage" else "Internal Storage/$subPath"
                        } else {
                            if (subPath.isBlank()) "SD Card ($volume)" else "SD Card ($volume)/$subPath"
                        }
                    }
                }
                "com.android.providers.downloads.documents" -> {
                    if (docId.startsWith("raw:")) {
                        return docId.removePrefix("raw:")
                    }
                    val docName = runCatching { DocumentFile.fromTreeUri(context, uri)?.name }.getOrNull()
                    return docName?.takeIf { it.isNotBlank() } ?: "Downloads (SAF)"
                }
            }
            val docName = runCatching { DocumentFile.fromTreeUri(context, uri)?.name }.getOrNull()
            if (!docName.isNullOrBlank()) return docName
        }
        if (trimmedPath.isNotEmpty() && !trimmedPath.startsWith("/tree/") && !trimmedPath.startsWith("content://")) {
            return trimmedPath
        }
        return "Selected SAF Folder"
    }

    if (trimmedPath.isEmpty()) {
        return "Public Downloads (Default)"
    }

    if (isAppPrivateDirectory(context, trimmedPath)) {
        val folderName = File(trimmedPath).name.ifBlank { "Downloads" }
        return "App Storage ($folderName)"
    }

    return trimmedPath
}

fun doesMediaTargetExist(context: Context, pathOrUri: String): Boolean {
    val trimmed = pathOrUri.trim()
    if (trimmed.isEmpty()) return false

    if (MimeUtils.isContentUri(trimmed)) {
        val uri = runCatching { trimmed.toUri() }.getOrNull() ?: return false
        val docExists = runCatching {
            DocumentFile.fromSingleUri(context, uri)?.exists() == true
        }.getOrDefault(false)
        if (docExists) return true

        val queryExists = runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor -> cursor.moveToFirst() } == true
        }.getOrDefault(false)
        if (queryExists) return true

        return runCatching {
            context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { true } ?: false
        }.getOrDefault(false)
    }

    val localPath = MimeUtils.normalizeLocalPath(trimmed)
    if (localPath.isEmpty()) return false
    return runCatching { File(localPath).exists() }.getOrDefault(false)
}

fun openMediaTarget(
    context: Context,
    pathOrUri: String,
    isAudioOnly: Boolean
): Result<Unit> {
    return try {
        val uri = resolveMediaShareUri(context, pathOrUri)
        val mimeType = resolveTargetMimeType(context, pathOrUri, uri, isAudioOnly)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mimeType)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (context !is Activity) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
        context.startActivity(intent)
        Result.success(Unit)
    } catch (e: ActivityNotFoundException) {
        Result.failure(IllegalStateException("No app installed to open this file type", e))
    } catch (e: Exception) {
        Result.failure(IllegalStateException(e.message ?: "Unable to open file", e))
    }
}

fun shareMediaTarget(
    context: Context,
    pathOrUri: String,
    isAudioOnly: Boolean
): Result<Unit> {
    return try {
        val uri = resolveMediaShareUri(context, pathOrUri)
        val mimeType = resolveTargetMimeType(context, pathOrUri, uri, isAudioOnly)
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newRawUri(null, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(shareIntent, "Share Media").apply {
            if (context !is Activity) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
        context.startActivity(chooser)
        Result.success(Unit)
    } catch (e: ActivityNotFoundException) {
        Result.failure(IllegalStateException("No app available to share this file", e))
    } catch (e: Exception) {
        Result.failure(IllegalStateException(e.message ?: "Unable to share file", e))
    }
}

private fun resolveMediaShareUri(context: Context, pathOrUri: String): Uri {
    val trimmed = pathOrUri.trim()
    return when (MimeUtils.resolveOpenShareMode(trimmed)) {
        OpenShareMode.DIRECT_CONTENT_URI -> trimmed.toUri()
        OpenShareMode.FILE_PROVIDER -> FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            File(MimeUtils.normalizeLocalPath(trimmed))
        )
    }
}

private fun resolveTargetMimeType(
    context: Context,
    pathOrUri: String,
    uri: Uri,
    isAudioOnly: Boolean
): String {
    return if (MimeUtils.isContentUri(pathOrUri)) {
        runCatching { context.contentResolver.getType(uri) }
            .getOrNull()
            ?.takeIf { it.isNotBlank() && it != "application/octet-stream" }
            ?: MimeUtils.resolveMimeType(pathOrUri, isAudioOnly)
    } else {
        MimeUtils.resolveMimeType(pathOrUri, isAudioOnly)
    }
}
