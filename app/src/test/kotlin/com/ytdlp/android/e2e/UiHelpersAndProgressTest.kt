package com.ytdlp.android.e2e

import com.ytdlp.android.data.model.DownloadProgress
import com.ytdlp.android.util.SubtitleParser
import com.ytdlp.android.util.UrlExtractor
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Locale

/**
 * E2E and contract verification for:
 * - Feature F10: Pure UI Helpers (UrlExtractor, SubtitleParser, DownloadProgress Locale.US & HH:MM:SS)
 */
class UiHelpersAndProgressTest {

    private lateinit var originalLocale: Locale

    @Before
    fun setUp() {
        originalLocale = Locale.getDefault()
    }

    @After
    fun tearDown() {
        Locale.setDefault(originalLocale)
    }

    // =========================================================================
    // Tier 1 — Core Functional Equivalence (>= 5)
    // =========================================================================

    @Test
    fun f10_tier1_urlExtractor_extractsDirectAndSharedUrls() {
        assertEquals("https://youtu.be/abc123", UrlExtractor.findUrlInText("https://youtu.be/abc123"))
        assertEquals(
            "https://youtu.be/abc?t=10s",
            UrlExtractor.findUrlInText("Watch this: https://youtu.be/abc?t=10s")
        )
        assertTrue(UrlExtractor.isValidHttpUrl("http://example.com/video"))
        assertTrue(UrlExtractor.isValidHttpUrl("https://example.com/video"))
    }

    @Test
    fun f10_tier1_urlExtractor_handlesCaseInsensitiveScheme() {
        assertEquals(
            "HTTPS://Example.com/Watch?v=1",
            UrlExtractor.findUrlInText("HTTPS://Example.com/Watch?v=1")
        )
        assertEquals(
            "Http://youtu.be/xyz",
            UrlExtractor.findUrlInText("Shared: Http://youtu.be/xyz")
        )
        assertTrue(UrlExtractor.isValidHttpUrl("HTTPS://example.com"))
    }

    @Test
    fun f10_tier1_subtitleParser_parsesMultiLanguageAndBcp47Codes() {
        val parsed = SubtitleParser.parseLanguages("en, es, ja, pt-BR, zh-Hans")
        assertEquals(listOf("en", "es", "ja", "pt-BR", "zh-Hans"), parsed)
        assertEquals("en, es, ja", SubtitleParser.formatLanguages(listOf("en", "es", "ja")))
    }

    @Test
    fun f10_tier1_downloadProgress_formatsHhMmSsWhenEtaAtLeastOneHour() {
        assertEquals("01:01:01", DownloadProgress(eta = 3661).formattedEta())
        assertEquals("01:00:00", DownloadProgress(eta = 3600).formattedEta())
        assertEquals("59:59", DownloadProgress(eta = 3599).formattedEta())
        assertEquals("00:59", DownloadProgress(eta = 59).formattedEta())
    }

    @Test
    fun f10_tier1_downloadProgress_usesLocaleUsUnderNonUsDefaultLocales() {
        val nonUsLocales = listOf(
            Locale.FRANCE,
            Locale.GERMANY,
            Locale.Builder().setLanguage("ar").setRegion("EG").build()
        )

        val progress = DownloadProgress(
            downloaded_bytes = 10L * 1024L * 1024L,
            total_bytes = 20L * 1024L * 1024L,
            speed = 1.5 * 1024.0 * 1024.0,
            eta = 3661
        )

        nonUsLocales.forEach { locale ->
            Locale.setDefault(locale)
            assertEquals("1.50 MB/s", progress.formattedSpeed())
            assertEquals("10.0 / 20.0 MB", progress.formattedSize())
            assertEquals("01:01:01", progress.formattedEta())
        }
    }

    // =========================================================================
    // Tier 2 — Boundary, Negative & Edge Cases (>= 5)
    // =========================================================================

    @Test
    fun f10_tier2_urlExtractor_stripsTrailingPunctuationAndWrappers() {
        assertEquals(
            "https://example.com/v?a=1",
            UrlExtractor.findUrlInText("(https://example.com/v?a=1).")
        )
        assertEquals(
            "https://example.com/v",
            UrlExtractor.findUrlInText("See https://example.com/v,")
        )
        assertEquals(
            "https://example.com/v",
            UrlExtractor.findUrlInText("<https://example.com/v>!")
        )
        assertEquals(
            "https://example.com/v?a=1&b=2",
            UrlExtractor.findUrlInText("\"https://example.com/v?a=1&b=2\";")
        )
    }

