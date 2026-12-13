package com.roxgarden.captcha

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptchaSolverTest {

    // 1. normalizeMathSymbols
    @Test
    fun normalizeMathSymbols_stripsCountdownTimer() {
        val result = CaptchaSolver.normalizeMathSymbols("00:14")
        assertFalse("Timer should not remain as math-like text", result.contains("00:14"))
        assertFalse(result.contains(":"))
    }

    @Test
    fun normalizeMathSymbols_normalizesMultiplication() {
        assertEquals("5*2", CaptchaSolver.normalizeMathSymbols("5×2"))
        assertEquals("6*3", CaptchaSolver.normalizeMathSymbols("6x3"))
        assertEquals("4*8", CaptchaSolver.normalizeMathSymbols("4·8"))
        assertEquals("9*2", CaptchaSolver.normalizeMathSymbols("9•2"))
    }

    @Test
    fun normalizeMathSymbols_normalizesDivisionAndMinus() {
        assertEquals("8/2", CaptchaSolver.normalizeMathSymbols("8÷2"))
        assertEquals("7-3", CaptchaSolver.normalizeMathSymbols("7—3"))
        assertEquals("7-3", CaptchaSolver.normalizeMathSymbols("7–3"))
        assertEquals("7-3", CaptchaSolver.normalizeMathSymbols("7一3"))
    }

    // 2. looksLikeCaptcha
    @Test
    fun looksLikeCaptcha_trueOnRealCaptcha() {
        assertTrue(CaptchaSolver.looksLikeCaptcha("verify if you're playing 4+8 confirm"))
        assertTrue(CaptchaSolver.looksLikeCaptcha("as your activity is low answer a question"))
    }

    @Test
    fun looksLikeCaptcha_falseOnSingleSignal() {
        assertFalse(CaptchaSolver.looksLikeCaptcha("cactus 4-4"))
        assertFalse(CaptchaSolver.looksLikeCaptcha("confirm"))
        assertFalse(CaptchaSolver.looksLikeCaptcha("gardening ready"))
    }

    // 3. extractMathQuestion
    @Test
    fun extractMathQuestion_parsesSimpleExpressions() {
        val simple = CaptchaSolver.extractMathQuestion("4+8")
        assertNotNull(simple)
        assertEquals(Triple(4, "+", 8), simple)

        val spaced = CaptchaSolver.extractMathQuestion("12 * 3")
        assertNotNull(spaced)
        assertEquals(Triple(12, "*", 3), spaced)
    }

    @Test
    fun extractMathQuestion_parsesExpressionAfterNoise() {
        val result = CaptchaSolver.extractMathQuestion("--4 | 4+8")
        assertNotNull(result)
        assertEquals(Triple(4, "+", 8), result)
    }

    @Test
    fun extractMathQuestion_ignoresThreeDigitNumbers() {
        assertNull(CaptchaSolver.extractMathQuestion("123+456"))
    }

    // 4. evaluateMath
    @Test
    fun evaluateMath_basicOperations() {
        assertEquals(12, CaptchaSolver.evaluateMath(4, "+", 8))
        assertEquals(4, CaptchaSolver.evaluateMath(7, "-", 3))
        assertEquals(24, CaptchaSolver.evaluateMath(4, "*", 6))
        assertEquals(4, CaptchaSolver.evaluateMath(8, "/", 2))
    }

    @Test
    fun evaluateMath_divisionByZeroReturnsMinusOne() {
        assertEquals(-1, CaptchaSolver.evaluateMath(8, "/", 0))
    }

    @Test
    fun evaluateMath_unknownOpReturnsMinusOne() {
        assertEquals(-1, CaptchaSolver.evaluateMath(8, "%", 2))
        assertEquals(-1, CaptchaSolver.evaluateMath(8, "^", 2))
    }
}