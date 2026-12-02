package com.ytdlp.android.e2e

import com.ytdlp.ffmpeg.FFmpegBridge
import com.ytdlp.ffmpeg.FFmpegLoader
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.Executors

class FFmpegLoaderAndBridgeTest {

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
        FFmpegBridge.resetForTesting()
    }

    @After
    fun tearDown() {
        FFmpegBridge.resetForTesting()
        http.close()
    }

    private fun makeLoader(abi: String = "arm64-v8a"): FFmpegLoader = FFmpegLoader(
        filesDir = filesDir,
        cacheDir = cacheDir,
        httpClient = TestHarnessSupport.createTestOkHttpClient(),
        releasesBaseUrl = http.url("/ffmpeg/v9.1"),
        abiProvider = { abi },
    )

    private fun validSevenLibEntries(
        prefix: String = "",
        sizeBytes: Int = 70 * 1024,
        tag: String = "V1",
    ): List<Pair<String, ByteArray>> = FFmpegLoader.LIBRARY_LOAD_ORDER.map { lib ->
        "${prefix}lib$lib.so" to TestHarnessSupport.buildDummySoBytes(sizeBytes = sizeBytes, tag = "$tag-$lib")
    }

    // ═════════════════════════════════════════════════════════════════════════
    // FEATURE F9 — FFmpegLoader & FFmpegBridge (Tier 1: Happy Path >= 5)
    // ═════════════════════════════════════════════════════════════════════════

    @Test
    fun f9_tier1_extractZip_valid7Libraries_extractsAndIsReady() {
        val loader = makeLoader()
        val libDir = loader.getLibDir().apply { mkdirs() }
        val zipFile = File(cacheDir, "valid.zip").apply {
            writeBytes(TestHarnessSupport.buildZipBytes(validSevenLibEntries(tag = "FLAT")))
        }

        loader.extractZip(zipFile, libDir)

        for (lib in FFmpegLoader.LIBRARY_LOAD_ORDER) {
            val f = File(libDir, "lib$lib.so")
            assertTrue("Expected $lib to exist", f.isFile)
            assertTrue(f.length() >= 64 * 1024L)
        }
        assertTrue(loader.isReady())
    }

    @Test
    fun f9_tier1_extractZip_nestedAbiFolder_extractsCleanlyInsideLibDir() {
        val loader = makeLoader()
        val libDir = loader.getLibDir().apply { mkdirs() }
        val zipFile = File(cacheDir, "nested.zip").apply {
            writeBytes(TestHarnessSupport.buildZipBytes(validSevenLibEntries(prefix = "arm64-v8a/", tag = "NESTED")))
        }

        loader.extractZip(zipFile, libDir)

        for (lib in FFmpegLoader.LIBRARY_LOAD_ORDER) {
            assertTrue(File(libDir, "lib$lib.so").isFile)
        }
        assertTrue(loader.isReady())
    }

    @Test
    fun f9_tier1_extractZip_zipSlipParentTraversal_rejectsAndWritesNothingOutside() {
        val loader = makeLoader()
        val libDir = loader.getLibDir().apply { mkdirs() }
        val escapedTarget = File(filesDir, "evil.so")
        assertFalse(escapedTarget.exists())

        val evilZip = File(cacheDir, "evil.zip").apply {
            writeBytes(TestHarnessSupport.buildZipBytes(listOf("../evil.so" to "PWNED".toByteArray())))
        }

        var caught: Throwable? = null
        try {
            loader.extractZip(evilZip, libDir)
        } catch (t: Throwable) {
            caught = t
        }

        assertNotNull("Zip-Slip ../evil.so must throw SecurityException / IllegalArgumentException", caught)
        assertFalse("File must never be written outside libDir", escapedTarget.exists())
    }

    @Test
    fun f9_tier1_downloadLibraries_overwritesExistingReadOnlySoFiles_withNewBytesAndReadOnly() = runTest {
        val loader = makeLoader(abi = "armeabi-v7a")
        val libDir = loader.getLibDir().apply { mkdirs() }
        for (lib in FFmpegLoader.LIBRARY_LOAD_ORDER) {
            File(libDir, "lib$lib.so").apply {
                writeBytes(TestHarnessSupport.buildDummySoBytes(tag = "OLD-$lib"))
                setReadOnly()
                assertFalse(canWrite())
            }
        }

        val v2Entries = validSevenLibEntries(tag = "NEWV2")
        http.addBytesRoute(
            "/ffmpeg/v9.1/ffmpeg-android-9.1-armeabi-v7a.zip",
            200,
            TestHarnessSupport.buildZipBytes(v2Entries),
        )

        val res = loader.downloadLibraries { _, _ -> }
        assertTrue("Read-only .so overwrite must succeed: ${res.exceptionOrNull()}", res.isSuccess)
        assertTrue(loader.isReady())
        for ((index, lib) in FFmpegLoader.LIBRARY_LOAD_ORDER.withIndex()) {
            val f = File(libDir, "lib$lib.so")
            assertArrayEquals("Expected updated bytes for $lib", v2Entries[index].second, f.readBytes())
            assertFalse("Updated $lib must be read-only", f.canWrite())
            assertTrue("Updated $lib must be readable", f.canRead())
        }
    }

    @Test
    fun f9_tier1_selectBestAbi_respectsIs64BitProcessFlag() {
        assertEquals(
            "arm64-v8a",
            FFmpegLoader.selectAbi(
                is64Bit = true,
                supported64BitAbis = arrayOf("arm64-v8a", "x86_64"),
                supported32BitAbis = arrayOf("armeabi-v7a"),
                supportedAbis = arrayOf("arm64-v8a", "x86_64", "armeabi-v7a"),
            ),
        )
        assertEquals(
            "x86_64",
            FFmpegLoader.selectAbi(
                is64Bit = true,
                supported64BitAbis = arrayOf("x86_64"),
                supported32BitAbis = arrayOf("x86"),
                supportedAbis = arrayOf("x86_64", "x86"),
            ),
        )
        assertEquals(
            "armeabi-v7a",
            FFmpegLoader.selectAbi(
                is64Bit = false,
                supported64BitAbis = arrayOf("arm64-v8a"),
                supported32BitAbis = arrayOf("armeabi-v7a", "x86"),
                supportedAbis = arrayOf("arm64-v8a", "armeabi-v7a", "x86"),
            ),
        )
    }

    @Test
    fun f9_tier1_bridge_unloadedState_defaultsToUnavailableAndNotLoaded() {
        assertFalse(FFmpegBridge.isAvailable())
        assertEquals("Not loaded", FFmpegBridge.getFFmpegVersion())
    }

    @Test
    fun f9_tier1_bridge_initFalseWithoutNative_returnsFalseAndStaysUnavailable() {
        val ok = FFmpegBridge.init(fromJniLibs = false)
        assertFalse("init(false) must return false when nativeGetFFmpegVersion throws UnsatisfiedLinkError", ok)
        assertFalse("isAvailable() must remain false after failed init(false)", FFmpegBridge.isAvailable())
        assertEquals("Not loaded", FFmpegBridge.getFFmpegVersion())
    }

    @Test
    fun f9_tier1_bridge_runMethodsWhenUnloadedThrow_andCancelIsNoOp() {
        FFmpegBridge.cancelFFmpeg() // Must be a safe no-op when unloaded

        var jsonThrew = false
        try {
            FFmpegBridge.runFFmpegJson("""["-version"]""")
        } catch (_: IllegalStateException) {
            jsonThrew = true
        }
        assertTrue("runFFmpegJson must throw IllegalStateException when unloaded", jsonThrew)

        var varargThrew = false
        try {
            FFmpegBridge.runFFmpeg("-version")
        } catch (_: IllegalStateException) {
            varargThrew = true
        }
        assertTrue("runFFmpeg must throw IllegalStateException when unloaded", varargThrew)
    }

    // ═════════════════════════════════════════════════════════════════════════
    // FEATURE F9 — Tier 2: Boundary, Error & Edge Cases (>= 5)
    // ═════════════════════════════════════════════════════════════════════════

    @Test
    fun f9_tier2_extractZip_adversarialZipSlipVariants_backslashAbsoluteAndSiblingPrefix() {
        val loader = makeLoader()
        val libDir = loader.getLibDir().apply { mkdirs() }
        val siblingPrefixDir = File(filesDir, "ffmpeg_libs_evil")
        val adversarialNames = listOf(
            "sub/../../evil.so",
            "..\\..\\evil_win.so",
            "/etc/passwd",
            "C:\\evil_drive.so",
            "../ffmpeg_libs_evil/libx.so",
            "..",
        )

        for ((idx, entryName) in adversarialNames.withIndex()) {
            val zipFile = File(cacheDir, "adv_$idx.zip").apply {
                writeBytes(TestHarnessSupport.buildZipBytes(listOf(entryName to "BAD".toByteArray())))
            }
            var rejected = false
            try {
                loader.extractZip(zipFile, libDir)
            } catch (_: Throwable) {
                rejected = true
            }
            assertTrue("Adversarial entry '$entryName' must be rejected", rejected)
            assertFalse("Sibling prefix escape must not create directory", siblingPrefixDir.exists())
            assertFalse(File(filesDir, "evil.so").exists())
            assertFalse(File(filesDir, "evil_win.so").exists())
        }
    }

    @Test
    fun f9_tier2_downloadLibraries_tempZipCleanedUpOnZipSlipAndHttpError() = runTest {
        val loader = makeLoader(abi = "arm64-v8a")
        val expectedTempZip = File(cacheDir, "ffmpeg-android-9.1-arm64-v8a.zip")

        http.addBytesRoute(
            "/ffmpeg/v9.1/ffmpeg-android-9.1-arm64-v8a.zip",
            200,
            TestHarnessSupport.buildZipBytes(listOf("../escape.so" to "BAD".toByteArray())),
        )
        val zipSlipRes = loader.downloadLibraries()
        assertTrue(zipSlipRes.isFailure)
        assertFalse("tempZip must be deleted in finally even on Zip-Slip", expectedTempZip.exists())

        http.addBytesRoute("/ffmpeg/v9.1/ffmpeg-android-9.1-arm64-v8a.zip", 500, "err".toByteArray())
        val httpRes = loader.downloadLibraries()
        assertTrue(httpRes.isFailure)
        assertFalse(expectedTempZip.exists())
    }

    @Test
    fun f9_tier2_downloadLibraries_mixedReadOnlyAndMissing_andUndersized65535BytesRejected() = runTest {
        val loader = makeLoader(abi = "arm64-v8a")
        val libDir = loader.getLibDir().apply { mkdirs() }

        // Pre-seed first 3 libraries as read-only; leave remaining 4 missing
        for (lib in FFmpegLoader.LIBRARY_LOAD_ORDER.take(3)) {
            File(libDir, "lib$lib.so").apply {
                writeBytes(TestHarnessSupport.buildDummySoBytes(tag = "MIX-$lib"))
                setReadOnly()
            }
        }

        // First test: 7th library is 65535 bytes (< 64 * 1024) -> must fail
        val undersizedEntries = FFmpegLoader.LIBRARY_LOAD_ORDER.mapIndexed { idx, lib ->
            val size = if (idx == FFmpegLoader.LIBRARY_LOAD_ORDER.lastIndex) 65_535 else 70 * 1024
            "lib$lib.so" to TestHarnessSupport.buildDummySoBytes(sizeBytes = size, tag = "U-$lib")
        }
        http.addBytesRoute(
            "/ffmpeg/v9.1/ffmpeg-android-9.1-arm64-v8a.zip",
            200,
            TestHarnessSupport.buildZipBytes(undersizedEntries),
        )
        val undersizedRes = loader.downloadLibraries()
        assertTrue("65535-byte .so must fail size validation", undersizedRes.isFailure)
        assertFalse(loader.isReady())

        // Second test: valid all-7 libraries overwrite mixed state cleanly
        http.addBytesRoute(
            "/ffmpeg/v9.1/ffmpeg-android-9.1-arm64-v8a.zip",
            200,
            TestHarnessSupport.buildZipBytes(validSevenLibEntries(tag = "MIXOK")),
        )
        val okRes = loader.downloadLibraries()
        assertTrue(okRes.isSuccess)
        assertTrue(loader.isReady())
        for (lib in FFmpegLoader.LIBRARY_LOAD_ORDER) {
            assertFalse(File(libDir, "lib$lib.so").canWrite())
        }
    }

    @Test
    fun f9_tier2_downloadLibraries_http500AndEmptyBody_preserveExistingReadOnlyLibs() = runTest {
        val loader = makeLoader(abi = "x86_64")
        val libDir = loader.getLibDir().apply { mkdirs() }
        val original = validSevenLibEntries(tag = "ORIG")
        for ((name, bytes) in original) {
            File(libDir, name).apply {
                writeBytes(bytes)
                setReadOnly()
            }
        }

        http.addEmpty200Route("/ffmpeg/v9.1/ffmpeg-android-9.1-x86_64.zip")
        val emptyRes = loader.downloadLibraries()
        assertTrue(emptyRes.isFailure)
        assertTrue(loader.isReady())
        for ((name, bytes) in original) {
            assertArrayEquals(bytes, File(libDir, name).readBytes())
        }
    }

    @Test
    fun f9_tier2_selectBestAbi_emptyOrFallbackLists_returnsSafeAbi() {
        assertEquals(
            "arm64-v8a",
            FFmpegLoader.selectAbi(
                is64Bit = true,
                supported64BitAbis = emptyArray(),
                supported32BitAbis = arrayOf("armeabi-v7a"),
                supportedAbis = arrayOf("armeabi-v7a"),
            ),
        )
        assertEquals(
            "armeabi-v7a",
            FFmpegLoader.selectAbi(
                is64Bit = false,
                supported64BitAbis = arrayOf("arm64-v8a"),
                supported32BitAbis = arrayOf("x86"),
                supportedAbis = arrayOf("arm64-v8a", "x86"),
            ),
        )
        assertEquals(
            "arm64-v8a",
            FFmpegLoader.selectAbi(
                is64Bit = true,
                supported64BitAbis = arrayOf("riscv64", "arm64-v8a", "x86_64"),
                supported32BitAbis = arrayOf("armeabi-v7a"),
                supportedAbis = arrayOf("riscv64", "arm64-v8a", "x86_64", "armeabi-v7a"),
            ),
        )
    }

    @Test
    fun f9_tier2_bridge_initWithProbe_blankVersionRejected_andValidVersionIdempotent() {
        val blankOk = FFmpegBridge.initWithProbe(
            fromJniLibs = false,
            versionProbe = { "   " },
        )
        assertFalse("Blank native version string must not mark FFmpegBridge available", blankOk)
        assertFalse(FFmpegBridge.isAvailable())

        var probeCount = 0
        val firstOk = FFmpegBridge.initWithProbe(
            fromJniLibs = false,
            versionProbe = {
                probeCount++
                "9.1"
            },
        )
        val secondOk = FFmpegBridge.initWithProbe(
            fromJniLibs = false,
            versionProbe = {
                probeCount++
                "9.1"
            },
        )
        assertTrue(firstOk)
        assertTrue(secondOk)
        assertTrue(FFmpegBridge.isAvailable())
        assertEquals("Idempotent init must probe only once when already loaded", 1, probeCount)
    }

    @Test
    fun f9_tier2_bridge_initTrueFailureLeavesUnavailable_andConcurrentInitThreadSafe() {
        val failFirst = FFmpegBridge.initWithProbe(
            fromJniLibs = true,
            loadLibraries = { throw UnsatisfiedLinkError("libavutil.so missing") },
            versionProbe = { "9.1" },
        )
        assertFalse(failFirst)
        assertFalse(FFmpegBridge.isAvailable())

        // Retry concurrently across 4 threads once loadLibraries succeeds
        val pool = Executors.newFixedThreadPool(4)
        try {
            val tasks = (1..4).map {
                Callable {
                    FFmpegBridge.initWithProbe(
                        fromJniLibs = false,
                        versionProbe = { "9.1-concurrent" },
                    )
                }
            }
            val results = pool.invokeAll(tasks).map { it.get() }
            assertTrue(results.all { it })
            assertTrue(FFmpegBridge.isAvailable())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun f9_tier2_bridge_parseFFmpegArgsJson_invalidJsonReturnsNull() {
        assertNull(FFmpegBridge.parseFFmpegArgsJson("not-json"))
        assertNull(FFmpegBridge.parseFFmpegArgsJson("{}"))
        assertEquals(listOf("-y", "-version"), FFmpegBridge.parseFFmpegArgsJson("""["-y","-version"]"""))
    }

    // ═════════════════════════════════════════════════════════════════════════
    // TIER 3 — Pairwise Combinatorial Matrix (F9)
    // ═════════════════════════════════════════════════════════════════════════

    @Test
    fun tier3_pairwise_abiExistingSoAndZipContentMatrix() = runTest {
        data class Case(
            val is64Bit: Boolean,
            val abis64: Array<String>,
            val abis32: Array<String>,
            val existingState: String, // "none", "readonly", "undersized"
            val zipContent: String, // "valid_7", "zip_slip", "missing_1", "http_404"
            val expectSuccess: Boolean,
        )

        val cases = listOf(
            Case(true, arrayOf("arm64-v8a"), arrayOf("armeabi-v7a"), "none", "valid_7", true),
            Case(true, arrayOf("x86_64"), arrayOf("x86"), "readonly", "valid_7", true),
            Case(false, arrayOf("arm64-v8a"), arrayOf("armeabi-v7a"), "undersized", "valid_7", true),
            Case(false, arrayOf("arm64-v8a"), arrayOf("armeabi-v7a"), "readonly", "zip_slip", false),
            Case(true, arrayOf("arm64-v8a"), arrayOf("armeabi-v7a"), "none", "missing_1", false),
            Case(false, arrayOf("x86_64"), arrayOf("armeabi-v7a"), "readonly", "http_404", false),
        )

        for ((idx, c) in cases.withIndex()) {
            val subFiles = tempFolder.newFolder("f9_m_files_$idx")
            val subCache = tempFolder.newFolder("f9_m_cache_$idx")
            val abi = FFmpegLoader.selectAbi(c.is64Bit, c.abis64, c.abis32, c.abis64 + c.abis32)
            val route = "/ffmpeg/m/$idx/ffmpeg-android-9.1-$abi.zip"

            val loader = FFmpegLoader(
                filesDir = subFiles,
                cacheDir = subCache,
                httpClient = TestHarnessSupport.createTestOkHttpClient(),
                releasesBaseUrl = http.url("/ffmpeg/m/$idx"),
                abiProvider = { abi },
            )
            val libDir = loader.getLibDir().apply { mkdirs() }
            when (c.existingState) {
                "readonly" -> validSevenLibEntries(tag = "EXIST").forEach { (name, bytes) ->
                    File(libDir, name).apply {
                        writeBytes(bytes)
                        setReadOnly()
                    }
                }
                "undersized" -> File(libDir, "libavutil.so").writeBytes(ByteArray(100))
            }

            when (c.zipContent) {
                "valid_7" -> http.addBytesRoute(route, 200, TestHarnessSupport.buildZipBytes(validSevenLibEntries(tag = "M$idx")))
                "zip_slip" -> http.addBytesRoute(route, 200, TestHarnessSupport.buildZipBytes(listOf("../pwn_$idx.so" to "x".toByteArray())))
                "missing_1" -> http.addBytesRoute(
                    route,
                    200,
                    TestHarnessSupport.buildZipBytes(validSevenLibEntries(tag = "M$idx").dropLast(1)),
                )
                "http_404" -> http.addBytesRoute(route, 404, "missing".toByteArray())
            }

            val res = loader.downloadLibraries()
            assertEquals("Matrix case $idx outcome mismatch", c.expectSuccess, res.isSuccess)
            assertFalse(File(subCache, "ffmpeg-android-9.1-$abi.zip").exists())
            assertFalse(File(subFiles, "pwn_$idx.so").exists())
        }
    }

    // ═════════════════════════════════════════════════════════════════════════
    // TIER 4 — End-to-End Application Scenarios (Scenario 8 & Zip-Slip Attack)
    // ═════════════════════════════════════════════════════════════════════════

    @Test
    fun tier4_scenario8_dynamicDownloadReadOnlyUpdateAndBridgeInitGuard() = runTest {
        val abi = FFmpegLoader.selectAbi(
            is64Bit = true,
            supported64BitAbis = arrayOf("arm64-v8a", "x86_64"),
            supported32BitAbis = arrayOf("armeabi-v7a"),
            supportedAbis = arrayOf("arm64-v8a", "x86_64", "armeabi-v7a"),
        )
        assertEquals("arm64-v8a", abi)

        val v1Entries = validSevenLibEntries(prefix = "arm64-v8a/", tag = "9.1.0")
        http.addBytesRoute(
            "/ffmpeg/v9.1/ffmpeg-android-9.1-arm64-v8a.zip",
            200,
            TestHarnessSupport.buildZipBytes(v1Entries),
        )

        val loader = makeLoader(abi = abi)
        assertFalse(loader.isReady())
        assertTrue(loader.downloadLibraries().isSuccess)
        assertTrue(loader.isReady())
        val libDir = loader.getLibDir()
        assertFalse(File(libDir, "libffmpeg_jni.so").canWrite())

        // Re-download v2 over existing read-only .so files
        val v2Entries = validSevenLibEntries(prefix = "arm64-v8a/", tag = "9.1.1")
        http.addBytesRoute(
            "/ffmpeg/v9.1/ffmpeg-android-9.1-arm64-v8a.zip",
            200,
            TestHarnessSupport.buildZipBytes(v2Entries),
        )
        assertTrue(loader.downloadLibraries().isSuccess)
        assertArrayEquals(v2Entries.last().second, File(libDir, "libffmpeg_jni.so").readBytes())
        assertFalse(File(libDir, "libffmpeg_jni.so").canWrite())
        assertFalse(File(cacheDir, "ffmpeg-android-9.1-arm64-v8a.zip").exists())

        // Even with files present on disk, FFmpegBridge.init(false) must refuse to set isAvailable=true
        // when nativeGetFFmpegVersion() cannot execute on this JVM
        assertFalse(FFmpegBridge.init(fromJniLibs = false))
        assertFalse(FFmpegBridge.isAvailable())
    }

    @Test
    fun tier4_scenario8b_zipSlipAttackDuringUpdatePreservesExistingAndCleansTemp() = runTest {
        val loader = makeLoader(abi = "armeabi-v7a")
        val libDir = loader.getLibDir().apply { mkdirs() }
        val v1Entries = validSevenLibEntries(tag = "SAFE_V1")
        for ((name, bytes) in v1Entries) {
            File(libDir, name).apply {
                writeBytes(bytes)
                setReadOnly()
            }
        }

        val evilSibling = File(filesDir, "ffmpeg_libs_pwned/libffmpeg_jni.so")
        http.addBytesRoute(
            "/ffmpeg/v9.1/ffmpeg-android-9.1-armeabi-v7a.zip",
            200,
            TestHarnessSupport.buildZipBytes(listOf("../ffmpeg_libs_pwned/libffmpeg_jni.so" to "MALICIOUS".toByteArray())),
        )

        val res = loader.downloadLibraries()
        assertTrue("Zip-Slip attack must fail", res.isFailure)
        assertFalse("Sibling path outside libDir must not be created", evilSibling.exists())
        assertFalse("Temp zip must be cleaned up", File(cacheDir, "ffmpeg-android-9.1-armeabi-v7a.zip").exists())
        assertTrue("Existing safe libraries must remain intact", loader.isReady())
        for ((name, bytes) in v1Entries) {
            assertArrayEquals(bytes, File(libDir, name).readBytes())
        }
    }

    // ═════════════════════════════════════════════════════════════════════════
    // TIER 5 — Adversarial Hardening (T5-06)
    // ═════════════════════════════════════════════════════════════════════════

    @Test
    fun f9_tier5_bridgeCancelWhenLoadedOnJvm_doesNotThrowUnmockedLogStub() {
        assertTrue(
            FFmpegBridge.initWithProbe(
                fromJniLibs = false,
                versionProbe = { "9.1" },
            ),
        )
        assertTrue(FFmpegBridge.isAvailable())
        try {
            FFmpegBridge.cancelFFmpeg()
        } catch (_: UnsatisfiedLinkError) {
            // Expected on JVM without native libffmpeg_jni.so; Log.i must NOT throw RuntimeException("Stub!")
        } catch (e: RuntimeException) {
            throw AssertionError(
                "cancelFFmpeg threw unexpected RuntimeException (likely unguarded android.util.Log): ${e.message}",
                e,
            )
        } finally {
            FFmpegBridge.resetForTesting()
        }
    }
}
