package com.roxgarden.daily

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit test murni JVM untuk [AutoFightController.computeCyanRatio].
 * Piksel cyan didefinisikan sebagai: b > 160 && g > 130 (komponen ARGB 8-bit).
 */
class AutoFightControllerTest {

    // Helper pembuat piksel ARGB opaque dengan komponen R, G, B tertentu.
    private fun argb(r: Int, g: Int, b: Int): Int =
        (0xFF shl 24) or (r shl 16) or (g shl 8) or b

    @Test
    fun `all cyan pixels returns ratio 1`() {
        // g=200 (>130), b=255 (>160) -> cyan semua.
        val pixels = intArrayOf(argb(0, 200, 255), argb(10, 131, 161), argb(0, 255, 161))
        assertEquals(1f, AutoFightController.computeCyanRatio(pixels), 1e-6f)
    }

    @Test
    fun `no cyan pixels returns ratio 0`() {
        val pixels = intArrayOf(
            argb(255, 100, 100), // merah muda (g <= 130)
            argb(0, 0, 0),       // hitam
            argb(255, 0, 0)      // merah
        )
        assertEquals(0f, AutoFightController.computeCyanRatio(pixels), 1e-6f)
    }

    @Test
    fun `empty array returns ratio 0`() {
        assertEquals(0f, AutoFightController.computeCyanRatio(IntArray(0)), 1e-6f)
    }

    @Test
    fun `mixed pixels exactly at threshold`() {
        // 1 cyan (g=131, b=161) dari 2 piksel -> 0.5.
        val pixels = intArrayOf(argb(0, 131, 161), argb(0, 130, 161))
        assertEquals(0.5f, AutoFightController.computeCyanRatio(pixels), 1e-6f)
    }

    @Test
    fun `boundary values are exclusive`() {
        // g=130 tidak > 130 -> bukan cyan; b=160 tidak > 160 -> bukan cyan.
        val pixels = intArrayOf(argb(0, 130, 255), argb(0, 200, 160))
        assertEquals(0f, AutoFightController.computeCyanRatio(pixels), 1e-6f)
    }

    @Test
    fun `red channel does not affect cyan detection`() {
        // r=255 tapi g=200, b=200 -> tetap cyan.
        val pixels = intArrayOf(argb(255, 200, 200))
        assertEquals(1f, AutoFightController.computeCyanRatio(pixels), 1e-6f)
    }

    @Test
    fun `three of four cyan returns 0_75`() {
        val pixels = intArrayOf(
            argb(0, 200, 200), // cyan
            argb(0, 200, 200), // cyan
            argb(0, 200, 200), // cyan
            argb(0, 0, 0)      // bukan cyan
        )
        assertEquals(0.75f, AutoFightController.computeCyanRatio(pixels), 1e-6f)
    }

    @Test
    fun `ratio is within unit interval for random-ish input`() {
        val pixels = IntArray(1000) { i -> argb(i and 0xFF, (i * 7) and 0xFF, (i * 13) and 0xFF) }
        val ratio = AutoFightController.computeCyanRatio(pixels)
        assertTrue("ratio harus di [0,1], dapat $ratio", ratio in 0f..1f)
    }
}