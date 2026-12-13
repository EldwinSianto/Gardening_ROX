package com.roxgarden.ocr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files

class OcrResourceAndModelTest {

    private class FakeCloseable : AutoCloseable {
        var closedCount = 0
        override fun close() {
            closedCount++
        }
    }

    // ── Subtugas D1: TextRecognizer.runWithAutoClose ──────────────────────

    @Test
    fun runWithAutoCloseClosesBothOnSuccess() {
        val inp = FakeCloseable()
        val out = FakeCloseable()

        val result = TextRecognizer.runWithAutoClose(
            createInput = { inp },
            runSession = { out },
            decode = { "OK" }
        )

        assertEquals("OK", result)
        assertEquals(1, inp.closedCount)
        assertEquals(1, out.closedCount)
    }

    @Test
    fun runWithAutoCloseClosesInputWhenRunSessionThrows() {
        val inp = FakeCloseable()

        try {
            TextRecognizer.runWithAutoClose(
                createInput = { inp },
                runSession = { throw IllegalStateException("onnx run failed") },
                decode = { "unreachable" }
            )
            fail("Seharusnya melempar IllegalStateException")
        } catch (e: IllegalStateException) {
            assertEquals("onnx run failed", e.message)
        }

        assertEquals("inputTensor wajib ditutup saat session.run error", 1, inp.closedCount)
    }

    @Test
    fun runWithAutoCloseClosesOutputAndInputWhenDecodeThrows() {
        val inp = FakeCloseable()
        val out = FakeCloseable()

        val thrown = runCatching {
            TextRecognizer.runWithAutoClose(
                createInput = { inp },
                runSession = { out },
                decode = { throw RuntimeException("decode failed") }
            )
        }.exceptionOrNull()
        assertTrue("Seharusnya melempar RuntimeException", thrown is RuntimeException)
        assertEquals("decode failed", thrown?.message)

        assertEquals("output wajib ditutup saat decode error", 1, out.closedCount)
        assertEquals("inputTensor wajib ditutup saat decode error", 1, inp.closedCount)
    }

    // ── Subtugas F: ModelManager.extractAssetsAtomically ──────────────────

    @Test
    fun extractAssetsAtomicallyExtractsSkipsOnSameVersionAndRefreshesOnNewVersion() {
        val dir = Files.createTempDirectory("model_mgr_test_").toFile()
        try {
            val filesV1 = mapOf(
                "rec.onnx" to "model-v1-bytes".toByteArray(Charsets.UTF_8),
                "dict.txt" to "0123456789".toByteArray(Charsets.UTF_8)
            )
            var openCount = 0

            // 1. Ekstraksi pertama
            val ok1 = ModelManager.extractAssetsAtomically(
                dir = dir,
                version = "v1",
                filenames = listOf("rec.onnx", "dict.txt")
            ) { name ->
                openCount++
                ByteArrayInputStream(filesV1.getValue(name))
            }
            assertTrue(ok1)
            assertEquals(2, openCount)
            assertEquals("model-v1-bytes", File(dir, "rec.onnx").readText(Charsets.UTF_8))
            assertEquals("v1", File(dir, ".model_version").readText(Charsets.UTF_8).trim())
            assertTrue("Tidak boleh ada sisa file .tmp", dir.listFiles().orEmpty().none { it.name.endsWith(".tmp") })

            // 2. Versi sama + file lengkap -> fast path (0 stream dibuka)
            openCount = 0
            val ok2 = ModelManager.extractAssetsAtomically(
                dir = dir,
                version = "v1",
                filenames = listOf("rec.onnx", "dict.txt")
            ) { name ->
                openCount++
                ByteArrayInputStream(filesV1.getValue(name))
            }
            assertTrue(ok2)
            assertEquals("Versi sama seharusnya tidak menyalin ulang", 0, openCount)

            // 3. Versi berubah (v1 -> v2) -> timpa file lama dan update .model_version
            val filesV2 = mapOf(
                "rec.onnx" to "model-v2-upgraded".toByteArray(Charsets.UTF_8),
                "dict.txt" to "0123456789+-*".toByteArray(Charsets.UTF_8)
            )
            val ok3 = ModelManager.extractAssetsAtomically(
                dir = dir,
                version = "v2",
                filenames = listOf("rec.onnx", "dict.txt")
            ) { name ->
                openCount++
                ByteArrayInputStream(filesV2.getValue(name))
            }
            assertTrue(ok3)
            assertEquals(2, openCount)
            assertEquals("model-v2-upgraded", File(dir, "rec.onnx").readText(Charsets.UTF_8))
            assertEquals("0123456789+-*", File(dir, "dict.txt").readText(Charsets.UTF_8))
            assertEquals("v2", File(dir, ".model_version").readText(Charsets.UTF_8).trim())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun extractAssetsAtomicallyPreservesOldCacheAndCleansTmpOnMidStreamFailure() {
        val dir = Files.createTempDirectory("model_mgr_fail_").toFile()
        try {
            // Pasang cache v1 yang valid dulu
            assertTrue(
                ModelManager.extractAssetsAtomically(dir, "v1", listOf("a", "b")) { name ->
                    ByteArrayInputStream("old-$name".toByteArray(Charsets.UTF_8))
                }
            )

            // Upgrade ke v2 gagal di file ke-2 ("b") di tengah baca stream
            val okFail = ModelManager.extractAssetsAtomically(dir, "v2", listOf("a", "b")) { name ->
                if (name == "a") {
                    ByteArrayInputStream("new-a".toByteArray(Charsets.UTF_8))
                } else {
                    object : InputStream() {
                        private var count = 0
                        override fun read(): Int {
                            if (count++ < 3) return 'x'.code
                            throw IOException("simulated disk/stream failure")
                        }
                    }
                }
            }

            assertFalse("Harus gagal jika stream file ke-2 error", okFail)
            assertEquals("File lama 'a' tidak boleh tertimpa sebagian", "old-a", File(dir, "a").readText(Charsets.UTF_8))
            assertEquals("File lama 'b' tidak boleh rusak", "old-b", File(dir, "b").readText(Charsets.UTF_8))
            assertEquals("Versi lama tidak boleh berubah", "v1", File(dir, ".model_version").readText(Charsets.UTF_8).trim())
            assertTrue("Semua file .tmp wajib dibersihkan", dir.listFiles().orEmpty().none { it.name.endsWith(".tmp") })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun extractAssetsAtomicallyRepairsMissingOrZeroByteFileEvenIfVersionMatches() {
        val dir = Files.createTempDirectory("model_mgr_repair_").toFile()
        try {
            assertTrue(
                ModelManager.extractAssetsAtomically(dir, "v1", listOf("rec.onnx", "dict.txt")) { name ->
                    ByteArrayInputStream("data-$name".toByteArray(Charsets.UTF_8))
                }
            )

            // Simulasikan rec.onnx rusak (0 byte) padahal .model_version masih v1
            File(dir, "rec.onnx").writeBytes(ByteArray(0))

            val reopened = mutableListOf<String>()
            val ok = ModelManager.extractAssetsAtomically(dir, "v1", listOf("rec.onnx", "dict.txt")) { name ->
                reopened.add(name)
                ByteArrayInputStream("repaired-$name".toByteArray(Charsets.UTF_8))
            }

            assertTrue(ok)
            assertEquals(listOf("rec.onnx"), reopened)
            assertEquals("repaired-rec.onnx", File(dir, "rec.onnx").readText(Charsets.UTF_8))
            assertEquals("data-dict.txt", File(dir, "dict.txt").readText(Charsets.UTF_8))
        } finally {
            dir.deleteRecursively()
        }
    }
}
