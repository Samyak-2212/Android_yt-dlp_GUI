package com.ytdlp.android.e2e

import com.ytdlp.android.updater.AppUpdater
import com.ytdlp.android.updater.BinaryUpdater
import com.ytdlp.android.updater.VersionSystem
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.charset.StandardCharsets

class UpdaterContractTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var http: LocalHttpFixture
    private lateinit var filesDir: File
    private lateinit var cacheDir: File

    @Before
    fun setUp() {
        http = LocalHttpFixture()
        filesDir = tempFolder.newFolder("files")
        cacheDir = tempFolder.newFolder("cache")
    }

    @After
    fun tearDown() {
        http.close()
    }

    private fun validYtDlpZipBytes(versionTag: String = "2026.12.01", withShebang: Boolean = false): ByteArray {
        val preamble = if (withShebang) {
            "#!/usr/bin/env python3\n".toByteArray(StandardCharsets.UTF_8)
        } else {
            ByteArray(0)
        }
        return TestHarnessSupport.buildZipBytes(
            entries = listOf(
                "yt_dlp/__init__.py" to "from .version import __version__\n".toByteArray(StandardCharsets.UTF_8),
                "yt_dlp/version.py" to "__version__ = '$versionTag'\n".toByteArray(StandardCharsets.UTF_8),
            ),
            preamble = preamble,
        )
    }

    private fun makeAppUpdater(
        currentVersion: String = "1.0.0",
        releasePath: String = "/app/releases/latest",
        canInstallPackages: () -> Boolean = { true },
        launchInstall: (File) -> Unit = {},
    ): AppUpdater = AppUpdater(
        cacheDir = cacheDir,
        httpClient = TestHarnessSupport.createTestOkHttpClient(),
        currentVersion = currentVersion,
        latestReleaseUrl = http.url(releasePath),
        canInstallPackages = canInstallPackages,
        launchInstall = launchInstall,
    )

    private fun makeBinaryUpdater(
        releasePath: String = "/ytdlp/releases/latest",
    ): BinaryUpdater = BinaryUpdater(
        filesDir = filesDir,
        cacheDir = cacheDir,
        httpClient = TestHarnessSupport.createTestOkHttpClient(),
        latestReleaseUrl = http.url(releasePath),
    )

    // ═════════════════════════════════════════════════════════════════════════
    // FEATURE F7 — AppUpdater Semver, .apk Asset Selection & .tmp Staging
    // ═════════════════════════════════════════════════════════════════════════

    // --- F7 Tier 1 (Happy Path >= 5) ---

    @Test
    fun f7_tier1_isVersionNewer_handlesStandardSemverAndCalver() {
        assertTrue(AppUpdater.isVersionNewer("1.0.10", "1.0.2"))
        assertTrue(AppUpdater.isVersionNewer("v2026.12.01", "2026.11.23"))
        assertTrue(AppUpdater.isVersionNewer("2.0.0", "1.9.9"))
        assertFalse(AppUpdater.isVersionNewer("1.0.2", "1.0.10"))
        assertFalse(AppUpdater.isVersionNewer("1.0.0", "1.0.0"))
    }

    @Test
    fun f7_tier1_isVersionNewer_handlesPreReleaseAndPostRelease() {
        assertTrue("Stable must supersede pre-release", AppUpdater.isVersionNewer("1.0.0", "1.0.0-beta"))
        assertTrue("rc2 must supersede rc1", AppUpdater.isVersionNewer("1.0.0-rc2", "1.0.0-rc1"))
        assertTrue("rc1 must supersede beta1", AppUpdater.isVersionNewer("1.0.0-rc1", "1.0.0-beta1"))
        assertTrue(".post1 must supersede base release", AppUpdater.isVersionNewer("2026.11.23.post1", "2026.11.23"))
        assertTrue("v1.2.0 must supersede v1.2.0-alpha", AppUpdater.isVersionNewer("v1.2.0", "v1.2.0-alpha"))
    }

    @Test
    fun f7_tier1_versionSystem_handlesNamedPreReleaseChannelsAndDisplay() {
        assertTrue("pre_2 must supersede pre_1", VersionSystem.isNewer("pre_2", "pre_1"))
        assertTrue("pre_10 must supersede pre_2", VersionSystem.isNewer("pre_10", "pre_2"))
        assertTrue("alpha_1 must supersede pre_1", VersionSystem.isNewer("alpha_1", "pre_1"))
        assertTrue("beta_1 must supersede alpha_1", VersionSystem.isNewer("beta_1", "alpha_1"))
        assertTrue("rc_1 must supersede beta_1", VersionSystem.isNewer("rc_1", "beta_1"))
        assertTrue("0.0.1 must supersede pre_1", VersionSystem.isNewer("0.0.1", "pre_1"))
        assertTrue("1.0.0 must supersede pre_1", VersionSystem.isNewer("1.0.0", "pre_1"))
        assertFalse("pre_1 is NOT newer than pre_1", VersionSystem.isNewer("pre_1", "pre_1"))
        assertFalse("pre_1 is NOT newer than pre_2", VersionSystem.isNewer("pre_1", "pre_2"))
        assertFalse("pre_1 is NOT newer than 1.0.0", VersionSystem.isNewer("pre_1", "1.0.0"))
        assertFalse("abc is NOT newer than pre_1", VersionSystem.isNewer("abc", "pre_1"))

        assertEquals("pre_1", VersionSystem.formatDisplay("pre_1"))
        assertEquals("v1.0.0", VersionSystem.formatDisplay("1.0.0"))
        assertEquals("v1.0.0", VersionSystem.formatDisplay("v1.0.0"))
        assertEquals("v2026.11.23", VersionSystem.formatDisplay("V2026.11.23"))
    }

    @Test
    fun f7_tier1_checkForUpdate_selectsApkAssetNeverHtmlUrl() = runTest {
        val apkUrl = http.url("/downloads/app-release.apk")
        val htmlUrl = http.url("/releases/tag/v1.2.0")
        http.addJsonRoute(
            "/app/releases/latest",
            200,
            """
            {
              "tag_name": "v1.2.0",
              "body": "Bug fixes",
              "html_url": "$htmlUrl",
              "assets": [
                {"name": "checksums.sha256", "browser_download_url": "${http.url("/downloads/checksums.sha256")}", "size": 64},
                {"name": "app-release.apk", "browser_download_url": "$apkUrl", "size": 1024}
              ]
            }
            """.trimIndent(),
        )
        val updater = makeAppUpdater(currentVersion = "1.0.0")
        val result = updater.checkForUpdate()
        assertTrue("Expected success: ${result.exceptionOrNull()}", result.isSuccess)
        val info = result.getOrThrow()
        assertEquals("1.2.0", info.tagName)
        assertTrue(info.isNewer)
        assertEquals(apkUrl, info.apkUrl)
        assertEquals(htmlUrl, info.releaseUrl)
        assertFalse("apkUrl must never fall back to html_url", info.apkUrl == htmlUrl)
        assertEquals("Bug fixes", info.changelog)
    }

    @Test
    fun f7_tier1_checkForUpdate_noApkAsset_neverFallsBackToHtmlUrl() = runTest {
        val htmlUrl = http.url("/releases/tag/v1.3.0")
        http.addJsonRoute(
            "/app/releases/latest",
            200,
            """
            {
              "tag_name": "v1.3.0",
              "body": "Source only",
              "html_url": "$htmlUrl",
              "assets": [
                {"name": "source.tar.gz", "browser_download_url": "${http.url("/downloads/source.tar.gz")}", "size": 2048}
              ]
            }
            """.trimIndent(),
        )
        val updater = makeAppUpdater(currentVersion = "1.0.0")
        val result = updater.checkForUpdate()
        val info = result.getOrNull()
        assertTrue(
            "When no .apk asset exists, checkForUpdate must either fail/return null or leave apkUrl blank — never html_url",
            result.isFailure || info == null || info.apkUrl.isBlank(),
        )
        if (info != null) {
            assertFalse(info.apkUrl == htmlUrl)
        }
    }

    @Test
    fun f7_tier1_downloadApk_stagesTmpAndRenamesAtomicallyWithProgress() = runTest {
        val payload = ByteArray(32 * 1024) { (it % 251).toByte() }
        http.addBytesRoute("/apk/v2.apk", 200, payload, "application/vnd.android.package-archive")

        val progressValues = mutableListOf<Float>()
        val updater = makeAppUpdater()
        val result = updater.downloadApk(http.url("/apk/v2.apk")) { p ->
            progressValues.add(p)
        }

        assertTrue("Expected downloadApk success: ${result.exceptionOrNull()}", result.isSuccess)
        val apkFile = result.getOrThrow()
        assertTrue(apkFile.isFile)
        assertArrayEquals(payload, apkFile.readBytes())
        assertFalse("Temp .tmp file must not remain after rename", File(cacheDir, "update.apk.tmp").exists())
        assertTrue("Progress callback should report values", progressValues.isNotEmpty())
        assertEquals(1.0f, progressValues.last(), 0.001f)
        for (i in 1 until progressValues.size) {
            assertTrue("Progress must be monotonic", progressValues[i] >= progressValues[i - 1])
        }
    }

    @Test
    fun f7_tier1_downloadApk_replacesExistingApkCleanly() = runTest {
        File(cacheDir, "update.apk").writeText("OLD_APK_CONTENT")
        val newBytes = "PK_NEW_APK_BYTES".toByteArray(StandardCharsets.UTF_8)
        http.addBytesRoute("/apk/new.apk", 200, newBytes)

        val updater = makeAppUpdater()
        val res = updater.downloadApk(http.url("/apk/new.apk")) {}
        assertTrue(res.isSuccess)
        assertArrayEquals(newBytes, res.getOrThrow().readBytes())
        assertFalse(File(cacheDir, "update.apk.tmp").exists())
    }

    // --- F7 Tier 2 (Boundary, Error & Edge Cases >= 5) ---

    @Test
    fun f7_tier2_isVersionNewer_boundaryPreReleaseAndMalformedInputs() {
        assertFalse("Pre-release is NOT newer than stable", AppUpdater.isVersionNewer("1.0.0-beta", "1.0.0"))
        assertFalse("alpha is NOT newer than beta", AppUpdater.isVersionNewer("1.0.0-alpha", "1.0.0-beta"))
        assertTrue("Numeric suffix beta.10 > beta.2", AppUpdater.isVersionNewer("1.0.0-beta.10", "1.0.0-beta.2"))
        assertFalse("Base release is NOT newer than .post1", AppUpdater.isVersionNewer("2026.11.23", "2026.11.23.post1"))
        assertFalse("Blank latest must not claim newer", AppUpdater.isVersionNewer("", "1.0.0"))
        assertFalse("Malformed latest must not claim newer", AppUpdater.isVersionNewer("abc", "1.0.0"))
    }

    @Test
    fun f7_tier2_checkForUpdate_httpErrorsAndMalformedJson_returnFailure() = runTest {
        val updater = makeAppUpdater()

        http.addJsonRoute("/app/releases/latest", 404, """{"message":"Not Found"}""")
        assertTrue(updater.checkForUpdate().isFailure)

        http.addJsonRoute("/app/releases/latest", 500, """{"message":"Server Error"}""")
        assertTrue(updater.checkForUpdate().isFailure)

        http.addJsonRoute("/app/releases/latest", 200, "{not valid json")
        assertTrue(updater.checkForUpdate().isFailure)

        http.addEmpty200Route("/app/releases/latest", "application/json")
        assertTrue(updater.checkForUpdate().isFailure)
    }

    @Test
    fun f7_tier2_checkForUpdate_ignoresApkAscSignatureAsset() = runTest {
        val htmlUrl = http.url("/releases/tag/v1.4.0")
        http.addJsonRoute(
            "/app/releases/latest",
            200,
            """
            {
              "tag_name": "v1.4.0",
              "body": "Sig test",
              "html_url": "$htmlUrl",
              "assets": [
                {"name": "app-release.apk.asc", "browser_download_url": "${http.url("/downloads/app-release.apk.asc")}", "size": 128}
              ]
            }
            """.trimIndent(),
        )
        val result = makeAppUpdater().checkForUpdate()
        val info = result.getOrNull()
        assertTrue(result.isFailure || info == null || info.apkUrl.isBlank())
        if (info != null) {
            assertFalse(info.apkUrl.endsWith(".apk.asc"))
            assertFalse(info.apkUrl == htmlUrl)
        }
    }

    @Test
    fun f7_tier2_downloadApk_emptyBodyAndHttp500_leaveNoApkOrTmp() = runTest {
        val existingApk = File(cacheDir, "update.apk").apply { writeText("PREVIOUS_APK") }
        val updater = makeAppUpdater()

        http.addEmpty200Route("/apk/empty.apk")
        val emptyRes = updater.downloadApk(http.url("/apk/empty.apk")) {}
        assertTrue("0-byte APK must fail", emptyRes.isFailure)
        assertEquals("PREVIOUS_APK", existingApk.readText())
        assertFalse(File(cacheDir, "update.apk.tmp").exists())

        http.addBytesRoute("/apk/fail500.apk", 500, "err".toByteArray())
        val errRes = updater.downloadApk(http.url("/apk/fail500.apk")) {}
        assertTrue(errRes.isFailure)
        assertEquals("PREVIOUS_APK", existingApk.readText())
        assertFalse(File(cacheDir, "update.apk.tmp").exists())
    }

    @Test
    fun f7_tier2_downloadApk_chunkedNoContentLength_succeedsWithoutDivByZero() = runTest {
        val bytes = "CHUNKED_APK_PAYLOAD".toByteArray(StandardCharsets.UTF_8)
        http.addBytesRoute("/apk/chunked.apk", 200, bytes, chunkedNoContentLength = true)

        val progressValues = mutableListOf<Float>()
        val res = makeAppUpdater().downloadApk(http.url("/apk/chunked.apk")) { progressValues.add(it) }
        assertTrue(res.isSuccess)
        assertArrayEquals(bytes, res.getOrThrow().readBytes())
        assertTrue(progressValues.none { it.isNaN() || it.isInfinite() })
    }

    @Test
    fun f7_tier2_installApk_permissionDeniedAndActivityLaunchException_handledSafely() {
        val apkFile = File(cacheDir, "update.apk").apply { writeText("APK") }
        var launched = false

        val deniedUpdater = makeAppUpdater(
            canInstallPackages = { false },
            launchInstall = { launched = true },
        )
        val deniedResult = deniedUpdater.installApk(apkFile)
        assertFalse("installApk must not launch package installer when permission denied", launched)
        assertTrue("Missing install permission must return Result.failure", deniedResult.isFailure)
        assertTrue(
            "Expected SecurityException when install permission is denied, got ${deniedResult.exceptionOrNull()}",
            deniedResult.exceptionOrNull() is SecurityException,
        )

        val throwingUpdater = makeAppUpdater(
            canInstallPackages = { true },
            launchInstall = { throw IllegalStateException("No activity found to handle ACTION_VIEW") },
        )
        val throwResult = throwingUpdater.installApk(apkFile)
        assertTrue("Activity launch failure must return Result.failure instead of crashing", throwResult.isFailure)

        var succeededWithFile: File? = null
        val okUpdater = makeAppUpdater(
            canInstallPackages = { true },
            launchInstall = { f -> succeededWithFile = f },
        )
        val okResult = okUpdater.installApk(apkFile)
        assertTrue(okResult.isSuccess)
        assertEquals(apkFile, succeededWithFile)
    }

    // ═════════════════════════════════════════════════════════════════════════
    // FEATURE F8 — BinaryUpdater ZIP Validation & Atomic Rollback
    // ═════════════════════════════════════════════════════════════════════════

    // --- F8 Tier 1 (Happy Path >= 5) ---

    @Test
    fun f8_tier1_downloadYtDlpUpdate_validZip_savesReadOnlyAndRemovesTmp() = runTest {
        val zipBytes = validYtDlpZipBytes("2026.12.01", withShebang = false)
        http.addBytesRoute("/ytdlp/yt-dlp", 200, zipBytes, "application/zip")

        val res = makeBinaryUpdater().downloadYtDlpUpdate(http.url("/ytdlp/yt-dlp")) {}
        assertTrue("Expected valid yt-dlp zip to succeed: ${res.exceptionOrNull()}", res.isSuccess)
        val target = res.getOrThrow()
        assertEquals("yt-dlp.zip", target.name)
        assertArrayEquals(zipBytes, target.readBytes())
        assertFalse("yt-dlp.zip must be marked read-only", target.canWrite())
        assertFalse("No .tmp file should remain", File(target.parentFile, "yt-dlp.zip.tmp").exists())
    }

    @Test
    fun f8_tier1_downloadYtDlpUpdate_shebangZipapp_validatesAndSavesReadOnly() = runTest {
        val zipappBytes = validYtDlpZipBytes("2026.12.05", withShebang = true)
        http.addBytesRoute("/ytdlp/zipapp", 200, zipappBytes)

        val res = makeBinaryUpdater().downloadYtDlpUpdate(http.url("/ytdlp/zipapp")) {}
        assertTrue("Real yt-dlp releases have a #!/usr/bin/env python3 preamble before PK header: ${res.exceptionOrNull()}", res.isSuccess)
        val target = res.getOrThrow()
        assertArrayEquals(zipappBytes, target.readBytes())
        assertFalse(target.canWrite())
    }

    @Test
    fun f8_tier1_downloadYtDlpUpdate_zipMissingYtDlpPackage_failsAndPreservesExisting() = runTest {
        val updatesDir = File(filesDir, "updates").apply { mkdirs() }
        val existingV1 = File(updatesDir, "yt-dlp.zip").apply {
            writeBytes(validYtDlpZipBytes("2026.11.23"))
            setReadOnly()
        }
        val expectedV1Bytes = existingV1.readBytes()

        val wrongZip = TestHarnessSupport.buildZipBytes(
            listOf("other_pkg/__init__.py" to "x = 1\n".toByteArray(StandardCharsets.UTF_8)),
        )
        http.addBytesRoute("/ytdlp/wrong.zip", 200, wrongZip)

        val res = makeBinaryUpdater().downloadYtDlpUpdate(http.url("/ytdlp/wrong.zip")) {}
        assertTrue("ZIP without yt_dlp/ package must be rejected", res.isFailure)
        assertArrayEquals(expectedV1Bytes, existingV1.readBytes())
        assertFalse(File(updatesDir, "yt-dlp.zip.tmp").exists())
    }

    @Test
    fun f8_tier1_downloadYtDlpUpdate_html200AndCorruptZip_failWithoutOverwriting() = runTest {
        val updatesDir = File(filesDir, "updates").apply { mkdirs() }
        val existingV1 = File(updatesDir, "yt-dlp.zip").apply {
            writeBytes(validYtDlpZipBytes("2026.11.23"))
            setReadOnly()
        }
        val expectedV1Bytes = existingV1.readBytes()
        val updater = makeBinaryUpdater()

        http.addBytesRoute("/ytdlp/html", 200, "<html>Rate Limited</html>".toByteArray(), "text/html")
        assertTrue(updater.downloadYtDlpUpdate(http.url("/ytdlp/html")) {}.isFailure)
        assertArrayEquals(expectedV1Bytes, existingV1.readBytes())
        assertFalse(File(updatesDir, "yt-dlp.zip.tmp").exists())

        val validZip = validYtDlpZipBytes("2026.12.01")
        val truncatedZip = validZip.copyOf(validZip.size / 2)
        http.addBytesRoute("/ytdlp/truncated", 200, truncatedZip)
        assertTrue(updater.downloadYtDlpUpdate(http.url("/ytdlp/truncated")) {}.isFailure)
        assertArrayEquals(expectedV1Bytes, existingV1.readBytes())
        assertFalse(File(updatesDir, "yt-dlp.zip.tmp").exists())
    }

    @Test
    fun f8_tier1_rollback_reloadFailsWithExistingReadOnlyV1_restoresV1ExactBytesAndReadOnly() = runTest {
        val updatesDir = File(filesDir, "updates").apply { mkdirs() }
        val v1Bytes = validYtDlpZipBytes("2026.11.23")
        val v1File = File(updatesDir, "yt-dlp.zip").apply {
            writeBytes(v1Bytes)
            setReadOnly()
        }
        val v2Bytes = validYtDlpZipBytes("2026.12.99")
        http.addBytesRoute("/ytdlp/v2", 200, v2Bytes)

        val updater = makeBinaryUpdater()
        val dlRes = updater.downloadYtDlpUpdate(http.url("/ytdlp/v2")) {}
        assertTrue(dlRes.isSuccess)
        assertArrayEquals(v2Bytes, v1File.readBytes())

        // Simulate reloadEngine() returning false -> caller triggers rollbackYtDlpUpdate()
        assertTrue("rollbackYtDlpUpdate must succeed", updater.rollbackYtDlpUpdate())
        assertTrue("v1 yt-dlp.zip must be restored", v1File.isFile)
        assertArrayEquals(v1Bytes, v1File.readBytes())
        assertFalse("Restored v1 yt-dlp.zip must be read-only", v1File.canWrite())
        assertFalse("Backup file must be consumed after rollback", File(updatesDir, "yt-dlp.zip.bak").exists())
    }

    @Test
    fun f8_tier1_rollback_validateArchiveAndReloadSucceeds_keepsV2AndReadOnly() = runTest {
        val updatesDir = File(filesDir, "updates").apply { mkdirs() }
        val v1Bytes = validYtDlpZipBytes("2026.11.23")
        val targetFile = File(updatesDir, "yt-dlp.zip").apply {
            writeBytes(v1Bytes)
            setReadOnly()
        }
        val v2Bytes = validYtDlpZipBytes("2026.12.10")
        http.addBytesRoute("/ytdlp/v2ok", 200, v2Bytes)

        val res = makeBinaryUpdater().downloadYtDlpUpdate(http.url("/ytdlp/v2ok")) {}
        assertTrue("Successful downloadYtDlpUpdate should succeed: ${res.exceptionOrNull()}", res.isSuccess)
        assertTrue(BinaryUpdater.validateYtDlpArchive(targetFile))
        assertArrayEquals(v2Bytes, targetFile.readBytes())
        assertFalse(targetFile.canWrite())
    }

    // --- F8 Tier 2 (Boundary, Error & Edge Cases >= 5) ---

    @Test
    fun f8_tier2_downloadYtDlpUpdate_emptyZipAndPrefixCollisionAndTraversal_rejected() = runTest {
        val updater = makeBinaryUpdater()

        val emptyZip = TestHarnessSupport.buildZipBytes(emptyList())
        http.addBytesRoute("/ytdlp/empty.zip", 200, emptyZip)
        assertTrue("Empty ZIP must fail", updater.downloadYtDlpUpdate(http.url("/ytdlp/empty.zip")) {}.isFailure)

        val prefixCollisionZip = TestHarnessSupport.buildZipBytes(
            listOf("yt_dlp_extra/__init__.py" to "x = 1\n".toByteArray()),
        )
        http.addBytesRoute("/ytdlp/prefix.zip", 200, prefixCollisionZip)
        assertTrue("yt_dlp_extra/ must not match yt_dlp/", updater.downloadYtDlpUpdate(http.url("/ytdlp/prefix.zip")) {}.isFailure)

        val traversalZip = TestHarnessSupport.buildZipBytes(
            listOf("../yt_dlp/__init__.py" to "x = 1\n".toByteArray()),
        )
        http.addBytesRoute("/ytdlp/traversal.zip", 200, traversalZip)
        assertTrue("../yt_dlp/ traversal entry must be rejected", updater.downloadYtDlpUpdate(http.url("/ytdlp/traversal.zip")) {}.isFailure)
    }

    @Test
    fun f8_tier2_downloadYtDlpUpdate_http500AndEmptyBody_preserveReadOnlyV1AndCleanTmp() = runTest {
        val updatesDir = File(filesDir, "updates").apply { mkdirs() }
        val v1Bytes = validYtDlpZipBytes("2026.11.23")
        val target = File(updatesDir, "yt-dlp.zip").apply {
            writeBytes(v1Bytes)
            setReadOnly()
        }
        val updater = makeBinaryUpdater()

        http.addBytesRoute("/ytdlp/500", 500, "err".toByteArray())
        assertTrue(updater.downloadYtDlpUpdate(http.url("/ytdlp/500")) {}.isFailure)
        assertArrayEquals(v1Bytes, target.readBytes())
        assertFalse(File(updatesDir, "yt-dlp.zip.tmp").exists())

        http.addEmpty200Route("/ytdlp/0bytes")
        assertTrue(updater.downloadYtDlpUpdate(http.url("/ytdlp/0bytes")) {}.isFailure)
        assertArrayEquals(v1Bytes, target.readBytes())
        assertFalse(File(updatesDir, "yt-dlp.zip.tmp").exists())
    }

    @Test
    fun f8_tier2_downloadYtDlpUpdate_midStreamIoError_cleansTmpAndPreservesV1() = runTest {
        val updatesDir = File(filesDir, "updates").apply { mkdirs() }
        val v1Bytes = validYtDlpZipBytes("2026.11.23")
        val target = File(updatesDir, "yt-dlp.zip").apply {
            writeBytes(v1Bytes)
            setReadOnly()
        }

        http.addRoute("/ytdlp/abort") { exchange ->
            exchange.sendResponseHeaders(200, 100_000L)
            exchange.responseBody.write("PARTIAL_DATA".toByteArray())
            exchange.responseBody.flush()
            exchange.close() // Premature EOF before Content-Length reached
        }

        val res = makeBinaryUpdater().downloadYtDlpUpdate(http.url("/ytdlp/abort")) {}
        assertTrue("Aborted stream must fail", res.isFailure)
        assertArrayEquals(v1Bytes, target.readBytes())
        assertFalse(File(updatesDir, "yt-dlp.zip.tmp").exists())
    }

    @Test
    fun f8_tier2_rollback_noPriorV1AndReloadFails_deletesBrokenV2Cleanly() = runTest {
        val updatesDir = File(filesDir, "updates").apply { mkdirs() }
        val target = File(updatesDir, "yt-dlp.zip")
        assertFalse(target.exists())

        http.addBytesRoute("/ytdlp/broken_v2", 200, validYtDlpZipBytes("2026.12.99"))
        val updater = makeBinaryUpdater()
        assertTrue(updater.downloadYtDlpUpdate(http.url("/ytdlp/broken_v2")) {}.isSuccess)
        assertTrue(target.exists())

        assertTrue(updater.rollbackYtDlpUpdate())
        assertFalse("Broken v2 must be removed when no prior v1 existed", target.exists())
        assertFalse(File(updatesDir, "yt-dlp.zip.bak").exists())
    }

    @Test
    fun f8_tier2_rollback_staleBakOverwrittenByNewUpdateAndRestoredCleanly() = runTest {
        val updatesDir = File(filesDir, "updates").apply { mkdirs() }
        val v1Bytes = validYtDlpZipBytes("2026.11.23")
        val target = File(updatesDir, "yt-dlp.zip").apply {
            writeBytes(v1Bytes)
            setReadOnly()
        }
        // Simulate leftover read-only .bak from an interrupted earlier run
        File(updatesDir, "yt-dlp.zip.bak").apply {
            writeText("STALE_BACKUP")
            setReadOnly()
        }

        http.addBytesRoute("/ytdlp/throw_v2", 200, validYtDlpZipBytes("2026.12.77"))
        val updater = makeBinaryUpdater()
        assertTrue(updater.downloadYtDlpUpdate(http.url("/ytdlp/throw_v2")) {}.isSuccess)
        assertTrue(updater.rollbackYtDlpUpdate())

        assertArrayEquals(v1Bytes, target.readBytes())
        assertFalse(target.canWrite())
        assertFalse(File(updatesDir, "yt-dlp.zip.bak").exists())
    }

    @Test
    fun f8_tier2_checkYtDlpUpdate_parsesAssetUrlAndHandlesHttpFailure() = runTest {
        val assetUrl = http.url("/ytdlp/custom-asset")
        http.addJsonRoute(
            "/ytdlp/releases/latest",
            200,
            """
            {
              "tag_name": "2026.12.15",
              "body": "Release notes",
              "assets": [
                {"name": "yt-dlp", "browser_download_url": "$assetUrl", "size": 5000}
              ]
            }
            """.trimIndent(),
        )
        val updater = makeBinaryUpdater()
        val okRes = updater.checkYtDlpUpdate("2026.11.23")
        assertTrue(okRes.isSuccess)
        val info = okRes.getOrThrow()
        assertTrue(info.hasUpdate)
        assertEquals("2026.12.15", info.latestVersion)
        assertEquals(assetUrl, info.downloadUrl)

        http.addJsonRoute("/ytdlp/releases/latest", 403, """{"message":"API rate limit exceeded"}""")
        assertTrue(updater.checkYtDlpUpdate("2026.11.23").isFailure)
    }

    // ═════════════════════════════════════════════════════════════════════════
    // TIER 3 — Pairwise Combinatorial Matrices (F7 & F8)
    // ═════════════════════════════════════════════════════════════════════════

    @Test
    fun tier3_pairwise_appUpdaterReleaseMatrix() = runTest {
        data class Case(
            val tag: String,
            val assetMode: String, // "apk", "asc_only", "none"
            val httpCode: Int,
            val expectSuccess: Boolean,
            val expectNewer: Boolean?,
        )
        val cases = listOf(
            Case("v2.0.0", "apk", 200, true, true),
            Case("v2.0.0-beta", "apk", 200, true, true),
            Case("v1.0.0", "apk", 200, true, false),
            Case("v2.0.0", "asc_only", 200, false, null),
            Case("v2.0.0", "none", 200, false, null),
            Case("v2.0.0", "apk", 404, false, null),
        )

        for ((idx, c) in cases.withIndex()) {
            val path = "/app/matrix/$idx"
            val htmlUrl = http.url("/html/$idx")
            val apkUrl = http.url("/dl/$idx/app.apk")
            val assetsJson = when (c.assetMode) {
                "apk" -> """[{"name":"app.apk","browser_download_url":"$apkUrl","size":100}]"""
                "asc_only" -> """[{"name":"app.apk.asc","browser_download_url":"$apkUrl.asc","size":10}]"""
                else -> "[]"
            }
            http.addJsonRoute(
                path,
                c.httpCode,
                """{"tag_name":"${c.tag}","body":"notes","html_url":"$htmlUrl","assets":$assetsJson}""",
            )
            val res = makeAppUpdater(currentVersion = "1.0.0", releasePath = path).checkForUpdate()
            if (c.expectSuccess) {
                assertTrue("Case $idx expected success", res.isSuccess)
                val info = res.getOrThrow()
                assertEquals(apkUrl, info.apkUrl)
                assertEquals(c.expectNewer, info.isNewer)
            } else {
                val info = res.getOrNull()
                assertTrue(
                    "Case $idx must not return html_url as apkUrl",
                    res.isFailure || info == null || info.apkUrl.isBlank(),
                )
                if (info != null) {
                    assertFalse(info.apkUrl == htmlUrl)
                }
            }
        }
    }

    @Test
    fun tier3_pairwise_binaryUpdaterPayloadAndRollbackMatrix() = runTest {
        data class Case(
            val hasExistingV1: Boolean,
            val payloadKind: String, // "zip", "shebang", "html", "missing_ytdlp", "http500"
            val reloadOk: Boolean,
            val expectUpdateSuccess: Boolean,
        )
        val cases = listOf(
            Case(false, "zip", true, true),
            Case(true, "shebang", true, true),
            Case(true, "zip", false, false),
            Case(false, "shebang", false, false),
            Case(true, "html", true, false),
            Case(false, "missing_ytdlp", true, false),
            Case(true, "http500", true, false),
        )
        val v1Bytes = validYtDlpZipBytes("2026.11.23")
        val v2Bytes = validYtDlpZipBytes("2026.12.20")
        val v2ShebangBytes = validYtDlpZipBytes("2026.12.21", withShebang = true)

        for ((idx, c) in cases.withIndex()) {
            val subFiles = tempFolder.newFolder("matrix_files_$idx")
            val subCache = tempFolder.newFolder("matrix_cache_$idx")
            val updatesDir = File(subFiles, "updates").apply { mkdirs() }
            val target = File(updatesDir, "yt-dlp.zip")
            if (c.hasExistingV1) {
                target.writeBytes(v1Bytes)
                target.setReadOnly()
            }

            val route = "/ytdlp/matrix/$idx"
            when (c.payloadKind) {
                "zip" -> http.addBytesRoute(route, 200, v2Bytes)
                "shebang" -> http.addBytesRoute(route, 200, v2ShebangBytes)
                "html" -> http.addBytesRoute(route, 200, "<html>404</html>".toByteArray())
                "missing_ytdlp" -> http.addBytesRoute(
                    route,
                    200,
                    TestHarnessSupport.buildZipBytes(listOf("foo/bar.py" to "x=1".toByteArray())),
                )
                "http500" -> http.addBytesRoute(route, 500, "err".toByteArray())
            }

            val updater = BinaryUpdater(
                filesDir = subFiles,
                cacheDir = subCache,
                httpClient = TestHarnessSupport.createTestOkHttpClient(),
                latestReleaseUrl = http.url("/ytdlp/unused"),
            )
            val dlRes = updater.downloadYtDlpUpdate(http.url(route)) {}
            val updateSucceeded = if (dlRes.isSuccess && !c.reloadOk) {
                updater.rollbackYtDlpUpdate()
                false
            } else {
                dlRes.isSuccess
            }

            assertEquals("Case $idx outcome mismatch", c.expectUpdateSuccess, updateSucceeded)
            if (c.expectUpdateSuccess) {
                val expected = if (c.payloadKind == "shebang") v2ShebangBytes else v2Bytes
                assertArrayEquals(expected, target.readBytes())
                assertFalse(target.canWrite())
            } else if (c.hasExistingV1) {
                assertTrue("Case $idx must preserve/restore v1", target.isFile)
                assertArrayEquals(v1Bytes, target.readBytes())
                assertFalse(target.canWrite())
            } else {
                assertFalse("Case $idx must not leave broken zip when no v1 existed", target.exists())
            }
            assertFalse(File(updatesDir, "yt-dlp.zip.tmp").exists())
            if (!c.reloadOk) {
                assertFalse(File(updatesDir, "yt-dlp.zip.bak").exists())
            }
        }
    }

    // ═════════════════════════════════════════════════════════════════════════
    // TIER 4 — End-to-End Application Scenario (Scenario 7)
    // ═════════════════════════════════════════════════════════════════════════

    @Test
    fun tier4_scenario7_appSelfUpdateAndYtDlpZipappAutomaticRollback() = runTest {
        // Part A: App self-update lifecycle
        val apkBytes = ByteArray(16 * 1024) { 0x5A }
        val apkDownloadUrl = http.url("/e2e/app-2.0.0.apk")
        val releaseHtmlUrl = http.url("/e2e/releases/v2.0.0")
        http.addJsonRoute(
            "/app/releases/latest",
            200,
            """
            {
              "tag_name": "v2.0.0",
              "body": "Major reliability update",
              "html_url": "$releaseHtmlUrl",
              "assets": [
                {"name": "Android_yt-dlp_GUI-v2.0.0.apk", "browser_download_url": "$apkDownloadUrl", "size": ${apkBytes.size}}
              ]
            }
            """.trimIndent(),
        )
        http.addBytesRoute("/e2e/app-2.0.0.apk", 200, apkBytes)

        var installAttempts = 0
        val appUpdater = makeAppUpdater(
            currentVersion = "1.0.0",
            canInstallPackages = { true },
            launchInstall = {
                installAttempts++
                throw IllegalStateException("Simulated headless test environment")
            },
        )
        val appCheck = appUpdater.checkForUpdate().getOrThrow()
        assertTrue(appCheck.isNewer)
        assertEquals(apkDownloadUrl, appCheck.apkUrl)

        val downloadedApk = appUpdater.downloadApk(appCheck.apkUrl) {}.getOrThrow()
        assertArrayEquals(apkBytes, downloadedApk.readBytes())
        assertFalse(File(cacheDir, "update.apk.tmp").exists())

        val installRes = appUpdater.installApk(downloadedApk)
        assertEquals(1, installAttempts)
        assertTrue("installApk failure must be surfaced as Result.failure", installRes.isFailure)

        // Part B: yt-dlp zipapp update + rollback + corrupt follow-up rejection
        val updatesDir = File(filesDir, "updates").apply { mkdirs() }
        val v1Bytes = validYtDlpZipBytes("2026.11.23", withShebang = true)
        val targetZip = File(updatesDir, "yt-dlp.zip").apply {
            writeBytes(v1Bytes)
            setReadOnly()
        }

        val badRuntimeV2 = validYtDlpZipBytes("2026.12.99", withShebang = true)
        http.addBytesRoute("/e2e/ytdlp-v2", 200, badRuntimeV2)
        http.addBytesRoute("/e2e/ytdlp-html", 200, "<html>502 Bad Gateway</html>".toByteArray())

        val binaryUpdater = makeBinaryUpdater()
        assertTrue(binaryUpdater.downloadYtDlpUpdate(http.url("/e2e/ytdlp-v2")) {}.isSuccess)
        assertTrue(binaryUpdater.rollbackYtDlpUpdate())
        assertArrayEquals(v1Bytes, targetZip.readBytes())
        assertFalse(targetZip.canWrite())

        val corruptRes = binaryUpdater.downloadYtDlpUpdate(http.url("/e2e/ytdlp-html")) {}
        assertTrue(corruptRes.isFailure)
        assertArrayEquals(v1Bytes, targetZip.readBytes())
        assertFalse(File(updatesDir, "yt-dlp.zip.tmp").exists())
        assertFalse(File(updatesDir, "yt-dlp.zip.bak").exists())
    }
}