    @Test
    fun f10_tier2_urlExtractor_rejectsNonHttpSchemesBareSchemesAndBlanks() {
        val invalidInputs = listOf(
            "ftp://example.com/a.mp4",
            "javascript:alert(1)",
            "file:///sdcard/a.mp4",
            "https://",
            "http://",
            "HTTPS://",
            "",
            "   \n\t  "
        )

        invalidInputs.forEach { input ->
            assertNull("Expected null for '$input'", UrlExtractor.findUrlInText(input))
            assertFalse("Expected false for '$input'", UrlExtractor.isValidHttpUrl(input))
        }
    }

    @Test
    fun f10_tier2_subtitleParser_supportsMidEditTrailingCommasAndEmptyStates() {
        assertEquals(listOf("en"), SubtitleParser.parseLanguages("en,"))
        assertEquals(listOf("en", "ja"), SubtitleParser.parseLanguages(" , en , , ja , "))
        assertEquals(emptyList<String>(), SubtitleParser.parseLanguages(""))
        assertEquals(emptyList<String>(), SubtitleParser.parseLanguages(",,,   "))
        assertEquals(listOf("en"), SubtitleParser.resolveOnCommit("", listOf("en")))
        assertEquals(listOf("fr", "de"), SubtitleParser.resolveOnCommit("fr, de", listOf("en")))
    }

    @Test
    fun f10_tier2_downloadProgress_clampsBoundsAndHandlesZeroOrNegativeMetrics() {
        val overflow = DownloadProgress(downloaded_bytes = 2000, total_bytes = 1000, speed = 1024.0 * 1024.0, eta = 0)
        assertEquals(1.0f, overflow.progressFraction, 0.0001f)
        assertEquals(100, overflow.progressPercent)
        assertEquals("1.00 MB/s", overflow.formattedSpeed())
        assertEquals("--:--", overflow.formattedEta())

        val negative = DownloadProgress(downloaded_bytes = -500, total_bytes = 1000, speed = -10.0, eta = -5)
        assertEquals(0.0f, negative.progressFraction, 0.0001f)
        assertEquals(0, negative.progressPercent)
        assertEquals("-- KB/s", negative.formattedSpeed())
        assertEquals("--:--", negative.formattedEta())

        val unknownTotal = DownloadProgress(downloaded_bytes = 5L * 1024L * 1024L, total_bytes = 0)
        assertEquals(0.0f, unknownTotal.progressFraction, 0.0001f)
        assertEquals("5.0 MB", unknownTotal.formattedSize())
    }

    @Test
    fun f10_tier2_urlExtractor_trimsSurroundingWhitespaceAndNewlines() {
        assertEquals(
            "https://youtube.com/watch?v=123",
            UrlExtractor.findUrlInText("\n  https://youtube.com/watch?v=123 \n\t")
        )
        assertTrue(UrlExtractor.isValidHttpUrl("  https://youtube.com/watch?v=123  "))
    }

    // =========================================================================
    // Tier 3 — Pairwise Combinations Matrix
    // =========================================================================

    @Test
    fun f10_tier3_pairwiseUrlExtractor_schemeContextAndQueryFragment() {
        val schemes = listOf("http://", "https://", "HTTPS://", "Http://", "ftp://")
        val contexts = listOf(
            { u: String -> u },
            { u: String -> "Check out $u" },
            { u: String -> "($u)." },
            { u: String -> "<$u>!?" }
        )
        val suffixes = listOf("", "?v=1&t=2#frag")

        for (scheme in schemes) {
            for (ctx in contexts) {
                for (suffix in suffixes) {
                    val cleanUrl = "${scheme}example.com/watch$suffix"
                    val wrapped = ctx(cleanUrl)
                    val extracted = UrlExtractor.findUrlInText(wrapped)
                    if (scheme.equals("ftp://", ignoreCase = true)) {
                        assertNull("FTP must be rejected for $wrapped", extracted)
                    } else {
                        assertEquals("Failed extraction for $wrapped", cleanUrl, extracted)
                    }
                }
            }
        }
    }

