package com.roxgarden.vision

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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.math.max
import kotlin.math.min

/**
 * Taksonomi kanonik 18 kelas tombol/ikon UI ROX untuk model `rox_ui_v1.onnx` (YOLO11n).
 * Urutan ID HARUS selalu sinkron 1:1 dengan `rox_ui_vision/classes.yaml`.
 */
enum class RoxUiClass(val id: Int) {
    TOOLBAR_TOGGLE_OPEN(0),
    TOOLBAR_TOGGLE_CLOSED(1),
    CARNIVAL_ICON(2),
    PANEL_SWITCH_ARROW(3),
    LIFE_ICON(4),
    BACKPACK_ICON(5),
    AUTO_FIGHT_ON(6),
    AUTO_FIGHT_OFF(7),
    QUEST_TAB_ACTIVE(8),
    QUEST_TAB_INACTIVE(9),
    GARDENING_ORB(10),
    FLY_WING_POPUP(11),
    INTERACT_HAND(12),
    GARDENING_CARD(13),
    MISSION_BOARD_CARD(14),
    MISSION_DONE_CHECK(15),
    CLOSE_X_BTN(16),
    BACK_ARROW_BTN(17);

    companion object {
        private val BY_ID: Array<RoxUiClass?> = arrayOfNulls<RoxUiClass>(values().size).apply {
            for (v in values()) this[v.id] = v
        }

        fun fromId(id: Int): RoxUiClass? = if (id in BY_ID.indices) BY_ID[id] else null
    }
}

/** Satu deteksi tombol/ikon UI ROX dalam fraksi layar kanonik (0..1). */
data class RoxUiDetection(
    val cls: RoxUiClass,
    val confidence: Float,
    val leftFrac: Float,
    val topFrac: Float,
    val rightFrac: Float,
    val bottomFrac: Float
) {
    val cxFrac: Float get() = (leftFrac + rightFrac) * 0.5f
    val cyFrac: Float get() = (topFrac + bottomFrac) * 0.5f
    val widthFrac: Float get() = (rightFrac - leftFrac).coerceAtLeast(0f)
    val heightFrac: Float get() = (bottomFrac - topFrac).coerceAtLeast(0f)

    fun centerPx(screenW: Float, screenH: Float): Pair<Float, Float> =
        (cxFrac * screenW) to (cyFrac * screenH)
}

/** Parameter letterbox dari frame asal (mis. 1280×720) ke kotak input YOLO (640×640). */
internal data class RoxUiLetterboxSpec(
    val inputSize: Int,
    val scale: Float,
    val scaledW: Int,
    val scaledH: Int,
    val padX: Float,
    val padY: Float
)

/**
 * Hasil inferensi 1 frame `rox_ui_v1.onnx` beserta helper semantik tingkat tinggi
 * (status toolbar kanan-atas, auto-fight ON/OFF, tab Quest aktif/non-aktif, tombol tutup modal).
 */
