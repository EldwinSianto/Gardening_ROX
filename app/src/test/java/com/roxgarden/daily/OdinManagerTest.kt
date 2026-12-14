package com.roxgarden.daily

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit test murni JVM untuk logika pure di [OdinManager]:
 * ambang stamina penuh, parser pecahan stamina, dan parser angka Odin.
 */
class OdinManagerTest {

    private fun manager(): OdinManager = OdinManager(
        capture = { null },
        tap = { _, _ -> },
        ocrProvider = { null },
        loadAsset = { null },
        hud = {},
        checkCaptcha = { false },
        isCaptchaActive = { false },
        closePanels = { },
        markActivity = {}
    )

    // ---------- isStaminaFull ----------

    @Test
    fun isStaminaFull_exactlyAtMarginBoundary() {
        // max=2000, margin=100 → batas 1900; tepat di batas dianggap penuh.
        assertTrue(OdinManager.isStaminaFull(1900, 2000))
    }

    @Test
    fun isStaminaFull_justBelowMarginBoundary() {
        assertFalse(OdinManager.isStaminaFull(1899, 2000))
    }

    @Test
    fun isStaminaFull_currentAboveMax() {
        assertTrue(OdinManager.isStaminaFull(2001, 2000))
    }

    @Test
    fun isStaminaFull_zeroMaxClampsToAtLeastOne() {
        // (max - margin).coerceAtLeast(1) → cur >= 1 dianggap penuh.
        assertTrue(OdinManager.isStaminaFull(1, 0))
        assertFalse(OdinManager.isStaminaFull(0, 0))
    }

    @Test
    fun isStaminaFull_negativeMax() {
        assertTrue(OdinManager.isStaminaFull(1, -50))
        assertFalse(OdinManager.isStaminaFull(0, -50))
    }

    @Test
    fun isStaminaFull_customMargin() {
        assertTrue(OdinManager.isStaminaFull(1950, 2000, margin = 50))
        assertFalse(OdinManager.isStaminaFull(1949, 2000, margin = 50))
    }

    @Test
    fun odinConstants_areConsistent() {
        assertEquals(8400, OdinManager.ODIN_HIGH_THRESHOLD)
        assertEquals(10000, OdinManager.ODIN_MAX)
        assertEquals(100, OdinManager.STAMINA_FULL_MARGIN)
        assertEquals(10, OdinManager.STAMINA_EMPTY_THRESHOLD)
        assertEquals(10, OdinManager.ODIN_MIN_FOR_BURN)
    }

    // ---------- parseStaminaFraction ----------

    @Test
    fun parseStamina_validFractionWithMultipleOfFiveHundredMax() {
        assertEquals(1500 to 2000, manager().parseStaminaFraction("1500/2000", allowAnyMax = false))
    }

    @Test
    fun parseStamina_leadingOReplacedByZero() {
        // OCR sering membaca "0" sebagai "O" → "O/4000" harus jadi 0/4000.
        assertEquals(0 to 4000, manager().parseStaminaFraction("O/4000", allowAnyMax = false))
        assertEquals(0 to 4000, manager().parseStaminaFraction("o / 4000", allowAnyMax = false))
    }

    @Test
    fun parseStamina_whitespaceAroundSlash() {
        assertEquals(100 to 1000, manager().parseStaminaFraction("100 / 1000", allowAnyMax = false))
    }

    @Test
    fun parseStamina_rejectsCurrentAboveMax() {
        assertNull(manager().parseStaminaFraction("2500/2000", allowAnyMax = true))
    }

    @Test
    fun parseStamina_rejectsMaxBelowThousand() {
        assertNull(manager().parseStaminaFraction("5/100", allowAnyMax = true))
    }

    @Test
    fun parseStamina_rejectsNonMultipleOfFiveHundredWhenStrict() {
        assertNull(manager().parseStaminaFraction("100/1200", allowAnyMax = false))
        // Tapi dengan allowAnyMax=true, max bukan kelipatan 500 diterima.
        assertEquals(100 to 1200, manager().parseStaminaFraction("100/1200", allowAnyMax = true))
    }

