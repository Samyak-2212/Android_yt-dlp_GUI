package com.ytdlp.android.updater

/**
 * Universal version parsing, comparison, and display formatting across:
 * - Named pre-release channels (`pre_1`, `pre-2`, `alpha_1`, `beta_2`, `rc_1`, `dev_1`, `nightly_20261203`)
 * - SemVer (`1.0.0`, `v1.2.3-beta.10+build42`)
 * - CalVer & post-releases (`2026.11.23`, `2026.11.23.post1`)
 */
object VersionSystem {

    private val CHANNEL_RANKS = mapOf(
        "dev" to -5,
        "nightly" to -5,
        "snapshot" to -5,
        "pre" to -4,
        "preview" to -4,
        "a" to -3,
        "alpha" to -3,
        "b" to -2,
        "beta" to -2,
        "rc" to -1,
        "post" to 1
    )

    data class ParsedVersion(
        val isValid: Boolean,
        val core: List<Int>,
        val qualifierRank: Int,
        val qualifierTokens: List<String>,
        val buildMetadata: String = ""
    )

    fun normalize(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.length >= 2 && (trimmed[0] == 'v' || trimmed[0] == 'V') && trimmed[1].isDigit()) {
            return trimmed.substring(1).trim()
        }
        return trimmed
    }

    fun formatDisplay(raw: String): String {
        val cleaned = normalize(raw)
        if (cleaned.isEmpty()) return ""
        return if (cleaned[0].isDigit()) "v$cleaned" else cleaned
    }

    fun parse(raw: String): ParsedVersion {
        val withoutPrefix = normalize(raw)
        if (withoutPrefix.isEmpty()) {
            return ParsedVersion(isValid = false, core = emptyList(), qualifierRank = 0, qualifierTokens = emptyList())
        }

        val plusIdx = withoutPrefix.indexOf('+')
        val cleaned = (if (plusIdx >= 0) withoutPrefix.substring(0, plusIdx) else withoutPrefix).trim()
        val buildMeta = if (plusIdx >= 0) withoutPrefix.substring(plusIdx + 1).trim() else ""
        if (cleaned.isEmpty()) {
            return ParsedVersion(isValid = false, core = emptyList(), qualifierRank = 0, qualifierTokens = emptyList(), buildMetadata = buildMeta)
        }

        val sepIdx = cleaned.indexOfFirst { it == '-' || it == '_' }
        val baseStr = if (sepIdx >= 0) cleaned.substring(0, sepIdx) else cleaned
        val sepQualifier = if (sepIdx >= 0) cleaned.substring(sepIdx + 1) else ""

        val baseParts = baseStr.split('.')
        val core = mutableListOf<Int>()
        val trailingDotParts = mutableListOf<String>()
        var hitNonNumeric = false
        for (part in baseParts) {
            val num = if (!hitNonNumeric) part.toIntOrNull() else null
            if (num != null) {
                core.add(num)
            } else if (part.isNotBlank()) {
                hitNonNumeric = true
                trailingDotParts.add(part)
            }
        }

        val qualifierRaw = listOfNotNull(
            trailingDotParts.takeIf { it.isNotEmpty() }?.joinToString("."),
            sepQualifier.takeIf { it.isNotBlank() }
        ).joinToString(".")

        val tokens = tokenizeQualifier(qualifierRaw)
        if (tokens.isEmpty()) {
            return ParsedVersion(
                isValid = core.isNotEmpty(),
                core = core,
                qualifierRank = 0,
                qualifierTokens = emptyList(),
                buildMetadata = buildMeta
            )
        }

        val first = tokens.first()
        val knownRank = CHANNEL_RANKS[first]
        if (core.isEmpty() && knownRank == null) {
            // Reject arbitrary non-version strings like "abc" when there is no numeric core
            return ParsedVersion(
                isValid = false,
                core = emptyList(),
                qualifierRank = 0,
                qualifierTokens = emptyList(),
                buildMetadata = buildMeta
            )
        }

        val rank = knownRank ?: -1
        val restTokens = if (knownRank != null) tokens.drop(1) else tokens
        return ParsedVersion(
            isValid = true,
            core = core,
            qualifierRank = rank,
            qualifierTokens = restTokens,
            buildMetadata = buildMeta
        )
    }

    fun isNewer(latest: String, current: String): Boolean {
        val l = parse(latest)
        if (!l.isValid) return false
        val c = parse(current)
        if (!c.isValid) return true

        val maxCore = maxOf(l.core.size, c.core.size)
        for (i in 0 until maxCore) {
            val lv = l.core.getOrElse(i) { 0 }
            val cv = c.core.getOrElse(i) { 0 }
            if (lv != cv) return lv > cv
        }

        if (l.qualifierRank != c.qualifierRank) {
            return l.qualifierRank > c.qualifierRank
        }

        val maxTokens = maxOf(l.qualifierTokens.size, c.qualifierTokens.size)
        for (i in 0 until maxTokens) {
            val lt = l.qualifierTokens.getOrNull(i)
            val ct = c.qualifierTokens.getOrNull(i)
            if (lt == ct) continue
            val li = lt?.toIntOrNull()
            val ci = ct?.toIntOrNull()
            return when {
                li != null && ci != null -> li > ci
                lt == null && ci != null -> 0 > ci
                li != null && ct == null -> li > 0
                lt == null -> false
                ct == null -> true
                else -> lt > ct
            }
        }
        return false
    }

    private fun tokenizeQualifier(raw: String): List<String> {
        if (raw.isBlank()) return emptyList()
        val tokens = mutableListOf<String>()
        val current = StringBuilder()
        var lastWasDigit: Boolean? = null
        for (ch in raw.lowercase()) {
            if (ch == '.' || ch == '-' || ch == '_') {
                if (current.isNotEmpty()) {
                    tokens.add(current.toString())
                    current.clear()
                }
                lastWasDigit = null
            } else {
                val isDigit = ch.isDigit()
                if (lastWasDigit != null && lastWasDigit != isDigit && current.isNotEmpty()) {
                    tokens.add(current.toString())
                    current.clear()
                }
                current.append(ch)
                lastWasDigit = isDigit
            }
        }
        if (current.isNotEmpty()) {
            tokens.add(current.toString())
        }
        return tokens
    }
}
