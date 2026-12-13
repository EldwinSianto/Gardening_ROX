package com.roxgarden.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Test JVM murni (tanpa Robolectric) untuk fungsi pure berbasis IntArray di [ScreenPixelAnalyzer].
 * Warna piksel memakai format ARGB 0xAARRGGBB yang sama dengan android.graphics.Color.
 */
class ScreenPixelAnalyzerTest {

    private fun argb(r: Int, g: Int, b: Int): Int =
        (0xFF shl 24) or (r shl 16) or (g shl 8) or b

    private fun solid(w: Int, h: Int, color: Int): IntArray = IntArray(w * h) { color }

    // ── isDarkPixels ────────────────────────────────────────────────────────

    @Test
    fun `isDarkPixels returns true for near-black image`() {
        val pixels = solid(60, 60, argb(5, 5, 5))
        assertTrue(ScreenPixelAnalyzer.isDarkPixels(pixels, 60, 60))
    }

    @Test
    fun `isDarkPixels returns false for gray panel`() {
        val pixels = solid(60, 60, argb(128, 128, 128))
        assertFalse(ScreenPixelAnalyzer.isDarkPixels(pixels, 60, 60))
    }

    @Test
    fun `isDarkPixels returns false for invalid dimensions`() {
        val pixels = solid(10, 10, argb(0, 0, 0))
        assertFalse(ScreenPixelAnalyzer.isDarkPixels(pixels, 0, 10))
        assertFalse(ScreenPixelAnalyzer.isDarkPixels(pixels, 10, 0))
        assertFalse(ScreenPixelAnalyzer.isDarkPixels(pixels, 100, 100))
    }

    // ── hpBarGreenRatio ─────────────────────────────────────────────────────

    @Test
    fun `hpBarGreenRatio is high for green HP bar pixels`() {
        val pixels = solid(60, 60, argb(40, 200, 60))
        val ratio = ScreenPixelAnalyzer.hpBarGreenRatio(pixels, 60, 60)
        assertTrue(ratio >= ScreenPixelAnalyzer.HUD_HP_GREEN_THRESHOLD)
    }

    @Test
    fun `hpBarGreenRatio is zero for gray panel`() {
        val pixels = solid(60, 60, argb(128, 128, 128))
        assertEquals(0.0, ScreenPixelAnalyzer.hpBarGreenRatio(pixels, 60, 60), 0.0001)
    }

    @Test
    fun `hpBarGreenRatio returns zero for invalid dimensions`() {
        val pixels = solid(10, 10, argb(40, 200, 60))
        assertEquals(0.0, ScreenPixelAnalyzer.hpBarGreenRatio(pixels, 0, 10), 0.0001)
        assertEquals(0.0, ScreenPixelAnalyzer.hpBarGreenRatio(pixels, 100, 100), 0.0001)
    }

    @Test
    fun `hpBarGreenRatio counts only sampled pixels on mixed image`() {
        // Baris/genap kolom saja yang disampling (step 2). Isi warna bergantian
        // hijau/abu pada piksel yang disampling agar rasio dapat diprediksi.
        val w = 8
        val h = 8
        val pixels = IntArray(w * h) { argb(128, 128, 128) }
        // Isi piksel yang disampling (x,y kelipatan 2) dengan hijau.
        var y = 0
        while (y < h) {
            var x = 0
            while (x < w) {
                pixels[y * w + x] = argb(40, 200, 60)
                x += 2
            }
            y += 2
        }
        assertEquals(1.0, ScreenPixelAnalyzer.hpBarGreenRatio(pixels, w, h), 0.0001)
    }

    // ── Threshold konstan (dipindah verbatim) ───────────────────────────────

    @Test
    fun `threshold constants match calibrated values`() {
        assertEquals(0.08, ScreenPixelAnalyzer.HUD_HP_GREEN_THRESHOLD, 0.0001)
        assertEquals(22.0, ScreenPixelAnalyzer.DARK_SCREEN_LUM_THRESHOLD, 0.0001)
        // Delegate UiScreenGraph harus meneruskan nilai yang sama.
        assertEquals(ScreenPixelAnalyzer.HUD_HP_GREEN_THRESHOLD, UiScreenGraph.HUD_HP_GREEN_THRESHOLD, 0.0001)
        assertEquals(ScreenPixelAnalyzer.DARK_SCREEN_LUM_THRESHOLD, UiScreenGraph.DARK_SCREEN_LUM_THRESHOLD, 0.0001)
    }

    // ── Delegate pure IntArray di UiScreenGraph tetap identik ──────────────

    @Test
    fun `UiScreenGraph delegates produce same results as ScreenPixelAnalyzer`() {
        val dark = solid(60, 60, argb(3, 3, 3))
        assertEquals(ScreenPixelAnalyzer.isDarkPixels(dark, 60, 60), UiScreenGraph.isDarkPixels(dark, 60, 60))
        val green = solid(60, 60, argb(40, 200, 60))
        assertEquals(
            ScreenPixelAnalyzer.hpBarGreenRatio(green, 60, 60),
            UiScreenGraph.hpBarGreenRatio(green, 60, 60),
            0.0
        )
    }
}