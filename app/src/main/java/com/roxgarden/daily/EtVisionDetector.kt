package com.roxgarden.daily

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import com.roxgarden.core.OrtSessionConfig
import com.roxgarden.ocr.ModelManager
import com.roxgarden.ocr.ImageUtils
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.Log
import java.io.File
import java.nio.FloatBuffer
import java.util.Arrays
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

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
 * Hasil inferensi lengkap 1 frame YOLO11n-seg: daftar deteksi objek + prototipe mask `32×160×160`
 * sehingga pemanggil bisa mengecek probabilitas mask (mis. `WALKABLE_FLOOR`) di titik mana pun
 * tanpa perlu inferensi ulang.
 */
class EtVisionFrameResult internal constructor(
    val detections: List<EtVisionDetection>,
    internal val protos: Array<Array<FloatArray>>,
    internal val srcW: Int,
    internal val srcH: Int,
    internal val spec: LetterboxSpec,
    internal val protosFlat: FloatArray = FloatArray(0),
    internal val numProtos: Int = 0,
    internal val protoH: Int = 0,
    internal val protoW: Int = 0
) {
    /** Deteksi confidence tertinggi untuk kelas tertentu. */
    fun best(cls: EtVisionClass, minConf: Float = 0.40f): EtVisionDetection? =
        detections.firstOrNull { it.cls == cls && it.confidence >= minConf }

    /**
     * Cek apakah titik layar `(xFrac, yFrac)` termasuk area lantai yang bisa dilalui (`WALKABLE_FLOOR`).
     * Jika tidak ada mask `WALKABLE_FLOOR` pada frame ini, kembalikan [defaultIfNoFloorMask].
     */
    fun isWalkableAt(
        xFrac: Float,
        yFrac: Float,
        maskThreshold: Float = 0.50f,
        defaultIfNoFloorMask: Boolean = true
    ): Boolean {
        val floor = best(EtVisionClass.WALKABLE_FLOOR, 0.35f) ?: return defaultIfNoFloorMask
        // Optimasi: gunakan flat array jika tersedia, hindari alokasi 5153 nested array per frame
        if (protosFlat.isNotEmpty() && floor.maskCoeffs.size == numProtos) {
            if (xFrac !in floor.leftFrac..floor.rightFrac || yFrac !in floor.topFrac..floor.bottomFrac) {
                return false
            }
            return EtVisionDetector.maskProbabilityAtFlat(
                floor, protosFlat, numProtos, protoH, protoW, srcW, srcH, spec, xFrac, yFrac
            ) >= maskThreshold
        }
        if (protos.isEmpty() || floor.maskCoeffs.size != protos.size) return defaultIfNoFloorMask
        // Cek cepat bounding box dulu agar titik jauh di luar area lantai langsung false
        if (xFrac !in floor.leftFrac..floor.rightFrac || yFrac !in floor.topFrac..floor.bottomFrac) {
            return false
        }
        return EtVisionDetector.maskProbabilityAt(floor, protos, srcW, srcH, spec, xFrac, yFrac) >= maskThreshold
    }

    /** Apakah model mendeteksi lantai yang bisa dilalui pada frame ini (false saat kamera tertutup tebing). */
    fun hasWalkableFloor(minConf: Float = 0.35f): Boolean = best(EtVisionClass.WALKABLE_FLOOR, minConf) != null
}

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
                val extracted = ModelManager.extractAssetsAtomically(
                    cacheDir, "et-seg-v1", listOf("et_seg_v1.onnx")
                ) { name -> context.assets.open("et_vision/$name") }
                if (!extracted) return null
                val targetFile = File(cacheDir, "et_seg_v1.onnx")

                val env = OrtEnvironment.getEnvironment()
                val threads = OrtSessionConfig.recommendedIntraOpThreads()
                val session = OrtSessionConfig.createLowCpuOptions().use { opts ->
                    env.createSession(targetFile.absolutePath, opts)
                }
                val inputName = session.inputNames.first()
                Log.d(TAG, "EtVisionDetector siap (${targetFile.length() / 1024} KB, threads=$threads, input=$inputName)")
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

        /**
         * Versi flat dari [decodeYoloOutput]: tensor output0 dibaca sebagai `FloatArray` 1-D
         * dengan layout `[channels, numAnchors]` (index = `ch * numAnchors + a`).
         * Logika identik dengan [decodeYoloOutput], hanya berbeda cara indexing.
         */
        internal fun decodeYoloOutputFlat(
            flat: FloatArray,
            numChannels: Int,
            numAnchors: Int,
            srcW: Int,
            srcH: Int,
            spec: LetterboxSpec,
            numClasses: Int = NUM_CLASSES,
            confThreshold: Float = DEFAULT_CONF_THRESH,
            iouThreshold: Float = DEFAULT_IOU_THRESH
        ): List<EtVisionDetection> {
            if (numChannels < 4 + numClasses) return emptyList()
            val hasMasks = numChannels >= 4 + numClasses + NUM_MASK_COEFFS
            val candidates = ArrayList<EtVisionDetection>()

            for (a in 0 until numAnchors) {
                var bestCls = -1
                var bestConf = confThreshold
                for (c in 0 until numClasses) {
                    val s = flat[(4 + c) * numAnchors + a]
                    if (s > bestConf) {
                        bestConf = s
                        bestCls = c
                    }
                }
                if (bestCls < 0) continue
                val enumCls = EtVisionClass.fromId(bestCls) ?: continue

                val cx = flat[0 * numAnchors + a]
                val cy = flat[1 * numAnchors + a]
                val bw = flat[2 * numAnchors + a]
                val bh = flat[3 * numAnchors + a]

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
                    FloatArray(NUM_MASK_COEFFS) { k -> flat[(4 + numClasses + k) * numAnchors + a] }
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

        /**
         * Versi flat dari [maskProbabilityAt]: prototipe mask dibaca sebagai `FloatArray` 1-D
         * dengan layout `[numProtos, protoH, protoW]` (index = `(k * protoH + py) * protoW + px`).
         * Logika sigmoid dot-product identik dengan [maskProbabilityAt].
         */
        internal fun maskProbabilityAtFlat(
            detection: EtVisionDetection,
            protosFlat: FloatArray,
            numProtos: Int,
            protoH: Int,
            protoW: Int,
            srcW: Int,
            srcH: Int,
            spec: LetterboxSpec,
            xFrac: Float,
            yFrac: Float
        ): Float {
            if (detection.maskCoeffs.size != numProtos || numProtos <= 0) return 0f
            val lx = xFrac * srcW * spec.scale + spec.padX
            val ly = yFrac * srcH * spec.scale + spec.padY
            val px = ((lx / spec.inputSize) * protoW).toInt().coerceIn(0, protoW - 1)
            val py = ((ly / spec.inputSize) * protoH).toInt().coerceIn(0, protoH - 1)

            var sum = 0f
            for (k in 0 until numProtos) {
                sum += detection.maskCoeffs[k] * protosFlat[(k * protoH + py) * protoW + px]
            }
            return (1.0 / (1.0 + exp(-sum.toDouble()))).toFloat()
        }

        /**
         * Pilih vektor arah satuan `(nx, ny)` yang menghindari tepi pagar/jurang/dinding
         * berdasarkan mask `WALKABLE_FLOOR`.
         *
         * Jika arah lurus ke target sudah berada di atas lantai yang bisa dilalui, kembalikan arah lurus.
         * Jika terhalang (mis. di tepi jembatan/air mancur), coba rotasi sudut `±25°, ±50°, ±75°`
         * dan pilih arah walkable terdekat dengan target.
         */
        internal fun chooseWalkableDirection(
            originX: Float,
            originY: Float,
            dirX: Float,
            dirY: Float,
            isWalkable: (Float, Float) -> Boolean
        ): Pair<Float, Float> {
            val len = hypot(dirX.toDouble(), dirY.toDouble()).toFloat()
            if (len < 1e-4f) return 0f to 0f
            val baseNx = dirX / len
            val baseNy = dirY / len

            val probeRadii = floatArrayOf(0.07f, 0.13f, 0.19f)
            fun scoreHeading(nx: Float, ny: Float): Int {
                var ok = 0
                for (r in probeRadii) {
                    val px = (originX + nx * r).coerceIn(0.02f, 0.98f)
                    val py = (originY + ny * r).coerceIn(0.02f, 0.98f)
                    if (isWalkable(px, py)) ok++
                }
                return ok
            }

            val straightScore = scoreHeading(baseNx, baseNy)
            if (straightScore >= 2) return baseNx to baseNy

            val offsetsDeg = floatArrayOf(25f, -25f, 50f, -50f, 75f, -75f)
            var bestScore = straightScore
            var bestDir = baseNx to baseNy
            for (deg in offsetsDeg) {
                val rad = Math.toRadians(deg.toDouble())
                val c = cos(rad).toFloat()
                val s = sin(rad).toFloat()
                val rx = baseNx * c - baseNy * s
                val ry = baseNx * s + baseNy * c
                val sc = scoreHeading(rx, ry)
                if (sc > bestScore) {
                    bestScore = sc
                    bestDir = rx to ry
                    if (sc == probeRadii.size) break
                }
            }
            return bestDir
        }

        /**
         * Cari arah maju (`dy < 0`) yang paling aman di tengah koridor/jembatan berdasarkan mask `WALKABLE_FLOOR`.
         * Mengembalikan vektor satuan `(nx, ny)` atau `null` jika tidak ada arah maju yang walkable.
         */
        internal fun computeForwardWalkableHeading(
            originX: Float,
            originY: Float,
            isWalkable: (Float, Float) -> Boolean
        ): Pair<Float, Float>? {
            val candidateDegs = floatArrayOf(0f, -15f, 15f, -35f, 35f, -55f, 55f)
            val probeRadii = floatArrayOf(0.06f, 0.12f, 0.18f, 0.24f)
            var bestScore = 0
            var bestDir: Pair<Float, Float>? = null
            for (deg in candidateDegs) {
                val rad = Math.toRadians(deg.toDouble())
                // Sudut 0° = lurus ke atas layar (nx=0, ny=-1)
                val nx = sin(rad).toFloat()
                val ny = -cos(rad).toFloat()
                var sc = 0
                for (r in probeRadii) {
                    val px = (originX + nx * r).coerceIn(0.02f, 0.98f)
                    val py = (originY + ny * r).coerceIn(0.02f, 0.98f)
                    if (isWalkable(px, py)) sc++ else break
                }
                if (sc > bestScore) {
                    bestScore = sc
                    bestDir = nx to ny
                }
            }
            return if (bestScore >= 2) bestDir else null
        }
    }

    /** Jalankan deteksi objek Endless Tower pada satu frame layar (mengembalikan deteksi terurut confidence). */
    fun detect(
        bitmap: Bitmap,
        confThreshold: Float = DEFAULT_CONF_THRESH
    ): List<EtVisionDetection> = detectFrameInternal(bitmap, confThreshold, decodeProtos = false).detections

    /**
     * Jalankan inferensi lengkap 1 frame YOLO11n-seg (deteksi + prototipe mask 160×160 untuk kueri `WALKABLE_FLOOR`).
     */
    fun detectFrame(
        bitmap: Bitmap,
        confThreshold: Float = DEFAULT_CONF_THRESH
    ): EtVisionFrameResult = detectFrameInternal(bitmap, confThreshold, decodeProtos = true)

    /**
     * Inti inferensi YOLO11n-seg: letterbox manual ke flat FloatArray (tanpa Canvas/Bitmap per-frame),
     * jalankan sesi ONNX, lalu decode output.
     *
     * @param decodeProtos jika `true`, tensor kedua (prototipe mask) juga dibaca agar
     *   [EtVisionFrameResult.isWalkableAt] bisa dipakai; jika `false`, hanya deteksi yang diambil.
     */
    private fun detectFrameInternal(
        bitmap: Bitmap,
        confThreshold: Float,
        decodeProtos: Boolean
    ): EtVisionFrameResult {
        val srcW = bitmap.width.coerceAtLeast(1)
        val srcH = bitmap.height.coerceAtLeast(1)
        val spec = computeLetterbox(srcW, srcH, INPUT_SIZE)

        val scaled = Bitmap.createScaledBitmap(bitmap, spec.scaledW, spec.scaledH, true)
        var inputTensor: OnnxTensor? = null
        var result: OrtSession.Result? = null
        var runOpts: OrtSession.RunOptions? = null
        return try {
            // Letterbox manual: isi data dengan warna padding abu-abu (114/255),
            // lalu sebar pixel dari bitmap yang sudah di-scale ke posisi letterbox.
            val plane = INPUT_SIZE * INPUT_SIZE
            val data = FloatArray(3 * plane)
            Arrays.fill(data, 114f / 255f)

            val pixels = IntArray(spec.scaledW * spec.scaledH)
            scaled.getPixels(pixels, 0, spec.scaledW, 0, 0, spec.scaledW, spec.scaledH)

            val padXInt = spec.padX.toInt()
            val padYInt = spec.padY.toInt()
            val inv255 = 1f / 255f
            for (y in 0 until spec.scaledH) {
                val rowOffset = (padYInt + y) * INPUT_SIZE + padXInt
                val pixRowOffset = y * spec.scaledW
                for (x in 0 until spec.scaledW) {
                    val p = pixels[pixRowOffset + x]
                    val idx = rowOffset + x
                    data[idx] = ((p shr 16) and 0xFF) * inv255
                    data[plane + idx] = ((p shr 8) and 0xFF) * inv255
                    data[2 * plane + idx] = (p and 0xFF) * inv255
                }
            }

            inputTensor = OnnxTensor.createTensor(
                ortEnv,
                FloatBuffer.wrap(data),
                longArrayOf(1L, 3L, INPUT_SIZE.toLong(), INPUT_SIZE.toLong())
            )
            runOpts = OrtSessionConfig.createLowMemRunOptions()
            result = session.run(mapOf(inputName to inputTensor), runOpts)

            // Decode output0 (YOLO detection head) dari flat FloatArray
            @Suppress("UNCHECKED_CAST")
            val tensor0 = result[0] as OnnxTensor
            val flat0 = ImageUtils.toFloatArray(tensor0.floatBuffer)
            // Shape output0: [1, channels, numAnchors]
            val shape0 = tensor0.info.shape
            val numChannels = shape0[1].toInt()
            val numAnchors = shape0[2].toInt()
            val dets = decodeYoloOutputFlat(flat0, numChannels, numAnchors, srcW, srcH, spec, NUM_CLASSES, confThreshold, DEFAULT_IOU_THRESH)

            // Decode output1 (prototipe mask) jika diminta
            val protos: Array<Array<FloatArray>> = emptyArray()
            var protosFlat = FloatArray(0)
            var numProtos = 0
            var protoH = 0
            var protoW = 0
            if (decodeProtos && result.size() >= 2) {
                @Suppress("UNCHECKED_CAST")
                val tensor1 = result[1] as OnnxTensor
                protosFlat = ImageUtils.toFloatArray(tensor1.floatBuffer)
                // Shape output1: [1, numProtos, protoH, protoW]
                val shape1 = tensor1.info.shape
                numProtos = shape1[1].toInt()
                protoH = shape1[2].toInt()
                protoW = shape1[3].toInt()
            }

            EtVisionFrameResult(dets, protos, srcW, srcH, spec, protosFlat, numProtos, protoH, protoW)
        } catch (t: Throwable) {
            Log.w(TAG, "Inferensi EtVision gagal: ${t.message}")
            EtVisionFrameResult(emptyList(), emptyArray(), srcW, srcH, spec)
        } finally {
            try { result?.close() } catch (_: Throwable) {}
            try { inputTensor?.close() } catch (_: Throwable) {}
            runCatching { runOpts?.close() }
            if (scaled !== bitmap && !scaled.isRecycled) scaled.recycle()
        }
    }

    override fun close() {
        try { session.close() } catch (_: Throwable) {}
    }
}
