package com.roxgarden.daily

import com.roxgarden.core.CarnivalSnapshot
import com.roxgarden.core.CarnivalTaskId
import com.roxgarden.core.CarnivalTaskStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit test murni JVM untuk logika pure di [CarnivalScanner] & [CarnivalSnapshot]:
 * helper warna centang hijau, parser rasio `cur/max`, dan normalisasi teks kartu.
 */
class CarnivalScannerTest {

    // ---------- CarnivalSnapshot ----------

    private fun task(
        id: CarnivalTaskId,
        done: Boolean,
        current: Int? = null,
        max: Int? = null,
        remaining: Int = 0
    ) = CarnivalTaskStatus(id, done, current, max, remaining, null, null)

    @Test
    fun snapshot_isTaskDone_trueWhenFlagSet() {
        val snap = CarnivalSnapshot(
            panelOpen = true,
            tasks = mapOf(CarnivalTaskId.MISSION_BOARD to task(CarnivalTaskId.MISSION_BOARD, done = true)),
            dayKey = "2024-01-01",
            scannedAtMs = 0L
        )
        assertTrue(snap.isTaskDone(CarnivalTaskId.MISSION_BOARD))
    }

    @Test
    fun snapshot_isTaskDone_falseWhenMissing() {
        val snap = CarnivalSnapshot(true, emptyMap(), "2024-01-01", 0L)
        assertFalse(snap.isTaskDone(CarnivalTaskId.GUILD_ORDERS))
    }

    @Test
    fun snapshot_remainingFor_returnsTaskRemaining() {
        val snap = CarnivalSnapshot(
            panelOpen = true,
            tasks = mapOf(CarnivalTaskId.GUILD_ORDERS to task(CarnivalTaskId.GUILD_ORDERS, done = false, current = 3, max = 8, remaining = 5)),
            dayKey = "2024-01-01",
            scannedAtMs = 0L
        )
        assertEquals(5, snap.remainingFor(CarnivalTaskId.GUILD_ORDERS))
    }

    @Test
    fun snapshot_remainingFor_usesDefaultWhenTaskMissing() {
        val snap = CarnivalSnapshot(true, emptyMap(), "2024-01-01", 0L)
        assertEquals(10, snap.remainingFor(CarnivalTaskId.MISSION_BOARD))
        assertEquals(8, snap.remainingFor(CarnivalTaskId.GUILD_ORDERS, defaultMax = 8))
    }

    @Test
    fun snapshot_combinedMissionBoardGuildOrdersAndCoc() {
        val snap = CarnivalSnapshot(
            panelOpen = true,
            tasks = mapOf(
                CarnivalTaskId.MISSION_BOARD to task(CarnivalTaskId.MISSION_BOARD, done = true, current = 10, max = 10, remaining = 0),
                CarnivalTaskId.GUILD_ORDERS to task(CarnivalTaskId.GUILD_ORDERS, done = false, current = 3, max = 8, remaining = 5),
                CarnivalTaskId.CHAMBER_OF_COMMERCE to task(CarnivalTaskId.CHAMBER_OF_COMMERCE, done = false, current = 0, max = 10, remaining = 10)
            ),
            dayKey = "2024-01-01",
            scannedAtMs = 123L
        )
        assertTrue(snap.isTaskDone(CarnivalTaskId.MISSION_BOARD))
        assertFalse(snap.isTaskDone(CarnivalTaskId.GUILD_ORDERS))
        assertFalse(snap.isTaskDone(CarnivalTaskId.CHAMBER_OF_COMMERCE))
        assertEquals(0, snap.remainingFor(CarnivalTaskId.MISSION_BOARD))
        assertEquals(5, snap.remainingFor(CarnivalTaskId.GUILD_ORDERS))
        assertEquals(10, snap.remainingFor(CarnivalTaskId.CHAMBER_OF_COMMERCE))
        assertEquals("2024-01-01", snap.dayKey)
        assertEquals(123L, snap.scannedAtMs)
    }

    @Test
    fun snapshot_closedPanel_hasNoTasks() {
        val snap = CarnivalSnapshot(false, emptyMap(), "2024-01-01", 0L)
        assertFalse(snap.panelOpen)
        assertTrue(snap.tasks.isEmpty())
        assertFalse(snap.isTaskDone(CarnivalTaskId.MISSION_BOARD))
    }

    // ---------- Parser rasio (FRAC_REGEX + validasi yang sama dengan scanner) ----------

