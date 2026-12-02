package com.ytdlp.android.util

import java.net.URI
import java.util.Locale

enum class OpenShareMode {
    DIRECT_CONTENT_URI,
    FILE_PROVIDER
}

object MimeUtils {

    fun isContentUri(pathOrUri: String): Boolean {
        return pathOrUri.trim().startsWith("content://", ignoreCase = true)
    }

    fun isLocalPath(pathOrUri: String): Boolean {
        val trimmed = pathOrUri.trim()
        if (trimmed.isEmpty() || isContentUri(trimmed)) return false
        if (trimmed.startsWith("file:", ignoreCase = true)) return true
        return !trimmed.contains("://")
    }

    fun normalizeLocalPath(pathOrUri: String): String {
        val trimmed = pathOrUri.trim()
        if (trimmed.isEmpty()) return ""
        if (!trimmed.startsWith("file:", ignoreCase = true)) {
            return trimmed
        }
        return try {
            val uri = URI(trimmed.replace('\\', '/'))
            val path = uri.path
            if (!path.isNullOrBlank()) {
                if (path.length >= 3 && path[0] == '/' && path[1].isLetter() && path[2] == ':') {
                    path.substring(1)
                } else {
                    path
                }
            } else {
                stripFileSchemeFallback(trimmed)
            }
        } catch (_: Exception) {
            stripFileSchemeFallback(trimmed)
        }
    }

    private fun stripFileSchemeFallback(raw: String): String {
        var stripped = raw.replace('\\', '/')
        stripped = when {
            stripped.startsWith("file:///", ignoreCase = true) -> stripped.substring(7)
            stripped.startsWith("file://", ignoreCase = true) -> stripped.substring(7)
            stripped.startsWith("file:/", ignoreCase = true) -> stripped.substring(5)
            stripped.startsWith("file:", ignoreCase = true) -> stripped.substring(5)
            else -> stripped
        }
        if (stripped.length >= 3 && stripped[0] == '/' && stripped[1].isLetter() && stripped[2] == ':') {
            return stripped.substring(1)
        }
        return stripped
    }

    fun resolveOpenShareMode(pathOrUri: String): OpenShareMode {
        return if (isContentUri(pathOrUri)) {
            OpenShareMode.DIRECT_CONTENT_URI
        } else {
            OpenShareMode.FILE_PROVIDER
        }
    }

    fun resolveMimeType(filePathOrUri: String, isAudioOnly: Boolean = false): String {
        val trimmed = filePathOrUri.trim()
        if (trimmed.isEmpty()) {
            return if (isAudioOnly) "audio/*" else "video/*"
        }

        val withoutFragment = trimmed.substringBefore('#')
        val withoutQuery = withoutFragment.substringBefore('?')
        val normalized = withoutQuery
            .replace("%2F", "/", ignoreCase = true)
            .replace('\\', '/')
        val lastSegment = normalized.substringAfterLast('/')
        val ext = lastSegment.substringAfterLast('.', "").lowercase(Locale.US)

        return when (ext) {
            "mp4", "m4v" -> "video/mp4"
            "webm" -> "video/webm"
            "mkv" -> "video/x-matroska"
            "mov" -> "video/quicktime"
            "avi" -> "video/x-msvideo"
            "3gp" -> "video/3gpp"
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
            else -> if (isAudioOnly) "audio/*" else "video/*"
        }
    }
}

object UrlExtractor {

    private val URL_CANDIDATE_REGEX = Regex("(?i)(?:^|[\\s(\\[<{\"'])((?:https?://)\\S+)")
    private val SIMPLE_TRAILING_PUNCTUATION = setOf('.', ',', ';', ':', '!', '?', '\'', '"', '>')

    fun isValidHttpUrl(candidate: String): Boolean {
        val trimmed = candidate.trim()
        if (trimmed.isEmpty()) return false
        if (trimmed.any { it.isWhitespace() }) return false

        val afterScheme = when {
            trimmed.startsWith("https://", ignoreCase = true) -> trimmed.substring(8)
            trimmed.startsWith("http://", ignoreCase = true) -> trimmed.substring(7)
            else -> return false
        }

        val authority = afterScheme
            .substringBefore('/')
            .substringBefore('?')
            .substringBefore('#')
        if (authority.isBlank()) return false

        val hostPart = authority.substringAfter('@')
        val hostOnly = if (hostPart.startsWith("[")) {
            hostPart.substringBefore(']', missingDelimiterValue = "")
        } else {
            hostPart.substringBefore(':')
        }
        if (hostOnly.isBlank() || hostOnly.none { it.isLetterOrDigit() }) return false

        return try {
            val normalizedScheme = if (trimmed.startsWith("https://", ignoreCase = true)) {
                "https://" + trimmed.substring(8)
            } else {
                "http://" + trimmed.substring(7)
            }
            val basePart = normalizedScheme.substringBefore('?').substringBefore('#')
            val uri = URI(basePart)
            !uri.host.isNullOrBlank() && (uri.port == -1 || uri.port in 1..65535)
        } catch (_: Exception) {
            false
        }
    }

    fun findUrlInText(text: String): String? {
        if (text.isBlank()) return null

        for (match in URL_CANDIDATE_REGEX.findAll(text)) {
            val rawCandidate = match.groupValues.getOrNull(1) ?: continue
            val cleaned = stripWrappingPunctuation(rawCandidate)
            if (isValidHttpUrl(cleaned)) {
                return cleaned
            }
        }
        return null
    }

    private fun stripWrappingPunctuation(raw: String): String {
        var value = raw.trim()
        while (value.isNotEmpty() && value.first() in setOf('<', '(', '[', '{', '"', '\'')) {
            value = value.drop(1)
        }
        while (value.isNotEmpty()) {
            val last = value.last()
            val shouldStrip = when {
                last in SIMPLE_TRAILING_PUNCTUATION -> true
                last == ')' -> value.count { it == '(' } < value.count { it == ')' }
                last == ']' -> value.count { it == '[' } < value.count { it == ']' }
                last == '}' -> value.count { it == '{' } < value.count { it == '}' }
                else -> false
            }
            if (shouldStrip) {
                value = value.dropLast(1)
            } else {
                break
            }
        }
        return value
    }
}

object SubtitleParser {

    fun parseLanguages(raw: String): List<String> {
        return raw.split(",")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
    }

    fun resolveOnCommit(raw: String, fallback: List<String> = listOf("en")): List<String> {
        return parseLanguages(raw).ifEmpty { fallback }
    }

    fun formatLanguages(languages: List<String>): String {
        return languages
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .joinToString(", ")
    }
}
