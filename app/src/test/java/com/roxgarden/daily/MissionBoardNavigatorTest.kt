package com.roxgarden.daily

import org.junit.Assert.assertEquals
import org.junit.Test

class MissionBoardNavigatorTest {

    // ---- parseRemaining ----

    @Test
    fun parseRemaining_zeroDone_returnsTotal() {
        assertEquals(10, MissionBoardNavigator.parseRemaining("0/10"))
    }

    @Test
    fun parseRemaining_partialDone_returnsRemaining() {
        assertEquals(7, MissionBoardNavigator.parseRemaining("3/10"))
    }

    @Test
    fun parseRemaining_allDone_returnsZero() {
        assertEquals(0, MissionBoardNavigator.parseRemaining("10/10"))
    }

    @Test
    fun parseRemaining_parenthesizedCounter_returnsRemaining() {
        assertEquals(4, MissionBoardNavigator.parseRemaining("(6/10)"))
    }

    @Test
    fun parseRemaining_spacesAroundSlash_returnsRemaining() {
        assertEquals(6, MissionBoardNavigator.parseRemaining(" 2 / 8 "))
    }

    @Test
    fun parseRemaining_null_returnsMinusOne() {
        assertEquals(-1, MissionBoardNavigator.parseRemaining(null))
    }

    @Test
    fun parseRemaining_emptyString_returnsMinusOne() {
        assertEquals(-1, MissionBoardNavigator.parseRemaining(""))
    }

    @Test
    fun parseRemaining_noCounterPattern_returnsMinusOne() {
        assertEquals(-1, MissionBoardNavigator.parseRemaining("Mission Board"))
    }

    @Test
    fun parseRemaining_doneGreaterThanTotal_returnsMinusOne() {
        assertEquals(-1, MissionBoardNavigator.parseRemaining("12/10"))
    }

    @Test
    fun parseRemaining_zeroTotal_returnsMinusOne() {
        assertEquals(-1, MissionBoardNavigator.parseRemaining("0/0"))
    }

    @Test
    fun parseRemaining_totalAboveTwenty_returnsMinusOne() {
        assertEquals(-1, MissionBoardNavigator.parseRemaining("5/21"))
    }

    @Test
    fun parseRemaining_ocrGarbageDigits_returnsMinusOne() {
        assertEquals(-1, MissionBoardNavigator.parseRemaining("6110"))
    }

    // ---- computeMissionsRemaining ----

    @Test
    fun computeMissionsRemaining_nullStatus_returnsFallback() {
        assertEquals(10, MissionBoardNavigator.computeMissionsRemaining(null))
    }

    @Test
    fun computeMissionsRemaining_panelOpenWithCheckmark_returnsZero() {
        val status = MissionBoardNavigator.BoardStatus(panelOpen = true, checkmark = true, counter = null)
        assertEquals(0, MissionBoardNavigator.computeMissionsRemaining(status))
    }

    @Test
    fun computeMissionsRemaining_counterAllDone_returnsZero() {
        val status = MissionBoardNavigator.BoardStatus(panelOpen = true, checkmark = false, counter = "(10/10)")
        assertEquals(0, MissionBoardNavigator.computeMissionsRemaining(status))
    }

    @Test
    fun computeMissionsRemaining_counterPartial_returnsRemaining() {
        val status = MissionBoardNavigator.BoardStatus(panelOpen = true, checkmark = false, counter = "(6/10)")
        assertEquals(4, MissionBoardNavigator.computeMissionsRemaining(status))
    }

    @Test
    fun computeMissionsRemaining_panelClosedWithCheckmark_returnsFallback() {
        val status = MissionBoardNavigator.BoardStatus(panelOpen = false, checkmark = true, counter = null)
        assertEquals(10, MissionBoardNavigator.computeMissionsRemaining(status))
    }

    @Test
    fun computeMissionsRemaining_panelOpenNoSignals_returnsFallback() {
        val status = MissionBoardNavigator.BoardStatus(panelOpen = true, checkmark = false, counter = null)
        assertEquals(10, MissionBoardNavigator.computeMissionsRemaining(status))
    }

    @Test
    fun computeMissionsRemaining_remainingAboveFallback_returnsFallback() {
        val status = MissionBoardNavigator.BoardStatus(panelOpen = true, checkmark = false, counter = "2/10")
        assertEquals(5, MissionBoardNavigator.computeMissionsRemaining(status, fallback = 5))
    }

    @Test
    fun computeMissionsRemaining_remainingWithinFallback_returnsRemaining() {
        val status = MissionBoardNavigator.BoardStatus(panelOpen = true, checkmark = false, counter = "7/10")
        assertEquals(3, MissionBoardNavigator.computeMissionsRemaining(status, fallback = 5))
    }

    // ---- decideCarnivalToolbarAction ----

    @Test
    fun decideCarnivalToolbarAction_toolbarLabelsReturnTapDirectly() {
        assertEquals(
            MissionBoardNavigator.ToolbarAction.TAP_CARNIVAL_DIRECTLY,
            MissionBoardNavigator.decideCarnivalToolbarAction("mvp top up kingdom pass")
        )
        assertEquals(
            MissionBoardNavigator.ToolbarAction.TAP_CARNIVAL_DIRECTLY,
            MissionBoardNavigator.decideCarnivalToolbarAction("exchange center season")
        )
    }

    @Test
    fun decideCarnivalToolbarAction_noToolbarLabelsReturnOpenThenTap() {
        assertEquals(
            MissionBoardNavigator.ToolbarAction.OPEN_TOOLBAR_THEN_TAP,
            MissionBoardNavigator.decideCarnivalToolbarAction("rachel ch 1 quest party")
        )
        // Kata "season" sendirian di banner berita world news TIDAK boleh dianggap
        // toolbar terbuka (toolbar bisa sedang terlipat).
        assertEquals(
            MissionBoardNavigator.ToolbarAction.OPEN_TOOLBAR_THEN_TAP,
            MissionBoardNavigator.decideCarnivalToolbarAction("world news: new season event begins")
        )
    }
}