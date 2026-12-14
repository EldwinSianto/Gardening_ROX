package com.roxgarden.daily

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QuestTrackerScannerTest {

    @Test
    fun extractEntryKey_returnsNormalizedWhenLongerThanFive() {
        assertEquals("dailykillroween", QuestTrackerScanner.extractEntryKey("[Daily] Kill Roween"))
    }

    @Test
    fun extractEntryKey_returnsNullWhenOnlyShortTag() {
        assertNull(QuestTrackerScanner.extractEntryKey("[Daily]"))
        assertNull(QuestTrackerScanner.extractEntryKey("abc"))
        assertNull(QuestTrackerScanner.extractEntryKey(""))
    }

    @Test
    fun isDailyTag_matchesBracketedOrPlainCaseInsensitive() {
        assertTrue(QuestTrackerScanner.isDailyTag("[Daily] Deliver item"))
        assertTrue(QuestTrackerScanner.isDailyTag("DAILY quest"))
        assertFalse(QuestTrackerScanner.isDailyTag("[Main] A Folk Remedy"))
        assertFalse(QuestTrackerScanner.isDailyTag("[Side] Tutorial"))
    }

    @Test
    fun looksLikeNonQuestTab_returnsTrueForNonQuestTexts() {
        assertTrue(QuestTrackerScanner.looksLikeNonQuestTab(listOf("TobatGaes", "145")))
    }

    @Test
    fun looksLikeNonQuestTab_returnsFalseForQuestTexts() {
        assertFalse(QuestTrackerScanner.looksLikeNonQuestTab(listOf("[Main] One Final Wish", "Talk to Lorraine")))
    }

    @Test
    fun looksLikeNonQuestTab_returnsFalseForEmptyList() {
        assertFalse(QuestTrackerScanner.looksLikeNonQuestTab(emptyList()))
    }

    @Test
    fun trackerOcrRoi_enclosesTrackerBandAndSavesScreenArea() {
        val roi = QuestTrackerScanner.TRACKER_OCR_ROI
        assertTrue("leftFrac too far right", roi.leftFrac <= 0.03f)
        assertTrue("rightFrac too far left", roi.rightFrac >= 0.26f)
        assertTrue("topFrac too far down", roi.topFrac <= 0.20f)
        assertTrue("bottomFrac too far up", roi.bottomFrac >= 0.62f)
        val areaFrac = (roi.rightFrac - roi.leftFrac) * (roi.bottomFrac - roi.topFrac)
        assertTrue("ROI area should be < 0.20 of full screen, was $areaFrac", areaFrac < 0.20f)
    }

    @Test
    fun shouldStopTrackerScroll_stopsOnDuplicateOrRepeatedEmptyReads() {
        assertFalse(QuestTrackerScanner.shouldStopTrackerScroll("abc", "def", 0))
        assertTrue(QuestTrackerScanner.shouldStopTrackerScroll("abc", "abc", 0))
        assertFalse(QuestTrackerScanner.shouldStopTrackerScroll("", "", 1))
        assertTrue(QuestTrackerScanner.shouldStopTrackerScroll("", "", 2))
    }
}
