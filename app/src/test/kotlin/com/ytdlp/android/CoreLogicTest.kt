package com.ytdlp.android

import com.ytdlp.android.data.model.DownloadProgress
import com.ytdlp.android.data.model.ExtractInfoResponse
import com.ytdlp.android.data.model.VideoCodec
import com.ytdlp.android.data.model.VideoQuality
import com.ytdlp.android.service.DownloadBridgeOptions
import com.ytdlp.android.updater.AppUpdater
import com.ytdlp.android.util.CodecSupportChecker
import com.ytdlp.android.util.DecoderEntry
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CoreLogicTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun downloadProgress_calculatesFractionAndPercent() {
        val progress = DownloadProgress(
            status = "downloading",
            downloaded_bytes = 500,
            total_bytes = 1000,
            speed = 2048.0,
            eta = 65
        )
        assertEquals(0.5f, progress.progressFraction, 0.001f)
        assertEquals(50, progress.progressPercent)
        assertEquals("01:05", progress.formattedEta())
        assertEquals("2.0 KB/s", progress.formattedSpeed())
    }

    @Test
    fun downloadProgress_handlesZeroTotalBytes() {
        val progress = DownloadProgress(downloaded_bytes = 1024 * 1024, total_bytes = 0)
        assertEquals(0f, progress.progressFraction, 0.001f)
        assertEquals(0, progress.progressPercent)
        assertEquals("--:--", progress.formattedEta())
        assertEquals("-- KB/s", progress.formattedSpeed())
    }

    @Test
    fun videoQuality_audioOnlyCheck() {
        assertTrue(VideoQuality.AUDIO_ONLY.isAudioOnly())
        assertFalse(VideoQuality.P720.isAudioOnly())
        assertFalse(VideoQuality.CUSTOM.isAudioOnly())
    }

    @Test
    fun videoQuality_prefersPlayableCodecs() {
        listOf(VideoQuality.P360, VideoQuality.P480, VideoQuality.P720, VideoQuality.P1080).forEach { q ->
            assertTrue("${q.name} should prefer H.264 (avc1) first", q.formatSpec.startsWith("bestvideo[height<="))
            assertTrue("${q.name} should include [vcodec^=avc1]", q.formatSpec.contains("[vcodec^=avc1]"))
            assertTrue("${q.name} should avoid av01 in fallback", q.formatSpec.contains("[vcodec!*=av01]"))
        }
        listOf(VideoQuality.P1440, VideoQuality.P4K, VideoQuality.BEST).forEach { q ->
            assertFalse("${q.name} should not cap at avc1", q.formatSpec.contains("[vcodec^=avc1]"))
            assertTrue("${q.name} should avoid av01 first", q.formatSpec.contains("[vcodec!*=av01]"))
        }
    }

    @Test
    fun extractInfoResponse_parsesAndMapsToVideoInfo() {
        val payload = """
            {
              "status": "ok",
              "title": "Test Video",
              "duration": 125,
              "uploader": "Channel",
              "webpage_url": "https://example.com/v",
              "formats": [{"height": 720, "ext": "mp4", "format_id": "22"}],
              "subtitles": ["en", "es"],
              "auto_subtitles": ["fr"]
            }
        """.trimIndent()
        val resp = json.decodeFromString<ExtractInfoResponse>(payload)
        val info = resp.toVideoInfo()
        assertEquals("Test Video", info.title)
        assertEquals(125L, info.duration)
        assertEquals(1, info.formats.size)
        assertEquals(720, info.formats.first().height)
        assertEquals(listOf("en", "es"), info.subtitles)
        assertEquals(listOf("fr"), info.autoSubtitles)
    }

    @Test
    fun appUpdater_semanticVersionComparison() {
        assertTrue(AppUpdater.isVersionNewer("1.0.10", "1.0.2"))
        assertTrue(AppUpdater.isVersionNewer("v1.1.0", "1.0.9"))
        assertTrue(AppUpdater.isVersionNewer("2.0.0", "1.9.9"))
        assertTrue(AppUpdater.isVersionNewer("2026.11.23", "2026.10.26"))
        assertFalse(AppUpdater.isVersionNewer("2026.11.23", "2026.11.23"))
        assertFalse(AppUpdater.isVersionNewer("1.0.0", "1.0.0"))
        assertFalse(AppUpdater.isVersionNewer("1.0.2", "1.0.10"))
    }

    @Test
    fun downloadBridgeOptions_serializesSubtitleFlags() {
        val opts = DownloadBridgeOptions(
            output_dir = "/tmp/dl",
            write_subtitles = true,
            embed_subtitles = true,
            download_separate_file = true,
            subtitle_langs = listOf("en", "ja")
        )
        val encoded = json.encodeToString(opts)
        assertTrue(encoded.contains("\"download_separate_file\":true"))
        assertTrue(encoded.contains("\"embed_subtitles\":true"))
    }

    @Test
    fun codecSupportChecker_evaluatesDecodersAndIgnoresEncoders() {
        val entries = listOf(
            DecoderEntry("OMX.Exynos.avc.dec", isEncoder = false, listOf("video/avc"), isSoftwareOnly = false),
            DecoderEntry("OMX.google.vp9.decoder", isEncoder = false, listOf("video/x-vnd.on2.vp9"), isSoftwareOnly = true),
            DecoderEntry("OMX.Exynos.av1.enc", isEncoder = true, listOf("video/av01"), isSoftwareOnly = false)
        )
        val support = CodecSupportChecker.evaluateSupport(entries)
        assertTrue(support[VideoCodec.AUTO]?.isSupported == true)
        assertTrue(support[VideoCodec.H264]?.isSupported == true)
        assertTrue(support[VideoCodec.H264]?.isHardwareAccelerated == true)
        assertTrue(support[VideoCodec.VP9]?.isSupported == true)
        assertFalse(support[VideoCodec.VP9]?.isHardwareAccelerated == true)
        assertFalse(support[VideoCodec.HEVC]?.isSupported == true)
        assertFalse(support[VideoCodec.AV1]?.isSupported == true)
    }

    @Test
    fun videoQuality_formatSpecForSpecificCodecs() {
        assertEquals(VideoQuality.P720.formatSpec, VideoQuality.P720.formatSpecFor(VideoCodec.AUTO))
        assertTrue(VideoQuality.P720.formatSpecFor(VideoCodec.H264).contains("[vcodec^=avc1]"))
        assertTrue(VideoQuality.P720.formatSpecFor(VideoCodec.VP9).contains("[vcodec^=vp9]"))
        assertTrue(VideoQuality.P720.formatSpecFor(VideoCodec.HEVC).contains("[vcodec^=hev1]"))
        assertTrue(VideoQuality.P720.formatSpecFor(VideoCodec.AV1).contains("[vcodec^=av01]"))
        assertEquals(VideoQuality.AUDIO_ONLY.formatSpec, VideoQuality.AUDIO_ONLY.formatSpecFor(VideoCodec.AV1))
        assertEquals(VideoQuality.CUSTOM.formatSpec, VideoQuality.CUSTOM.formatSpecFor(VideoCodec.VP9))
    }
}