    @Test
    fun f10_tier3_pairwiseDownloadProgress_localeEtaAndTotalBytes() {
        val locales = listOf(Locale.US, Locale.FRANCE, Locale.GERMANY)
        val etas = listOf(-1L to "--:--", 0L to "--:--", 65L to "01:05", 3599L to "59:59", 3600L to "01:00:00", 36610L to "10:10:10")
        val totals = listOf(0L, 1_048_576L, 524_288L)

        for (loc in locales) {
            Locale.setDefault(loc)
            for ((etaSec, expectedEta) in etas) {
                for (total in totals) {
                    val p = DownloadProgress(
                        downloaded_bytes = 524_288L,
                        total_bytes = total,
                        speed = 512.0 * 1024.0,
                        eta = etaSec
                    )
                    assertEquals(expectedEta, p.formattedEta())
                    assertEquals("512.0 KB/s", p.formattedSpeed())
                    assertFalse("Must never use comma decimal in size", p.formattedSize().contains(','))
                    assertFalse("Must never use comma decimal in speed", p.formattedSpeed().contains(','))
                }
            }
        }
    }

    // =========================================================================
    // Tier 4 — Real-World Application Scenario
    // =========================================================================

    @Test
    fun f10_tier4_shareSheetTextToSubtitleEditToNonUsLocale4KProgressLifecycle() {
        // 1. Android share sheet delivers mixed-case URL wrapped in punctuation
        val sharedPayload = "Check out this live set!\n(HTTPS://music.youtube.com/watch?v=xyz123&list=PL1)."
        val extractedUrl = UrlExtractor.findUrlInText(sharedPayload)
        assertEquals("HTTPS://music.youtube.com/watch?v=xyz123&list=PL1", extractedUrl)
        assertTrue(UrlExtractor.isValidHttpUrl(extractedUrl!!))

        // 2. User edits subtitle text field incrementally without mid-edit comma loss
        var rawText = "en"
        assertEquals(listOf("en"), SubtitleParser.parseLanguages(rawText))

        rawText = "en,"
        assertEquals(listOf("en"), SubtitleParser.parseLanguages(rawText))

        rawText = "en, ja, pt-BR"
        val committedLangs = SubtitleParser.resolveOnCommit(rawText)
        assertEquals(listOf("en", "ja", "pt-BR"), committedLangs)

        // 3. Long 4K download runs under non-US locale (Locale.FRANCE)
        Locale.setDefault(Locale.FRANCE)
        val progress4k = DownloadProgress(
            status = "downloading",
            downloaded_bytes = 524_288_000L, // 500.0 MiB
            total_bytes = 1_048_576_000L,    // 1000.0 MiB
            speed = 2_621_440.0,             // 2.50 MiB/s
            eta = 5432L                      // 01:30:32
        )

        assertEquals(50, progress4k.progressPercent)
        assertEquals("01:30:32", progress4k.formattedEta())
        assertEquals("2.50 MB/s", progress4k.formattedSpeed())
        assertEquals("500.0 / 1000.0 MB", progress4k.formattedSize())
    }

    // =========================================================================
    // Tier 5 — Adversarial Hardening (T5-05)
    // =========================================================================

    @Test
    fun f10_tier5_urlExtractor_rejectsOutOfRangePorts() {
        val outOfRangePorts = listOf(
            "https://example.com:0/v",
            "https://example.com:65536/v",
            "https://example.com:999999/v",
            "https://[::1]:99999/v",
            "http://example.com:0"
        )
        outOfRangePorts.forEach { url ->
            assertFalse("Expected false for out-of-range port URL: $url", UrlExtractor.isValidHttpUrl(url))
            assertNull("Expected null extraction for out-of-range port URL: $url", UrlExtractor.findUrlInText(url))
        }

        val validPorts = listOf(
            "https://example.com:1/v",
            "http://example.com:80/v",
            "https://example.com:443/v",
            "https://example.com:65535/v",
            "https://[::1]:8080/v"
        )
        validPorts.forEach { url ->
            assertTrue("Expected true for valid port URL: $url", UrlExtractor.isValidHttpUrl(url))
            assertEquals(url, UrlExtractor.findUrlInText(url))
        }
    }
}
