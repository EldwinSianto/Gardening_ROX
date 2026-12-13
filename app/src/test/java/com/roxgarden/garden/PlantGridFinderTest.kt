package com.roxgarden.garden

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Unit test murni JVM untuk helper pure di [PlantGridFinder.companion].
 * Tidak menyentuh Android/Bitmap/coroutine — hanya logika arah scroll.
 */
class PlantGridFinderTest {

    @Test
    fun `chooseScrollDirection returns DOWN when target is after anchor`() {
        assertEquals(1, PlantGridFinder.chooseScrollDirection(targetOrder = 20, anchorOrder = 10))
    }

    @Test
    fun `chooseScrollDirection returns UP when target is before anchor`() {
        assertEquals(-1, PlantGridFinder.chooseScrollDirection(targetOrder = 5, anchorOrder = 15))
    }

    @Test
    fun `chooseScrollDirection returns UNKNOWN when target equals anchor`() {
        assertEquals(0, PlantGridFinder.chooseScrollDirection(targetOrder = 10, anchorOrder = 10))
    }

    @Test
    fun `chooseScrollDirection returns UNKNOWN when both orders are null`() {
        assertEquals(0, PlantGridFinder.chooseScrollDirection(targetOrder = null, anchorOrder = null))
    }

    @Test
    fun `chooseScrollDirection returns UNKNOWN when target order is null`() {
        assertEquals(0, PlantGridFinder.chooseScrollDirection(targetOrder = null, anchorOrder = 12))
    }

    @Test
    fun `chooseScrollDirection returns UNKNOWN when anchor order is null`() {
        assertEquals(0, PlantGridFinder.chooseScrollDirection(targetOrder = 12, anchorOrder = null))
    }

    @Test
    fun `chooseScrollDirection handles negative and large orders`() {
        assertEquals(1, PlantGridFinder.chooseScrollDirection(targetOrder = 100, anchorOrder = -1))
        assertEquals(-1, PlantGridFinder.chooseScrollDirection(targetOrder = -5, anchorOrder = 0))
    }
}