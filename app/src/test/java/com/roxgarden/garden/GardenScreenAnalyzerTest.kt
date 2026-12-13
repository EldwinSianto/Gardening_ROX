package com.roxgarden.garden

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GardenScreenAnalyzerTest {

    // 1. isG1Window
    @Test
    fun isG1Window_evenHourMinutes1To39_true() {
        assertTrue(GardenScreenAnalyzer.isG1Window(10, 1))
        assertTrue(GardenScreenAnalyzer.isG1Window(10, 39))
        assertTrue(GardenScreenAnalyzer.isG1Window(0, 20))
    }

    @Test
    fun isG1Window_evenHourMinute0Or40To59_false() {
        assertFalse(GardenScreenAnalyzer.isG1Window(10, 0))
        assertFalse(GardenScreenAnalyzer.isG1Window(10, 40))
        assertFalse(GardenScreenAnalyzer.isG1Window(10, 59))
    }

    @Test
    fun isG1Window_oddHour_false() {
        assertFalse(GardenScreenAnalyzer.isG1Window(11, 15))
        assertFalse(GardenScreenAnalyzer.isG1Window(13, 1))
    }

    // 2. shouldSampleAudit
    @Test
    fun shouldSampleAudit_defaultSampling() {
        assertTrue(GardenScreenAnalyzer.shouldSampleAudit(1))
        assertTrue(GardenScreenAnalyzer.shouldSampleAudit(11))
        assertTrue(GardenScreenAnalyzer.shouldSampleAudit(21))
        for (n in 2..10) assertFalse("call $n should not sample", GardenScreenAnalyzer.shouldSampleAudit(n))
        for (n in 12..20) assertFalse("call $n should not sample", GardenScreenAnalyzer.shouldSampleAudit(n))
    }

    // 3. isObtainedToast
    @Test
    fun isObtainedToast_true() {
        assertTrue(GardenScreenAnalyzer.isObtainedToast("obtained dark olive x1"))
        assertTrue(GardenScreenAnalyzer.isObtainedToast("diperoleh item"))
        assertTrue(GardenScreenAnalyzer.isObtainedToast("didapat 1"))
    }

    @Test
    fun isObtainedToast_false() {
        assertFalse(GardenScreenAnalyzer.isObtainedToast("gardening ready"))
        assertFalse(GardenScreenAnalyzer.isObtainedToast("cannot garden"))
    }

    // 4. isNoGardenToast
    @Test
    fun isNoGardenToast_true() {
        assertTrue(GardenScreenAnalyzer.isNoGardenToast("plant is not fully grown"))
        assertTrue(GardenScreenAnalyzer.isNoGardenToast("cannot garden! 9s remaining"))
        assertTrue(GardenScreenAnalyzer.isNoGardenToast("insufficient stamina"))
        assertTrue(GardenScreenAnalyzer.isNoGardenToast("will not grow in the current period"))
    }

    @Test
    fun isNoGardenToast_false() {
        assertFalse(GardenScreenAnalyzer.isNoGardenToast("obtained dark olive x1"))
        assertFalse(GardenScreenAnalyzer.isNoGardenToast("gardening"))
    }

    // 5. parseMaturitySeconds & parseCannotGardenSeconds
    @Test
    fun parseMaturitySeconds_cases() {
        org.junit.Assert.assertEquals(25, GardenScreenAnalyzer.parseMaturitySeconds("until maturity 25s"))
        org.junit.Assert.assertEquals(0, GardenScreenAnalyzer.parseMaturitySeconds("maturity 300s"))
        org.junit.Assert.assertEquals(0, GardenScreenAnalyzer.parseMaturitySeconds("no number"))
    }

    @Test
    fun parseCannotGardenSeconds_cases() {
        org.junit.Assert.assertEquals(9, GardenScreenAnalyzer.parseCannotGardenSeconds("cannot garden 9s"))
        org.junit.Assert.assertEquals(60, GardenScreenAnalyzer.parseCannotGardenSeconds("cannot garden"))
        org.junit.Assert.assertEquals(60, GardenScreenAnalyzer.parseCannotGardenSeconds("cannot garden 120s"))
    }
}