    @Test
    fun parseStamina_emptyOrRandomTextReturnsNull() {
        assertNull(manager().parseStaminaFraction("", allowAnyMax = true))
        assertNull(manager().parseStaminaFraction("Stamina", allowAnyMax = true))
        assertNull(manager().parseStaminaFraction("no ratio here", allowAnyMax = false))
    }

    @Test
    fun parseStamina_maxAboveTenThousandRejected() {
        assertNull(manager().parseStaminaFraction("100/10001", allowAnyMax = true))
    }

    // ---------- Parser angka Odin (logika yang sama dengan readTopLeftHudFromBitmap) ----------

    /** Meniru ekstraksi angka Odin: filter digit lalu validasi 0..ODIN_MAX. */
    private fun parseOdinNumber(raw: String): Int? {
        val digits = raw.filter { it.isDigit() }
        val value = digits.toIntOrNull()
        return if (value != null && value in 0..OdinManager.ODIN_MAX) value else null
    }

    @Test
    fun parseOdin_plainNumber() {
        assertEquals(9329, parseOdinNumber("9329"))
        assertEquals(10000, parseOdinNumber("10000"))
        assertEquals(0, parseOdinNumber("0"))
    }

    @Test
    fun parseOdin_numberWithNoiseCharacters() {
        assertEquals(9329, parseOdinNumber("9,329"))
        assertEquals(9329, parseOdinNumber(" 9 3 2 9 "))
        assertEquals(9329, parseOdinNumber("Odin: 9329"))
    }

    @Test
    fun parseOdin_rejectsValueAboveMax() {
        assertNull(parseOdinNumber("999999"))
    }

    @Test
    fun parseOdin_rejectsTextWithoutDigits() {
        assertNull(parseOdinNumber("Odin"))
        assertNull(parseOdinNumber(""))
    }

    @Test
    fun staminaFracRegex_matchesPlainFraction() {
        val m = OdinManager.STAMINA_FRAC_REGEX.find("1500/2000")
        assertEquals("1500", m?.groupValues?.get(1))
        assertEquals("2000", m?.groupValues?.get(2))
    }

    @Test
    fun leadingOSlashRegex_onlyMatchesBeforeSlash() {
        assertEquals("0/4000", OdinManager.LEADING_O_SLASH_REGEX.replace("O/4000", "0"))
        // Huruf 'o' yang tidak diikuti '/' tidak diganti.
        assertEquals("Odin", OdinManager.LEADING_O_SLASH_REGEX.replace("Odin", "0"))
    }

    // ---------- shouldCheckDeathResurrectOcr (Task 3: hemat OCR saat HUD hidup) ----------

    @Test
    fun shouldCheckDeathResurrectOcr_skippedWhenHudHpBarVisible() {
        // Bar HP hijau terlihat -> karakter terbukti hidup, OCR "Resurrect" tidak perlu.
        assertFalse(OdinManager.shouldCheckDeathResurrectOcr(true))
    }

    @Test
    fun shouldCheckDeathResurrectOcr_runsWhenHudHpBarMissing() {
        // Tanpa bar HP -> mungkin mati, OCR pojok kanan-bawah wajib dijalankan.
        assertTrue(OdinManager.shouldCheckDeathResurrectOcr(false))
    }

    // ---------- shouldReadHuntHudOdin (Task 3: OCR Odin berkala tiap 4 poll) ----------

    @Test
    fun shouldReadHuntHudOdin_readsFirstPollThenEveryFourth() {
        // Poll pertama selalu dibaca, lalu berkala setiap HUNT_ODIN_OCR_EVERY (=4) poll.
        val expected = mapOf(
            1 to true, 2 to false, 3 to false, 4 to false,
            5 to true, 6 to false, 7 to false, 8 to false,
            9 to true
        )
        expected.forEach { (poll, should) ->
            assertEquals(
                "poll #$poll seharusnya OCR=$should",
                should,
                OdinManager.shouldReadHuntHudOdin(poll)
            )
        }
    }