class RoxUiFrameResult(
    val detections: List<RoxUiDetection>,
    val inferenceMs: Long = 0L
) {
    /** Deteksi confidence tertinggi untuk kelas tertentu. */
    fun best(cls: RoxUiClass, minConf: Float = 0.45f): RoxUiDetection? =
        detections.firstOrNull { it.cls == cls && it.confidence >= minConf }

    /** Semua deteksi untuk kelas tertentu (terurut dari confidence tertinggi). */
    fun all(cls: RoxUiClass, minConf: Float = 0.45f): List<RoxUiDetection> =
        detections.filter { it.cls == cls && it.confidence >= minConf }

    /** True jika kelas tertentu terdeteksi di atas [minConf]. */
    fun has(cls: RoxUiClass, minConf: Float = 0.45f): Boolean = best(cls, minConf) != null

    /** Deteksi terbaik yang titik tengahnya berada di dalam [rectFrac] `[x0, y0, x1, y1]`. */
    fun bestInRect(cls: RoxUiClass, rectFrac: FloatArray, minConf: Float = 0.45f): RoxUiDetection? {
        if (rectFrac.size < 4) return best(cls, minConf)
        return detections.firstOrNull { d ->
            d.cls == cls &&
                d.confidence >= minConf &&
                d.cxFrac in rectFrac[0]..rectFrac[2] &&
                d.cyFrac in rectFrac[1]..rectFrac[3]
        }
    }

    /**
     * Status toolbar kanan-atas:
     * - `true`  = terbuka (ikon Carnival terlihat atau tombol toggle terbuka menang),
     * - `false` = terlipat (tombol toggle tertutup menang dan ikon Carnival tidak ada),
     * - `null`  = tidak terlihat di frame (mis. layar loading / modal penuh).
     */
    fun toolbarExpanded(minConf: Float = 0.45f): Boolean? {
        if (has(RoxUiClass.CARNIVAL_ICON, minConf)) return true
        val openDet = best(RoxUiClass.TOOLBAR_TOGGLE_OPEN, minConf)
        val closedDet = best(RoxUiClass.TOOLBAR_TOGGLE_CLOSED, minConf)
        return when {
            openDet != null && closedDet != null -> openDet.confidence >= closedDet.confidence
            openDet != null -> true
            closedDet != null -> false
            else -> null
        }
    }

    /** Status tombol Auto-Fight (`true` = ON, `false` = OFF, `null` = tidak terdeteksi). */
    fun autoFightOn(minConf: Float = 0.45f): Boolean? {
        val onDet = best(RoxUiClass.AUTO_FIGHT_ON, minConf)
        val offDet = best(RoxUiClass.AUTO_FIGHT_OFF, minConf)
        return when {
            onDet != null && offDet != null -> onDet.confidence >= offDet.confidence
            onDet != null -> true
            offDet != null -> false
            else -> null
        }
    }

    /** Status tab Quest vertikal kiri (`true` = aktif, `false` = non-aktif / tab Party, `null` = tidak terdeteksi). */
    fun isQuestTabActive(minConf: Float = 0.45f): Boolean? {
        val activeDet = best(RoxUiClass.QUEST_TAB_ACTIVE, minConf)
        val inactiveDet = best(RoxUiClass.QUEST_TAB_INACTIVE, minConf)
        return when {
            activeDet != null && inactiveDet != null -> activeDet.confidence >= inactiveDet.confidence
            activeDet != null -> true
            inactiveDet != null -> false
            else -> null
        }
    }

    /** Tombol tutup modal terbaik (`CLOSE_X_BTN` atau `BACK_ARROW_BTN`). */
    fun bestDismissButton(minConf: Float = 0.50f): RoxUiDetection? {
        val closeBtn = best(RoxUiClass.CLOSE_X_BTN, minConf)
        val backBtn = best(RoxUiClass.BACK_ARROW_BTN, minConf)
        return when {
            closeBtn != null && backBtn != null ->
                if (closeBtn.confidence >= backBtn.confidence) closeBtn else backBtn
            closeBtn != null -> closeBtn
            else -> backBtn
        }
    }

    fun summary(minConf: Float = 0.40f): String =
        detections
            .filter { it.confidence >= minConf }
            .joinToString(", ") { d ->
                "${d.cls.name.lowercase()}=${"%.2f".format(d.confidence)}@(${"%.2f".format(d.cxFrac)},${"%.2f".format(d.cyFrac)})"
            }
}

/**
 * Detektor visual universal untuk 18 elemen UI ROX berbasis **YOLO11n ONNX** (~15-25 ms CPU).
 *
 * Thread-safe penuh via [ReentrantReadWriteLock]: [detectFrame] memegang read-lock dan [close]
 * memegang write-lock sehingga menutup detektor di tengah inferensi (mis. saat `STOP BOT`)
 * tidak pernah menyebabkan `SIGSEGV` di `libonnxruntime.so`.
 *
 * Jika `assets/rox_ui/rox_ui_v1.onnx` tidak ada, [tryCreate] mengembalikan `null` sehingga
 * seluruh modul navigasi tetap berjalan normal melalui fallback OCR/template/koordinat.
 */
