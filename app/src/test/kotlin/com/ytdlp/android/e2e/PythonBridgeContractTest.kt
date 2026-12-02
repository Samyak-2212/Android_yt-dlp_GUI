package com.ytdlp.android.e2e

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PythonBridgeContractTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val json = Json { ignoreUnknownKeys = true }

    private lateinit var projectRoot: File
    private lateinit var pythonDir: File
    private lateinit var pythonExe: String
    private lateinit var filesDir: File
    private lateinit var stubDir: File
    private lateinit var workDir: File
    private var bundledYtDlpDir: File? = null

    @Before
    fun setUp() {
        projectRoot = TestHarnessSupport.findProjectRoot()
        pythonDir = TestHarnessSupport.findPythonDir(projectRoot)
        val detectedPython = TestHarnessSupport.findPythonExecutable(projectRoot)
        Assume.assumeTrue("Python 3 executable unavailable for bridge tests", detectedPython != null)
        pythonExe = detectedPython!!

        bundledYtDlpDir = TestHarnessSupport.findBundledYtDlpDir(projectRoot)
        filesDir = tempFolder.newFolder("files")
        stubDir = tempFolder.newFolder("stubs")
        workDir = tempFolder.newFolder("work")

        TestHarnessSupport.writeChaquopyAndFFmpegStubs(stubDir, filesDir)
        if (bundledYtDlpDir == null) {
            TestHarnessSupport.writeFakeYtDlpPackage(stubDir)
        }
    }

    private fun buildPythonPath(): List<File> = buildList {
        add(stubDir)
        add(pythonDir)
        bundledYtDlpDir?.let { add(it) }
    }

    private fun runBridgePython(script: String): PythonRunResult {
        val result = TestHarnessSupport.runPythonScript(
            workDir = workDir,
            pythonExe = pythonExe,
            pythonPathEntries = buildPythonPath(),
            scriptContent = script,
            timeoutSeconds = 20,
        )
        assertEquals(
            "Python script failed (exit=${result.exitCode}).\nSTDOUT:\n${result.stdout}\nSTDERR:\n${result.stderr}",
            0,
            result.exitCode,
        )
        return result
    }

    private fun requireBundledRealYtDlp() {
        Assume.assumeTrue(
            "Bundled yt_dlp==2026.11.23 not present in app/build/python/pip/debug/common",
            bundledYtDlpDir != null,
        )
    }

    // ═════════════════════════════════════════════════════════════════════════
    // FEATURE F5 — Chapter Fixup, Returncode, os.makedirs, reload_ytdlp, cleanup
    // ═════════════════════════════════════════════════════════════════════════

    // --- F5 Tier 1 (Happy Path >= 5) ---

    @Test
    fun f5_tier1_fixupChapters_singleOpenEndedChapter_resolvesDurationAndProducesMeta() {
        requireBundledRealYtDlp()
        val mediaFile = File(workDir, "sample.mp4").apply { writeText("video") }
        val res = runBridgePython(
            """
            import json, os
            import ytdlp_bridge
            from yt_dlp.postprocessor.ffmpeg import FFmpegMetadataPP
            from com.ytdlp.ffmpeg import FFmpegBridge

            info = {
                "filepath": r'''${mediaFile.absolutePath}''',
                "ext": "mp4",
                "title": "Chapter Test",
                "duration": 120,
                "chapters": [{"start_time": 0, "end_time": None, "title": "Intro"}],
            }
            pp = FFmpegMetadataPP(None, add_metadata=True, add_chapters=True, add_infojson=False)
            pp.run(info)
            assert info["chapters"][0]["end_time"] == 120, f"Expected 120, got {info['chapters']}"
            assert len(FFmpegBridge._calls) == 1, f"Expected 1 FFmpeg call, got {FFmpegBridge._calls}"
            print(json.dumps({"end_time": info["chapters"][0]["end_time"], "calls": len(FFmpegBridge._calls)}))
            """.trimIndent(),
        )
        val obj = json.parseToJsonElement(res.stdout.trim().lines().last()).jsonObject
        assertEquals(120, obj["end_time"]!!.jsonPrimitive.int)
        assertEquals(1, obj["calls"]!!.jsonPrimitive.int)
    }

    @Test
    fun f5_tier1_fixupChapters_multiChapterFinalOpenEnded_preservesEarlierEnds() {
        requireBundledRealYtDlp()
        val mediaFile = File(workDir, "multi.mp4").apply { writeText("video") }
        val res = runBridgePython(
            """
            import json
            import ytdlp_bridge
            from yt_dlp.postprocessor.ffmpeg import FFmpegMetadataPP

            info = {
                "filepath": r'''${mediaFile.absolutePath}''',
                "ext": "mp4",
                "title": "Multi",
                "duration": 300,
                "chapters": [
                    {"start_time": 0, "end_time": 60, "title": "Part 1"},
                    {"start_time": 60, "end_time": 180, "title": "Part 2"},
                    {"start_time": 180, "end_time": None, "title": "Part 3"},
                ],
            }
            pp = FFmpegMetadataPP(None, add_metadata=False, add_chapters=True, add_infojson=False)
            pp.run(info)
            assert info["chapters"][0]["end_time"] == 60
            assert info["chapters"][1]["end_time"] == 180
            assert info["chapters"][2]["end_time"] == 300
            print(json.dumps({"ends": [c["end_time"] for c in info["chapters"]]}))
            """.trimIndent(),
        )
        val ends = json.parseToJsonElement(res.stdout.trim().lines().last()).jsonObject["ends"]!!.jsonArray
        assertEquals(listOf(60, 180, 300), ends.map { it.jsonPrimitive.int })
    }

    @Test
    fun f5_tier1_download_retcodeZero_returnsCompleteWithTitleAndFilename() {
        val outDir = File(workDir, "out_ok").apply { mkdirs() }
        val outFile = File(outDir, "Sample Title.mp4").apply { writeText("ok") }
        val res = runBridgePython(
            """
            import json
            import yt_dlp
            import ytdlp_bridge

            class FakeYDL:
                def __init__(self, opts):
                    self.opts = opts
                def __enter__(self):
                    return self
                def __exit__(self, *a):
                    return False
                def download(self, urls):
                    for h in self.opts.get("progress_hooks", []):
                        h({"status": "downloading", "downloaded_bytes": 50, "total_bytes": 100, "filename": r'''${outFile.absolutePath}'''})
                    for h in self.opts.get("post_hooks", []):
                        h(r'''${outFile.absolutePath}''')
                    return 0

            yt_dlp.YoutubeDL = FakeYDL
            ytdlp_bridge.yt_dlp = yt_dlp
            raw = ytdlp_bridge.download("t_ok", "https://example.com/v", json.dumps({"output_dir": r'''${outDir.absolutePath}'''}), "jni")
            print(raw)
            """.trimIndent(),
        )
        val obj = json.parseToJsonElement(res.stdout.trim().lines().last()).jsonObject
        assertEquals("complete", obj["status"]!!.jsonPrimitive.content)
        assertEquals("t_ok", obj["task_id"]!!.jsonPrimitive.content)
        assertEquals(0, obj["returncode"]!!.jsonPrimitive.int)
        assertEquals(outFile.absolutePath, obj["filename"]!!.jsonPrimitive.content)
        assertTrue("Expected title field in download result", obj.containsKey("title"))
    }

    @Test
    fun f5_tier1_download_nonZeroRetcode_returnsErrorNeverComplete() {
        val outDir = File(workDir, "out_err").apply { mkdirs() }
        val res = runBridgePython(
            """
            import json
            import yt_dlp
            import ytdlp_bridge

            class FailRetYDL:
                def __init__(self, opts):
                    self.opts = opts
                def __enter__(self):
                    return self
                def __exit__(self, *a):
                    return False
                def download(self, urls):
                    return 1

            yt_dlp.YoutubeDL = FailRetYDL
            ytdlp_bridge.yt_dlp = yt_dlp
            raw = ytdlp_bridge.download("t_ret1", "https://example.com/v", json.dumps({"output_dir": r'''${outDir.absolutePath}'''}), "jni")
            print(raw)
            """.trimIndent(),
        )
        val obj = json.parseToJsonElement(res.stdout.trim().lines().last()).jsonObject
        assertEquals("error", obj["status"]!!.jsonPrimitive.content)
        assertEquals(1, obj["returncode"]!!.jsonPrimitive.int)
    }

    @Test
    fun f5_tier1_download_cancelEventSetBeforeReturn_returnsCancelled() {
        val outDir = File(workDir, "out_cancel").apply { mkdirs() }
        val res = runBridgePython(
            """
            import json
            import yt_dlp
            import ytdlp_bridge

            class CancelInDownloadYDL:
                def __init__(self, opts):
                    self.opts = opts
                def __enter__(self):
                    return self
                def __exit__(self, *a):
                    return False
                def download(self, urls):
                    ytdlp_bridge.cancel_download("t_cancel_ret0")
                    return 0

            yt_dlp.YoutubeDL = CancelInDownloadYDL
            ytdlp_bridge.yt_dlp = yt_dlp
            raw = ytdlp_bridge.download("t_cancel_ret0", "https://example.com/v", json.dumps({"output_dir": r'''${outDir.absolutePath}'''}), "jni")
            print(raw)
            """.trimIndent(),
        )
        val obj = json.parseToJsonElement(res.stdout.trim().lines().last()).jsonObject
        assertEquals("cancelled", obj["status"]!!.jsonPrimitive.content)
    }

    @Test
    fun f5_tier1_cleanupTask_removesProgressAndCancelState() {
        val outDir = File(workDir, "out_cleanup").apply { mkdirs() }
        val res = runBridgePython(
            """
            import json
            import yt_dlp
            import ytdlp_bridge

            class OkYDL:
                def __init__(self, opts):
                    self.opts = opts
                def __enter__(self):
                    return self
                def __exit__(self, *a):
                    return False
                def download(self, urls):
                    for h in self.opts.get("progress_hooks", []):
                        h({"status": "downloading", "downloaded_bytes": 10, "total_bytes": 20, "filename": "a.mp4"})
                    return 0

            yt_dlp.YoutubeDL = OkYDL
            ytdlp_bridge.yt_dlp = yt_dlp
            ytdlp_bridge.download("t_clean", "https://example.com/v", json.dumps({"output_dir": r'''${outDir.absolutePath}'''}))
            before = json.loads(ytdlp_bridge.get_progress("t_clean"))
            ytdlp_bridge.cleanup_task("t_clean")
            after = json.loads(ytdlp_bridge.get_progress("t_clean"))
            print(json.dumps({"before": before["status"], "after": after["status"], "in_cancel": "t_clean" in ytdlp_bridge._cancel_events}))
            """.trimIndent(),
        )
        val obj = json.parseToJsonElement(res.stdout.trim().lines().last()).jsonObject
        assertEquals("downloading", obj["before"]!!.jsonPrimitive.content)
        assertEquals("unknown", obj["after"]!!.jsonPrimitive.content)
        assertFalse(obj["in_cancel"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun f5_tier1_reloadYtdlp_idle_succeedsAndRehooksFFmpeg() {
        val res = runBridgePython(
            """
            import json
            import ytdlp_bridge
            from yt_dlp.postprocessor.ffmpeg import FFmpegPostProcessor

            ytdlp_bridge._jni_ffmpeg_hooked = False
            raw = ytdlp_bridge.reload_ytdlp()
            data = json.loads(raw)
            assert data["status"] == "ok", data
            assert ytdlp_bridge._jni_ffmpeg_hooked is True
            print(raw)
            """.trimIndent(),
        )
        val obj = json.parseToJsonElement(res.stdout.trim().lines().last()).jsonObject
        assertEquals("ok", obj["status"]!!.jsonPrimitive.content)
        assertTrue(obj["version"]!!.jsonPrimitive.content.isNotBlank())
    }

    @Test
    fun f5_tier1_reloadYtdlp_whileActiveDownload_returnsErrorAndPreservesModule() {
        val outDir = File(workDir, "out_reload_guard").apply { mkdirs() }
        val res = runBridgePython(
            """
            import json, sys, threading
            import yt_dlp
            import ytdlp_bridge

            entered = threading.Event()
            release = threading.Event()
            reload_result = {}
            before_mod = sys.modules["yt_dlp"]

            class BlockingYDL:
                def __init__(self, opts):
                    pass
                def __enter__(self):
                    return self
                def __exit__(self, *a):
                    return False
                def download(self, urls):
                    entered.set()
                    release.wait(timeout=5.0)
                    return 0

            yt_dlp.YoutubeDL = BlockingYDL
            ytdlp_bridge.yt_dlp = yt_dlp
            t = threading.Thread(target=lambda: ytdlp_bridge.download("t_active", "https://example.com/v", json.dumps({"output_dir": r'''${outDir.absolutePath}'''})))
            t.start()
            assert entered.wait(timeout=5.0)
            reload_result["res"] = json.loads(ytdlp_bridge.reload_ytdlp())
            after_mod = sys.modules.get("yt_dlp")
            release.set()
            t.join(timeout=5.0)
            assert before_mod is after_mod, "yt_dlp module should not be evicted while download active"
            print(json.dumps(reload_result["res"]))
            """.trimIndent(),
        )
        val obj = json.parseToJsonElement(res.stdout.trim().lines().last()).jsonObject
        assertEquals("error", obj["status"]!!.jsonPrimitive.content)
        assertTrue(
            obj["error"]!!.jsonPrimitive.content.contains("progress", ignoreCase = true) ||
                obj["error"]!!.jsonPrimitive.content.contains("active", ignoreCase = true),
        )
    }

    // --- F5 Tier 2 (Boundary, Error & Edge Cases >= 5) ---

    @Test
    fun f5_tier2_fixupChapters_edgeCases_zeroEnd_missingDuration_durationLessThanStart() {
        requireBundledRealYtDlp()
        val mediaFile = File(workDir, "edge.mp4").apply { writeText("video") }
        runBridgePython(
            """
            import ytdlp_bridge
            from yt_dlp.postprocessor.ffmpeg import FFmpegMetadataPP

            pp = FFmpegMetadataPP(None, add_metadata=False, add_chapters=True, add_infojson=False)

            # 1) end_time=0 on single chapter with duration=90
            info1 = {
                "filepath": r'''${mediaFile.absolutePath}''',
                "ext": "mp4",
                "duration": 90,
                "chapters": [{"start_time": 0, "end_time": 0, "title": "ZeroEnd"}],
            }
            pp.run(info1)

            # 2) start_time=60, end_time=None, duration=40 (duration < start_time)
            info2 = {
                "filepath": r'''${mediaFile.absolutePath}''',
                "ext": "mp4",
                "duration": 40,
                "chapters": [{"start_time": 60, "end_time": None, "title": "Clamp"}],
            }
            pp.run(info2)
            assert isinstance(info2["chapters"][0]["end_time"], (int, float))
            assert info2["chapters"][0]["end_time"] >= 60

            # 3) start_time=15, end_time=None, duration=None
            info3 = {
                "filepath": r'''${mediaFile.absolutePath}''',
                "ext": "mp4",
                "duration": None,
                "chapters": [{"start_time": 15, "end_time": None, "title": "NoDur"}],
            }
            pp.run(info3)
            assert isinstance(info3["chapters"][0]["end_time"], (int, float))
            assert info3["chapters"][0]["end_time"] >= 15

            # 4) Empty chapters / None chapters
            pp.run({"filepath": r'''${mediaFile.absolutePath}''', "ext": "mp4", "chapters": None})
            pp.run({"filepath": r'''${mediaFile.absolutePath}''', "ext": "mp4", "chapters": []})
            print("OK")
            """.trimIndent(),
        )
    }

    @Test
    fun f5_tier2_download_nonZeroRetcodeWithStaleFilename_stillReturnsError() {
        val outDir = File(workDir, "out_stale").apply { mkdirs() }
        val partialFile = File(outDir, "partial.mp4").apply { writeText("partial") }
        val res = runBridgePython(
            """
            import json
            import yt_dlp
            import ytdlp_bridge

            class PartialFailYDL:
                def __init__(self, opts):
                    self.opts = opts
                def __enter__(self):
                    return self
                def __exit__(self, *a):
                    return False
                def download(self, urls):
                    for h in self.opts.get("progress_hooks", []):
                        h({"status": "finished", "downloaded_bytes": 100, "total_bytes": 100, "filename": r'''${partialFile.absolutePath}'''})
                    return 2

            yt_dlp.YoutubeDL = PartialFailYDL
            ytdlp_bridge.yt_dlp = yt_dlp
            raw = ytdlp_bridge.download("t_ret2", "https://example.com/v", json.dumps({"output_dir": r'''${outDir.absolutePath}'''}))
            print(raw)
            """.trimIndent(),
        )
        val obj = json.parseToJsonElement(res.stdout.trim().lines().last()).jsonObject
        assertEquals("error", obj["status"]!!.jsonPrimitive.content)
        assertEquals(2, obj["returncode"]!!.jsonPrimitive.int)
    }

    @Test
    fun f5_tier2_download_osMakedirsPointsToRegularFile_returnsErrorAndCleansCancelEvent() {
        val blockingFile = File(workDir, "not_a_dir").apply { writeText("occupied") }
        val validDir = File(workDir, "valid_after_err").apply { mkdirs() }
        val res = runBridgePython(
            """
            import json
            import yt_dlp
            import ytdlp_bridge

            class OkYDL:
                def __init__(self, opts):
                    pass
                def __enter__(self):
                    return self
                def __exit__(self, *a):
                    return False
                def download(self, urls):
                    return 0

            yt_dlp.YoutubeDL = OkYDL
            ytdlp_bridge.yt_dlp = yt_dlp

            err_res = json.loads(ytdlp_bridge.download("t_mkdir_err", "https://example.com/v", json.dumps({"output_dir": r'''${blockingFile.absolutePath}'''})))
            leaked_after_err = "t_mkdir_err" in ytdlp_bridge._cancel_events
            retry_res = json.loads(ytdlp_bridge.download("t_mkdir_err", "https://example.com/v", json.dumps({"output_dir": r'''${validDir.absolutePath}'''})))
            print(json.dumps({"err_res": err_res, "leaked": leaked_after_err, "retry_res": retry_res}))
            """.trimIndent(),
        )
        val obj = json.parseToJsonElement(res.stdout.trim().lines().last()).jsonObject
        assertEquals("error", obj["err_res"]!!.jsonObject["status"]!!.jsonPrimitive.content)
        assertFalse(obj["leaked"]!!.jsonPrimitive.boolean)
        assertEquals("complete", obj["retry_res"]!!.jsonObject["status"]!!.jsonPrimitive.content)
    }

    @Test
    fun f5_tier2_download_invalidOptsJson_returnsErrorWithoutLeakingCancelEvent() {
        val res = runBridgePython(
            """
            import json
            import ytdlp_bridge

            res = json.loads(ytdlp_bridge.download("t_bad_json", "https://example.com/v", "{not valid json"))
            print(json.dumps({"status": res["status"], "leaked": "t_bad_json" in ytdlp_bridge._cancel_events}))
            """.trimIndent(),
        )
        val obj = json.parseToJsonElement(res.stdout.trim().lines().last()).jsonObject
        assertEquals("error", obj["status"]!!.jsonPrimitive.content)
        assertFalse(obj["leaked"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun f5_tier2_download_ffmpegPathProvided_doesNotMutateClassContextVarMissing() {
        requireBundledRealYtDlp()
        val outDir = File(workDir, "out_ffmpeg_loc").apply { mkdirs() }
        val fakeFfmpeg = File(workDir, "ffmpeg").apply { writeText("bin") }
        runBridgePython(
            """
            import contextvars, json
            import yt_dlp
            import ytdlp_bridge
            from yt_dlp.postprocessor.ffmpeg import FFmpegPostProcessor

            class CheckContextVarYDL:
                def __init__(self, opts):
                    pass
                def __enter__(self):
                    return self
                def __exit__(self, *a):
                    return False
                def download(self, urls):
                    return 0

            yt_dlp.YoutubeDL = CheckContextVarYDL
            ytdlp_bridge.yt_dlp = yt_dlp
            ytdlp_bridge.download("t_ffloc", "https://example.com/v", json.dumps({"output_dir": r'''${outDir.absolutePath}'''}), r'''${fakeFfmpeg.absolutePath}''')
            assert isinstance(FFmpegPostProcessor._ffmpeg_location, contextvars.ContextVar)
            assert hasattr(FFmpegPostProcessor._ffmpeg_location, "get")
            assert FFmpegPostProcessor._ffmpeg_location.get() is None
            print("OK")
            """.trimIndent(),
        )
    }

    @Test
    fun f5_tier2_cleanupTask_unknownAndDoubleCall_idempotentAndThreadSafe() {
        val res = runBridgePython(
            """
            import json, threading
            import ytdlp_bridge

            ytdlp_bridge.cleanup_task("never_existed")
            with ytdlp_bridge._progress_lock:
                ytdlp_bridge._progress_data["t_keep"] = {"status": "downloading"}
                ytdlp_bridge._progress_data["t_drop"] = {"status": "finished"}
            errors = []
            def worker():
                try:
                    ytdlp_bridge.cleanup_task("t_drop")
                    ytdlp_bridge.cleanup_task("t_drop")
                except Exception as e:
                    errors.append(str(e))
            threads = [threading.Thread(target=worker) for _ in range(8)]
            for th in threads:
                th.start()
            for th in threads:
                th.join(timeout=5.0)
            drop_prog = json.loads(ytdlp_bridge.get_progress("t_drop"))
            keep_prog = json.loads(ytdlp_bridge.get_progress("t_keep"))
            print(json.dumps({"errors": errors, "drop": drop_prog["status"], "keep": keep_prog["status"]}))
            """.trimIndent(),
        )
        val obj = json.parseToJsonElement(res.stdout.trim().lines().last()).jsonObject
        assertEquals(0, obj["errors"]!!.jsonArray.size)
        assertEquals("unknown", obj["drop"]!!.jsonPrimitive.content)
        assertEquals("downloading", obj["keep"]!!.jsonPrimitive.content)
    }

    @Test
    fun f5_tier2_reloadYtdlp_afterErrorAndCorruptUpdateZip_handledCleanly() {
        val outDir = File(workDir, "out_reload_err").apply { mkdirs() }
        val updatesDir = File(filesDir, "updates").apply { mkdirs() }
        val corruptZip = File(updatesDir, "yt-dlp.zip")
        val res = runBridgePython(
            """
            import json, os
            import yt_dlp
            import ytdlp_bridge

            class ErrYDL:
                def __init__(self, opts):
                    pass
                def __enter__(self):
                    return self
                def __exit__(self, *a):
                    return False
                def download(self, urls):
                    raise yt_dlp.utils.DownloadError("boom")

            yt_dlp.YoutubeDL = ErrYDL
            ytdlp_bridge.yt_dlp = yt_dlp
            dl_res = json.loads(ytdlp_bridge.download("t_dlerr", "https://example.com/v", json.dumps({"output_dir": r'''${outDir.absolutePath}'''})))
            assert dl_res["status"] == "error"

            # Now active download count is 0, so reload_ytdlp should succeed
            ok_reload = json.loads(ytdlp_bridge.reload_ytdlp())
            assert ok_reload["status"] == "ok", ok_reload

            # Corrupt update zip in updates/yt-dlp.zip (without yt_dlp module) should still be safe
            with open(r'''${corruptZip.absolutePath}''', "wb") as f:
                f.write(b"NOT_A_ZIP")
            after_corrupt = json.loads(ytdlp_bridge.reload_ytdlp())
            os.remove(r'''${corruptZip.absolutePath}''')
            print(json.dumps({"ok_status": ok_reload["status"], "after_corrupt_status": after_corrupt["status"]}))
            """.trimIndent(),
        )
        val obj = json.parseToJsonElement(res.stdout.trim().lines().last()).jsonObject
        assertEquals("ok", obj["ok_status"]!!.jsonPrimitive.content)
        assertTrue(obj["after_corrupt_status"]!!.jsonPrimitive.content in listOf("ok", "error"))
    }

    // ═════════════════════════════════════════════════════════════════════════
    // FEATURE F6 — Cancel Scoping, Subtitles, Formats & Audio Codec
    // ═════════════════════════════════════════════════════════════════════════

    // --- F6 Tier 1 (Happy Path >= 5) ---

    @Test
    fun f6_tier1_cancelDownload_whileTaskOwnsFFmpeg_callsCancelFFmpegAndReportsOwner() {
        val outDir = File(workDir, "out_ffcancel").apply { mkdirs() }
        val inFile = File(workDir, "in.mp4").apply { writeText("in") }
        val outFile = File(outDir, "out.mp4")
        val res = runBridgePython(
            """
            import json, threading
            import yt_dlp
            import ytdlp_bridge
            from yt_dlp.postprocessor.ffmpeg import FFmpegPostProcessor
            from com.ytdlp.ffmpeg import FFmpegBridge

            FFmpegBridge._block_until_released = True
            FFmpegBridge._retcode = 1

            class FFmpegYDL:
                def __init__(self, opts):
                    pass
                def __enter__(self):
                    return self
                def __exit__(self, *a):
                    return False
                def download(self, urls):
                    pp = FFmpegPostProcessor(None)
                    pp.real_run_ffmpeg([(r'''${inFile.absolutePath}''', [])], [(r'''${outFile.absolutePath}''', [])])
                    return 0

            yt_dlp.YoutubeDL = FFmpegYDL
            ytdlp_bridge.yt_dlp = yt_dlp

            dl_out = {}
            def run_dl():
                dl_out["res"] = json.loads(ytdlp_bridge.download("t_ff", "https://example.com/v", json.dumps({"output_dir": r'''${outDir.absolutePath}'''})))

            t = threading.Thread(target=run_dl)
            t.start()
            assert FFmpegBridge._entered_event.wait(timeout=5.0)
            cancel_res = json.loads(ytdlp_bridge.cancel_download("t_ff"))
            FFmpegBridge._release_event.set()
            t.join(timeout=5.0)
            print(json.dumps({
                "cancel_res": cancel_res,
                "dl_res": dl_out["res"],
                "cancel_ffmpeg_calls": FFmpegBridge._cancel_count,
            }))
            """.trimIndent(),
        )
        val obj = json.parseToJsonElement(res.stdout.trim().lines().last()).jsonObject
        val cancelRes = obj["cancel_res"]!!.jsonObject
        assertEquals("cancelled", cancelRes["status"]!!.jsonPrimitive.content)
        assertTrue(cancelRes["ffmpeg_owner"]!!.jsonPrimitive.boolean)
        assertEquals(1, obj["cancel_ffmpeg_calls"]!!.jsonPrimitive.int)
        assertEquals("cancelled", obj["dl_res"]!!.jsonObject["status"]!!.jsonPrimitive.content)
    }

    @Test
    fun f6_tier1_cancelDownload_whileTaskInDownloadPhase_doesNotCallCancelFFmpeg() {
        val outDir = File(workDir, "out_dlcancel").apply { mkdirs() }
        val res = runBridgePython(
            """
            import json, threading
            import yt_dlp
            import ytdlp_bridge
            from com.ytdlp.ffmpeg import FFmpegBridge

            entered = threading.Event()
            release = threading.Event()

            class SlowYDL:
                def __init__(self, opts):
                    pass
                def __enter__(self):
                    return self
                def __exit__(self, *a):
                    return False
                def download(self, urls):
                    entered.set()
                    release.wait(timeout=5.0)
                    return 0

            yt_dlp.YoutubeDL = SlowYDL
            ytdlp_bridge.yt_dlp = yt_dlp
            dl_out = {}
            t = threading.Thread(target=lambda: dl_out.update({"res": json.loads(
                ytdlp_bridge.download("t_dl", "https://example.com/v", json.dumps({"output_dir": r'''${outDir.absolutePath}'''}))
            )}))
            t.start()
            assert entered.wait(timeout=5.0)
            cancel_res = json.loads(ytdlp_bridge.cancel_download("t_dl"))
            release.set()
            t.join(timeout=5.0)
            print(json.dumps({
                "cancel_res": cancel_res,
                "dl_res": dl_out["res"],
                "cancel_ffmpeg_calls": FFmpegBridge._cancel_count,
            }))
            """.trimIndent(),
        )
        val obj = json.parseToJsonElement(res.stdout.trim().lines().last()).jsonObject
        assertEquals("cancelled", obj["cancel_res"]!!.jsonObject["status"]!!.jsonPrimitive.content)
        assertFalse(obj["cancel_res"]!!.jsonObject["ffmpeg_owner"]!!.jsonPrimitive.boolean)
        assertEquals(0, obj["cancel_ffmpeg_calls"]!!.jsonPrimitive.int)
        assertEquals("cancelled", obj["dl_res"]!!.jsonObject["status"]!!.jsonPrimitive.content)
    }

    @Test
    fun f6_tier1_cancelDownload_unknownTask_returnsNotFound() {
        val res = runBridgePython(
            """
            import json
            import ytdlp_bridge
            from com.ytdlp.ffmpeg import FFmpegBridge

            cancel_res = json.loads(ytdlp_bridge.cancel_download("nonexistent_task"))
            print(json.dumps({"cancel_res": cancel_res, "cancel_ffmpeg_calls": FFmpegBridge._cancel_count}))
            """.trimIndent(),
        )
        val obj = json.parseToJsonElement(res.stdout.trim().lines().last()).jsonObject
        assertEquals("not_found", obj["cancel_res"]!!.jsonObject["status"]!!.jsonPrimitive.content)
        assertFalse(obj["cancel_res"]!!.jsonObject["ffmpeg_owner"]!!.jsonPrimitive.boolean)
        assertEquals(0, obj["cancel_ffmpeg_calls"]!!.jsonPrimitive.int)
    }

    @Test
    fun f6_tier1_subtitles_embedVideo_enablesWriteAndEmbedPostprocessor() {
        val outDir = File(workDir, "out_sub_embed").apply { mkdirs() }
        val res = runBridgePython(
            """
            import json
            import yt_dlp
            import ytdlp_bridge

            captured = {}
            class CaptureYDL:
                def __init__(self, opts):
                    captured.update(opts)
                def __enter__(self):
                    return self
                def __exit__(self, *a):
                    return False
                def download(self, urls):
                    return 0

            yt_dlp.YoutubeDL = CaptureYDL
            ytdlp_bridge.yt_dlp = yt_dlp
            ytdlp_bridge.download("t_sub1", "https://example.com/v", json.dumps({
                "output_dir": r'''${outDir.absolutePath}''',
                "write_subtitles": True,
                "embed_subtitles": True,
                "audio_only": False,
                "download_separate_file": False,
            }))
            print(json.dumps({
                "writesubtitles": captured.get("writesubtitles", False),
                "subtitlesformat": captured.get("subtitlesformat", ""),
                "subtitleslangs": captured.get("subtitleslangs", []),
                "pps": captured.get("postprocessors", []),
            }))
            """.trimIndent(),
        )
        val obj = json.parseToJsonElement(res.stdout.trim().lines().last()).jsonObject
        assertTrue(obj["writesubtitles"]!!.jsonPrimitive.boolean)
        assertEquals("srt/vtt/ass/best", obj["subtitlesformat"]!!.jsonPrimitive.content)
        assertEquals(listOf("en"), obj["subtitleslangs"]!!.jsonArray.map { it.jsonPrimitive.content })
        val embedPp = obj["pps"]!!.jsonArray.firstOrNull {
            it.jsonObject["key"]?.jsonPrimitive?.content == "FFmpegEmbedSubtitle"
        }?.jsonObject
        assertTrue("Expected FFmpegEmbedSubtitle postprocessor", embedPp != null)
        assertFalse(embedPp!!["already_have_subtitle"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun f6_tier1_subtitles_autoSeparate_setsWriteAutomaticSubAndDefaults() {
        val outDir = File(workDir, "out_sub_auto").apply { mkdirs() }
        val res = runBridgePython(
            """
            import json
            import yt_dlp
            import ytdlp_bridge

            captured = {}
            class CaptureYDL:
                def __init__(self, opts):
                    captured.update(opts)
                def __enter__(self):
                    return self
                def __exit__(self, *a):
                    return False
                def download(self, urls):
                    return 0

            yt_dlp.YoutubeDL = CaptureYDL
            ytdlp_bridge.yt_dlp = yt_dlp
            ytdlp_bridge.download("t_sub2", "https://example.com/v", json.dumps({
                "output_dir": r'''${outDir.absolutePath}''',
                "write_subtitles": True,
                "auto_subtitles": True,
                "embed_subtitles": False,
                "download_separate_file": True,
                "subtitle_langs": ["en", "ja"],
                "subtitle_format": "vtt",
            }))
            print(json.dumps({
                "writesubtitles": captured.get("writesubtitles", False),
                "writeautomaticsub": captured.get("writeautomaticsub", False),
                "subtitlesformat": captured.get("subtitlesformat", ""),
                "subtitleslangs": captured.get("subtitleslangs", []),
            }))
            """.trimIndent(),
        )
        val obj = json.parseToJsonElement(res.stdout.trim().lines().last()).jsonObject
        assertTrue(obj["writesubtitles"]!!.jsonPrimitive.boolean)
        assertTrue(obj["writeautomaticsub"]!!.jsonPrimitive.boolean)
        assertEquals("vtt", obj["subtitlesformat"]!!.jsonPrimitive.content)
        assertEquals(listOf("en", "ja"), obj["subtitleslangs"]!!.jsonArray.map { it.jsonPrimitive.content })
    }

    @Test
    fun f6_tier1_extractFormatList_keepsAudioOnlyAndSortsVideoHeights() {
        val res = runBridgePython(
            """
            import json
            import ytdlp_bridge

            info = {
                "formats": [
                    {"format_id": "251", "ext": "webm", "height": None, "vcodec": "none", "acodec": "opus", "abr": 160, "filesize": 4000},
                    {"format_id": "140", "ext": "m4a", "height": None, "vcodec": "none", "acodec": "mp4a.40.2", "abr": 128, "filesize": 3200},
                    {"format_id": "137", "ext": "mp4", "height": 1080, "vcodec": "avc1", "acodec": "none", "filesize": 50000},
                    {"format_id": "18", "ext": "mp4", "height": 360, "vcodec": "avc1", "acodec": "mp4a", "filesize": 10000},
                    {"format_id": "22", "ext": "mp4", "height": 720, "vcodec": "avc1", "acodec": "mp4a", "filesize": 25000},
                ]
            }
            formats = ytdlp_bridge._extract_format_list(info)
            print(json.dumps(formats))
            """.trimIndent(),
        )
        val arr = json.parseToJsonElement(res.stdout.trim().lines().last()).jsonArray
        val videoHeights = arr.mapNotNull { it.jsonObject["height"]?.jsonPrimitive?.content?.toIntOrNull() }
            .filter { it > 0 }
        assertEquals(listOf(360, 720, 1080), videoHeights)
        val audioEntries = arr.filter {
            val h = it.jsonObject["height"]?.jsonPrimitive?.content?.toIntOrNull() ?: 0
            h == 0
        }
        assertTrue("Expected audio-only format entries to be preserved", audioEntries.isNotEmpty())
    }

    @Test
    fun f6_tier1_jniGetAudioCodec_knownExtensionsAndAmbiguousContainers() {
        val snifferDir = File(workDir, "codec_sniffer_t1").apply { mkdirs() }
        val res = runBridgePython(
            """
            import json
            import os
            import ytdlp_bridge
            from yt_dlp.postprocessor.ffmpeg import FFmpegPostProcessor

            sniffer_dir = r'''${snifferDir.absolutePath}'''
            m4a_aac = os.path.join(sniffer_dir, "real_aac.m4a")
            with open(m4a_aac, "wb") as f:
                f.write(b"\x00\x00\x00\x18ftypM4A \x00\x00\x00\x00M4A isom" + b"\x00" * 16 + b"stsd" + b"\x00" * 12 + b"mp4a")
            m4a_alac = os.path.join(sniffer_dir, "real_alac.m4a")
            with open(m4a_alac, "wb") as f:
                f.write(b"\x00\x00\x00\x18ftypM4A \x00\x00\x00\x00M4A isom" + b"\x00" * 16 + b"stsd" + b"\x00" * 12 + b"alac")
            ogg_vorbis = os.path.join(sniffer_dir, "real_vorbis.ogg")
            with open(ogg_vorbis, "wb") as f:
                f.write(b"OggS" + b"\x00" * 24 + b"\x01vorbis")
            ogg_opus = os.path.join(sniffer_dir, "real_opus.ogg")
            with open(ogg_opus, "wb") as f:
                f.write(b"OggS" + b"\x00" * 24 + b"OpusHead")

            pp = FFmpegPostProcessor(None)
            results = {
                "real_m4a_aac": pp.get_audio_codec(m4a_aac),
                "real_m4a_alac": pp.get_audio_codec(m4a_alac),
                "real_ogg_vorbis": pp.get_audio_codec(ogg_vorbis),
                "real_ogg_opus": pp.get_audio_codec(ogg_opus),
                "aac": pp.get_audio_codec("file:/tmp/a.aac"),
                "mp3": pp.get_audio_codec("/tmp/a.mp3"),
                "opus": pp.get_audio_codec("/tmp/a.opus"),
                "flac": pp.get_audio_codec("/tmp/a.flac"),
                "wav": pp.get_audio_codec("/tmp/a.wav"),
                "missing_m4a": pp.get_audio_codec("/tmp/a.m4a"),
                "missing_ogg": pp.get_audio_codec("/tmp/a.ogg"),
                "mkv": pp.get_audio_codec("/tmp/a.mkv"),
                "mp4": pp.get_audio_codec("/tmp/a.mp4"),
                "unknown": pp.get_audio_codec("/tmp/a.unknown"),
            }
            print(json.dumps(results))
            """.trimIndent(),
        )
        val obj = json.parseToJsonElement(res.stdout.trim().lines().last()).jsonObject
        assertEquals("aac", obj["real_m4a_aac"]!!.jsonPrimitive.content)
        assertEquals("alac", obj["real_m4a_alac"]!!.jsonPrimitive.content)
        assertEquals("vorbis", obj["real_ogg_vorbis"]!!.jsonPrimitive.content)
        assertEquals("opus", obj["real_ogg_opus"]!!.jsonPrimitive.content)
        assertEquals("aac", obj["aac"]!!.jsonPrimitive.content)
        assertEquals("mp3", obj["mp3"]!!.jsonPrimitive.content)
        assertEquals("opus", obj["opus"]!!.jsonPrimitive.content)
        assertEquals("flac", obj["flac"]!!.jsonPrimitive.content)
        assertEquals("pcm_s16le", obj["wav"]!!.jsonPrimitive.content)
        // Ambiguous/unknown containers without readable headers must return 'unknown' (not falsely 'aac'/'vorbis')
        assertEquals("unknown", obj["missing_m4a"]!!.jsonPrimitive.content)
        assertEquals("unknown", obj["missing_ogg"]!!.jsonPrimitive.content)
        assertEquals("unknown", obj["mkv"]!!.jsonPrimitive.content)
        assertEquals("unknown", obj["mp4"]!!.jsonPrimitive.content)
        assertEquals("unknown", obj["unknown"]!!.jsonPrimitive.content)
    }

    // --- F6 Tier 2 (Boundary, Error & Edge Cases >= 5) ---

    @Test
    fun f6_tier2_cancelDownload_taskBWhileTaskAOwnsFFmpeg_isolatesFFmpegCancel() {
        val outDir = File(workDir, "out_iso").apply { mkdirs() }
        val inFile = File(workDir, "in_a.mp4").apply { writeText("in") }
        val outFile = File(outDir, "out_a.mp4")
        val res = runBridgePython(
            """
            import json, threading
            import yt_dlp
            import ytdlp_bridge
            from yt_dlp.postprocessor.ffmpeg import FFmpegPostProcessor
            from com.ytdlp.ffmpeg import FFmpegBridge

            FFmpegBridge._block_until_released = True
            FFmpegBridge._retcode = 0
            b_entered = threading.Event()
            b_release = threading.Event()

            class DualYDL:
                def __init__(self, opts):
                    self.opts = opts
                def __enter__(self):
                    return self
                def __exit__(self, *a):
                    return False
                def download(self, urls):
                    if urls[0].endswith("/A"):
                        pp = FFmpegPostProcessor(None)
                        pp.real_run_ffmpeg([(r'''${inFile.absolutePath}''', [])], [(r'''${outFile.absolutePath}''', [])])
                        return 0
                    b_entered.set()
                    b_release.wait(timeout=5.0)
                    return 0

            yt_dlp.YoutubeDL = DualYDL
            ytdlp_bridge.yt_dlp = yt_dlp

            res_a, res_b = {}, {}
            ta = threading.Thread(target=lambda: res_a.update(json.loads(
                ytdlp_bridge.download("taskA", "https://example.com/A", json.dumps({"output_dir": r'''${outDir.absolutePath}'''}))
            )))
            tb = threading.Thread(target=lambda: res_b.update(json.loads(
                ytdlp_bridge.download("taskB", "https://example.com/B", json.dumps({"output_dir": r'''${outDir.absolutePath}'''}))
            )))
            ta.start()
            tb.start()
            assert FFmpegBridge._entered_event.wait(timeout=5.0)
            assert b_entered.wait(timeout=5.0)

            cancel_b = json.loads(ytdlp_bridge.cancel_download("taskB"))
            cancel_calls_after_b = FFmpegBridge._cancel_count
            FFmpegBridge._release_event.set()
            b_release.set()
            ta.join(timeout=5.0)
            tb.join(timeout=5.0)
            print(json.dumps({
                "cancel_b": cancel_b,
                "cancel_calls_after_b": cancel_calls_after_b,
                "res_a": res_a,
                "res_b": res_b,
            }))
            """.trimIndent(),
        )
        val obj = json.parseToJsonElement(res.stdout.trim().lines().last()).jsonObject
        assertEquals("cancelled", obj["cancel_b"]!!.jsonObject["status"]!!.jsonPrimitive.content)
        assertFalse(obj["cancel_b"]!!.jsonObject["ffmpeg_owner"]!!.jsonPrimitive.boolean)
        assertEquals(0, obj["cancel_calls_after_b"]!!.jsonPrimitive.int)
        assertEquals("complete", obj["res_a"]!!.jsonObject["status"]!!.jsonPrimitive.content)
        assertEquals("cancelled", obj["res_b"]!!.jsonObject["status"]!!.jsonPrimitive.content)
    }

    @Test
    fun f6_tier2_cancelDownload_arrivesBeforeFFmpegEntry_abortsBeforeRunFFmpegJson() {
        val outDir = File(workDir, "out_preff").apply { mkdirs() }
        val inFile = File(workDir, "in_pre.mp4").apply { writeText("in") }
        val outFile = File(outDir, "out_pre.mp4")
        val res = runBridgePython(
            """
            import json
            import yt_dlp
            import ytdlp_bridge
            from yt_dlp.postprocessor.ffmpeg import FFmpegPostProcessor
            from com.ytdlp.ffmpeg import FFmpegBridge

            class PreCancelYDL:
                def __init__(self, opts):
                    pass
                def __enter__(self):
                    return self
                def __exit__(self, *a):
                    return False
                def download(self, urls):
                    ytdlp_bridge.cancel_download("t_pre")
                    pp = FFmpegPostProcessor(None)
                    pp.real_run_ffmpeg([(r'''${inFile.absolutePath}''', [])], [(r'''${outFile.absolutePath}''', [])])
                    return 0

            yt_dlp.YoutubeDL = PreCancelYDL
            ytdlp_bridge.yt_dlp = yt_dlp
            dl_res = json.loads(ytdlp_bridge.download("t_pre", "https://example.com/v", json.dumps({"output_dir": r'''${outDir.absolutePath}'''})))
            print(json.dumps({"dl_res": dl_res, "ffmpeg_calls": len(FFmpegBridge._calls)}))
            """.trimIndent(),
        )
        val obj = json.parseToJsonElement(res.stdout.trim().lines().last()).jsonObject
        assertEquals("cancelled", obj["dl_res"]!!.jsonObject["status"]!!.jsonPrimitive.content)
        assertEquals(0, obj["ffmpeg_calls"]!!.jsonPrimitive.int)
    }

    @Test
    fun f6_tier2_subtitles_ungatedAndAudioOnlyEdgeCases() {
        val outDir = File(workDir, "out_sub_edge").apply { mkdirs() }
        val res = runBridgePython(
            """
            import json
            import yt_dlp
            import ytdlp_bridge

            captured_list = []
            class CaptureYDL:
                def __init__(self, opts):
                    captured_list.append(dict(opts))
                def __enter__(self):
                    return self
                def __exit__(self, *a):
                    return False
                def download(self, urls):
                    return 0

            yt_dlp.YoutubeDL = CaptureYDL
            ytdlp_bridge.yt_dlp = yt_dlp

            # Case 1: write_subtitles=True, embed=False, separate=False -> writesubtitles NOT enabled
            ytdlp_bridge.download("t_s1", "https://example.com/1", json.dumps({
                "output_dir": r'''${outDir.absolutePath}''',
                "write_subtitles": True,
                "embed_subtitles": False,
                "download_separate_file": False,
                "audio_only": False,
            }))
            # Case 2: write_subtitles=True, embed=True, audio_only=True, separate=False -> writesubtitles NOT enabled
            ytdlp_bridge.download("t_s2", "https://example.com/2", json.dumps({
                "output_dir": r'''${outDir.absolutePath}''',
                "write_subtitles": True,
                "embed_subtitles": True,
                "download_separate_file": False,
                "audio_only": True,
            }))
            # Case 3: blank subtitle_langs and empty subtitle_format -> fallbacks
            ytdlp_bridge.download("t_s3", "https://example.com/3", json.dumps({
                "output_dir": r'''${outDir.absolutePath}''',
                "write_subtitles": True,
                "embed_subtitles": True,
                "download_separate_file": False,
                "audio_only": False,
                "subtitle_langs": ["", "  "],
                "subtitle_format": "",
            }))

            print(json.dumps([
                {"writesubtitles": captured_list[0].get("writesubtitles", False)},
                {"writesubtitles": captured_list[1].get("writesubtitles", False)},
                {
                    "writesubtitles": captured_list[2].get("writesubtitles", False),
                    "langs": captured_list[2].get("subtitleslangs", []),
                    "fmt": captured_list[2].get("subtitlesformat", ""),
                },
            ]))
            """.trimIndent(),
        )
        val arr = json.parseToJsonElement(res.stdout.trim().lines().last()).jsonArray
        assertFalse(arr[0].jsonObject["writesubtitles"]!!.jsonPrimitive.boolean)
        assertFalse(arr[1].jsonObject["writesubtitles"]!!.jsonPrimitive.boolean)
        assertTrue(arr[2].jsonObject["writesubtitles"]!!.jsonPrimitive.boolean)
        assertEquals(listOf("en"), arr[2].jsonObject["langs"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals("srt/vtt/ass/best", arr[2].jsonObject["fmt"]!!.jsonPrimitive.content)
    }

    @Test
    fun f6_tier2_audioOnly_customFormatAndQuality_configuresExtractAudioPP() {
        val outDir = File(workDir, "out_audio_opts").apply { mkdirs() }
        val res = runBridgePython(
            """
            import json
            import yt_dlp
            import ytdlp_bridge

            captured = {}
            class CaptureYDL:
                def __init__(self, opts):
                    captured.update(opts)
                def __enter__(self):
                    return self
                def __exit__(self, *a):
                    return False
                def download(self, urls):
                    return 0

            yt_dlp.YoutubeDL = CaptureYDL
            ytdlp_bridge.yt_dlp = yt_dlp
            ytdlp_bridge.download("t_aud", "https://example.com/a", json.dumps({
                "output_dir": r'''${outDir.absolutePath}''',
                "audio_only": True,
                "audio_format": "mp3",
                "audio_quality": "320",
            }))
            print(json.dumps({
                "format": captured.get("format", ""),
                "merge_output_format": captured.get("merge_output_format"),
                "pps": captured.get("postprocessors", []),
            }))
            """.trimIndent(),
        )
        val obj = json.parseToJsonElement(res.stdout.trim().lines().last()).jsonObject
        assertTrue(obj["format"]!!.jsonPrimitive.content.contains("bestaudio"))
        val extractPp = obj["pps"]!!.jsonArray.first {
            it.jsonObject["key"]?.jsonPrimitive?.content == "FFmpegExtractAudio"
        }.jsonObject
        assertEquals("mp3", extractPp["preferredcodec"]!!.jsonPrimitive.content)
        assertEquals("320", extractPp["preferredquality"]!!.jsonPrimitive.content)
    }

    @Test
    fun f6_tier2_extractFormatList_edgeCases_storyboardZeroHeightMissingFields() {
        val res = runBridgePython(
            """
            import json
            import ytdlp_bridge

            assert ytdlp_bridge._extract_format_list({}) == []
            assert ytdlp_bridge._extract_format_list({"formats": None}) == []

            info = {
                "formats": [
                    {"format_id": "sb0", "ext": "mhtml", "height": None, "vcodec": "none", "acodec": "none"},
                    {"format_id": "h0", "ext": None, "height": 0, "vcodec": "avc1", "acodec": "none", "filesize": None, "filesize_approx": None},
                    {"format_id": "251", "ext": "webm", "height": None, "vcodec": "none", "acodec": "opus", "abr": 160, "filesize": None, "filesize_approx": None},
                    {"format_id": "22", "ext": "mp4", "height": 720, "vcodec": "avc1", "acodec": "mp4a", "filesize": None, "filesize_approx": 12345},
                ]
            }
            extracted = ytdlp_bridge._extract_format_list(info)
            print(json.dumps(extracted))
            """.trimIndent(),
        )
        val arr = json.parseToJsonElement(res.stdout.trim().lines().last()).jsonArray
        val ids = arr.map { it.jsonObject["format_id"]!!.jsonPrimitive.content }
        assertFalse("Storyboard format (vcodec=none, acodec=none) must not be treated as audio", ids.contains("sb0"))
        assertTrue("Expected 720p format", ids.contains("22"))
        assertTrue("Expected opus audio-only format", ids.contains("251"))
    }

    @Test
    fun f6_tier2_jniGetAudioCodec_caseInsensitiveAndFilePrefixWithColons() {
        val snifferDir = File(workDir, "codec_sniffer_t2").apply { mkdirs() }
        val res = runBridgePython(
            """
            import json
            import os
            import ytdlp_bridge
            from yt_dlp.postprocessor.ffmpeg import FFmpegPostProcessor

            upper_real_m4a = os.path.join(r'''${snifferDir.absolutePath}''', "TRACK.M4A")
            with open(upper_real_m4a, "wb") as f:
                f.write(b"\x00\x00\x00\x18ftypM4A \x00\x00\x00\x00M4A isom" + b"\x00" * 16 + b"stsd" + b"\x00" * 12 + b"mp4a")

            pp = FFmpegPostProcessor(None)
            print(json.dumps({
                "upper_real_m4a": pp.get_audio_codec(f"file:{upper_real_m4a}"),
                "upper_missing_m4a": pp.get_audio_codec("/tmp/TRACK.M4A"),
                "upper_mp3": pp.get_audio_codec("/tmp/TRACK.MP3"),
                "colon_opus": pp.get_audio_codec("file:/storage/a:b.opus"),
                "upper_mkv": pp.get_audio_codec("/tmp/VIDEO.MKV"),
                "no_ext": pp.get_audio_codec("/tmp/stream"),
            }))
            """.trimIndent(),
        )
        val obj = json.parseToJsonElement(res.stdout.trim().lines().last()).jsonObject
        assertEquals("aac", obj["upper_real_m4a"]!!.jsonPrimitive.content)
        assertEquals("unknown", obj["upper_missing_m4a"]!!.jsonPrimitive.content)
        assertEquals("mp3", obj["upper_mp3"]!!.jsonPrimitive.content)
        assertEquals("opus", obj["colon_opus"]!!.jsonPrimitive.content)
        assertEquals("unknown", obj["upper_mkv"]!!.jsonPrimitive.content)
        assertEquals("unknown", obj["no_ext"]!!.jsonPrimitive.content)
    }

    // ═════════════════════════════════════════════════════════════════════════
    // TIER 3 — Pairwise Combinatorial Matrices (F5 & F6)
    // ═════════════════════════════════════════════════════════════════════════

    @Test
    fun tier3_pairwise_subtitleAndAudioOptionsMatrix() {
        val outDir = File(workDir, "out_matrix_sub").apply { mkdirs() }
        val res = runBridgePython(
            """
            import json
            import yt_dlp
            import ytdlp_bridge

            captured = []
            class CaptureYDL:
                def __init__(self, opts):
                    captured.append(dict(opts))
                def __enter__(self):
                    return self
                def __exit__(self, *a):
                    return False
                def download(self, urls):
                    return 0

            yt_dlp.YoutubeDL = CaptureYDL
            ytdlp_bridge.yt_dlp = yt_dlp

            # Pairwise covering array over (audio_only, write_subtitles, auto_subtitles, embed_subtitles, download_separate_file)
            cases = [
                (False, True,  False, True,  False),
                (False, True,  True,  False, True),
                (False, False, True,  True,  False),
                (False, True,  False, False, False),
                (True,  True,  False, True,  False),
                (True,  True,  True,  False, True),
                (True,  False, True,  True,  True),
                (True,  False, False, False, False),
            ]
            results = []
            for idx, (ao, ws, aus, emb, sep) in enumerate(cases):
                captured.clear()
                ytdlp_bridge.download(f"m_{idx}", "https://example.com/v", json.dumps({
                    "output_dir": r'''${outDir.absolutePath}''',
                    "audio_only": ao,
                    "write_subtitles": ws,
                    "auto_subtitles": aus,
                    "embed_subtitles": emb,
                    "download_separate_file": sep,
                }))
                opts = captured[-1]
                pp_keys = [p["key"] for p in opts.get("postprocessors", [])]
                results.append({
                    "case": idx,
                    "gate": (emb and not ao) or sep,
                    "writesubtitles": bool(opts.get("writesubtitles", False)),
                    "writeautomaticsub": bool(opts.get("writeautomaticsub", False)),
                    "has_embed": "FFmpegEmbedSubtitle" in pp_keys,
                    "has_extract_audio": "FFmpegExtractAudio" in pp_keys,
                    "expected_write_sub": ws and ((emb and not ao) or sep),
                    "expected_auto_sub": ws and aus and ((emb and not ao) or sep),
                    "expected_embed": ws and emb and not ao,
                    "expected_audio": ao,
                })
            print(json.dumps(results))
            """.trimIndent(),
        )
        val arr = json.parseToJsonElement(res.stdout.trim().lines().last()).jsonArray
        assertEquals(8, arr.size)
        for (item in arr) {
            val o = item.jsonObject
            val idx = o["case"]!!.jsonPrimitive.int
            assertEquals("writesubtitles mismatch at case $idx", o["expected_write_sub"]!!.jsonPrimitive.boolean, o["writesubtitles"]!!.jsonPrimitive.boolean)
            assertEquals("writeautomaticsub mismatch at case $idx", o["expected_auto_sub"]!!.jsonPrimitive.boolean, o["writeautomaticsub"]!!.jsonPrimitive.boolean)
            assertEquals("FFmpegEmbedSubtitle mismatch at case $idx", o["expected_embed"]!!.jsonPrimitive.boolean, o["has_embed"]!!.jsonPrimitive.boolean)
            assertEquals("FFmpegExtractAudio mismatch at case $idx", o["expected_audio"]!!.jsonPrimitive.boolean, o["has_extract_audio"]!!.jsonPrimitive.boolean)
        }
    }

    @Test
    fun tier3_pairwise_retcodeCancelChaptersMetadataMatrix() {
        requireBundledRealYtDlp()
        val outDir = File(workDir, "out_matrix_ret").apply { mkdirs() }
        val mediaFile = File(outDir, "m.mp4").apply { writeText("media") }
        val res = runBridgePython(
            """
            import json
            import yt_dlp
            import ytdlp_bridge
            from yt_dlp.postprocessor.ffmpeg import FFmpegMetadataPP

            cases = [
                (0, False, 120,  True),
                (0, True,  None, False),
                (1, False, None, True),
                (1, True,  120,  False),
            ]
            out = []
            for idx, (retcode, do_cancel, ch_end, add_meta) in enumerate(cases):
                tid = f"rc_{idx}"
                class MatrixYDL:
                    def __init__(self, opts):
                        pass
                    def __enter__(self):
                        return self
                    def __exit__(self, *a):
                        return False
                    def download(self, urls):
                        if add_meta:
                            pp = FFmpegMetadataPP(None, add_metadata=True, add_chapters=True, add_infojson=False)
                            pp.run({
                                "filepath": r'''${mediaFile.absolutePath}''',
                                "ext": "mp4",
                                "duration": 150,
                                "chapters": [{"start_time": 0, "end_time": ch_end, "title": "C1"}],
                            })
                        if do_cancel:
                            ytdlp_bridge.cancel_download(tid)
                        return retcode

                yt_dlp.YoutubeDL = MatrixYDL
                ytdlp_bridge.yt_dlp = yt_dlp
                r = json.loads(ytdlp_bridge.download(tid, "https://example.com/v", json.dumps({"output_dir": r'''${outDir.absolutePath}'''})))
                ytdlp_bridge.cleanup_task(tid)
                expected = "cancelled" if do_cancel else ("complete" if retcode == 0 else "error")
                out.append({"idx": idx, "actual": r["status"], "expected": expected})
            print(json.dumps(out))
            """.trimIndent(),
        )
        val arr = json.parseToJsonElement(res.stdout.trim().lines().last()).jsonArray
        for (item in arr) {
            val o = item.jsonObject
            assertEquals("Case ${o["idx"]} status mismatch", o["expected"]!!.jsonPrimitive.content, o["actual"]!!.jsonPrimitive.content)
        }
    }

    // ═════════════════════════════════════════════════════════════════════════
    // TIER 4 — End-to-End Application Scenarios (Scenarios 5 & 6)
    // ═════════════════════════════════════════════════════════════════════════

    @Test
    fun tier4_scenario5_fullExtractDownloadMetadataSubtitlesCleanupReloadPipeline() {
        requireBundledRealYtDlp()
        val outDir = File(workDir, "e2e_s5").apply { mkdirs() }
        val finalFile = File(outDir, "E2E Video.mp4").apply { writeText("video") }
        val res = runBridgePython(
            """
            import json
            import yt_dlp
            import ytdlp_bridge
            from yt_dlp.postprocessor.ffmpeg import FFmpegMetadataPP
            from com.ytdlp.ffmpeg import FFmpegBridge

            class FullPipelineYDL:
                def __init__(self, opts):
                    self.opts = opts
                def __enter__(self):
                    return self
                def __exit__(self, *a):
                    return False
                def extract_info(self, url, download=False):
                    return {
                        "title": "E2E Video",
                        "duration": 240,
                        "uploader": "Channel",
                        "webpage_url": url,
                        "subtitles": {"en": [], "ja": []},
                        "automatic_captions": {"es": []},
                        "formats": [
                            {"format_id": "251", "ext": "webm", "height": None, "vcodec": "none", "acodec": "opus", "abr": 160},
                            {"format_id": "22", "ext": "mp4", "height": 720, "vcodec": "avc1", "acodec": "mp4a", "filesize": 12000},
                            {"format_id": "137", "ext": "mp4", "height": 1080, "vcodec": "avc1", "acodec": "none", "filesize": 32000},
                        ],
                    }
                def download(self, urls):
                    for h in self.opts.get("progress_hooks", []):
                        h({"status": "downloading", "downloaded_bytes": 500, "total_bytes": 1000, "filename": r'''${finalFile.absolutePath}'''})
                    info = {
                        "filepath": r'''${finalFile.absolutePath}''',
                        "ext": "mp4",
                        "title": "E2E Video",
                        "duration": 240,
                        "chapters": [
                            {"start_time": 0, "end_time": 60, "title": "Intro"},
                            {"start_time": 60, "end_time": None, "title": "Body"},
                        ],
                    }
                    FFmpegMetadataPP(None, add_metadata=True, add_chapters=True, add_infojson=False).run(info)
                    for h in self.opts.get("post_hooks", []):
                        h(r'''${finalFile.absolutePath}''')
                    return 0

            yt_dlp.YoutubeDL = FullPipelineYDL
            ytdlp_bridge.yt_dlp = yt_dlp

            info_res = json.loads(ytdlp_bridge.extract_info("https://example.com/e2e"))
            assert info_res["status"] == "ok"
            assert info_res["subtitles"] == ["en", "ja"]
            assert info_res["auto_subtitles"] == ["es"]

            dl_res = json.loads(ytdlp_bridge.download("e2e_5", "https://example.com/e2e", json.dumps({
                "output_dir": r'''${outDir.absolutePath}''',
                "write_subtitles": True,
                "embed_subtitles": True,
                "add_metadata": True,
            }), "jni"))
            prog_during = json.loads(ytdlp_bridge.get_progress("e2e_5"))
            ytdlp_bridge.cleanup_task("e2e_5")
            prog_after = json.loads(ytdlp_bridge.get_progress("e2e_5"))
            reload_res = json.loads(ytdlp_bridge.reload_ytdlp())

            print(json.dumps({
                "formats_count": len(info_res["formats"]),
                "dl_res": dl_res,
                "ffmpeg_calls": len(FFmpegBridge._calls),
                "prog_during": prog_during["status"],
                "prog_after": prog_after["status"],
                "reload_status": reload_res["status"],
            }))
            """.trimIndent(),
        )
        val obj = json.parseToJsonElement(res.stdout.trim().lines().last()).jsonObject
        assertEquals(3, obj["formats_count"]!!.jsonPrimitive.int)
        assertEquals("complete", obj["dl_res"]!!.jsonObject["status"]!!.jsonPrimitive.content)
        assertEquals("E2E Video", obj["dl_res"]!!.jsonObject["title"]!!.jsonPrimitive.content)
        assertEquals(1, obj["ffmpeg_calls"]!!.jsonPrimitive.int)
        assertEquals("finished", obj["prog_during"]!!.jsonPrimitive.content)
        assertEquals("unknown", obj["prog_after"]!!.jsonPrimitive.content)
        assertEquals("ok", obj["reload_status"]!!.jsonPrimitive.content)
    }

    @Test
    fun tier4_scenario6_concurrentMultiTaskCancellationIsolationAndLeakRecovery() {
        val outDir = File(workDir, "e2e_s6").apply { mkdirs() }
        val inA = File(workDir, "s6_in.mp4").apply { writeText("a") }
        val outA = File(outDir, "s6_out.mp4")
        val blockingFile = File(workDir, "s6_blocking_file").apply { writeText("x") }
        val res = runBridgePython(
            """
            import json, threading
            import yt_dlp
            import ytdlp_bridge
            from yt_dlp.postprocessor.ffmpeg import FFmpegPostProcessor
            from com.ytdlp.ffmpeg import FFmpegBridge

            FFmpegBridge._block_until_released = True
            FFmpegBridge._retcode = 0
            b_entered = threading.Event()
            b_release = threading.Event()

            class ConcurrentYDL:
                def __init__(self, opts):
                    self.opts = opts
                def __enter__(self):
                    return self
                def __exit__(self, *a):
                    return False
                def download(self, urls):
                    if urls[0].endswith("/A"):
                        FFmpegPostProcessor(None).real_run_ffmpeg([(r'''${inA.absolutePath}''', [])], [(r'''${outA.absolutePath}''', [])])
                        for h in self.opts.get("post_hooks", []):
                            h(r'''${outA.absolutePath}''')
                        return 0
                    b_entered.set()
                    b_release.wait(timeout=5.0)
                    return 0

            yt_dlp.YoutubeDL = ConcurrentYDL
            ytdlp_bridge.yt_dlp = yt_dlp

            res_a, res_b = {}, {}
            ta = threading.Thread(target=lambda: res_a.update(json.loads(
                ytdlp_bridge.download("s6_A", "https://example.com/A", json.dumps({"output_dir": r'''${outDir.absolutePath}'''}))
            )))
            tb = threading.Thread(target=lambda: res_b.update(json.loads(
                ytdlp_bridge.download("s6_B", "https://example.com/B", json.dumps({"output_dir": r'''${outDir.absolutePath}'''}))
            )))
            ta.start()
            tb.start()
            assert FFmpegBridge._entered_event.wait(timeout=5.0)
            assert b_entered.wait(timeout=5.0)

            cancel_b = json.loads(ytdlp_bridge.cancel_download("s6_B"))
            reload_while_a = json.loads(ytdlp_bridge.reload_ytdlp())
            assert FFmpegBridge._cancel_count == 0

            FFmpegBridge._release_event.set()
            b_release.set()
            ta.join(timeout=5.0)
            tb.join(timeout=5.0)

            # Trigger os.makedirs failure on task C and verify zero cancel-event leak
            res_c = json.loads(ytdlp_bridge.download("s6_C", "https://example.com/C", json.dumps({"output_dir": r'''${blockingFile.absolutePath}'''})))

            ytdlp_bridge.cleanup_task("s6_A")
            ytdlp_bridge.cleanup_task("s6_B")
            ytdlp_bridge.cleanup_task("s6_C")
            reload_after = json.loads(ytdlp_bridge.reload_ytdlp())

            print(json.dumps({
                "cancel_b": cancel_b,
                "reload_while_a": reload_while_a["status"],
                "res_a": res_a["status"],
                "res_b": res_b["status"],
                "res_c": res_c["status"],
                "cancel_events_len": len(ytdlp_bridge._cancel_events),
                "reload_after": reload_after["status"],
            }))
            """.trimIndent(),
        )
        val obj = json.parseToJsonElement(res.stdout.trim().lines().last()).jsonObject
        assertEquals("cancelled", obj["cancel_b"]!!.jsonObject["status"]!!.jsonPrimitive.content)
        assertFalse(obj["cancel_b"]!!.jsonObject["ffmpeg_owner"]!!.jsonPrimitive.boolean)
        assertEquals("error", obj["reload_while_a"]!!.jsonPrimitive.content)
        assertEquals("complete", obj["res_a"]!!.jsonPrimitive.content)
        assertEquals("cancelled", obj["res_b"]!!.jsonPrimitive.content)
        assertEquals("error", obj["res_c"]!!.jsonPrimitive.content)
        assertEquals(0, obj["cancel_events_len"]!!.jsonPrimitive.int)
        assertEquals("ok", obj["reload_after"]!!.jsonPrimitive.content)
    }

    // ═════════════════════════════════════════════════════════════════════════
    // TIER 5 — Adversarial Hardening (T5-01, T5-02, T5-10)
    // ═════════════════════════════════════════════════════════════════════════

    @Test
    fun f5_tier5_nonFiniteFloatsInProgressFormatsAndDuration_doNotRaiseOrEmitInvalidJson() {
        val res = runBridgePython(
            """
            import json
            import yt_dlp
            import ytdlp_bridge

            def reject_constant(token):
                raise ValueError(f"Invalid non-RFC-8259 JSON constant: {token}")

            # 1) Direct _to_int / _to_float checks
            for bad in [float("nan"), float("inf"), float("-inf"), "nan", "inf", "-inf", 1e400]:
                assert ytdlp_bridge._to_int(bad, -1) == -1
                assert ytdlp_bridge._to_float(bad, -2.5) == -2.5

            # 2) _progress_hook + get_progress must never raise OverflowError or emit NaN/Infinity
            ytdlp_bridge._progress_hook("t_nonfinite", {
                "status": "downloading",
                "downloaded_bytes": float("inf"),
                "total_bytes": float("nan"),
                "speed": float("inf"),
                "eta": float("-inf"),
                "filename": "clip.mp4",
            })
            prog_raw = ytdlp_bridge.get_progress("t_nonfinite")
            prog_obj = json.loads(prog_raw, parse_constant=reject_constant)
            assert prog_obj["downloaded_bytes"] == 0
            assert prog_obj["total_bytes"] == 0
            assert prog_obj["speed"] == 0.0
            assert prog_obj["eta"] == 0
            ytdlp_bridge.cleanup_task("t_nonfinite")

            # 3) _extract_format_list must handle non-finite height/filesize cleanly
            formats = ytdlp_bridge._extract_format_list({
                "formats": [
                    {"format_id": "v1", "ext": "mp4", "height": 720, "vcodec": "avc1", "acodec": "mp4a", "filesize": float("inf")},
                    {"format_id": "v_nan", "ext": "mp4", "height": float("nan"), "vcodec": "avc1", "acodec": "mp4a", "filesize_approx": float("-inf")},
                ]
            })
            assert len(formats) == 2
            assert formats[0]["filesize"] == 0

            # 4) extract_info with non-finite duration must succeed and emit valid RFC-8259 JSON
            class InfDurationYDL:
                def __init__(self, opts):
                    pass
                def __enter__(self):
                    return self
                def __exit__(self, *a):
                    return False
                def extract_info(self, url, download=False):
                    return {
                        "title": "Inf Duration",
                        "duration": float("inf"),
                        "uploader": "Test",
                        "formats": [
                            {"format_id": "22", "ext": "mp4", "height": 720, "vcodec": "avc1", "acodec": "mp4a", "filesize": float("inf")}
                        ],
                    }

            yt_dlp.YoutubeDL = InfDurationYDL
            ytdlp_bridge.yt_dlp = yt_dlp
            info_raw = ytdlp_bridge.extract_info("https://example.com/inf")
            info_obj = json.loads(info_raw, parse_constant=reject_constant)
            assert info_obj["status"] == "ok", info_obj
            assert info_obj["duration"] == 0
            print(json.dumps({"prog_status": prog_obj["status"], "info_duration": info_obj["duration"]}))
            """.trimIndent(),
        )
        val obj = json.parseToJsonElement(res.stdout.trim().lines().last()).jsonObject
        assertEquals("downloading", obj["prog_status"]!!.jsonPrimitive.content)
        assertEquals(0, obj["info_duration"]!!.jsonPrimitive.int)
    }

    @Test
    fun f5_tier5_reloadYtdlp_brokenFfmpegHookInUpdateZip_rollsBackAndReturnsError() {
        val updatesDir = File(filesDir, "updates").apply { mkdirs() }
        val stagedBrokenZip = File(workDir, "broken-yt-dlp.zip")
        val targetZip = File(updatesDir, "yt-dlp.zip")
        val zipBytes = TestHarnessSupport.buildZipBytes(
            entries = listOf(
                "yt_dlp/__init__.py" to "from .version import __version__\n".toByteArray(),
                "yt_dlp/version.py" to "__version__ = '2099.01.01-broken-pp'\n".toByteArray(),
            ),
        )
        stagedBrokenZip.writeBytes(zipBytes)

        val res = runBridgePython(
            """
            import json, os, shutil, sys
            import ytdlp_bridge

            assert ytdlp_bridge._jni_ffmpeg_hooked is True
            orig_mod = sys.modules.get("yt_dlp")
            orig_version = ytdlp_bridge.get_version()

            # Stage broken update zip AFTER initial import (matching BinaryUpdater update flow)
            shutil.copyfile(r'''${stagedBrokenZip.absolutePath}''', r'''${targetZip.absolutePath}''')
            res = json.loads(ytdlp_bridge.reload_ytdlp())
            os.remove(r'''${targetZip.absolutePath}''')

            assert res["status"] == "error", f"Expected error when postprocessor.ffmpeg missing, got {res}"
            assert ytdlp_bridge._jni_ffmpeg_hooked is True, "Rollback must re-hook original FFmpegPostProcessor"
            assert sys.modules.get("yt_dlp") is orig_mod, "Original yt_dlp module must be restored"
            assert ytdlp_bridge.get_version() == orig_version, "Original yt_dlp version must be restored"
            print(json.dumps({
                "status": res["status"],
                "hooked": ytdlp_bridge._jni_ffmpeg_hooked,
                "restored_version": ytdlp_bridge.get_version(),
                "orig_version": orig_version,
            }))
            """.trimIndent(),
        )
        val obj = json.parseToJsonElement(res.stdout.trim().lines().last()).jsonObject
        assertEquals("error", obj["status"]!!.jsonPrimitive.content)
        assertTrue(obj["hooked"]!!.jsonPrimitive.boolean)
        assertEquals(
            obj["orig_version"]!!.jsonPrimitive.content,
            obj["restored_version"]!!.jsonPrimitive.content,
        )
    }

    @Test
    fun f6_tier5_jniGetAudioCodec_stsdStraddling64KbBoundary_stillDetectsCodec() {
        val snifferDir = File(workDir, "codec_sniffer_t5").apply { mkdirs() }
        val res = runBridgePython(
            """
            import json, os
            import ytdlp_bridge
            from yt_dlp.postprocessor.ffmpeg import FFmpegPostProcessor

            sniffer_dir = r'''${snifferDir.absolutePath}'''
            header = b"\x00\x00\x00\x18ftypM4A \x00\x00\x00\x00M4A isom"

            # Case 1: 'stsd' starts at 65532 (just before 64 KB) and 'mp4a' is right past 65536
            m4a_near = os.path.join(sniffer_dir, "stsd_65532.m4a")
            buf1 = bytearray(b"\x00" * 140000)
            buf1[0:len(header)] = header
            buf1[65532:65536] = b"stsd"
            buf1[65548:65552] = b"mp4a"
            with open(m4a_near, "wb") as f:
                f.write(buf1)

            # Case 2: 'stsd' itself straddles byte 65536 (starts at 65534) and 'alac' follows at 65550
            m4a_straddle = os.path.join(sniffer_dir, "stsd_65534.m4a")
            buf2 = bytearray(b"\x00" * 300000)
            buf2[0:len(header)] = header
            buf2[65534:65538] = b"stsd"
            buf2[65550:65554] = b"alac"
            with open(m4a_straddle, "wb") as f:
                f.write(buf2)

            pp = FFmpegPostProcessor(None)
            print(json.dumps({
                "near_65532": pp.get_audio_codec(m4a_near),
                "straddle_65534": pp.get_audio_codec(m4a_straddle),
            }))
            """.trimIndent(),
        )
        val obj = json.parseToJsonElement(res.stdout.trim().lines().last()).jsonObject
        assertEquals("aac", obj["near_65532"]!!.jsonPrimitive.content)
        assertEquals("alac", obj["straddle_65534"]!!.jsonPrimitive.content)
    }

    @Test
    fun f5_tier5_fixupChapters_intermediateNullNextStartTime_doesNotOverlap() {
        requireBundledRealYtDlp()
        val mediaFile = File(workDir, "chapter_overlap.mp4").apply { writeText("video") }
        val res = runBridgePython(
            """
            import json
            import ytdlp_bridge
            from yt_dlp.postprocessor.ffmpeg import FFmpegMetadataPP

            info = {
                "filepath": r'''${mediaFile.absolutePath}''',
                "ext": "mp4",
                "duration": 300,
                "chapters": [
                    {"start_time": 0, "end_time": None, "title": "Ch1"},
                    {"start_time": None, "end_time": 60, "title": "Ch2"},
                    {"start_time": 60, "end_time": None, "title": "Ch3"},
                ],
            }
            pp = FFmpegMetadataPP(None, add_metadata=False, add_chapters=True, add_infojson=False)
            pp.run(info)
            chapters = info["chapters"]
            assert chapters[0]["end_time"] == 0, f"Expected Ch1 end_time=0 (non-overlapping), got {chapters}"
            assert chapters[1]["start_time"] == 0, f"Expected Ch2 start_time=0, got {chapters}"
            assert chapters[1]["end_time"] == 60, f"Expected Ch2 end_time=60, got {chapters}"
            assert chapters[2]["end_time"] == 300, f"Expected Ch3 end_time=300, got {chapters}"
            print(json.dumps({"chapters": chapters}))
            """.trimIndent(),
        )
        val chapters = json.parseToJsonElement(res.stdout.trim().lines().last()).jsonObject["chapters"]!!.jsonArray
        assertEquals(0, chapters[0].jsonObject["end_time"]!!.jsonPrimitive.int)
        assertEquals(0, chapters[1].jsonObject["start_time"]!!.jsonPrimitive.int)
        assertEquals(60, chapters[1].jsonObject["end_time"]!!.jsonPrimitive.int)
        assertEquals(300, chapters[2].jsonObject["end_time"]!!.jsonPrimitive.int)
    }
}