    @Test
    fun shouldReadHuntHudOdin_customEveryN() {
        // everyN custom tetap membaca poll pertama lalu kelipatannya.
        assertTrue(OdinManager.shouldReadHuntHudOdin(1, everyN = 3))
        assertTrue(OdinManager.shouldReadHuntHudOdin(4, everyN = 3))
        assertFalse(OdinManager.shouldReadHuntHudOdin(5, everyN = 3))
    }

    @Test
    fun shouldCheckDeathResurrectOcr_skipsWhenHpBarVisible() {
        // Jika HP bar terlihat, OCR death/resurrect dilewati.
        assertFalse(OdinManager.shouldCheckDeathResurrectOcr(true))
        assertTrue(OdinManager.shouldCheckDeathResurrectOcr(false))
    }

    @Test
    fun nextArrivePollDelayMs_slowsDownOnlyWhileActivelyPathfinding() {
        // Tidak ada pathfinding → selalu 2.5 detik.
        assertEquals(2500L, OdinManager.nextArrivePollDelayMs(sawPathfinding = false, idleStreak = 0))
        // Sedang pathfinding dan idleStreak == 0 → 4 detik.
        assertEquals(OdinManager.ARRIVE_POLL_PATHFINDING_MS, OdinManager.nextArrivePollDelayMs(sawPathfinding = true, idleStreak = 0))
        // Pathfinding tapi idleStreak > 0 → kembali ke 2.5 detik.
        assertEquals(2500L, OdinManager.nextArrivePollDelayMs(sawPathfinding = true, idleStreak = 1))
    }

    @Test
    fun shouldReadHuntHudOdin_readsFirstPollThenPeriodically() {
        // Poll pertama selalu dibaca, lalu setiap kelipatan everyN (default 4).
        assertTrue(OdinManager.shouldReadHuntHudOdin(1))
        assertFalse(OdinManager.shouldReadHuntHudOdin(2))
        assertFalse(OdinManager.shouldReadHuntHudOdin(3))
        assertFalse(OdinManager.shouldReadHuntHudOdin(4))
        assertTrue(OdinManager.shouldReadHuntHudOdin(5))
        assertFalse(OdinManager.shouldReadHuntHudOdin(6))
        assertFalse(OdinManager.shouldReadHuntHudOdin(7))
        assertFalse(OdinManager.shouldReadHuntHudOdin(8))
        assertTrue(OdinManager.shouldReadHuntHudOdin(9))
    }

    @Test
    fun isYellowGoButtonPixel_distinguishesGoldButtonFromCardBackground() {
        assertTrue(OdinManager.isYellowGoButtonPixel(244, 193, 65))
        assertFalse(OdinManager.isYellowGoButtonPixel(232, 231, 231))
        assertFalse(OdinManager.isYellowGoButtonPixel(168, 187, 216))
        assertFalse(OdinManager.isYellowGoButtonPixel(230, 50, 50))
    }

    @Test
    fun isRecommendedPanelHeaderText_detectsOpenPanelHeader() {
        assertTrue(OdinManager.isRecommendedPanelHeaderText("215030msodinsblessingre145hard"))
        assertTrue(OdinManager.isRecommendedPanelHeaderText("recommendedtrainingpoints"))
        assertFalse(OdinManager.isRecommendedPanelHeaderText("215132ms32847656740news"))
    }

    // ---------- isPathfindingText ----------

    @Test
    fun isPathfindingText_detectsPathfindingVariants() {
        assertTrue(OdinManager.isPathfindingText("pathfinding"))
        assertTrue(OdinManager.isPathfindingText("pathfind"))
        assertTrue(OdinManager.isPathfindingText("autopath"))
        assertTrue(OdinManager.isPathfindingText("path fnding"))
        assertFalse(OdinManager.isPathfindingText("battle"))
        assertFalse(OdinManager.isPathfindingText(""))
    }

