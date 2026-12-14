package com.roxgarden.daily

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.Log
import java.io.File
import java.nio.FloatBuffer
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

/** Kelas objek & segmentasi yang dilatih pada model `et_seg_v1.onnx` (YOLO11n-seg). */
enum class EtVisionClass(val id: Int) {
    PORTAL(0),
    TOTEM(1),
    CHEST_CLOSED(2),
    NPC_MERCHANT(3),
    NPC_SUNDRIES(4),
    ENDLESS_STONE(5),
    BLUE_BARRIER(6),
    WALKABLE_FLOOR(7);

    companion object {
        fun fromId(id: Int): EtVisionClass? = values().firstOrNull { it.id == id }
    }
}

/** Satu objek hasil deteksi/segmentasi YOLO11n-seg dalam fraksi layar kanonik (0..1). */
data class EtVisionDetection(
    val cls: EtVisionClass,
    val confidence: Float,
    val leftFrac: Float,
    val topFrac: Float,
    val rightFrac: Float,
    val bottomFrac: Float,
    val maskCoeffs: FloatArray = FloatArray(0)
) {
    val cxFrac: Float get() = (leftFrac + rightFrac) * 0.5f
    val cyFrac: Float get() = (topFrac + bottomFrac) * 0.5f
    val widthFrac: Float get() = (rightFrac - leftFrac).coerceAtLeast(0f)
    val heightFrac: Float get() = (bottomFrac - topFrac).coerceAtLeast(0f)
}

/** Parameter letterbox dari frame asal (mis. 1280×720) ke kotak input YOLO (mis. 640×640). */
internal data class LetterboxSpec(
    val inputSize: Int,
    val scale: Float,
    val scaledW: Int,
    val scaledH: Int,
    val padX: Float,
    val padY: Float
)

/**
 * Inferensi **YOLO11n-seg ONNX** di CPU Android menggunakan ONNX Runtime yang sudah
 * tersedia di proyek (zero dependency tambahan).
 *
 * Jika `assets/et_vision/et_seg_v1.onnx` belum di-deploy, [tryCreate] mengembalikan `null`
 * sehingga [EndlessTowerRunner] tetap berjalan mulus memakai fallback OCR/Minimap.
 */
