package com.roxgarden.ocr

import android.content.Context
import android.graphics.Bitmap
import java.io.File
import java.io.FileOutputStream
import java.util.Locale

/**
 * Konfigurasi auto-collector potongan teks OCR ber-confidence rendah/borderline
 * untuk bahan fine-tuning model recognizer khusus UI ROX (`rox_ui_rec_v1.onnx`).
 */
data class CropCollectorConfig(
    val enabled: Boolean = true,
    val minScore: Float = 0.30f,
    val maxScore: Float = 0.85f,
    val minIntervalMs: Long = 1_500L,
    val dedupCooldownMs: Long = 30_000L,
    val maxFiles: Int = 500
)

/**
 * Pengumpul otomatis potongan gambar teks OCR yang skor pengenalannya berada di zona rawan
 * (`[minScore, maxScore)`) secara aman:
 * - Zero overhead untuk teks ber-confidence tinggi (`>= maxScore`, langsung return tanpa lock/IO).
 * - Di-throttle per interval waktu ([CropCollectorConfig.minIntervalMs]) & deduplikasi `(tag, teks)`.
 * - Dibatasi ketat maksimum [CropCollectorConfig.maxFiles] file PNG agar penyimpanan emulator tidak membengkak.
 * - Setiap kegagalan disk ditelan secara aman agar tidak pernah mengganggu alur OCR utama.
 */