class RoxUiDetector private constructor(
    private val ortEnv: OrtEnvironment,
    private val session: OrtSession,
    private val inputName: String
) : AutoCloseable {

    companion object {
        private const val TAG = "RoxUiDetector"
        const val ASSET_DIR = "rox_ui"
        const val ASSET_MODEL_NAME = "rox_ui_v1.onnx"
        const val ASSET_MODEL_PATH = "$ASSET_DIR/$ASSET_MODEL_NAME"
        const val INPUT_SIZE = 640
        const val NUM_CLASSES = 18
        const val DEFAULT_CONF_THRESH = 0.35f
        const val DEFAULT_IOU_THRESH = 0.45f

        /**
         * Muat `assets/rox_ui/rox_ui_v1.onnx` secara aman (salin atomik ke `filesDir`).
         * Return `null` bila aset model tidak ada atau gagal dimuat.
         */
        fun tryCreate(context: Context): RoxUiDetector? {
            return try {
                val assetExists = context.assets.list(ASSET_DIR)?.contains(ASSET_MODEL_NAME) == true
                if (!assetExists) {
                    Log.d(TAG, "Model $ASSET_MODEL_PATH belum tersedia -> pakai fallback OCR/template")
                    return null
                }
                val cacheDir = File(context.filesDir, ASSET_DIR).apply { mkdirs() }
                // Optimasi: hindari copy ~10.7 MB tiap restart dengan extract atomik berbasis versi
                val extracted = ModelManager.extractAssetsAtomically(
                    cacheDir, "rox-ui-v1", listOf(ASSET_MODEL_NAME)
                ) { name -> context.assets.open("$ASSET_DIR/$name") }
                if (!extracted) {
                    Log.w(TAG, "Gagal extract model $ASSET_MODEL_PATH -> pakai fallback OCR/template")
                    return null
                }
                val targetFile = File(cacheDir, ASSET_MODEL_NAME)

                val env = OrtEnvironment.getEnvironment()
                val threads = OrtSessionConfig.recommendedIntraOpThreads()
                val session = OrtSessionConfig.createLowCpuOptions().use { opts ->
                    env.createSession(targetFile.absolutePath, opts)
                }
                val inputName = session.inputNames.first()
                Log.d(TAG, "RoxUiDetector siap (${targetFile.length() / 1024} KB, classes=$NUM_CLASSES, threads=$threads, input=$inputName)")
                RoxUiDetector(env, session, inputName)
            } catch (t: Throwable) {
                Log.w(TAG, "Gagal memuat RoxUiDetector: ${t.message}")
                null
            }
        }

        // ---- Helper murni JVM (internal untuk unit test) ----

        internal fun computeLetterbox(srcW: Int, srcH: Int, inputSize: Int = INPUT_SIZE): RoxUiLetterboxSpec {
            val safeW = srcW.coerceAtLeast(1)
            val safeH = srcH.coerceAtLeast(1)
            val scale = min(inputSize.toFloat() / safeW, inputSize.toFloat() / safeH)
            val scaledW = (safeW * scale).toInt().coerceAtLeast(1)
            val scaledH = (safeH * scale).toInt().coerceAtLeast(1)
            val padX = (inputSize - scaledW) * 0.5f
            val padY = (inputSize - scaledH) * 0.5f
            return RoxUiLetterboxSpec(inputSize, scale, scaledW, scaledH, padX, padY)
        }

        /**
         * Decode tensor output YOLO11n detection-only berbentuk `[4 + numClasses, numAnchors]`
         * (yaitu `[22, 8400]` untuk 18 kelas, `imgsz=640`) menjadi daftar [RoxUiDetection]
         * terfilter NMS per kelas dalam fraksi layar (0..1), terurut dari confidence tertinggi.
         */
        internal fun decodeYoloOutput(
            output: Array<FloatArray>,
            srcW: Int,
            srcH: Int,
            spec: RoxUiLetterboxSpec,
            numClasses: Int = NUM_CLASSES,
            confThreshold: Float = DEFAULT_CONF_THRESH,
            iouThreshold: Float = DEFAULT_IOU_THRESH
        ): List<RoxUiDetection> {
            if (output.size < 4 + numClasses || output[0].isEmpty()) return emptyList()
            val safeW = srcW.coerceAtLeast(1).toFloat()
            val safeH = srcH.coerceAtLeast(1).toFloat()
            val numAnchors = output[0].size
            val candidates = ArrayList<RoxUiDetection>()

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
                val enumCls = RoxUiClass.fromId(bestCls) ?: continue

                val cx = output[0][a]
                val cy = output[1][a]
                val bw = output[2][a]
                val bh = output[3][a]

                val x1Orig = ((cx - bw * 0.5f) - spec.padX) / spec.scale
                val y1Orig = ((cy - bh * 0.5f) - spec.padY) / spec.scale
                val x2Orig = ((cx + bw * 0.5f) - spec.padX) / spec.scale
                val y2Orig = ((cy + bh * 0.5f) - spec.padY) / spec.scale

                val left = (x1Orig / safeW).coerceIn(0f, 1f)
                val top = (y1Orig / safeH).coerceIn(0f, 1f)
                val right = (x2Orig / safeW).coerceIn(0f, 1f)
                val bottom = (y2Orig / safeH).coerceIn(0f, 1f)
                if (right <= left || bottom <= top) continue

                candidates.add(RoxUiDetection(enumCls, bestConf, left, top, right, bottom))
            }
            return nmsPerClass(candidates, iouThreshold)
        }

        /**
         * Decode tensor output YOLO11n detection-only dari flat FloatArray `[numChannels, numAnchors]` row-major.
         * Layout: channel `ch` anchor `a` ada di `flat[ch * numAnchors + a]`.
         * Logika decoding & NMS identik dengan [decodeYoloOutput].
         */
        internal fun decodeYoloOutputFlat(
            flat: FloatArray,
            numChannels: Int,
            numAnchors: Int,
            srcW: Int,
            srcH: Int,
            spec: RoxUiLetterboxSpec,
            numClasses: Int = NUM_CLASSES,
            confThreshold: Float = DEFAULT_CONF_THRESH,
            iouThreshold: Float = DEFAULT_IOU_THRESH
        ): List<RoxUiDetection> {
            if (numChannels < 4 + numClasses || numAnchors <= 0) return emptyList()
            val safeW = srcW.coerceAtLeast(1).toFloat()
            val safeH = srcH.coerceAtLeast(1).toFloat()
            val candidates = ArrayList<RoxUiDetection>()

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
                val enumCls = RoxUiClass.fromId(bestCls) ?: continue

                val cx = flat[0 * numAnchors + a]
                val cy = flat[1 * numAnchors + a]
                val bw = flat[2 * numAnchors + a]
                val bh = flat[3 * numAnchors + a]

                val x1Orig = ((cx - bw * 0.5f) - spec.padX) / spec.scale
                val y1Orig = ((cy - bh * 0.5f) - spec.padY) / spec.scale
                val x2Orig = ((cx + bw * 0.5f) - spec.padX) / spec.scale
                val y2Orig = ((cy + bh * 0.5f) - spec.padY) / spec.scale

                val left = (x1Orig / safeW).coerceIn(0f, 1f)
                val top = (y1Orig / safeH).coerceIn(0f, 1f)
                val right = (x2Orig / safeW).coerceIn(0f, 1f)
                val bottom = (y2Orig / safeH).coerceIn(0f, 1f)
                if (right <= left || bottom <= top) continue

                candidates.add(RoxUiDetection(enumCls, bestConf, left, top, right, bottom))
            }
            return nmsPerClass(candidates, iouThreshold)
        }

        internal fun nmsPerClass(
            detections: List<RoxUiDetection>,
            iouThreshold: Float = DEFAULT_IOU_THRESH
        ): List<RoxUiDetection> {
            if (detections.size <= 1) return detections
            val out = ArrayList<RoxUiDetection>()
            for ((_, group) in detections.groupBy { it.cls }) {
                val sorted = group.sortedByDescending { it.confidence }
                val kept = ArrayList<RoxUiDetection>()
                for (cand in sorted) {
                    if (kept.none { iou(it, cand) > iouThreshold }) {
                        kept.add(cand)
                    }
                }
                out.addAll(kept)
            }
            return out.sortedByDescending { it.confidence }
        }

        internal fun iou(a: RoxUiDetection, b: RoxUiDetection): Float {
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

        internal inline fun <T> runWithReadLock(
            lock: ReentrantReadWriteLock,
            isClosed: () -> Boolean,
            fallback: () -> T,
            block: () -> T
        ): T {
            if (isClosed()) return fallback()
            lock.readLock().lock()
            try {
                if (isClosed()) return fallback()
                return block()
            } finally {
                lock.readLock().unlock()
            }
        }

        internal fun closeWithWriteLock(
            lock: ReentrantReadWriteLock,
            markClosed: () -> Unit,
            alreadyClosed: () -> Boolean,
            closeBlock: () -> Unit
        ) {
            markClosed()
            lock.writeLock().lock()
            try {
                if (!alreadyClosed()) closeBlock()
            } finally {
                lock.writeLock().unlock()
            }
        }
    }

    private val sessionLock = ReentrantReadWriteLock()
    @Volatile private var closed = false
    private val nativeClosed = AtomicBoolean(false)

    /** Jalankan deteksi 18 elemen UI ROX pada satu frame layar (thread-safe terhadap [close]). */
    fun detectFrame(
        bitmap: Bitmap,
        confThreshold: Float = DEFAULT_CONF_THRESH
    ): RoxUiFrameResult = runWithReadLock(
        lock = sessionLock,
        isClosed = { closed },
        fallback = { RoxUiFrameResult(emptyList(), 0L) }
    ) {
        val t0 = System.nanoTime()
        val srcW = bitmap.width.coerceAtLeast(1)
        val srcH = bitmap.height.coerceAtLeast(1)
        val spec = computeLetterbox(srcW, srcH, INPUT_SIZE)

        val scaled = Bitmap.createScaledBitmap(bitmap, spec.scaledW, spec.scaledH, true)
        var inputTensor: OnnxTensor? = null
        var result: OrtSession.Result? = null
        var runOpts: OrtSession.RunOptions? = null
        try {
            // Optimasi preprocessing: hindari alokasi Bitmap 640x640 + Canvas, langsung scatter-normalize
            val plane = INPUT_SIZE * INPUT_SIZE
            val data = FloatArray(3 * plane)
            Arrays.fill(data, 114f / 255f) // padding abu-abu default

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
            // Optimasi: hindari konversi ke Array<Array<FloatArray>> yang alokasi jutaan objek
            val tensor = result[0] as OnnxTensor
            val shape = tensor.info.shape
            val numChannels = shape[1].toInt()
            val numAnchors = shape[2].toInt()
            val flat = ImageUtils.toFloatArray(tensor.floatBuffer)
            val dets = decodeYoloOutputFlat(
                flat = flat,
                numChannels = numChannels,
                numAnchors = numAnchors,
                srcW = srcW,
                srcH = srcH,
                spec = spec,
                numClasses = NUM_CLASSES,
                confThreshold = confThreshold,
                iouThreshold = DEFAULT_IOU_THRESH
            )
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
            RoxUiFrameResult(dets, elapsedMs)
        } catch (t: Throwable) {
            Log.w(TAG, "Inferensi RoxUiDetector gagal: ${t.message}")
            RoxUiFrameResult(emptyList(), (System.nanoTime() - t0) / 1_000_000L)
        } finally {
            try { result?.close() } catch (_: Throwable) {}
            try { inputTensor?.close() } catch (_: Throwable) {}
            runCatching { runOpts?.close() }
            if (scaled !== bitmap && !scaled.isRecycled) scaled.recycle()
        }
    }

    override fun close() {
        closeWithWriteLock(
            lock = sessionLock,
            markClosed = { closed = true },
            alreadyClosed = { !nativeClosed.compareAndSet(false, true) },
            closeBlock = { runCatching { session.close() } }
        )
    }
}