class EtVisionDetector private constructor(
    private val ortEnv: OrtEnvironment,
    private val session: OrtSession,
    private val inputName: String
) : AutoCloseable {

    companion object {
        private const val TAG = "EtVision"
        const val ASSET_MODEL_PATH = "et_vision/et_seg_v1.onnx"
        const val INPUT_SIZE = 640
        const val NUM_CLASSES = 8
        const val NUM_MASK_COEFFS = 32
        private const val DEFAULT_CONF_THRESH = 0.35f
        private const val DEFAULT_IOU_THRESH = 0.45f

        /**
         * Muat `assets/et_vision/et_seg_v1.onnx` secara aman (salin atomik ke cache dir).
         * Return `null` bila aset model belum ada (belum dilatih/di-deploy).
         */
        fun tryCreate(context: Context): EtVisionDetector? {
            return try {
                val assetExists = context.assets.list("et_vision")?.contains("et_seg_v1.onnx") == true
                if (!assetExists) {
                    Log.d(TAG, "Model $ASSET_MODEL_PATH belum tersedia -> pakai fallback OCR/Minimap")
                    return null
                }
                val cacheDir = File(context.filesDir, "et_vision").apply { mkdirs() }
                val targetFile = File(cacheDir, "et_seg_v1.onnx")
                val tmpFile = File(cacheDir, "et_seg_v1.onnx.tmp")
                context.assets.open(ASSET_MODEL_PATH).use { input ->
                    tmpFile.outputStream().use { out -> input.copyTo(out) }
                }
                if (targetFile.exists()) targetFile.delete()
                tmpFile.renameTo(targetFile)

                val env = OrtEnvironment.getEnvironment()
                val opts = OrtSession.SessionOptions().apply {
                    setIntraOpNumThreads(4)
                    setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                }
                val session = env.createSession(targetFile.absolutePath, opts)
                val inputName = session.inputNames.first()
                Log.d(TAG, "EtVisionDetector siap (${targetFile.length() / 1024} KB, input=$inputName)")
                EtVisionDetector(env, session, inputName)
            } catch (t: Throwable) {
                Log.w(TAG, "Gagal memuat EtVisionDetector: ${t.message}")
                null
            }
        }

        // ---- Helper murni (internal agar mudah diuji JVM unit test) ----

        internal fun computeLetterbox(srcW: Int, srcH: Int, inputSize: Int = INPUT_SIZE): LetterboxSpec {
            val scale = min(inputSize.toFloat() / srcW.coerceAtLeast(1), inputSize.toFloat() / srcH.coerceAtLeast(1))
            val scaledW = (srcW * scale).toInt().coerceAtLeast(1)
            val scaledH = (srcH * scale).toInt().coerceAtLeast(1)
            val padX = (inputSize - scaledW) * 0.5f
            val padY = (inputSize - scaledH) * 0.5f
            return LetterboxSpec(inputSize, scale, scaledW, scaledH, padX, padY)
        }

        /**
         * Decode tensor output0 YOLO11n-seg berbentuk `[channels, numAnchors]`
         * (di mana `channels = 4 + numClasses + numMaskCoeffs`, mis. `4 + 8 + 32 = 44`)
         * menjadi daftar [EtVisionDetection] terfilter NMS dalam fraksi layar (0..1).
         */
        internal fun decodeYoloOutput(
            output: Array<FloatArray>,
            srcW: Int,
            srcH: Int,
            spec: LetterboxSpec,
            numClasses: Int = NUM_CLASSES,
            confThreshold: Float = DEFAULT_CONF_THRESH,
            iouThreshold: Float = DEFAULT_IOU_THRESH
        ): List<EtVisionDetection> {
            if (output.size < 4 + numClasses) return emptyList()
            val numAnchors = output[0].size
            val hasMasks = output.size >= 4 + numClasses + NUM_MASK_COEFFS
            val candidates = ArrayList<EtVisionDetection>()

            for (a in 0 until numAnchors) {
                var bestCls = -1
                var bestConf = confThreshold
                for (c in 0 until numClasses) {
                    val s = output[4 + c][a]
                    if (s > bestConf) {
                        bestConf = s
                        bestCls = c
                    }
                }
                if (bestCls < 0) continue
                val enumCls = EtVisionClass.fromId(bestCls) ?: continue

                val cx = output[0][a]
                val cy = output[1][a]
                val bw = output[2][a]
                val bh = output[3][a]

                val x1Orig = ((cx - bw * 0.5f) - spec.padX) / spec.scale
                val y1Orig = ((cy - bh * 0.5f) - spec.padY) / spec.scale
                val x2Orig = ((cx + bw * 0.5f) - spec.padX) / spec.scale
                val y2Orig = ((cy + bh * 0.5f) - spec.padY) / spec.scale

                val left = (x1Orig / srcW).coerceIn(0f, 1f)
                val top = (y1Orig / srcH).coerceIn(0f, 1f)
                val right = (x2Orig / srcW).coerceIn(0f, 1f)
                val bottom = (y2Orig / srcH).coerceIn(0f, 1f)
                if (right <= left || bottom <= top) continue

                val coeffs = if (hasMasks) {
                    FloatArray(NUM_MASK_COEFFS) { k -> output[4 + numClasses + k][a] }
                } else {
                    FloatArray(0)
                }
                candidates.add(EtVisionDetection(enumCls, bestConf, left, top, right, bottom, coeffs))
            }
            return nmsPerClass(candidates, iouThreshold)
        }

        internal fun nmsPerClass(
            detections: List<EtVisionDetection>,
            iouThreshold: Float = DEFAULT_IOU_THRESH
        ): List<EtVisionDetection> {
            if (detections.size <= 1) return detections
            val out = ArrayList<EtVisionDetection>()
            for ((_, group) in detections.groupBy { it.cls }) {
                val sorted = group.sortedByDescending { it.confidence }
                val kept = ArrayList<EtVisionDetection>()
                for (cand in sorted) {
                    if (kept.none { iou(it, cand) > iouThreshold }) {
                        kept.add(cand)
                    }
                }
                out.addAll(kept)
            }
            return out.sortedByDescending { it.confidence }
        }

        internal fun iou(a: EtVisionDetection, b: EtVisionDetection): Float {
            val ix1 = max(a.leftFrac, b.leftFrac)
            val iy1 = max(a.topFrac, b.topFrac)
            val ix2 = min(a.rightFrac, b.rightFrac)
            val iy2 = min(a.bottomFrac, b.bottomFrac)
            val iw = (ix2 - ix1).coerceAtLeast(0f)
            val ih = (iy2 - iy1).coerceAtLeast(0f)
            val inter = iw * ih
            if (inter <= 0f) return 0f
            val union = a.widthFrac * a.heightFrac + b.widthFrac * b.heightFrac - inter
            return if (union > 0f) inter / union else 0f
        }

        /**
         * Evaluasi probabilitas mask segmentasi (0..1) di titik layar `(xFrac, yFrac)`
         * menggunakan kombinasi linear koefisien mask (`32`) × prototipe `[32][protoH][protoW]`.
         */
        internal fun maskProbabilityAt(
            detection: EtVisionDetection,
            protos: Array<Array<FloatArray>>,
            srcW: Int,
            srcH: Int,
            spec: LetterboxSpec,
            xFrac: Float,
            yFrac: Float
        ): Float {
            if (detection.maskCoeffs.size != protos.size || protos.isEmpty()) return 0f
            val protoH = protos[0].size
            val protoW = protos[0][0].size
            val lx = xFrac * srcW * spec.scale + spec.padX
            val ly = yFrac * srcH * spec.scale + spec.padY
            val px = ((lx / spec.inputSize) * protoW).toInt().coerceIn(0, protoW - 1)
            val py = ((ly / spec.inputSize) * protoH).toInt().coerceIn(0, protoH - 1)

            var sum = 0f
            for (k in protos.indices) {
                sum += detection.maskCoeffs[k] * protos[k][py][px]
            }
            return (1.0 / (1.0 + exp(-sum.toDouble()))).toFloat()
        }
    }

    /** Jalankan deteksi objek Endless Tower pada satu frame layar (mengembalikan deteksi terurut confidence). */
    fun detect(
        bitmap: Bitmap,
        confThreshold: Float = DEFAULT_CONF_THRESH
    ): List<EtVisionDetection> {
        val srcW = bitmap.width.coerceAtLeast(1)
        val srcH = bitmap.height.coerceAtLeast(1)
        val spec = computeLetterbox(srcW, srcH, INPUT_SIZE)

        val letterboxed = Bitmap.createBitmap(INPUT_SIZE, INPUT_SIZE, Bitmap.Config.ARGB_8888)
        val scaled = Bitmap.createScaledBitmap(bitmap, spec.scaledW, spec.scaledH, true)
        var inputTensor: OnnxTensor? = null
        var result: OrtSession.Result? = null
        return try {
            val canvas = Canvas(letterboxed)
            canvas.drawColor(Color.rgb(114, 114, 114))
            canvas.drawBitmap(scaled, spec.padX, spec.padY, Paint(Paint.FILTER_BITMAP_FLAG))

            val pixels = IntArray(INPUT_SIZE * INPUT_SIZE)
            letterboxed.getPixels(pixels, 0, INPUT_SIZE, 0, 0, INPUT_SIZE, INPUT_SIZE)
            val plane = INPUT_SIZE * INPUT_SIZE
            val data = FloatArray(3 * plane)
            for (i in 0 until plane) {
                val p = pixels[i]
                data[i] = ((p shr 16) and 0xFF) / 255f
                data[plane + i] = ((p shr 8) and 0xFF) / 255f
                data[2 * plane + i] = (p and 0xFF) / 255f
            }

            inputTensor = OnnxTensor.createTensor(
                ortEnv,
                FloatBuffer.wrap(data),
                longArrayOf(1L, 3L, INPUT_SIZE.toLong(), INPUT_SIZE.toLong())
            )
            result = session.run(mapOf(inputName to inputTensor))
            @Suppress("UNCHECKED_CAST")
            val rawOut = result[0].value as Array<Array<FloatArray>>
            decodeYoloOutput(rawOut[0], srcW, srcH, spec, NUM_CLASSES, confThreshold, DEFAULT_IOU_THRESH)
        } catch (t: Throwable) {
            Log.w(TAG, "Inferensi EtVision gagal: ${t.message}")
            emptyList()
        } finally {
            try { result?.close() } catch (_: Throwable) {}
            try { inputTensor?.close() } catch (_: Throwable) {}
            if (!scaled.isRecycled) scaled.recycle()
            if (!letterboxed.isRecycled) letterboxed.recycle()
        }
    }

    override fun close() {
        try { session.close() } catch (_: Throwable) {}
    }
}