    // ---------- computeMinimapChangedRatio ----------

    @Test
    fun computeMinimapChangedRatio_identicalArraysReturnsZero() {
        val lum = intArrayOf(100, 150, 200, 50)
        assertEquals(0f, OdinManager.computeMinimapChangedRatio(lum, lum), 0.001f)
    }

    @Test
    fun computeMinimapChangedRatio_allChangedReturnsOne() {
        val prev = intArrayOf(0, 0, 0, 0)
        val cur = intArrayOf(100, 100, 100, 100)
        assertEquals(1f, OdinManager.computeMinimapChangedRatio(prev, cur), 0.001f)
    }

    @Test
    fun computeMinimapChangedRatio_emptyArraysReturnsZero() {
        assertEquals(0f, OdinManager.computeMinimapChangedRatio(IntArray(0), IntArray(0)), 0.001f)
    }

    @Test
    fun computeMinimapChangedRatio_partialChange() {
        val prev = intArrayOf(0, 0, 0, 0)
        val cur = intArrayOf(100, 0, 0, 0)
        // 1 out of 4 changed = 0.25
        assertEquals(0.25f, OdinManager.computeMinimapChangedRatio(prev, cur), 0.001f)
    }

    // ---------- evaluateArrivePoll ----------

    @Test
    fun evaluateArrivePoll_loadingOverridesAutoFightOn() {
        // LOADING_OR_OFF_HUD harus mengalahkan autoFightOn
        assertEquals(
            OdinManager.Companion.ArrivePollOutcome.LOADING_OR_OFF_HUD,
            OdinManager.evaluateArrivePoll(
                autoFightOn = true,
                hasHudHpBar = false,
                isLoadingOrDark = true,
                pathfindingVisible = false,
                minimapChangedRatio = 0f
            )
        )
    }

    @Test
    fun evaluateArrivePoll_minimapMovingPreventsIdle() {
        // Ratio >= 0.14f harus MINIMAP_MOVING, bukan IDLE
        assertEquals(
            OdinManager.Companion.ArrivePollOutcome.MINIMAP_MOVING,
            OdinManager.evaluateArrivePoll(
                autoFightOn = false,
                hasHudHpBar = true,
                isLoadingOrDark = false,
                pathfindingVisible = false,
                minimapChangedRatio = 0.14f
            )
        )
    }

    @Test
    fun evaluateArrivePoll_idleWhenLowRatio() {
        // Diam dengan rasio rendah (0.02f) harus menghasilkan IDLE
        assertEquals(
            OdinManager.Companion.ArrivePollOutcome.IDLE,
            OdinManager.evaluateArrivePoll(
                autoFightOn = false,
                hasHudHpBar = true,
                isLoadingOrDark = false,
                pathfindingVisible = false,
                minimapChangedRatio = 0.02f
            )
        )
    }

    @Test
    fun evaluateArrivePoll_autoFightOnWhenHudVisible() {
        assertEquals(
            OdinManager.Companion.ArrivePollOutcome.AUTO_FIGHT_ON,
            OdinManager.evaluateArrivePoll(
                autoFightOn = true,
                hasHudHpBar = true,
                isLoadingOrDark = false,
                pathfindingVisible = false,
                minimapChangedRatio = 0f
            )
        )
    }

    @Test
    fun evaluateArrivePoll_pathfindingWhenVisible() {
        assertEquals(
            OdinManager.Companion.ArrivePollOutcome.PATHFINDING,
            OdinManager.evaluateArrivePoll(
                autoFightOn = false,
                hasHudHpBar = true,
                isLoadingOrDark = false,
                pathfindingVisible = true,
                minimapChangedRatio = 0f
            )
        )
    }
}