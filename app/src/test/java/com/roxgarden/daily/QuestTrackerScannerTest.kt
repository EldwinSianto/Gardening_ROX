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
}
