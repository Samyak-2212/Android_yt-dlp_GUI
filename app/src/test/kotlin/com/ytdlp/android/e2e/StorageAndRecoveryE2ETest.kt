package com.ytdlp.android.e2e

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import com.ytdlp.android.data.model.DownloadStatus
import com.ytdlp.android.data.model.DownloadTask
import com.ytdlp.android.data.model.SubtitleConfig
import com.ytdlp.android.data.model.VideoQuality
import com.ytdlp.android.data.preferences.PreferencesManager
import com.ytdlp.android.service.DownloadService
import com.ytdlp.android.service.StorageExportPlan
import com.ytdlp.android.service.StorageExportRoute
import com.ytdlp.android.service.StorageExporter
import com.ytdlp.android.util.MimeUtils
import com.ytdlp.android.util.OpenShareMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.UUID

/**
 * E2E and contract verification for:
 * - Feature F1: Storage Target Resolution & API 24-35+ Export Routing
 * - Feature F2: Persisted Storage Recovery & Open/Share MIME Routing
 */
class StorageAndRecoveryE2ETest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var dataStoreScope: CoroutineScope
    private lateinit var dataStoreFile: File
    private lateinit var dataStore: DataStore<Preferences>
    private lateinit var preferencesManager: PreferencesManager

    @Before
    fun setUp() {
        dataStoreScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dsDir = tempFolder.newFolder("datastore_${UUID.randomUUID()}")
        dataStoreFile = File(dsDir, "ytdlp_settings.preferences_pb")
        dataStore = PreferenceDataStoreFactory.create(
            scope = dataStoreScope,
            produceFile = { dataStoreFile }
        )
        preferencesManager = PreferencesManager(dataStore)
    }

    @After
    fun tearDown() {
        dataStoreScope.cancel()
    }

    // =========================================================================
    // Feature F1 — Tier 1: Core Functional Equivalence (>= 5)
    // =========================================================================

    @Test
    fun f1_tier1_api29PlusDefaultPublicDownloads_routesToMediaStoreWithoutPermission() = runBlocking {
        val stagingDir = tempFolder.newFolder("staging_f1_t1_1")
        val plan = DownloadService.resolveExportPlan(
            sdkInt = 33,
            outputUri = "",
            outputDir = "",
            hasWritePermission = false,
            hasPersistedSafGrant = false,
            isAppPrivateDir = false
        )

        assertTrue(plan is StorageExportPlan.Ready)
        val ready = plan as StorageExportPlan.Ready
        assertEquals(StorageExportRoute.MEDIA_STORE_DOWNLOADS, ready.route)

        val task = DownloadTask(id = "f1-t1-1", url = "https://example.com/v1", title = "MediaStore Video")
        val exporter = StorageExporter { dir, _, exportPlan ->
            assertEquals(StorageExportRoute.MEDIA_STORE_DOWNLOADS, exportPlan.route)
            assertTrue(File(dir, "video.mp4").isFile)
            Result.success("content://media/external/downloads/1042")
        }

        val result = DownloadService.executeStagedExport(
            task = task,
            stagingDir = stagingDir,
            plan = ready,
            exporter = exporter,
            runBridge = { dir ->
                val media = File(dir, "video.mp4").apply { writeText("mp4-bytes") }
                Result.success(media.absolutePath)
            }
        )

        assertTrue(result.isSuccess)
        assertEquals("content://media/external/downloads/1042", result.getOrNull())
        assertFalse("Staging dir must be deleted after export", stagingDir.exists())
    }

    @Test
    fun f1_tier1_api24To28PublicDownloadsWithPermission_routesToPublicPosixAndExportsMediaPlusSubs() = runBlocking {
        val stagingDir = tempFolder.newFolder("staging_f1_t1_2")
        val publicDownloads = tempFolder.newFolder("public_downloads_api27")

        val plan = DownloadService.resolveExportPlan(
            sdkInt = 27,
            outputUri = "",
            outputDir = "",
            hasWritePermission = true,
            hasPersistedSafGrant = false,
            isAppPrivateDir = false
        )

        assertTrue(plan is StorageExportPlan.Ready)
        val ready = plan as StorageExportPlan.Ready
        assertEquals(StorageExportRoute.PUBLIC_DOWNLOADS_POSIX, ready.route)

        val exportedNames = mutableListOf<String>()
        val task = DownloadTask(
            id = "f1-t1-2",
            url = "https://example.com/v2",
            subtitleConfig = SubtitleConfig(enabled = true, downloadSeparateFile = true)
        )
        val exporter = StorageExporter { dir, _, _ ->
            dir.listFiles()?.forEach { src ->
                val dest = File(publicDownloads, src.name)
                src.copyTo(dest, overwrite = true)
                exportedNames += dest.name
            }
            Result.success(File(publicDownloads, "clip.mp4").absolutePath)
        }

        val result = DownloadService.executeStagedExport(
            task = task,
            stagingDir = stagingDir,
            plan = ready,
            exporter = exporter,
            runBridge = { dir ->
                val media = File(dir, "clip.mp4").apply { writeText("video") }
                File(dir, "clip.en.srt").writeText("1\n00:00:00,000 --> 00:00:01,000\nHi\n")
                Result.success(media.absolutePath)
            }
        )

        assertTrue(result.isSuccess)
        assertTrue(exportedNames.containsAll(listOf("clip.mp4", "clip.en.srt")))
        assertTrue(File(publicDownloads, "clip.mp4").isFile)
        assertTrue(File(publicDownloads, "clip.en.srt").isFile)
        assertFalse(stagingDir.exists())
    }

    @Test
    fun f1_tier1_validSafTreeUri_routesToSafDocumentTreeAndExportsSeparateSubs() = runBlocking {
        val stagingDir = tempFolder.newFolder("staging_f1_t1_3")
        val safUri = "content://com.android.externalstorage.documents/tree/primary%3AMovies"

        val plan = DownloadService.resolveExportPlan(
            sdkInt = 34,
            outputUri = safUri,
            outputDir = "/storage/emulated/0/Movies",
            hasWritePermission = false,
            hasPersistedSafGrant = true,
            isAppPrivateDir = false
        )

        assertTrue(plan is StorageExportPlan.Ready)
        val ready = plan as StorageExportPlan.Ready
        assertEquals(StorageExportRoute.SAF_DOCUMENT_TREE, ready.route)
        assertEquals(safUri, ready.targetUri)

        val exportedArtifacts = mutableListOf<String>()
        val exporter = StorageExporter { dir, _, exportPlan ->
            assertEquals(safUri, exportPlan.targetUri)
            dir.listFiles()?.forEach { exportedArtifacts += it.name }
            Result.success("content://com.android.externalstorage.documents/tree/primary%3AMovies/document/primary%3AMovies%2Fmovie.mp4")
        }

        val result = DownloadService.executeStagedExport(
            task = DownloadTask(id = "f1-t1-3", url = "https://example.com/v3", outputUri = safUri),
            stagingDir = stagingDir,
            plan = ready,
            exporter = exporter,
            runBridge = { dir ->
                val media = File(dir, "movie.mp4").apply { writeText("mp4") }
                File(dir, "movie.ja.vtt").writeText("WEBVTT\n")
                Result.success(media.absolutePath)
            }
        )

        assertTrue(result.isSuccess)
        assertTrue(result.getOrThrow().startsWith("content://"))
        assertEquals(setOf("movie.mp4", "movie.ja.vtt"), exportedArtifacts.toSet())
        assertFalse(stagingDir.exists())
    }

    @Test
    fun f1_tier1_appPrivateStorageSelection_routesToAppPrivatePosixWithoutPermissions() = runBlocking {
        val stagingDir = tempFolder.newFolder("staging_f1_t1_4")
        val appPrivateDir = tempFolder.newFolder("app_private_downloads")

        val plan = DownloadService.resolveExportPlan(
            sdkInt = 35,
            outputUri = "",
            outputDir = appPrivateDir.absolutePath,
            hasWritePermission = false,
            hasPersistedSafGrant = false,
            isAppPrivateDir = true
        )

        assertTrue(plan is StorageExportPlan.Ready)
        val ready = plan as StorageExportPlan.Ready
        assertEquals(StorageExportRoute.APP_PRIVATE_POSIX, ready.route)
        assertEquals(appPrivateDir.absolutePath, ready.targetDir)

        val exporter = StorageExporter { dir, _, exportPlan ->
            val src = File(dir, "audio.m4a")
            val dest = File(exportPlan.targetDir, src.name)
            src.copyTo(dest, overwrite = true)
            Result.success(dest.absolutePath)
        }

        val result = DownloadService.executeStagedExport(
            task = DownloadTask(id = "f1-t1-4", url = "https://example.com/a1", quality = VideoQuality.AUDIO_ONLY),
            stagingDir = stagingDir,
            plan = ready,
            exporter = exporter,
            runBridge = { dir ->
                Result.success(File(dir, "audio.m4a").apply { writeText("m4a") }.absolutePath)
            }
        )

        assertTrue(result.isSuccess)
        assertTrue(File(appPrivateDir, "audio.m4a").isFile)
        assertFalse(stagingDir.exists())
    }

    @Test
    fun f1_tier1_preferencesPersistBothOutputDirAndOutputUri_andResetClearsBoth() = runBlocking {
        val safUri = "content://com.android.externalstorage.documents/tree/primary%3ADownload%2FYT"
        val displayPath = "/storage/emulated/0/Download/YT"

        preferencesManager.setDefaultOutputLocation(displayPath, safUri)
        assertEquals(displayPath, preferencesManager.defaultOutputDir.first())
        assertEquals(safUri, preferencesManager.defaultOutputUri.first())

        preferencesManager.resetOutputLocation()
        assertEquals("", preferencesManager.defaultOutputDir.first())
        assertEquals("", preferencesManager.defaultOutputUri.first())
    }

    // =========================================================================
    // Feature F1 — Tier 2: Boundary, Negative & Edge Cases (>= 5)
    // =========================================================================

    @Test
    fun f1_tier2_api24To28PermissionDenied_fallsBackGracefullyToAppPrivateDownloads() = runBlocking {
        for (api in listOf(24, 26, 28)) {
            val plan = DownloadService.resolveExportPlan(
                sdkInt = api,
                outputUri = "",
                outputDir = "",
                hasWritePermission = false,
                hasPersistedSafGrant = false,
                isAppPrivateDir = false
            )
            assertTrue("API $api should return Ready fallback", plan is StorageExportPlan.Ready)
            assertEquals(
                StorageExportRoute.APP_PRIVATE_DOWNLOADS_FALLBACK,
                (plan as StorageExportPlan.Ready).route
            )
        }
    }

    @Test
    fun f1_tier2_revokedSafGrant_returnsActionableFailureAndCleansStaging() = runBlocking {
        val stagingDir = tempFolder.newFolder("staging_f1_t2_2")
        File(stagingDir, "leftover.part").writeText("partial")
        val safUri = "content://com.android.externalstorage.documents/tree/primary%3AMovies"

        val plan = DownloadService.resolveExportPlan(
            sdkInt = 33,
            outputUri = safUri,
            outputDir = "/storage/emulated/0/Movies",
            hasWritePermission = false,
            hasPersistedSafGrant = false,
            isAppPrivateDir = false
        )

        assertTrue(plan is StorageExportPlan.InvalidSafGrant)
        var bridgeCalled = false
        var exporterCalled = false
        val result = DownloadService.executeStagedExport(
            task = DownloadTask(id = "f1-t2-2", url = "https://example.com/v", outputUri = safUri),
            stagingDir = stagingDir,
            plan = plan,
            exporter = StorageExporter { _, _, _ ->
                exporterCalled = true
                Result.success("should-not-happen")
            },
            runBridge = {
                bridgeCalled = true
                Result.success("should-not-run")
            }
        )

        assertTrue(result.isFailure)
        assertFalse(bridgeCalled)
        assertFalse(exporterCalled)
        assertFalse("Staging dir must be cleaned even on invalid SAF grant", stagingDir.exists())
        assertTrue(result.exceptionOrNull()?.message?.isNotBlank() == true)
    }

    @Test
    fun f1_tier2_stagingCleanedUpOnBridgeFailureAndException() = runBlocking {
        val stagingFail = tempFolder.newFolder("staging_f1_t2_fail")
        val stagingThrow = tempFolder.newFolder("staging_f1_t2_throw")
        val ready = StorageExportPlan.Ready(StorageExportRoute.MEDIA_STORE_DOWNLOADS)
        val noopExporter = StorageExporter { _, _, _ -> Result.success("unused") }

        val failureResult = DownloadService.executeStagedExport(
            task = DownloadTask(id = "f1-t2-fail", url = "https://example.com/fail"),
            stagingDir = stagingFail,
            plan = ready,
            exporter = noopExporter,
            runBridge = { dir ->
                File(dir, "video.f137.mp4.part").writeText("partial")
                File(dir, "video.en.srt").writeText("sub")
                Result.failure(IllegalStateException("HTTP Error 403"))
            }
        )
        assertTrue(failureResult.isFailure)
        assertFalse(stagingFail.exists())

        val throwResult = runCatching {
            DownloadService.executeStagedExport(
                task = DownloadTask(id = "f1-t2-throw", url = "https://example.com/throw"),
                stagingDir = stagingThrow,
                plan = ready,
                exporter = noopExporter,
                runBridge = { dir ->
                    File(dir, "crash.tmp").writeText("bytes")
                    throw RuntimeException("FFmpeg JNI crash")
                }
            )
        }
        assertTrue(throwResult.isFailure)
        assertFalse(stagingThrow.exists())
    }

    @Test
    fun f1_tier2_exporterFailure_cleansStagingAndPropagatesError() = runBlocking {
        val stagingDir = tempFolder.newFolder("staging_f1_t2_export_fail")
        val ready = StorageExportPlan.Ready(StorageExportRoute.MEDIA_STORE_DOWNLOADS)

        val result = DownloadService.executeStagedExport(
            task = DownloadTask(id = "f1-t2-exp", url = "https://example.com/v"),
            stagingDir = stagingDir,
            plan = ready,
            exporter = StorageExporter { _, _, _ ->
                Result.failure(IllegalStateException("MediaStore insert returned null"))
            },
            runBridge = { dir ->
                Result.success(File(dir, "out.mp4").apply { writeText("ok") }.absolutePath)
            }
        )

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message?.contains("MediaStore") == true)
        assertFalse(stagingDir.exists())
    }

    @Test
    fun f1_tier2_recentPathsCappedAt10WithoutDuplicates() = runBlocking {
        for (i in 1..15) {
            preferencesManager.setDefaultOutputLocation("/storage/emulated/0/Download/Folder$i", "")
        }
        val recent = preferencesManager.recentPaths.first()
        assertTrue("recentPaths size ${recent.size} must be <= 10", recent.size <= 10)
        assertTrue(recent.contains("/storage/emulated/0/Download/Folder15"))
    }

    // =========================================================================
    // Feature F2 — Tier 1: Core Functional Equivalence (>= 5)
    // =========================================================================

    @Test
    fun f2_tier1_sanitizeValidSafLocation_keepsUriWhenGrantActive() {
        val uri = "content://com.android.externalstorage.documents/tree/primary%3AMovies"
        val sanitized = PreferencesManager.sanitizeStorageLocation(
            outputDir = "/storage/emulated/0/Movies",
            outputUri = uri,
            sdkInt = 34,
            hasPersistedSafGrant = true,
            isAppPrivateDir = false
        )

        assertFalse(sanitized.wasRecovered)
        assertEquals("/storage/emulated/0/Movies", sanitized.outputDir)
        assertEquals(uri, sanitized.outputUri)
    }

    @Test
    fun f2_tier1_switchFromExternalSafToAppPrivate_clearsOutputUri() = runBlocking {
        val appDir = tempFolder.newFolder("app_files_dl").absolutePath
        preferencesManager.setDefaultOutputLocation(
            "/storage/emulated/0/Movies",
            "content://com.android.externalstorage.documents/tree/primary%3AMovies"
        )
        assertNotEquals("", preferencesManager.defaultOutputUri.first())

        preferencesManager.setDefaultOutputLocation(appDir, "")
        assertEquals(appDir, preferencesManager.defaultOutputDir.first())
        assertEquals("", preferencesManager.defaultOutputUri.first())
    }

    @Test
    fun f2_tier1_mimeUtilsResolvesExactVideoAudioAndSubtitleTypes() {
        assertEquals("video/mp4", MimeUtils.resolveMimeType("/storage/emulated/0/Download/v.mp4", isAudioOnly = false))
        assertEquals("video/webm", MimeUtils.resolveMimeType("content://media/external/downloads/10/clip.webm", isAudioOnly = false))
        assertEquals("video/x-matroska", MimeUtils.resolveMimeType("/data/user/0/app/files/clip.mkv", isAudioOnly = false))
        assertEquals("audio/mp4", MimeUtils.resolveMimeType("/data/user/0/app/files/song.m4a", isAudioOnly = true))
        assertEquals("audio/mpeg", MimeUtils.resolveMimeType("/data/user/0/app/files/song.mp3", isAudioOnly = true))
        assertEquals("audio/opus", MimeUtils.resolveMimeType("/data/user/0/app/files/song.opus", isAudioOnly = true))
        assertEquals("audio/flac", MimeUtils.resolveMimeType("/data/user/0/app/files/song.flac", isAudioOnly = true))
        assertEquals("application/x-subrip", MimeUtils.resolveMimeType("/tmp/subs.srt", isAudioOnly = false))
        assertEquals("text/vtt", MimeUtils.resolveMimeType("/tmp/subs.vtt", isAudioOnly = false))
    }

    @Test
    fun f2_tier1_mimeUtilsOpenShareRouting_separatesContentUrisFromLocalPaths() {
        val contentUri = "content://media/external/downloads/999"
        val localPath = "/data/user/0/com.ytdlp.android/files/Downloads/video.mp4"

        assertTrue(MimeUtils.isContentUri(contentUri))
        assertFalse(MimeUtils.isLocalPath(contentUri))
        assertEquals(OpenShareMode.DIRECT_CONTENT_URI, MimeUtils.resolveOpenShareMode(contentUri))

        assertFalse(MimeUtils.isContentUri(localPath))
        assertTrue(MimeUtils.isLocalPath(localPath))
        assertEquals(OpenShareMode.FILE_PROVIDER, MimeUtils.resolveOpenShareMode(localPath))
    }

    @Test
    fun f2_tier1_appPrivateDirOnScopedStorage_isPreservedWithoutRecovery() {
        val appDir = "/data/user/0/com.ytdlp.android/files/Downloads"
        val sanitized = PreferencesManager.sanitizeStorageLocation(
            outputDir = appDir,
            outputUri = "",
            sdkInt = 35,
            hasPersistedSafGrant = false,
            isAppPrivateDir = true
        )

        assertFalse(sanitized.wasRecovered)
        assertEquals(appDir, sanitized.outputDir)
        assertEquals("", sanitized.outputUri)
    }

    // =========================================================================
    // Feature F2 — Tier 2: Boundary, Negative & Edge Cases (>= 5)
    // =========================================================================

    @Test
    fun f2_tier2_staleTreePathWithoutUri_recoversToPublicDownloads() = runBlocking {
        dataStore.edit { prefs ->
            prefs[PreferencesManager.KEY_DEFAULT_OUTPUT_DIR] = "/tree/primary:Movies"
            prefs[PreferencesManager.KEY_DEFAULT_OUTPUT_URI] = ""
        }

        val recovered = preferencesManager.sanitizeAndRecoverOutputLocation(
            sdkInt = 31,
            hasPersistedSafGrant = { false },
            isAppPrivateDir = { false }
        )

        assertTrue(recovered.wasRecovered)
        assertEquals("", recovered.outputDir)
        assertEquals("", recovered.outputUri)
        assertEquals("", preferencesManager.defaultOutputDir.first())
        assertEquals("", preferencesManager.defaultOutputUri.first())
    }

    @Test
    fun f2_tier2_staleRawExternalPathOnApi29PlusWithoutUri_recoversToPublicDownloads() = runBlocking {
        dataStore.edit { prefs ->
            prefs[PreferencesManager.KEY_DEFAULT_OUTPUT_DIR] = "/storage/emulated/0/Download/Custom"
            prefs[PreferencesManager.KEY_DEFAULT_OUTPUT_URI] = ""
        }

        val recovered = preferencesManager.sanitizeAndRecoverOutputLocation(
            sdkInt = 30,
            hasPersistedSafGrant = { false },
            isAppPrivateDir = { false }
        )

        assertTrue(recovered.wasRecovered)
        assertEquals("", recovered.outputDir)
        assertEquals("", recovered.outputUri)
        assertEquals("", preferencesManager.defaultOutputDir.first())
    }

    @Test
    fun f2_tier2_revokedSafUriInPreferences_autoRecoversOnLoad() = runBlocking {
        val revokedUri = "content://com.android.externalstorage.documents/tree/1234-5678%3AVideos"
        preferencesManager.setDefaultOutputLocation("/storage/1234-5678/Videos", revokedUri)

        val recovered = preferencesManager.sanitizeAndRecoverOutputLocation(
            sdkInt = 34,
            hasPersistedSafGrant = { false },
            isAppPrivateDir = { false }
        )

        assertTrue(recovered.wasRecovered)
        assertEquals("", recovered.outputDir)
        assertEquals("", recovered.outputUri)
        assertEquals("", preferencesManager.defaultOutputUri.first())
    }

    @Test
    fun f2_tier2_mimeUtilsEdgeInputs_handleUppercaseQueryParamsAndNoExtension() {
        assertEquals("video/mp4", MimeUtils.resolveMimeType("https://cdn.example.com/CLIP.MP4?token=abc#top", isAudioOnly = false))
        assertEquals("video/*", MimeUtils.resolveMimeType("content://media/external/downloads/42", isAudioOnly = false))
        assertEquals("audio/*", MimeUtils.resolveMimeType("content://media/external/downloads/42", isAudioOnly = true))
        assertEquals("video/*", MimeUtils.resolveMimeType("", isAudioOnly = false))
        assertEquals("audio/*", MimeUtils.resolveMimeType("   ", isAudioOnly = true))
        assertFalse(MimeUtils.isContentUri(""))
        assertFalse(MimeUtils.isLocalPath(""))
    }

    @Test
    fun f2_tier2_legacyPosixExternalPathOnApi27_isAllowedWhenNotTree() {
        val sanitized = PreferencesManager.sanitizeStorageLocation(
            outputDir = "/storage/emulated/0/Download/YT",
            outputUri = "",
            sdkInt = 27,
            hasPersistedSafGrant = false,
            isAppPrivateDir = false
        )

        assertFalse(sanitized.wasRecovered)
        assertEquals("/storage/emulated/0/Download/YT", sanitized.outputDir)
    }

    // =========================================================================
    // Tier 3 — Pairwise Combinations Matrix (F1 & F2)
    // =========================================================================

    private enum class TargetMode {
        DEFAULT_PUBLIC, APP_PRIVATE, SAF_VALID, SAF_REVOKED, LEGACY_RAW_EXTERNAL
    }

    private data class PairwiseStorageCase(
        val api: Int,
        val mode: TargetMode,
        val hasWritePerm: Boolean,
        val separateSubs: Boolean,
        val expectPlanError: Boolean,
        val expectedRoute: StorageExportRoute?
    )

    @Test
    fun f1_f2_tier3_pairwiseApiTargetPermissionAndArtifactsMatrix() = runBlocking {
        val appDir = tempFolder.newFolder("pairwise_app_dir").absolutePath
        val cases = listOf(
            PairwiseStorageCase(24, TargetMode.DEFAULT_PUBLIC, hasWritePerm = false, separateSubs = false, expectPlanError = false, expectedRoute = StorageExportRoute.APP_PRIVATE_DOWNLOADS_FALLBACK),
            PairwiseStorageCase(28, TargetMode.DEFAULT_PUBLIC, hasWritePerm = true, separateSubs = true, expectPlanError = false, expectedRoute = StorageExportRoute.PUBLIC_DOWNLOADS_POSIX),
            PairwiseStorageCase(28, TargetMode.LEGACY_RAW_EXTERNAL, hasWritePerm = true, separateSubs = true, expectPlanError = false, expectedRoute = StorageExportRoute.PUBLIC_DOWNLOADS_POSIX),
            PairwiseStorageCase(29, TargetMode.DEFAULT_PUBLIC, hasWritePerm = false, separateSubs = false, expectPlanError = false, expectedRoute = StorageExportRoute.MEDIA_STORE_DOWNLOADS),
            PairwiseStorageCase(29, TargetMode.LEGACY_RAW_EXTERNAL, hasWritePerm = false, separateSubs = false, expectPlanError = false, expectedRoute = StorageExportRoute.MEDIA_STORE_DOWNLOADS),
            PairwiseStorageCase(34, TargetMode.SAF_VALID, hasWritePerm = false, separateSubs = true, expectPlanError = false, expectedRoute = StorageExportRoute.SAF_DOCUMENT_TREE),
            PairwiseStorageCase(35, TargetMode.SAF_REVOKED, hasWritePerm = false, separateSubs = false, expectPlanError = true, expectedRoute = null),
            PairwiseStorageCase(35, TargetMode.APP_PRIVATE, hasWritePerm = false, separateSubs = true, expectPlanError = false, expectedRoute = StorageExportRoute.APP_PRIVATE_POSIX)
        )

        cases.forEachIndexed { idx, c ->
            val rawDir = when (c.mode) {
                TargetMode.DEFAULT_PUBLIC -> ""
                TargetMode.APP_PRIVATE -> appDir
                TargetMode.SAF_VALID, TargetMode.SAF_REVOKED -> "/storage/emulated/0/Movies"
                TargetMode.LEGACY_RAW_EXTERNAL -> "/storage/emulated/0/Download/Legacy"
            }
            val rawUri = when (c.mode) {
                TargetMode.SAF_VALID, TargetMode.SAF_REVOKED -> "content://com.android.externalstorage.documents/tree/primary%3AMovies"
                else -> ""
            }
            val hasGrant = c.mode == TargetMode.SAF_VALID
            val isAppPrivate = c.mode == TargetMode.APP_PRIVATE

            // For LEGACY_RAW_EXTERNAL on API 29+, sanitizer recovers before planning
            val effective = if (c.mode == TargetMode.LEGACY_RAW_EXTERNAL) {
                PreferencesManager.sanitizeStorageLocation(
                    outputDir = rawDir,
                    outputUri = rawUri,
                    sdkInt = c.api,
                    hasPersistedSafGrant = hasGrant,
                    isAppPrivateDir = isAppPrivate
                )
            } else {
                PreferencesManager.sanitizeStorageLocation(
                    outputDir = rawDir,
                    outputUri = rawUri,
                    sdkInt = c.api,
                    hasPersistedSafGrant = hasGrant,
                    isAppPrivateDir = isAppPrivate
                ).let {
                    if (c.mode == TargetMode.SAF_REVOKED) {
                        // Also test resolveExportPlan directly against unrecovered revoked URI
                        it.copy(outputDir = rawDir, outputUri = rawUri)
                    } else it
                }
            }

            val plan = DownloadService.resolveExportPlan(
                sdkInt = c.api,
                outputUri = effective.outputUri,
                outputDir = effective.outputDir,
                hasWritePermission = c.hasWritePerm,
                hasPersistedSafGrant = hasGrant,
                isAppPrivateDir = isAppPrivate
            )

            val staging = tempFolder.newFolder("pairwise_stage_$idx")
            if (c.expectPlanError) {
                assertTrue("Case $idx expected InvalidSafGrant", plan is StorageExportPlan.InvalidSafGrant)
                val res = DownloadService.executeStagedExport(
                    task = DownloadTask(id = "pw-$idx", url = "https://example.com/$idx", outputUri = rawUri),
                    stagingDir = staging,
                    plan = plan,
                    exporter = StorageExporter { _, _, _ -> Result.success("unexpected") },
                    runBridge = { Result.success("unexpected") }
                )
                assertTrue(res.isFailure)
                assertFalse(staging.exists())
            } else {
                assertTrue("Case $idx expected Ready, got $plan", plan is StorageExportPlan.Ready)
                val ready = plan as StorageExportPlan.Ready
                assertEquals("Case $idx route mismatch", c.expectedRoute, ready.route)

                val exportedFiles = mutableListOf<String>()
                val res = DownloadService.executeStagedExport(
                    task = DownloadTask(id = "pw-$idx", url = "https://example.com/$idx"),
                    stagingDir = staging,
                    plan = ready,
                    exporter = StorageExporter { dir, _, _ ->
                        dir.listFiles()?.forEach { exportedFiles += it.name }
                        Result.success("exported-$idx.mp4")
                    },
                    runBridge = { dir ->
                        val media = File(dir, "video.mp4").apply { writeText("v") }
                        if (c.separateSubs) File(dir, "video.en.srt").writeText("s")
                        Result.success(media.absolutePath)
                    }
                )
                assertTrue("Case $idx export failed: ${res.exceptionOrNull()}", res.isSuccess)
                assertEquals(if (c.separateSubs) 2 else 1, exportedFiles.size)
                assertFalse(staging.exists())
            }
        }
    }

    // =========================================================================
    // Tier 4 — Real-World E2E Scenarios
    // =========================================================================

    @Test
    fun f1_f2_tier4_scenario1_externalFolderToBrokenThenSwitchBackToAppAndPublicStorageWithoutUninstall() = runBlocking {
        val appStorage = tempFolder.newFolder("app_storage_recovery")

        // Step 1: Legacy DataStore contains stale SAF tree path & revoked URI from previous install/session
        val brokenUri = "content://com.android.externalstorage.documents/tree/primary%3AExternalBroken"
        preferencesManager.setDefaultOutputLocation("/tree/primary:ExternalBroken", brokenUri)

        // Step 2: User tries a download while SAF permission is revoked -> fails cleanly, staging cleaned
        val badPlan = DownloadService.resolveExportPlan(
            sdkInt = 34,
            outputUri = preferencesManager.defaultOutputUri.first(),
            outputDir = preferencesManager.defaultOutputDir.first(),
            hasWritePermission = false,
            hasPersistedSafGrant = false,
            isAppPrivateDir = false
        )
        assertTrue(badPlan is StorageExportPlan.InvalidSafGrant)
        val stage1 = tempFolder.newFolder("t4_s1_stage1")
        val failedExport = DownloadService.executeStagedExport(
            task = DownloadTask(id = "t4-s1-1", url = "https://example.com/1", outputUri = brokenUri),
            stagingDir = stage1,
            plan = badPlan,
            exporter = StorageExporter { _, _, _ -> Result.success("never") },
            runBridge = { Result.success("never") }
        )
        assertTrue(failedExport.isFailure)
        assertFalse(stage1.exists())

        // Step 3: User switches back to App Private Storage -> DataStore clears outputUri completely
        preferencesManager.setDefaultOutputLocation(appStorage.absolutePath, "")
        assertEquals(appStorage.absolutePath, preferencesManager.defaultOutputDir.first())
        assertEquals("", preferencesManager.defaultOutputUri.first())

        // Verify next download succeeds immediately without uninstall!
        val appPlan = DownloadService.resolveExportPlan(
            sdkInt = 34,
            outputUri = preferencesManager.defaultOutputUri.first(),
            outputDir = preferencesManager.defaultOutputDir.first(),
            hasWritePermission = false,
            hasPersistedSafGrant = false,
            isAppPrivateDir = true
        )
        assertTrue(appPlan is StorageExportPlan.Ready)
        assertEquals(StorageExportRoute.APP_PRIVATE_POSIX, (appPlan as StorageExportPlan.Ready).route)

        val stage2 = tempFolder.newFolder("t4_s1_stage2")
        val appSuccess = DownloadService.executeStagedExport(
            task = DownloadTask(id = "t4-s1-2", url = "https://example.com/2", outputDir = appStorage.absolutePath),
            stagingDir = stage2,
            plan = appPlan,
            exporter = StorageExporter { dir, _, exportPlan ->
                val src = File(dir, "recovered.mp4")
                val out = File(exportPlan.targetDir, src.name)
                src.copyTo(out, overwrite = true)
                Result.success(out.absolutePath)
            },
            runBridge = { dir ->
                Result.success(File(dir, "recovered.mp4").apply { writeText("ok") }.absolutePath)
            }
        )
        assertTrue(appSuccess.isSuccess)
        assertTrue(File(appStorage, "recovered.mp4").isFile)
        assertFalse(stage2.exists())

        // Step 4: User switches again to Public Downloads (resetOutputLocation) -> MediaStore works cleanly
        preferencesManager.resetOutputLocation()
        assertEquals("", preferencesManager.defaultOutputDir.first())
        assertEquals("", preferencesManager.defaultOutputUri.first())

        val publicPlan = DownloadService.resolveExportPlan(
            sdkInt = 34,
            outputUri = preferencesManager.defaultOutputUri.first(),
            outputDir = preferencesManager.defaultOutputDir.first(),
            hasWritePermission = false,
            hasPersistedSafGrant = false,
            isAppPrivateDir = false
        )
        assertEquals(StorageExportRoute.MEDIA_STORE_DOWNLOADS, (publicPlan as StorageExportPlan.Ready).route)
    }

    @Test
    fun f1_f2_tier4_scenario2_stagedMediaPlusSubsExportToMediaStoreAndHistoryOpenShareResolution() = runBlocking {
        val staging = tempFolder.newFolder("t4_s2_stage")
        val exportedMediaStoreUri = "content://media/external/downloads/202611.mp4"
        val exportedSubtitleUris = mutableListOf<String>()

        val plan = DownloadService.resolveExportPlan(
            sdkInt = 33,
            outputUri = "",
            outputDir = "",
            hasWritePermission = false,
            hasPersistedSafGrant = false,
            isAppPrivateDir = false
        ) as StorageExportPlan.Ready

        val task = DownloadTask(
            id = "t4-s2",
            url = "https://youtube.com/watch?v=abc",
            title = "Conference Talk",
            quality = VideoQuality.P1080,
            subtitleConfig = SubtitleConfig(enabled = true, downloadSeparateFile = true, format = "srt")
        )

        val exportResult = DownloadService.executeStagedExport(
            task = task,
            stagingDir = staging,
            plan = plan,
            exporter = StorageExporter { dir, _, _ ->
                val files = dir.listFiles()?.sortedBy { it.name }.orEmpty()
                assertTrue(files.any { it.name.endsWith(".mp4") })
                assertTrue(files.any { it.name.endsWith(".srt") })
                files.filter { it.name.endsWith(".srt") }.forEach {
                    exportedSubtitleUris += "content://media/external/downloads/${it.name}"
                }
                Result.success(exportedMediaStoreUri)
            },
            runBridge = { dir ->
                val mp4 = File(dir, "Conference Talk.mp4").apply { writeText("mp4data") }
                File(dir, "Conference Talk.en.srt").writeText("1\n00:00:00,000 --> 00:00:02,000\nHello\n")
                Result.success(mp4.absolutePath)
            }
        )

        assertTrue(exportResult.isSuccess)
        val completedTask = task.copy(
            status = DownloadStatus.COMPLETE,
            filePath = exportResult.getOrThrow()
        )

        // History Open/Share verification
        assertEquals(OpenShareMode.DIRECT_CONTENT_URI, MimeUtils.resolveOpenShareMode(completedTask.filePath))
        assertEquals("video/mp4", MimeUtils.resolveMimeType(completedTask.filePath, completedTask.quality.isAudioOnly()))
        assertEquals(1, exportedSubtitleUris.size)
        assertEquals("application/x-subrip", MimeUtils.resolveMimeType(exportedSubtitleUris.first(), false))
        assertFalse(staging.exists())
    }

    // =========================================================================
    // Tier 5 — Adversarial Hardening (T5-04)
    // =========================================================================

    @Test
    fun f2_tier5_mimeUtilsNormalizeLocalPath_stripsFileSchemeAndPreservesPosix() {
        assertEquals(
            "/storage/emulated/0/Download/a.mp4",
            MimeUtils.normalizeLocalPath("file:///storage/emulated/0/Download/a.mp4")
        )
        assertEquals(
            "/storage/emulated/0/Download/My Video.mp4",
            MimeUtils.normalizeLocalPath("file:///storage/emulated/0/Download/My%20Video.mp4")
        )
        assertEquals(
            "C:/tmp/a.mp4",
            MimeUtils.normalizeLocalPath("file:/C:/tmp/a.mp4")
        )
        assertEquals(
            "C:/tmp/a.mp4",
            MimeUtils.normalizeLocalPath("file:///C:\\tmp\\a.mp4")
        )
        assertEquals(
            "/storage/emulated/0/Download/a.mp4",
            MimeUtils.normalizeLocalPath("/storage/emulated/0/Download/a.mp4")
        )
        assertEquals("", MimeUtils.normalizeLocalPath("   "))
        assertTrue(MimeUtils.isLocalPath("file:///storage/emulated/0/Download/a.mp4"))
        assertTrue(MimeUtils.isLocalPath("file:/C:/tmp/a.mp4"))
        assertEquals(OpenShareMode.FILE_PROVIDER, MimeUtils.resolveOpenShareMode("file:///storage/emulated/0/Download/a.mp4"))
    }
}
