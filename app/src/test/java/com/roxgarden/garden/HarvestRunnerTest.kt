package com.roxgarden.garden

import org.junit.Assert.assertEquals
import org.junit.Test

class HarvestRunnerTest {

    // ---- computePickupDelay ----

    @Test
    fun computePickupDelay_zeroCapEma_returnsLearnedAsIs() {
        assertEquals(1200L, HarvestRunner.computePickupDelay(1200L, 0L))
    }

    @Test
    fun computePickupDelay_negativeCapEma_returnsLearnedAsIs() {
        assertEquals(1200L, HarvestRunner.computePickupDelay(1200L, -50L))
    }

    @Test
    fun computePickupDelay_normalSubtractsCapEma() {
        assertEquals(900L, HarvestRunner.computePickupDelay(1200L, 300L))
    }

    @Test
    fun computePickupDelay_clampsToFloorWhenDifferenceBelowFloor() {
        assertEquals(150L, HarvestRunner.computePickupDelay(500L, 450L))
    }

    @Test
    fun computePickupDelay_clampsToFloorWhenCapEmaExceedsLearned() {
        assertEquals(150L, HarvestRunner.computePickupDelay(200L, 1000L))
    }

    // ---- shavePickup ----

    @Test
    fun shavePickup_subtractsShaveMs() {
        assertEquals(1100L, HarvestRunner.shavePickup(1200L))
    }

    @Test
    fun shavePickup_neverGoesBelowFloor() {
        assertEquals(150L, HarvestRunner.shavePickup(200L))
    }

    @Test
    fun shavePickup_atFloorStaysAtFloor() {
        assertEquals(150L, HarvestRunner.shavePickup(150L))
    }

    // ---- backoffPickup ----

    @Test
    fun backoffPickup_addsBackoffMs() {
        assertEquals(700L, HarvestRunner.backoffPickup(400L))
    }

    @Test
    fun backoffPickup_capsAtDelayAfterGather() {
        assertEquals(1200L, HarvestRunner.backoffPickup(1000L))
    }

    @Test
    fun backoffPickup_atCapStaysAtCap() {
        assertEquals(1200L, HarvestRunner.backoffPickup(1200L))
    }

    // ---- nextPollWaitMs ----

    @Test
    fun nextPollWaitMs_zeroCastFloor_returnsCoarse() {
        assertEquals(800L, HarvestRunner.nextPollWaitMs(0L, 0L))
    }

    @Test
    fun nextPollWaitMs_negativeCastFloor_returnsCoarse() {
        assertEquals(800L, HarvestRunner.nextPollWaitMs(-100L, 500L))
    }

    @Test
    fun nextPollWaitMs_farFromBoundary_cappedAtBlindMax() {
        assertEquals(2000L, HarvestRunner.nextPollWaitMs(6000L, 500L))
    }

    @Test
    fun nextPollWaitMs_betweenNearAndBlindMax_returnsUntilBoundary() {
        assertEquals(1000L, HarvestRunner.nextPollWaitMs(3000L, 1500L))
    }

    @Test
    fun nextPollWaitMs_atNearBoundary_returnsNear() {
        assertEquals(300L, HarvestRunner.nextPollWaitMs(3000L, 2200L))
    }

    @Test
    fun nextPollWaitMs_pastBoundary_returnsNear() {
        assertEquals(300L, HarvestRunner.nextPollWaitMs(3000L, 3500L))
    }

    // ---- shouldCheckObtainedToastOcr ----

    @Test
    fun shouldCheckObtainedToastOcr_checksFirstThenEveryThirdPoll() {
        val expected = listOf(true, false, false, true, false, false, true)
        for (i in 1..7) {
            assertEquals("poll $i", expected[i - 1], HarvestRunner.shouldCheckObtainedToastOcr(i))
        }
    }
}