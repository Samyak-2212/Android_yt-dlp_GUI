package com.ytdlp.android.data.preferences

import android.content.Context
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.ytdlp.android.data.model.DownloadTask
import com.ytdlp.android.data.model.VideoCodec
import com.ytdlp.android.data.model.VideoQuality
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

val Context.dataStore: DataStore<Preferences> by preferencesDataStore(
    name = "ytdlp_settings",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() }
)

data class SanitizedStorageLocation(
    val outputDir: String,
    val outputUri: String,
    val wasRecovered: Boolean = false,
    val reason: String? = null
)

class PreferencesManager internal constructor(private val dataStore: DataStore<Preferences>) {

    constructor(context: Context) : this(context.dataStore)

    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
        coerceInputValues = true
    }

    companion object {
        private const val TAG = "PreferencesManager"
        private const val MAX_RECENT_PATHS = 10
        private const val MAX_HISTORY_ENTRIES = 500

        val KEY_THEME_MODE = stringPreferencesKey("theme_mode")
        val KEY_DEFAULT_QUALITY = stringPreferencesKey("default_quality")
        val KEY_DEFAULT_VIDEO_CODEC = stringPreferencesKey("default_video_codec")
        val KEY_DEFAULT_CUSTOM_FORMAT = stringPreferencesKey("default_custom_format")
        val KEY_DEFAULT_OUTPUT_DIR = stringPreferencesKey("default_output_dir")
        val KEY_DEFAULT_OUTPUT_URI = stringPreferencesKey("default_output_uri")
        val KEY_RECENT_PATHS = stringSetPreferencesKey("recent_paths")
        val KEY_MAX_CONCURRENT = intPreferencesKey("max_concurrent_downloads")
        val KEY_DEFAULT_EMBED_SUBS = booleanPreferencesKey("default_embed_subs")
        val KEY_DEFAULT_SUB_LANG = stringPreferencesKey("default_sub_lang")
        val KEY_DEFAULT_AUTO_SUBS = booleanPreferencesKey("default_auto_subs")
        val KEY_DEFAULT_DOWNLOAD_LYRICS = booleanPreferencesKey("default_download_lyrics")
        val KEY_IS_SETUP_COMPLETE = booleanPreferencesKey("is_setup_complete")
        val KEY_DOWNLOAD_HISTORY = stringPreferencesKey("download_history_json")

        fun sanitizeStorageLocation(
            outputDir: String,
            outputUri: String,
            sdkInt: Int,
            hasPersistedSafGrant: Boolean = false,
            isAppPrivateDir: Boolean = false
        ): SanitizedStorageLocation {
            val trimmedDir = outputDir.trim()
            val trimmedUri = outputUri.trim()

            if (trimmedUri.isNotEmpty()) {
                return if (trimmedUri.startsWith("content://") && hasPersistedSafGrant) {
                    SanitizedStorageLocation(
                        outputDir = trimmedDir,
                        outputUri = trimmedUri,
                        wasRecovered = false
                    )
                } else {
                    SanitizedStorageLocation(
                        outputDir = "",
                        outputUri = "",
                        wasRecovered = true,
                        reason = "SAF folder permission was revoked or invalid"
                    )
                }
            }

            if (trimmedDir.isEmpty()) {
                return SanitizedStorageLocation(
                    outputDir = "",
                    outputUri = "",
                    wasRecovered = false
                )
            }

            if (isAppPrivateDir) {
                return SanitizedStorageLocation(
                    outputDir = trimmedDir,
                    outputUri = "",
                    wasRecovered = false
                )
            }

            if (trimmedDir.startsWith("/tree/") || trimmedDir.startsWith("content://")) {
                return SanitizedStorageLocation(
                    outputDir = "",
                    outputUri = "",
                    wasRecovered = true,
                    reason = "Stale SAF tree path without persisted URI"
                )
            }

            if (sdkInt >= 29) {
                return SanitizedStorageLocation(
                    outputDir = "",
                    outputUri = "",
                    wasRecovered = true,
                    reason = "External POSIX path cannot be written directly on Android 10+"
                )
            }

            return SanitizedStorageLocation(
                outputDir = trimmedDir,
                outputUri = "",
                wasRecovered = false
            )
        }
    }

    val themeMode: Flow<String> = dataStore.data.map { prefs ->
        prefs[KEY_THEME_MODE] ?: "SYSTEM"
    }.distinctUntilChanged()

    suspend fun setThemeMode(mode: String) {
        dataStore.edit { it[KEY_THEME_MODE] = mode }
    }

    val defaultQuality: Flow<VideoQuality> = dataStore.data.map { prefs ->
        val name = prefs[KEY_DEFAULT_QUALITY] ?: VideoQuality.P720.name
        try {
            VideoQuality.valueOf(name)
        } catch (_: Exception) {
            VideoQuality.P720
        }
    }.distinctUntilChanged()

    suspend fun setDefaultQuality(quality: VideoQuality) {
        dataStore.edit { it[KEY_DEFAULT_QUALITY] = quality.name }
    }

    val defaultVideoCodec: Flow<VideoCodec> = dataStore.data.map { prefs ->
        val name = prefs[KEY_DEFAULT_VIDEO_CODEC] ?: VideoCodec.AUTO.name
        try {
            VideoCodec.valueOf(name)
        } catch (_: Exception) {
            VideoCodec.AUTO
        }
    }.distinctUntilChanged()

    suspend fun setDefaultVideoCodec(codec: VideoCodec) {
        dataStore.edit { it[KEY_DEFAULT_VIDEO_CODEC] = codec.name }
    }

    val defaultCustomFormat: Flow<String> = dataStore.data.map { prefs ->
        prefs[KEY_DEFAULT_CUSTOM_FORMAT] ?: ""
    }.distinctUntilChanged()

    suspend fun setDefaultCustomFormat(format: String) {
        dataStore.edit { it[KEY_DEFAULT_CUSTOM_FORMAT] = format }
    }

    val defaultOutputDir: Flow<String> = dataStore.data.map { prefs ->
        prefs[KEY_DEFAULT_OUTPUT_DIR] ?: ""
    }.distinctUntilChanged()

    val defaultOutputUri: Flow<String> = dataStore.data.map { prefs ->
        prefs[KEY_DEFAULT_OUTPUT_URI] ?: ""
    }.distinctUntilChanged()

    suspend fun setDefaultOutputLocation(path: String, uri: String = "") {
        val cleanPath = path.trim()
        val cleanUri = uri.trim()
        dataStore.edit { prefs ->
            prefs[KEY_DEFAULT_OUTPUT_DIR] = cleanPath
            prefs[KEY_DEFAULT_OUTPUT_URI] = cleanUri
            if (cleanPath.isNotEmpty() && !cleanPath.startsWith("/tree/") && !cleanPath.startsWith("content://")) {
                val existing = prefs[KEY_RECENT_PATHS].orEmpty().filterNot { it == cleanPath }
                prefs[KEY_RECENT_PATHS] = (listOf(cleanPath) + existing).take(MAX_RECENT_PATHS).toSet()
            }
        }
    }

    suspend fun setDefaultOutputDir(path: String) {
        setDefaultOutputLocation(path, "")
    }

    suspend fun resetOutputLocation() {
        dataStore.edit { prefs ->
            prefs[KEY_DEFAULT_OUTPUT_DIR] = ""
            prefs[KEY_DEFAULT_OUTPUT_URI] = ""
        }
    }

    suspend fun sanitizeAndRecoverOutputLocation(
        sdkInt: Int,
        hasPersistedSafGrant: (String) -> Boolean,
        isAppPrivateDir: (String) -> Boolean
    ): SanitizedStorageLocation {
        val prefs = dataStore.data.first()
        val dir = prefs[KEY_DEFAULT_OUTPUT_DIR] ?: ""
        val uri = prefs[KEY_DEFAULT_OUTPUT_URI] ?: ""
        val hasGrant = if (uri.isNotBlank()) hasPersistedSafGrant(uri) else false
        val appPrivate = if (dir.isNotBlank()) isAppPrivateDir(dir) else false
        val sanitized = sanitizeStorageLocation(
            outputDir = dir,
            outputUri = uri,
            sdkInt = sdkInt,
            hasPersistedSafGrant = hasGrant,
            isAppPrivateDir = appPrivate
        )
        if (!sanitized.wasRecovered) {
            return sanitized
        }
        var result = sanitized
        dataStore.edit { mutablePrefs ->
            val curDir = mutablePrefs[KEY_DEFAULT_OUTPUT_DIR] ?: ""
            val curUri = mutablePrefs[KEY_DEFAULT_OUTPUT_URI] ?: ""
            val curHasGrant = if (curUri.isNotBlank()) hasPersistedSafGrant(curUri) else false
            val curAppPrivate = if (curDir.isNotBlank()) isAppPrivateDir(curDir) else false
            val curSanitized = sanitizeStorageLocation(
                outputDir = curDir,
                outputUri = curUri,
                sdkInt = sdkInt,
                hasPersistedSafGrant = curHasGrant,
                isAppPrivateDir = curAppPrivate
            )
            if (curSanitized.wasRecovered) {
                mutablePrefs[KEY_DEFAULT_OUTPUT_DIR] = curSanitized.outputDir
                mutablePrefs[KEY_DEFAULT_OUTPUT_URI] = curSanitized.outputUri
            }
            result = curSanitized
        }
        return result
    }

    val recentPaths: Flow<Set<String>> = dataStore.data.map { prefs ->
        prefs[KEY_RECENT_PATHS] ?: emptySet()
    }.distinctUntilChanged()

    val maxConcurrentDownloads: Flow<Int> = dataStore.data.map { prefs ->
        prefs[KEY_MAX_CONCURRENT] ?: 2
    }.distinctUntilChanged()

    suspend fun setMaxConcurrentDownloads(max: Int) {
        dataStore.edit { it[KEY_MAX_CONCURRENT] = max.coerceIn(1, 5) }
    }

    val defaultEmbedSubtitles: Flow<Boolean> = dataStore.data.map { prefs ->
        prefs[KEY_DEFAULT_EMBED_SUBS] ?: true
    }.distinctUntilChanged()

    suspend fun setDefaultEmbedSubtitles(enabled: Boolean) {
        dataStore.edit { it[KEY_DEFAULT_EMBED_SUBS] = enabled }
    }

    val defaultSubtitleLang: Flow<String> = dataStore.data.map { prefs ->
        prefs[KEY_DEFAULT_SUB_LANG] ?: "en"
    }.distinctUntilChanged()

    suspend fun setDefaultSubtitleLang(lang: String) {
        dataStore.edit { it[KEY_DEFAULT_SUB_LANG] = lang }
    }

    val defaultAutoSubtitles: Flow<Boolean> = dataStore.data.map { prefs ->
        prefs[KEY_DEFAULT_AUTO_SUBS] ?: true
    }.distinctUntilChanged()

    suspend fun setDefaultAutoSubtitles(enabled: Boolean) {
        dataStore.edit { it[KEY_DEFAULT_AUTO_SUBS] = enabled }
    }

    val defaultDownloadLyrics: Flow<Boolean> = dataStore.data.map { prefs ->
        prefs[KEY_DEFAULT_DOWNLOAD_LYRICS] ?: false
    }.distinctUntilChanged()

    suspend fun setDefaultDownloadLyrics(enabled: Boolean) {
        dataStore.edit { it[KEY_DEFAULT_DOWNLOAD_LYRICS] = enabled }
    }

    val isSetupComplete: Flow<Boolean> = dataStore.data.map { prefs ->
        prefs[KEY_IS_SETUP_COMPLETE] ?: false
    }.distinctUntilChanged()

    suspend fun setSetupComplete(complete: Boolean) {
        dataStore.edit { it[KEY_IS_SETUP_COMPLETE] = complete }
    }

    val downloadHistory: Flow<List<DownloadTask>> = dataStore.data.map { prefs ->
        val jsonStr = prefs[KEY_DOWNLOAD_HISTORY]
        if (jsonStr.isNullOrBlank()) {
            emptyList()
        } else {
            try {
                json.decodeFromString<List<DownloadTask>>(jsonStr)
                    .distinctBy { it.id }
                    .take(MAX_HISTORY_ENTRIES)
            } catch (e: Exception) {
                runCatching { Log.w(TAG, "Failed to decode download history", e) }
                emptyList()
            }
        }
    }

    suspend fun saveDownloadHistory(history: List<DownloadTask>) {
        val capped = history.distinctBy { it.id }.take(MAX_HISTORY_ENTRIES)
        dataStore.edit { prefs ->
            prefs[KEY_DOWNLOAD_HISTORY] = json.encodeToString(capped)
        }
    }
}
