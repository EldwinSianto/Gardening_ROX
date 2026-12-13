package com.roxgarden.io

import org.junit.Assert.assertEquals
import org.junit.Test

class TouchDispatcherTest {

    // ── mapCoord ──────────────────────────────────────────────────────────────

    @Test
    fun mapCoord_oneToOne_returnsSameValue() {
        // 1280x720 -> 1280x720: faktor 1, tanpa perubahan
        assertEquals(640f, TouchDispatcher.mapCoord(640f, 1280f, 1280), 0.0001f)
        assertEquals(360f, TouchDispatcher.mapCoord(360f, 720f, 720), 0.0001f)
        assertEquals(0f, TouchDispatcher.mapCoord(0f, 1280f, 1280), 0.0001f)
        assertEquals(1280f, TouchDispatcher.mapCoord(1280f, 1280f, 1280), 0.0001f)
    }

    @Test
    fun mapCoord_scaledTo1920x1080() {
        // kanonik 1280x720 -> real 1920x1080 (faktor 1.5)
        assertEquals(960f, TouchDispatcher.mapCoord(640f, 1920f, 1280), 0.0001f)
        assertEquals(540f, TouchDispatcher.mapCoord(360f, 1080f, 720), 0.0001f)
        assertEquals(1920f, TouchDispatcher.mapCoord(1280f, 1920f, 1280), 0.0001f)
        assertEquals(1080f, TouchDispatcher.mapCoord(720f, 1080f, 720), 0.0001f)
    }

    @Test
    fun mapCoord_scaledTo2560x1440() {
        // kanonik 1280x720 -> real 2560x1440 (faktor 2.0)
        assertEquals(1280f, TouchDispatcher.mapCoord(640f, 2560f, 1280), 0.0001f)
        assertEquals(720f, TouchDispatcher.mapCoord(360f, 1440f, 720), 0.0001f)
        assertEquals(2560f, TouchDispatcher.mapCoord(1280f, 2560f, 1280), 0.0001f)
        assertEquals(1440f, TouchDispatcher.mapCoord(720f, 1440f, 720), 0.0001f)
    }

    @Test
    fun mapCoord_nonPositiveCanonDim_returnsCoordUnchanged() {
        // Guard: canonDim <= 0 → koordinat dikembalikan apa adanya (tanpa pembagian nol)
        assertEquals(123f, TouchDispatcher.mapCoord(123f, 1920f, 0), 0.0001f)
        assertEquals(456f, TouchDispatcher.mapCoord(456f, 1080f, -1), 0.0001f)
        assertEquals(0f, TouchDispatcher.mapCoord(0f, 1920f, 0), 0.0001f)
    }

    // ── computeGapWaitMs ──────────────────────────────────────────────────────

    @Test
    fun computeGapWaitMs_elapsedLessThanMinGap_returnsRemaining() {
        // elapsed 40ms < 100ms → sisa 60ms
        assertEquals(60L, TouchDispatcher.computeGapWaitMs(1000L, 960L))
        // elapsed 0ms → penuh 100ms
        assertEquals(100L, TouchDispatcher.computeGapWaitMs(1000L, 1000L))
    }

    @Test
    fun computeGapWaitMs_elapsedExactlyMinGap_returnsZero() {
        // elapsed tepat 100ms → 0
        assertEquals(0L, TouchDispatcher.computeGapWaitMs(1100L, 1000L))
    }

    @Test
    fun computeGapWaitMs_elapsedMoreThanMinGap_returnsZeroNotNegative() {
        // elapsed 250ms > 100ms → coerceAtLeast(0) → 0 (tidak pernah negatif)
        assertEquals(0L, TouchDispatcher.computeGapWaitMs(1250L, 1000L))
        assertEquals(0L, TouchDispatcher.computeGapWaitMs(999999L, 1000L))
    }

    @Test
    fun computeGapWaitMs_customMinGap() {
        assertEquals(50L, TouchDispatcher.computeGapWaitMs(1000L, 980L, minGapMs = 70L))
        assertEquals(0L, TouchDispatcher.computeGapWaitMs(1000L, 900L, minGapMs = 70L))
    }
}