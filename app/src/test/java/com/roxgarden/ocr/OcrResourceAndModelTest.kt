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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantReadWriteLock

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

    // ── Pilar 1: ModelManager.resolveRecognizerOverride (assets/ocr_rox_ui/) ──

    @Test
    fun resolveRecognizerOverrideKeepsBaseWhenRoxUiAssetsMissingAndAppliesWhenPresent() {
        val root = Files.createTempDirectory("model_mgr_rox_ui_").toFile()
        try {
            val baseDir = File(root, "ocr_english").apply { mkdirs() }
            val roxUiDir = File(root, "ocr_rox_ui")
            val base = ModelFiles(
                version = "english-assets-v1",
                baseDir = baseDir,
                detectionModel = File(baseDir, "det.onnx"),
                recognitionModel = File(baseDir, "rec.onnx"),
                classificationModel = File(baseDir, "cls.onnx"),
                dictionaryFile = File(baseDir, "dict.txt")
            )

            // 1. Jika assets/ocr_rox_ui/ belum ada -> fallback mulus ke base
            val unchanged = ModelManager.resolveRecognizerOverride(
                base = base,
                overrideDir = roxUiDir,
                overrideVersion = "rox-ui-rec-v1",
                availableAssets = emptySet()
            ) { error("Tidak boleh membuka stream saat asset tidak ada") }
            assertEquals(base, unchanged)

            // 2. Jika hanya ada rec.onnx tanpa dict.txt -> tetap fallback ke base
            val partial = ModelManager.resolveRecognizerOverride(
                base = base,
                overrideDir = roxUiDir,
                overrideVersion = "rox-ui-rec-v1",
                availableAssets = setOf("rec.onnx")
            ) { error("Tidak boleh membuka stream saat dict.txt hilang") }
            assertEquals(base, partial)

            // 3. Jika lengkap (rec.onnx + dict.txt) -> det & cls tetap base, rec & dict ganti ke roxUiDir!
            val upgraded = ModelManager.resolveRecognizerOverride(
                base = base,
                overrideDir = roxUiDir,
                overrideVersion = "rox-ui-rec-v1",
                availableAssets = setOf("rec.onnx", "dict.txt")
            ) { name -> ByteArrayInputStream("rox-ui-$name".toByteArray(Charsets.UTF_8)) }

            assertEquals("english-assets-v1+rox-ui-rec-v1", upgraded.version)
            assertEquals(base.detectionModel, upgraded.detectionModel)
            assertEquals(base.classificationModel, upgraded.classificationModel)
            assertEquals(File(roxUiDir, "rec.onnx"), upgraded.recognitionModel)
            assertEquals(File(roxUiDir, "dict.txt"), upgraded.dictionaryFile)
            assertEquals("rox-ui-rec.onnx", upgraded.recognitionModel.readText(Charsets.UTF_8))
        } finally {
            root.deleteRecursively()
        }
    }

    // ── closeWithWriteLock / runWithReadLock concurrency ──────────────────────

    @Test
    fun closeWithWriteLock_waitsForActiveReadLock_beforeCloseBlock() {
        val lock = ReentrantReadWriteLock()
        var closed = false
        var closeBlockExecuted = false
        val readLatch = CountDownLatch(1)
        val closeLatch = CountDownLatch(1)

        // Thread 1: simulate an active read-lock (inference in progress)
        val readThread = Thread {
            OcrProcessor.runWithReadLock(
                lock = lock,
                isClosed = { closed },
                fallback = { "fallback" },
                block = {
                    readLatch.countDown()   // signal: read lock is held
                    try { Thread.sleep(200) } catch (_: InterruptedException) {}
                    "result"
                }
            )
        }

        // Thread 2: close — should block until read lock is released
        val closeThread = Thread {
            OcrProcessor.closeWithWriteLock(
                lock = lock,
                markClosed = { closed = true },
                alreadyClosed = { false },
                closeBlock = {
                    closeBlockExecuted = true
                    closeLatch.countDown()
                }
            )
        }

        readThread.start()
        assertTrue("Read lock should be acquired", readLatch.await(2, TimeUnit.SECONDS))

        closeThread.start()
        // closeBlock must NOT have executed yet (read lock still held)
        Thread.sleep(50)
        assertFalse("closeBlock should not execute while read lock is held", closeBlockExecuted)

        readThread.join(2000)
        assertTrue("closeLatch should fire after read lock released", closeLatch.await(2, TimeUnit.SECONDS))
        closeThread.join(2000)
        assertTrue("closeBlock should have executed", closeBlockExecuted)

        // After close, runWithReadLock should return fallback without executing block
        val result = OcrProcessor.runWithReadLock(
            lock = lock,
            isClosed = { closed },
            fallback = { "fallback" },
            block = { fail("block should not execute after close"); "unreachable" }
        )
        assertEquals("fallback", result)
    }
}
