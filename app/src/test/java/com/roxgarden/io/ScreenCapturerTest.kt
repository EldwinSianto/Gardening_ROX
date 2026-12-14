package com.roxgarden.io

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import com.roxgarden.ui.BotHud

class ScreenCapturerTest {

    private fun leHeader(w: Int, h: Int, format: Int = 1): ByteArray {
        val b = ByteArray(16)
        b[0] = (w and 0xff).toByte()
        b[1] = ((w ushr 8) and 0xff).toByte()
        b[2] = ((w ushr 16) and 0xff).toByte()
        b[3] = ((w ushr 24) and 0xff).toByte()
        b[4] = (h and 0xff).toByte()
        b[5] = ((h ushr 8) and 0xff).toByte()
        b[6] = ((h ushr 16) and 0xff).toByte()
        b[7] = ((h ushr 24) and 0xff).toByte()
        b[8] = (format and 0xff).toByte()
        return b
    }

    // --- parseScreencapHeader ---

    @Test
    fun parseHeader_16ByteHeaderWithValidPayload() {
        val w = 2
        val h = 1
        val need = w * h * 4
        val raw = leHeader(w, h) + ByteArray(need)
        val result = ScreenCapturer.parseScreencapHeader(raw, raw.size)
        assertEquals(Triple(w, h, 16), result)
    }

    @Test
    fun parseHeader_12ByteHeaderWithValidPayload() {
        val w = 2
        val h = 1
        val need = w * h * 4
        // 12-byte header (Android lama tanpa colorspace): len = 12 + need -> offset 12
        val raw = leHeader(w, h).copyOf(12) + ByteArray(need)
        val result = ScreenCapturer.parseScreencapHeader(raw, raw.size)
        assertEquals(Triple(w, h, 12), result)
    }

    @Test
    fun parseHeader_truncatedBuffer_returnsNull() {
        val raw = ByteArray(8)
        assertNull(ScreenCapturer.parseScreencapHeader(raw, raw.size))
    }

    @Test
    fun parseHeader_payloadTooShort_returnsNull() {
        val raw = leHeader(100, 100) + ByteArray(16)
        assertNull(ScreenCapturer.parseScreencapHeader(raw, raw.size))
    }

    @Test
    fun parseHeader_invalidDimensions_returnsNull() {
        assertNull(ScreenCapturer.parseScreencapHeader(leHeader(0, 10), 16))
        assertNull(ScreenCapturer.parseScreencapHeader(leHeader(10, -1), 16))
        assertNull(ScreenCapturer.parseScreencapHeader(leHeader(5000, 10), 16))
    }

    // --- computeRawVariance ---

    @Test
    fun variance_uniformBlackBuffer_isZero() {
        val w = 64
        val h = 64
        val raw = ByteArray(w * h * 4)
        assertEquals(0.0, ScreenCapturer.computeRawVariance(raw, 0, w, h), 1e-9)
    }

    @Test
    fun variance_alternatingBlackWhite_isLarge() {
        val w = 64
        val h = 64
        val raw = ByteArray(w * h * 4)
        var x = 0
        var white = false
        while (x < w) {
            if (white) {
                val i = x * 4
                raw[i] = 0xff.toByte()
                raw[i + 1] = 0xff.toByte()
                raw[i + 2] = 0xff.toByte()
            }
            x += 32
            white = !white
        }
        val v = ScreenCapturer.computeRawVariance(raw, 0, w, h)
        assertTrue("expected variance > 1000 but was $v", v > 1000.0)
    }

    // --- canonicalWidth ---

    @Test
    fun canonicalWidth_cases() {
        assertEquals(1280, ScreenCapturer.canonicalWidth(1280, 720))
        assertEquals(1280, ScreenCapturer.canonicalWidth(1920, 1080))
        assertEquals(1280, ScreenCapturer.canonicalWidth(2560, 1440))
        assertEquals(1600, ScreenCapturer.canonicalWidth(2400, 1080))
        assertEquals(800, ScreenCapturer.canonicalWidth(800, 0))
        assertEquals(800, ScreenCapturer.canonicalWidth(800, -5))
    }

    @Test
    fun buildRootCaptureCommand_runsChmodOnlyWhenNeeded() {
        val withChmod = ScreenCapturer.buildRootCaptureCommand(42L, needChmod = true)
        assertTrue(withChmod.contains("screencap -d 42"))
        assertTrue(withChmod.contains("chmod 666"))

        val withoutChmod = ScreenCapturer.buildRootCaptureCommand(42L, needChmod = false)
        assertTrue(withoutChmod.contains("screencap -d 42"))
        assertFalse(withoutChmod.contains("chmod"))
    }

    @Test
    fun botHudStatsThrottle_rules() {
        // Teks sama -> tidak perlu redraw.
        assertFalse(BotHud.shouldUpdateStatsHud(5000L, 0L, "cap 50ms", "cap 50ms"))
        // Baris pertama (oldText kosong) -> selalu tampil segera.
        assertTrue(BotHud.shouldUpdateStatsHud(100L, 0L, "cap 50ms", ""))
        // Di bawah interval minimum 2000ms -> ditahan.
        assertFalse(BotHud.shouldUpdateStatsHud(1500L, 100L, "cap 60ms", "cap 50ms"))
        // Mencapai/melewati interval minimum -> boleh redraw.
        assertTrue(BotHud.shouldUpdateStatsHud(2100L, 100L, "cap 60ms", "cap 50ms"))
    }
}