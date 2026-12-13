package com.roxgarden.garden

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class WeatherScannerCancelTest {

    @Test
    fun runScanBodyRethrowsCancellationWithoutCallingOnErrorOrOnNormalEnd() = runBlocking {
        var normalEnd = false
        var errorCalled = false
        var finallyCalled = false

        try {
            WeatherScanner.runScanBody(
                onNormalEnd = { normalEnd = true },
                onError = { errorCalled = true },
                onFinally = { finallyCalled = true },
                body = { throw CancellationException("user pressed STOP") }
            )
            fail("CancellationException harus dilempar ulang")
        } catch (_: CancellationException) {
            // diharapkan
        }

        assertFalse("onNormalEnd tidak boleh dipanggil saat dibatalkan", normalEnd)
        assertFalse("onError tidak boleh dipanggil saat dibatalkan (cegah tap pasca-STOP)", errorCalled)
        assertTrue("onFinally wajib selalu dipanggil untuk reset scanning=false", finallyCalled)
    }

    @Test
    fun runScanBodyCallsOnErrorForNonCancelExceptions() = runBlocking {
        var normalEnd = false
        var errorMsg: String? = null
        var finallyCalled = false

        WeatherScanner.runScanBody(
            onNormalEnd = { normalEnd = true },
            onError = { t -> errorMsg = t.message },
            onFinally = { finallyCalled = true },
            body = { throw IllegalStateException("map glitch") }
        )

        assertFalse(normalEnd)
        assertEquals("map glitch", errorMsg)
        assertTrue(finallyCalled)
    }

    @Test
    fun runScanBodyCallsOnNormalEndAndFinallyWhenBodyCompletes() = runBlocking {
        var normalEnd = false
        var errorCalled = false
        var finallyCalled = false

        WeatherScanner.runScanBody(
            onNormalEnd = { normalEnd = true },
            onError = { errorCalled = true },
            onFinally = { finallyCalled = true },
            body = { /* sukses */ }
        )

        assertTrue(normalEnd)
        assertFalse(errorCalled)
        assertTrue(finallyCalled)
    }
}