    /** Meniru validasi rasio yang dipakai scanner: max 1..20 dan cur 0..max. */
    private fun parseRatio(raw: String): Pair<Int, Int>? {
        val m = CarnivalScanner.FRAC_REGEX.find(raw) ?: return null
        val c = m.groupValues[1].toIntOrNull()
        val mx = m.groupValues[2].toIntOrNull()
        if (c != null && mx != null && mx in 1..20 && c in 0..mx) return c to mx
        return null
    }

    @Test
    fun fracRegex_parsesZeroOverTen() {
        assertEquals(0 to 10, parseRatio("0/10"))
    }

    @Test
    fun fracRegex_parsesTenOverTen() {
        assertEquals(10 to 10, parseRatio("10/10"))
    }

    @Test
    fun fracRegex_parsesThreeOverEight() {
        assertEquals(3 to 8, parseRatio("3/8"))
    }

    @Test
    fun fracRegex_parsesWhitespaceAndParentheses() {
        assertEquals(0 to 8, parseRatio("(0/8)"))
        assertEquals(2 to 8, parseRatio(" 2 / 8 "))
    }

    @Test
    fun fracRegex_rejectsCurrentGreaterThanMax() {
        // cur > max harus ditolak oleh validasi scanner (bukan oleh regex-nya).
        assertNull(parseRatio("12/10"))
        assertNull(parseRatio("9/8"))
    }

    @Test
    fun fracRegex_rejectsRandomTextWithoutRatio() {
        assertNull(parseRatio("Mission Board"))
        assertNull(parseRatio("no numbers here"))
        assertNull(parseRatio(""))
    }

    @Test
    fun fracRegex_rejectsMaxAboveTwenty() {
        assertNull(parseRatio("5/21"))
    }

    // ---------- Helper pure lain ----------

    @Test
    fun norm_lowercasesAndStripsNonAlphanumerics() {
        val scanner = CarnivalScanner(
            capture = { null },
            tap = { _, _ -> },
            ocrProvider = { null },
            loadAsset = { null },
            hud = {},
            closePanels = { }
        )
        assertEquals("missionboard", scanner.norm("Mission Board"))
        assertEquals("guildorders", scanner.norm("GUILD ORDERS!"))
        assertEquals("chamberofcommerce", scanner.norm("Chamber of Commerce"))
        assertEquals("", scanner.norm("..."))
    }

    @Test
    fun computeVividGreenRatio_allGreenPixels() {
        val w = 4; val h = 4
        val green = 0x00FF00.toInt()
        val ratio = CarnivalScanner.computeVividGreenRatio(IntArray(w * h) { green }, w, h, 0, 0, w, h)
        assertEquals(1.0, ratio, 1e-9)
    }

    @Test
    fun computeVividGreenRatio_noGreenPixels() {
        val w = 4; val h = 4
        val white = 0x00FFFFFF.toInt()
        val ratio = CarnivalScanner.computeVividGreenRatio(IntArray(w * h) { white }, w, h, 0, 0, w, h)
        assertEquals(0.0, ratio, 1e-9)
    }

    @Test
    fun computeVividGreenRatio_halfGreen() {
        val w = 2; val h = 2
        val green = 0x00FF00.toInt()
        val pixels = intArrayOf(green, 0x00FFFFFF.toInt(), 0x00FFFFFF.toInt(), 0x00FFFFFF.toInt())
        val ratio = CarnivalScanner.computeVividGreenRatio(pixels, w, h, 0, 0, w, h)
        assertEquals(0.25, ratio, 1e-9)
    }

    @Test
    fun computeVividGreenRatio_invalidRectReturnsZero() {
        val pixels = IntArray(4) { 0x00FF00.toInt() }
        assertEquals(0.0, CarnivalScanner.computeVividGreenRatio(pixels, 0, 0, 0, 0, 0, 0), 1e-9)
        assertEquals(0.0, CarnivalScanner.computeVividGreenRatio(pixels, 2, 2, 5, 5, 5, 5), 1e-9)
    }

    @Test
    fun computeVividGreenRatio_clampsRectToImage() {
        val w = 2; val h = 2
        val green = 0x00FF00.toInt()
        // Rect di luar gambar di-clamp → area kosong → 0.0
        val ratio = CarnivalScanner.computeVividGreenRatio(IntArray(w * h) { green }, w, h, 3, 3, 4, 4)
        assertEquals(0.0, ratio, 1e-9)
        assertNotNull(CarnivalTaskId.MISSION_BOARD.label)
    }
}