class OcrCropCollector(
    private val outputDir: File,
    private val config: CropCollectorConfig = CropCollectorConfig(),
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    companion object {
        const val DEFAULT_DIR_NAME = "rox_ocr_crops"
        const val META_FILE_NAME = "crops_meta.tsv"
        private const val MIN_BITMAP_WIDTH = 8
        private const val MIN_BITMAP_HEIGHT = 6
        private val TAG_UNSAFE_REGEX = Regex("[^A-Za-z0-9_-]")

        /**
         * Buat collector yang menyimpan ke external files dir app
         * (`/sdcard/Android/data/<pkg>/files/rox_ocr_crops`) agar mudah ditarik lewat `adb pull`
         * tanpa perlu `run-as`, dengan fallback ke internal `filesDir`.
         */
        fun forAndroid(
            context: Context,
            config: CropCollectorConfig = CropCollectorConfig()
        ): OcrCropCollector {
            val baseDir = context.getExternalFilesDir(null) ?: context.filesDir
            return OcrCropCollector(
                outputDir = File(baseDir, DEFAULT_DIR_NAME),
                config = config
            )
        }

        internal fun sanitizeTsvField(raw: String): String =
            raw.replace('\t', ' ').replace('\r', ' ').replace('\n', ' ').trim()

        internal fun sanitizeTag(raw: String): String {
            val cleaned = sanitizeTsvField(raw).replace(TAG_UNSAFE_REGEX, "_")
            return cleaned.ifEmpty { "full" }.take(32)
        }

        internal fun formatMetaLine(
            fileName: String,
            predictedText: String,
            score: Float,
            contextTag: String,
            timestampMs: Long
        ): String {
            val safeText = sanitizeTsvField(predictedText)
            val safeTag = sanitizeTag(contextTag)
            val scoreStr = String.format(Locale.US, "%.3f", score)
            return "$fileName\t$safeText\t$scoreStr\t$safeTag\t$timestampMs\n"
        }
    }

    private data class ReservedSlot(
        val fileName: String,
        val timestampMs: Long,
        val safeText: String,
        val safeTag: String
    )

    private val stateLock = Any()
    private val ioLock = Any()
    private var initializedCount = false
    private var savedFileCount = 0
    private var lastSaveMs = Long.MIN_VALUE
    private var seqCounter = 0
    private val recentKeys = HashMap<String, Long>()

    /** Kembalikan pasangan `(jumlahFileTersimpan, batasMaksimum)` untuk diagnostik. */
    fun stats(): Pair<Int, Int> = synchronized(stateLock) {
        ensureCountInitializedLocked()
        savedFileCount to config.maxFiles
    }

    /** Simpan potongan [bitmap] bila lolos filter confidence, throttle, dedup, dan kuota file. */
    fun maybeCollectBitmap(
        bitmap: Bitmap,
        predictedText: String,
        score: Float,
        contextTag: String = "full"
    ): File? {
        if (!config.enabled) return null
        if (score.isNaN() || score < config.minScore || score >= config.maxScore) return null
        if (bitmap.isRecycled || bitmap.width < MIN_BITMAP_WIDTH || bitmap.height < MIN_BITMAP_HEIGHT) return null

        val slot = reserveSlot(predictedText, score, contextTag) ?: return null
        return writeCropAndMeta(slot, score) { targetFile ->
            FileOutputStream(targetFile).use { stream ->
                if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)) {
                    throw IllegalStateException("Bitmap PNG compress returned false")
                }
            }
        }
    }

    /** Varian berbasis `ByteArray` murni JVM untuk pengujian unit test penuh tanpa Android Bitmap. */
    internal fun collectPngBytes(
        pngBytes: ByteArray,
        predictedText: String,
        score: Float,
        contextTag: String = "full"
    ): File? {
        if (!config.enabled || pngBytes.isEmpty()) return null
        if (score.isNaN() || score < config.minScore || score >= config.maxScore) return null

        val slot = reserveSlot(predictedText, score, contextTag) ?: return null
        return writeCropAndMeta(slot, score) { targetFile ->
            FileOutputStream(targetFile).use { stream ->
                stream.write(pngBytes)
                stream.flush()
            }
        }
    }

    private fun reserveSlot(predictedText: String, score: Float, contextTag: String): ReservedSlot? {
        val safeText = sanitizeTsvField(predictedText)
        if (safeText.isEmpty()) return null
        val safeTag = sanitizeTag(contextTag)

        synchronized(stateLock) {
            if (!config.enabled) return null
            if (score.isNaN() || score < config.minScore || score >= config.maxScore) return null

            ensureCountInitializedLocked()
            if (savedFileCount >= config.maxFiles) return null

            val now = clockMs()
            if (lastSaveMs != Long.MIN_VALUE && (now - lastSaveMs) < config.minIntervalMs) {
                return null
            }

            val dedupKey = "$safeTag|${safeText.lowercase(Locale.US)}"
            val prevSeen = recentKeys[dedupKey]
            if (prevSeen != null && (now - prevSeen) < config.dedupCooldownMs) {
                return null
            }

            if (recentKeys.size >= 256) {
                val cutoff = now - config.dedupCooldownMs
                recentKeys.entries.removeIf { it.value < cutoff }
            }

            lastSaveMs = now
            recentKeys[dedupKey] = now
            seqCounter++
            savedFileCount++

            val fileName = String.format(Locale.US, "crop_%d_%04d_%s.png", now, seqCounter, safeTag)
            return ReservedSlot(
                fileName = fileName,
                timestampMs = now,
                safeText = safeText,
                safeTag = safeTag
            )
        }
    }

    private fun writeCropAndMeta(
        slot: ReservedSlot,
        score: Float,
        writeImage: (File) -> Unit
    ): File? {
        return try {
            synchronized(ioLock) {
                if (!outputDir.exists() && !outputDir.mkdirs()) {
                    releaseReservedCount()
                    return null
                }
                val imageFile = File(outputDir, slot.fileName)
                writeImage(imageFile)

                val metaFile = File(outputDir, META_FILE_NAME)
                val line = formatMetaLine(
                    fileName = slot.fileName,
                    predictedText = slot.safeText,
                    score = score,
                    contextTag = slot.safeTag,
                    timestampMs = slot.timestampMs
                )
                FileOutputStream(metaFile, true).use { stream ->
                    stream.write(line.toByteArray(Charsets.UTF_8))
                    stream.flush()
                }
                imageFile
            }
        } catch (_: Throwable) {
            releaseReservedCount()
            null
        }
    }

    private fun releaseReservedCount() {
        synchronized(stateLock) {
            if (savedFileCount > 0) savedFileCount--
        }
    }

    private fun ensureCountInitializedLocked() {
        if (initializedCount) return
        savedFileCount = if (outputDir.isDirectory) {
            outputDir.listFiles { f -> f.isFile && f.name.endsWith(".png", ignoreCase = true) }?.size ?: 0
        } else {
            0
        }
        initializedCount = true
    }
}
