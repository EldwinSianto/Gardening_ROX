package com.roxgarden.ocr

import com.roxgarden.core.OrtSessionConfig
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

    // ── Task 1: OrtSessionConfig.recommendedIntraOpThreads (hemat CPU) ─────────

    @Test
    fun recommendedIntraOpThreads_capsToOneForSmallCoreCounts() {
        // <= 3 core (emulator/cloud phone 2-core): 1 thread saja agar tidak berebut core dengan ROX.
        assertEquals(1, OrtSessionConfig.recommendedIntraOpThreads(0))
        assertEquals(1, OrtSessionConfig.recommendedIntraOpThreads(1))
        assertEquals(1, OrtSessionConfig.recommendedIntraOpThreads(2))
        assertEquals(1, OrtSessionConfig.recommendedIntraOpThreads(3))
    }

    @Test
    fun recommendedIntraOpThreads_capsAtTwoForLargerCoreCounts() {
        // >= 4 core: maksimal 2 thread intra-op (core/2, di-cap 2).
        assertEquals(2, OrtSessionConfig.recommendedIntraOpThreads(4))
        assertEquals(2, OrtSessionConfig.recommendedIntraOpThreads(6))
        assertEquals(2, OrtSessionConfig.recommendedIntraOpThreads(8))
    }

    // ── Task 2: OcrProcessor.selectRotatedIndices (hindari double-OCR) ─────────

    @Test
    fun selectRotatedIndices_emptyInputsReturnEmpty() {
        assertEquals(emptyList<Int>(), OcrProcessor.selectRotatedIndices(emptyList(), emptyList()))
        assertEquals(emptyList<Int>(), OcrProcessor.selectRotatedIndices(listOf(0, 1), emptyList()))
        assertEquals(emptyList<Int>(), OcrProcessor.selectRotatedIndices(emptyList(), listOf(true, false)))
    }

    @Test
    fun selectRotatedIndices_allFalseReturnsEmpty() {
        // Tidak ada yang diputar -> tidak ada recognizeText() kedua sama sekali.
        assertEquals(
            emptyList<Int>(),
            OcrProcessor.selectRotatedIndices(listOf(0, 1, 2), listOf(false, false, false))
        )
    }

    @Test
    fun selectRotatedIndices_mixedFlagsKeepsOnlyRotatedInOrder() {
        assertEquals(
            listOf(1, 3),
            OcrProcessor.selectRotatedIndices(listOf(0, 1, 2, 3), listOf(false, true, false, true))
        )
        // Urutan indeks mengikuti list indices, bukan urutan flag.
        assertEquals(
            listOf(7, 2),
            OcrProcessor.selectRotatedIndices(listOf(7, 2), listOf(true, true))
        )
    }

    @Test
    fun selectRotatedIndices_mismatchedSizesHandledSafely() {
        // Ukuran berbeda -> hanya irisan terpendek yang diproses, tanpa exception.
        assertEquals(
            listOf(1),
            OcrProcessor.selectRotatedIndices(listOf(0, 1, 2), listOf(false, true))
        )
        assertEquals(
            listOf(1),
            OcrProcessor.selectRotatedIndices(listOf(0, 1), listOf(false, true, true))
        )
    }

    // ── Tahap 2A: TextRecognizer.computeTargetWidth ──────────────────────────

    @Test
    fun computeTargetWidth_clampsShortTextsAndAlignsMultipleOf8() {
        // Rasio pendek (0.5f) -> di bawah minWidth, clamp ke 96 (kelipatan 8)
        assertEquals(96, TextRecognizer.computeTargetWidth(0.5f))

        // Rasio 2.0f -> ceil(48*2)+16 = 112 (sudah kelipatan 8)
        assertEquals(112, TextRecognizer.computeTargetWidth(2.0f))

        // Rasio 3.0f -> ceil(48*3)+16 = 160 (sudah kelipatan 8)
        assertEquals(160, TextRecognizer.computeTargetWidth(3.0f))

        // Rasio 7.0f -> ceil(48*7)+16 = 352 (melebihi 320, tetap kelipatan 8)
        assertEquals(352, TextRecognizer.computeTargetWidth(7.0f))

        // Rasio ganjil 2.1f -> ceil(48*2.1)+16 = ceil(100.8)+16 = 101+16 = 117 -> align ke 120
        assertEquals(120, TextRecognizer.computeTargetWidth(2.1f))
    }

    // ── Tahap 2A: TextDetector.extractComponentHullInputs ────────────────────

    @Test
    fun extractComponentHullInputs_extractsSortedBlobsAndSkipsNoise() {
        // Buat probMap 12x10 (flat FloatArray)
        val width = 12
        val height = 10
        val prob = FloatArray(width * height)

        // Blob A: persegi panjang 4x3 di x=1..4, y=1..3 (12 piksel, nilai 0.9f)
        for (y in 1..3) {
            for (x in 1..4) {
                prob[y * width + x] = 0.9f
            }
        }

        // Blob B: persegi panjang 2x3 di x=8..9, y=5..7 (6 piksel, nilai 0.8f)
        for (y in 5..7) {
            for (x in 8..9) {
                prob[y * width + x] = 0.8f
            }
        }

        // Noise: 2 piksel di x=0, y=8..9 (nilai 0.9f, < 4 piksel -> harus di-skip)
        prob[8 * width + 0] = 0.9f
        prob[9 * width + 0] = 0.9f

        val components = TextDetector.extractComponentHullInputs(prob, width, height)

        // Harus ada 2 komponen, diurutkan berdasarkan ukuran descending
        assertEquals(2, components.size)
        assertEquals(12, components[0].first) // Blob A (12 piksel)
        assertEquals(6, components[1].first)  // Blob B (6 piksel)

        // Periksa titik extrema baris untuk Blob A:
        // 3 baris (y=1..3), masing-masing 2 titik (min & max X) = 6 titik total
        val blobAPoints = components[0].second
        assertTrue("Titik extrema blob A harus <= 6", blobAPoints.size <= 6)

        // Min/max X = 1..4, min/max Y = 1..3 (Pair<Int, Int> murni JVM, tanpa stub PointF)
        val minX = blobAPoints.minOf { it.first }
        val maxX = blobAPoints.maxOf { it.first }
        val minY = blobAPoints.minOf { it.second }
        val maxY = blobAPoints.maxOf { it.second }
        assertEquals(1, minX)
        assertEquals(4, maxX)
        assertEquals(1, minY)
        assertEquals(3, maxY)
    }

    @Test
    fun ortSessionConfig_dynamicShapeDisablesMemoryPatternAndConfigConstants() {
        assertFalse(OrtSessionConfig.shouldEnableMemoryPattern(dynamicInputShape = true))
        assertTrue(OrtSessionConfig.shouldEnableMemoryPattern(dynamicInputShape = false))
        assertEquals("cpu:0", OrtSessionConfig.ARENA_SHRINKAGE_CPU)
        assertEquals("1", OrtSessionConfig.DENORMAL_AS_ZERO_ON)
    }
}
