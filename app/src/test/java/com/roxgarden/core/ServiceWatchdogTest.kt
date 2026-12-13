package com.roxgarden.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ServiceWatchdogTest {

    private val threshold = 5 * 60_000L

    private fun watchdog() = ServiceWatchdog(
        stuckThresholdMs = threshold,
        tag = "TEST",
        setGardenPaused = {},
        removeLoopCallbacks = {},
        launchRecovery = {},
        getLoopGeneration = { 0L },
        bumpLoopGeneration = { 0L },
        cancelAuxJob = {},
        isRunning = { false },
        repostLoop = { _, _ -> },
        reloadPlantSelection = {},
        resolveRecoveryTarget = { null },
        navigateToTarget = { false },
        onRecoverySuccess = {},
        onRecoveryFailure = {}
    )

    // ── isStuckElapsed (pure) ──────────────────────────────────────────────

    @Test
    fun `isStuckElapsed - never active (last == 0) is never stuck`() {
        assertFalse(ServiceWatchdog.isStuckElapsed(0L, nowMs = 10_000_000L, thresholdMs = threshold))
    }

    @Test
    fun `isStuckElapsed - within threshold is not stuck`() {
        assertFalse(ServiceWatchdog.isStuckElapsed(lastActivityMs = 1_000L, nowMs = 1_000L + threshold, thresholdMs = threshold))
    }

    @Test
    fun `isStuckElapsed - strictly past threshold is stuck`() {
        assertTrue(ServiceWatchdog.isStuckElapsed(lastActivityMs = 1_000L, nowMs = 1_000L + threshold + 1, thresholdMs = threshold))
    }

    // ── markActivity ───────────────────────────────────────────────────────

    @Test
    fun `markActivity - initial state is 0 and updates lastGardenActivityMs`() {
        val w = watchdog()
        assertEquals(0L, w.lastGardenActivityMs)
        w.markActivity(nowMs = 123_456L)
        assertEquals(123_456L, w.lastGardenActivityMs)
        w.markActivity(nowMs = 654_321L)
        assertEquals(654_321L, w.lastGardenActivityMs)
    }

    @Test
    fun `forceStuck - sets activity far enough in the past to be stuck`() {
        val w = watchdog()
        val now = 10_000_000L
        w.forceStuck(nowMs = now)
        assertTrue(ServiceWatchdog.isStuckElapsed(w.lastGardenActivityMs, now, threshold))
    }

    // ── isStuckTooLong ─────────────────────────────────────────────────────

    @Test
    fun `isStuckTooLong - false when never active even if long past`() {
        val w = watchdog()
        assertFalse(w.isStuckTooLong(nowMs = 99_999_999L))
    }

    @Test
    fun `isStuckTooLong - true when active long ago and bot running`() {
        val w = watchdog()
        w.markActivity(nowMs = 1_000L)
        assertTrue(w.isStuckTooLong(nowMs = 1_000L + threshold + 1))
    }

    @Test
    fun `isStuckTooLong - false when not running, paused, or handling captcha`() {
        val w = watchdog()
        w.markActivity(nowMs = 1_000L)
        val far = 1_000L + threshold + 1
        assertFalse(w.isStuckTooLong(nowMs = far, isRunning = false))
        assertFalse(w.isStuckTooLong(nowMs = far, isPaused = true))
        assertFalse(w.isStuckTooLong(nowMs = far, isHandlingCaptcha = true))
    }
}