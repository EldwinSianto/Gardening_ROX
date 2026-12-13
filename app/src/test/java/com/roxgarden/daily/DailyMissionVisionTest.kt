package com.roxgarden.daily

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Unit test murni JVM untuk fungsi pure di DailyMissionVision.companion.
 * Tanpa Robolectric — hanya menguji logika yang tidak menyentuh android.*.
 */
class DailyMissionVisionTest {

    // ---- norm() ----

    @Test
    fun norm_lowercasesAndKeepsLettersDigits() {
        assertEquals("gonow", DailyMissionVision.norm("Go Now"))
    }

    @Test
    fun norm_stripsPunctuationAndSpaces() {
        assertEquals("handovermysteriouspackage", DailyMissionVision.norm("Hand Over Mysterious Package!"))
    }

    @Test
    fun norm_emptyStringStaysEmpty() {
        assertEquals("", DailyMissionVision.norm(""))
    }

    @Test
    fun norm_keepsDigitsAndDropsSymbols() {
        assertEquals("020", DailyMissionVision.norm("0/20"))
        assertEquals("killroween020", DailyMissionVision.norm("Kill Roween 0/20"))
    }

    // ---- patchMeanDiff() ----

    @Test
    fun patchMeanDiff_identicalPatchesIsZero() {
        val a = intArrayOf(0xFF00FF00.toInt(), 0xFF123456.toInt(), 0xFFABCDEF.toInt())
        assertEquals(0.0, DailyMissionVision.patchMeanDiff(a, a), 1e-9)
    }

    @Test
    fun patchMeanDiff_emptyArraysIsZero() {
        assertEquals(0.0, DailyMissionVision.patchMeanDiff(IntArray(0), IntArray(0)), 1e-9)
    }

    @Test
    fun patchMeanDiff_oneEmptyArrayIsZero() {
        assertEquals(0.0, DailyMissionVision.patchMeanDiff(IntArray(0), intArrayOf(0xFF000000.toInt())), 1e-9)
    }

    @Test
    fun patchMeanDiff_differentLengthsUsesShorterPrefix() {
        // Differensi hanya di elemen ke-2 (di luar prefix panjang 1) -> prefix identik -> 0.0
        val a = intArrayOf(0xFF102030.toInt(), 0xFFFFFFFF.toInt())
        val b = intArrayOf(0xFF102030.toInt())
        assertEquals(0.0, DailyMissionVision.patchMeanDiff(a, b), 1e-9)
    }

    @Test
    fun patchMeanDiff_computesMeanChannelDifference() {
        // Beda merah 30, hijau 60, biru 90 pada satu piksel -> (30+60+90)/3 = 60.0
        val a = intArrayOf(0xFF000000.toInt())
        val b = intArrayOf(0xFF1C3C5A.toInt()) // r=0x1C=28? -> pakai delta eksplisit di bawah
        // Hitung eksplisit: a=(0,0,0), b=(0x1C,0x3C,0x5A)=(28,60,90) -> (28+60+90)/3
        val expected = (28 + 60 + 90) / 3.0
        assertEquals(expected, DailyMissionVision.patchMeanDiff(a, b), 1e-9)
    }

    @Test
    fun patchMeanDiff_averagesAcrossMultiplePixels() {
        // Piksel 1: beda total 30 (10 per kanal). Piksel 2: identik.
        // Rata-rata = (10+10+10 + 0+0+0) / (2*3) = 5.0
        val a = intArrayOf(0xFF000000.toInt(), 0xFF112233.toInt())
        val b = intArrayOf(0xFF0A0A0A.toInt(), 0xFF112233.toInt())
        assertEquals(5.0, DailyMissionVision.patchMeanDiff(a, b), 1e-9)
    }

    @Test
    fun patchMeanDiff_isSymmetric() {
        val a = intArrayOf(0xFF010203.toInt(), 0xFF040506.toInt())
        val b = intArrayOf(0xFF0B0C0D.toInt(), 0xFF000000.toInt())
        assertEquals(DailyMissionVision.patchMeanDiff(a, b), DailyMissionVision.patchMeanDiff(b, a), 1e-9)
    }

    @Test
    fun patchMeanDiff_alphaChannelIsIgnored() {
        // Hanya alpha yang berbeda -> diff harus 0 (fungsi hanya membaca RGB).
        val a = intArrayOf(0x00112233)
        val b = intArrayOf(0xFF112233.toInt())
        assertEquals(0.0, DailyMissionVision.patchMeanDiff(a, b), 1e-9)
    }
}