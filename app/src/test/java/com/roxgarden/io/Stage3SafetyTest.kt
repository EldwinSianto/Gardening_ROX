package com.roxgarden.io

import com.roxgarden.ocr.OcrProcessor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.io.StringReader
import java.util.concurrent.atomic.AtomicBoolean

class Stage3SafetyTest {

    // ── Subtugas A: Timeout baca pipe shell root ──────────────────────────

    @Test
    fun readLineWithTimeoutReturnsLineNormally() {
        val reader = BufferedReader(StringReader("OK\n"))
        val res = RootTouchInjector.readLineWithTimeout(reader, timeoutMs = 1000L)
        assertEquals("OK", res)
    }

    @Test
    fun readLineWithTimeoutUnblocksAndCallsOnTimeoutWhenPipeHangs() {
        val pipeOut = PipedOutputStream()
        val pipeIn = PipedInputStream(pipeOut)
        val reader = BufferedReader(InputStreamReader(pipeIn))
        val timedOut = AtomicBoolean(false)

        val t0 = System.currentTimeMillis()
        val res = RootTouchInjector.readLineWithTimeout(
            reader = reader,
            timeoutMs = 120L,
            onTimeout = {
                timedOut.set(true)
                runCatching { pipeOut.close() }
                runCatching { pipeIn.close() }
            }
        )
        val elapsed = System.currentTimeMillis() - t0

        assertNull("Pipe macet harus mengembalikan null setelah timeout", res)
        assertTrue("Callback onTimeout wajib dipanggil", timedOut.get())
        assertTrue("Harus keluar cepat tanpa membeku (elapsed=${elapsed}ms)", elapsed < 2000L)
    }

    @Test
    fun readLinesUntilMarkerReadsUntilMarkerAndTimesOutWhenStuck() {
        val okReader = BufferedReader(StringReader("line1\nline2\n__END__\nignored\n"))
        val lines = RootTouchInjector.readLinesUntilMarkerWithTimeout(okReader, "__END__", timeoutMs = 1000L)
        assertEquals(listOf("line1", "line2"), lines)

        val pipeOut = PipedOutputStream()
        val pipeIn = PipedInputStream(pipeOut)
        pipeOut.write("partial line\n".toByteArray())
        pipeOut.flush()
        val stuckReader = BufferedReader(InputStreamReader(pipeIn))
        val timedOut = AtomicBoolean(false)

        val res = RootTouchInjector.readLinesUntilMarkerWithTimeout(
            reader = stuckReader,
            marker = "__END__",
            timeoutMs = 120L,
            onTimeout = {
                timedOut.set(true)
                runCatching { pipeOut.close() }
                runCatching { pipeIn.close() }
            }
        )

        assertNull("Marker tak kunjung muncul harus timeout -> null", res)
        assertTrue(timedOut.get())
    }

    // ── Subtugas G: Kepemilikan sesi ONNX det+cls saat close() ────────────

    @Test
    fun closeOwnedSessionsRespectsOwnershipAndSurvivesSingleCloseFailure() {
        var detClosed = 0; var recClosed = 0; var clsClosed = 0

        // Pemilik utama: semua 3 sesi ditutup
        OcrProcessor.closeOwnedSessions(
            ownsDet = true,
            ownsCls = true,
            closeDet = { detClosed++ },
            closeRec = { recClosed++ },
            closeCls = { clsClosed++ }
        )
        assertEquals(1, detClosed)
        assertEquals(1, recClosed)
        assertEquals(1, clsClosed)

        // Peminjam (captchaOcrProcessor): HANYA rec yang ditutup, det & cls TIDAK disentuh
        detClosed = 0; recClosed = 0; clsClosed = 0
        OcrProcessor.closeOwnedSessions(
            ownsDet = false,
            ownsCls = false,
            closeDet = { detClosed++ },
            closeRec = { recClosed++ },
            closeCls = { clsClosed++ }
        )
        assertEquals(0, detClosed)
        assertEquals(1, recClosed)
        assertEquals(0, clsClosed)

        // Error pada closeRec() tidak boleh menggagalkan penutupan det & cls yang dimiliki
        detClosed = 0; clsClosed = 0
        OcrProcessor.closeOwnedSessions(
            ownsDet = true,
            ownsCls = true,
            closeDet = { detClosed++ },
            closeRec = { throw RuntimeException("rec close error") },
            closeCls = { clsClosed++ }
        )
        assertEquals(1, detClosed)
        assertEquals(1, clsClosed)
    }
}
