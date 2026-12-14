package com.roxgarden.ocr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class OcrRoiAndCollectorTest {

    // ── OcrRoiHelper: crop clamping, upscale cap, coordinate remapping ──

    @Test
    fun computePixelCropRectClampsAndRejectsDegenerateRois() {
        val header = OcrRoiSpec(0.79f, 0.00f, 1.00f, 0.09f, scaleFactor = 2.0f, tag = "et_header")
        val rect = OcrRoiHelper.computePixelCropRect(1280, 720, header)
        assertNotNull(rect)
        assertEquals(1011, rect!!.left)
        assertEquals(0, rect.top)
        assertEquals(269, rect.width)
        assertEquals(65, rect.height)

        // Clamping out-of-range fractions
        val clamped = OcrRoiHelper.computePixelCropRect(
            1280,
            720,
            OcrRoiSpec(-0.2f, -0.1f, 1.5f, 0.1f)
        )
        assertNotNull(clamped)
        assertEquals(0, clamped!!.left)
        assertEquals(0, clamped.top)
        assertEquals(1280, clamped.width)
        assertEquals(72, clamped.height)

        // Degenerate / inverted ROIs must return null
        assertNull(OcrRoiHelper.computePixelCropRect(1280, 720, OcrRoiSpec(0.8f, 0.1f, 0.8f, 0.2f)))
        assertNull(OcrRoiHelper.computePixelCropRect(1280, 720, OcrRoiSpec(0.9f, 0.5f, 0.4f, 0.8f)))
        assertNull(OcrRoiHelper.computePixelCropRect(2, 2, header))
    }

    @Test
    fun computeScaledRoiInfoUpscalesSmallBannerAndCapsAtDbNetLimit() {
        // Banner kanan-atas 269x65 upscale 2.0x -> 538x130 (di bawah batas 960px DBNet)
        val banner = OcrRoiSpec(0.79f, 0.00f, 1.00f, 0.09f, scaleFactor = 2.0f, tag = "et_header")
        val info = OcrRoiHelper.computeScaledRoiInfo(1280, 720, banner)
        assertNotNull(info)
        assertEquals(538, info!!.scaledWidth)
        assertEquals(130, info.scaledHeight)
        assertEquals(2.0f, info.scaleX, 0.001f)
        assertEquals(2.0f, info.scaleY, 0.001f)

        // ROI besar 640x360 diminta 3.0x -> di-cap ke sisi maks 960px (1.5x = 960x540)
        val big = OcrRoiSpec(0.25f, 0.25f, 0.75f, 0.75f, scaleFactor = 3.0f, tag = "center")
        val capped = OcrRoiHelper.computeScaledRoiInfo(1280, 720, big, maxUpscaledSide = 960)
        assertNotNull(capped)
        assertEquals(960, capped!!.scaledWidth)
        assertEquals(540, capped.scaledHeight)
        assertEquals(1.5f, capped.scaleX, 0.001f)
    }

    @Test
    fun mapPointToFullScreenRestoresExactFloor100Position() {
        val header = OcrRoiSpec(0.79f, 0.00f, 1.00f, 0.09f, scaleFactor = 2.0f, tag = "et_header")
        val info = OcrRoiHelper.computeScaledRoiInfo(1280, 720, header)!!

        // Misal "Floor 100" berada di kanan-atas layar asli di (1231, 28) -> di crop (220, 28) -> di 2x upscaled (440, 56)
        val (fx, fy) = OcrRoiHelper.mapPointToFullScreen(440f, 56f, info, 1280, 720)
        assertEquals(1231f, fx, 0.5f)
        assertEquals(28f, fy, 0.5f)

        val cxFrac = fx / 1280f
        val cyFrac = fy / 720f
        assertEquals(0.9617f, cxFrac, 0.002f)
        assertEquals(0.0389f, cyFrac, 0.002f)
    }

    @Test
    fun mergeOcrResultsCombinesMultipleRoisInOrder() {
        val r1 = OcrResult(
            boxes = listOf(TextBox(emptyList())),
            texts = listOf("Floor 100"),
            scores = listOf(0.97f),
            characters = listOf(emptyList())
        )
        val r2 = OcrResult(
            boxes = listOf(TextBox(emptyList()), TextBox(emptyList())),
            texts = listOf("Exterminate Pharaoh", "40"),
            scores = listOf(0.95f, 0.99f),
            characters = listOf(emptyList(), emptyList())
        )

        val merged = OcrRoiHelper.mergeOcrResults(listOf(r1, r2))
        assertEquals(listOf("Floor 100", "Exterminate Pharaoh", "40"), merged.texts)
        assertEquals(3, merged.boxes.size)
        assertEquals(3, merged.scores.size)
        assertEquals(3, merged.characters.size)
    }

    // ── OcrCropCollector: confidence range, throttle, dedup, maxFiles, TSV sanitization ──

    @Test
    fun cropCollectorSavesBorderlineScoresAndSkipsHighOrNoiseScores() {
        val dir = Files.createTempDirectory("ocr_crop_collector_").toFile()
        try {
            var now = 10_000L
            val collector = OcrCropCollector(
                outputDir = dir,
                config = CropCollectorConfig(
                    enabled = true,
                    minScore = 0.30f,
                    maxScore = 0.85f,
                    minIntervalMs = 1_000L,
                    dedupCooldownMs = 30_000L,
                    maxFiles = 5
                ),
                clockMs = { now }
            )
            val fakePng = byteArrayOf(1, 2, 3, 4)

            // Skor terlalu tinggi (>= 0.85) -> skip
            assertNull(collector.collectPngBytes(fakePng, "Floor 100", 0.92f, "et_header"))
            // Skor noise (< 0.30) -> skip
            assertNull(collector.collectPngBytes(fakePng, "???", 0.18f, "et_header"))
            // Teks kosong -> skip
            assertNull(collector.collectPngBytes(fakePng, "   ", 0.65f, "et_header"))

            // Skor borderline (0.71) -> simpan!
            val saved1 = collector.collectPngBytes(fakePng, "Floar\t100\n", 0.712f, "et_header")
            assertNotNull(saved1)
            assertTrue(saved1!!.isFile)
            assertEquals(1 to 5, collector.stats())

            // Dalam minIntervalMs (500ms) -> throttle skip
            now += 500L
            assertNull(collector.collectPngBytes(fakePng, "Openec 0/1", 0.61f, "et_objective"))

            // Lewat minIntervalMs tapi (tag, text) sama dalam dedupCooldownMs -> dedup skip
            now += 1_500L
            assertNull(collector.collectPngBytes(fakePng, "floar 100", 0.72f, "et_header"))

            // Teks berbeda lewat interval -> simpan!
            val saved2 = collector.collectPngBytes(fakePng, "Openec 0/1", 0.615f, "et_objective")
            assertNotNull(saved2)
            assertEquals(2 to 5, collector.stats())

            // Cek isi crops_meta.tsv: tab/newline pada teks harus disanitasi agar tepat 5 kolom TSV
            val metaLines = File(dir, OcrCropCollector.META_FILE_NAME).readLines(Charsets.UTF_8)
            assertEquals(2, metaLines.size)
            val cols1 = metaLines[0].split('\t')
            assertEquals(5, cols1.size)
            assertEquals(saved1.name, cols1[0])
            assertEquals("Floar 100", cols1[1])
            assertEquals("0.712", cols1[2])
            assertEquals("et_header", cols1[3])
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun cropCollectorEnforcesMaxFilesCapIncludingPreExistingFiles() {
        val dir = Files.createTempDirectory("ocr_crop_cap_").toFile()
        try {
            // Simulasikan sudah ada 2 file PNG dari sesi sebelumnya
            File(dir, "old_1.png").writeBytes(byteArrayOf(1))
            File(dir, "old_2.png").writeBytes(byteArrayOf(2))

            var now = 1_000L
            val collector = OcrCropCollector(
                outputDir = dir,
                config = CropCollectorConfig(
                    enabled = true,
                    minIntervalMs = 0L,
                    dedupCooldownMs = 0L,
                    maxFiles = 3
                ),
                clockMs = { now }
            )

            assertEquals(2 to 3, collector.stats())
            val saved3 = collector.collectPngBytes(byteArrayOf(9, 9), "Claimed", 0.70f, "et_objective")
            assertNotNull("File ke-3 masih dalam kuota maxFiles=3", saved3)
            assertEquals(3 to 3, collector.stats())

            now += 5_000L
            val blocked = collector.collectPngBytes(byteArrayOf(9, 9), "Floor 99", 0.70f, "et_header")
            assertNull("File ke-4 wajib ditolak karena maxFiles=3 sudah penuh", blocked)
        } finally {
            dir.deleteRecursively()
        }
    }
}
