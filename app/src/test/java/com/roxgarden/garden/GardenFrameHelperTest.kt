package com.roxgarden.garden

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GardenFrameHelperTest {

    // ── levenshtein ──

    @Test
    fun levenshteinIdenticalStringsIsZero() {
        assertEquals(0, GardenFrameHelper.levenshtein("jakarta", "jakarta"))
    }

    @Test
    fun levenshteinEmptyStringsIsZero() {
        assertEquals(0, GardenFrameHelper.levenshtein("", ""))
    }

    @Test
    fun levenshteinOneEmptyStringIsOtherLength() {
        assertEquals(7, GardenFrameHelper.levenshtein("", "jakarta"))
        assertEquals(7, GardenFrameHelper.levenshtein("jakarta", ""))
    }

    @Test
    fun levenshteinSingleEdit() {
        assertEquals(1, GardenFrameHelper.levenshtein("bandung", "bandong"))
    }

    @Test
    fun levenshteinCityTypo() {
        assertEquals(1, GardenFrameHelper.levenshtein("surabaya", "surabya"))
    }

    // ── similarity ──

    @Test
    fun similarityIdenticalIsOne() {
        assertEquals(1.0, GardenFrameHelper.similarity("jakarta", "jakarta"), 1e-9)
    }

    @Test
    fun similarityWithEmptyStringIsZero() {
        assertEquals(0.0, GardenFrameHelper.similarity("", "jakarta"), 1e-9)
        assertEquals(0.0, GardenFrameHelper.similarity("jakarta", ""), 1e-9)
        assertEquals(0.0, GardenFrameHelper.similarity("", ""), 1e-9)
    }

    @Test
    fun similarityCityTypoIsHigh() {
        val s = GardenFrameHelper.similarity("surabaya", "surabya")
        assertTrue("expected high similarity for typo, got $s", s >= 0.8)
        assertTrue("expected similarity < 1.0 for typo, got $s", s < 1.0)
    }

    @Test
    fun similarityIsCaseSensitive() {
        // levenshtein membandingkan karakter apa adanya → beda case dihitung beda.
        val s = GardenFrameHelper.similarity("jakarta", "Jakarta")
        assertTrue("expected similarity < 1.0 for case diff, got $s", s < 1.0)
        assertTrue("expected similarity > 0 for case diff, got $s", s > 0.0)
    }

    // ── captureRetry ──

    @Test
    fun captureRetryReturnsFirstNonNullImmediately() = runBlocking {
        var calls = 0
        val result = GardenFrameHelper.retryUntilNonNull(
            capture = { calls++; "frame1" },
            tag = "test",
            tries = 5,
            retryDelayMs = 1L
        )
        assertEquals(1, calls)
        assertEquals("frame1", result)
    }

    @Test
    fun captureRetryRetriesUntilSuccess() = runBlocking {
        var calls = 0
        val result = GardenFrameHelper.retryUntilNonNull(
            capture = { calls++; if (calls < 3) null else "frame3" },
            tag = "test",
            tries = 5,
            retryDelayMs = 1L
        )
        assertEquals(3, calls)
        assertEquals("frame3", result)
    }

    @Test
    fun captureRetryReturnsNullAfterAllTriesFail() = runBlocking {
        var calls = 0
        val result = GardenFrameHelper.retryUntilNonNull<String>(
            capture = { calls++; null },
            tag = "test",
            tries = 5,
            retryDelayMs = 1L
        )
        assertNull(result)
        assertEquals(5, calls)
    }
}