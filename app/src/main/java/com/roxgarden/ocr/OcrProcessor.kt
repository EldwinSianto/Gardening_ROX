package com.roxgarden.ocr

import android.content.Context
import android.graphics.Bitmap
import android.graphics.PointF
import android.graphics.RectF
import android.util.Log
import ai.onnxruntime.*
import com.roxgarden.core.OrtSessionConfig
import java.io.File
import java.io.FileOutputStream
import java.util.Locale

data class CharacterBox(
    val text: String,
    val confidence: Float,
    val points: List<PointF>
)

data class OcrResult(
    val boxes: List<TextBox>,
    val texts: List<String>,
    val scores: List<Float>,
    val characters: List<List<CharacterBox>>
)

data class TextBox(
    val points: List<PointF>
) {
    fun boundingRect(): RectF {
        if (points.isEmpty()) {
            return RectF()
        }

        var minX = points[0].x
        var maxX = points[0].x
        var minY = points[0].y
        var maxY = points[0].y

        for (point in points) {
            if (point.x < minX) minX = point.x
            if (point.x > maxX) maxX = point.x
            if (point.y < minY) minY = point.y
            if (point.y > maxY) maxY = point.y
        }

        return RectF(minX, minY, maxX, maxY)
    }
}

data class DebugOptions(
    val saveCrops: Boolean = false,
    val logRecognition: Boolean = false,
    val outputDirectoryName: String = "onnx_ocr_debug"
)

class OcrProcessor(
    private val context: Context,
    private val modelFiles: ModelFiles,
    // Teks UI ROX selalu horizontal (tidak pernah terbalik 180°); matikan cls secara default
    // untuk menghemat RAM cls.onnx, inferensi cls, dan mencegah double-recognition.
    private val useAngleClassification: Boolean = false,
    private val debugOptions: DebugOptions = DebugOptions(),
    sharedDetectionSession: OrtSession? = null,
    sharedClassificationSession: OrtSession? = null,
    private val cropCollector: OcrCropCollector? = null,
    private val sessionLock: java.util.concurrent.locks.ReentrantReadWriteLock =
        java.util.concurrent.locks.ReentrantReadWriteLock(),
    // Tidak ada pemanggil produksi yang membaca OcrResult.characters; default false agar
    // tidak membuang CPU untuk orderPointsClockwise/atan2 dan alokasi PointF per karakter.
    private val buildCharacters: Boolean = false
) {
    companion object {
        private const val MIN_RECOGNITION_SCORE = 0.8f
        private const val FALLBACK_MIN_RECOGNITION_SCORE = 0.5f
        private const val ANGLE_ASPECT_RATIO_THRESHOLD = 0.5f
        private const val LOW_CONFIDENCE_THRESHOLD = 0.65f
        private const val DEBUG_TAG = "OnnxOcrDebug"

        /**
         * Logika penutupan sesi berbasis kepemilikan (murni JVM untuk unit test):
         * - recognition session SELALU ditutup (selalu milik sendiri).
         * - detection & classification hanya ditutup bila dimiliki sendiri.
         */
        internal fun closeOwnedSessions(
            ownsDet: Boolean,
            ownsCls: Boolean,
            closeDet: () -> Unit,
            closeRec: () -> Unit,
            closeCls: () -> Unit
        ) {
            runCatching { closeRec() }
            if (ownsDet) runCatching { closeDet() }
            if (ownsCls) runCatching { closeCls() }
        }

        /**
         * Jalankan inferensi di bawah READ lock: close() memakai WRITE lock sehingga
         * menunggu inferensi yang sedang berjalan selesai sebelum menutup sesi native
         * (mencegah SIGSEGV di libonnxruntime.so). Murni JVM untuk unit test.
         */
        internal inline fun <T> runWithReadLock(
            lock: java.util.concurrent.locks.ReentrantReadWriteLock,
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

        /**
         * Pilih hanya indeks crop yang benar-benar diputar 180° oleh classifier agar
         * recognizeText() kedua tidak mengulang inferensi pada gambar yang tidak berubah.
         * Murni JVM untuk unit test.
         */
        internal fun selectRotatedIndices(
            indices: List<Int>,
            rotatedFlags: List<Boolean>
        ): List<Int> {
            val n = minOf(indices.size, rotatedFlags.size)
            if (n == 0) return emptyList()
            val rotated = ArrayList<Int>()
            for (i in 0 until n) {
                if (rotatedFlags[i]) rotated.add(indices[i])
            }
            return rotated
        }

        /**
         * Tutup sesi di bawah WRITE lock. markClosed() dipanggil PALING DULU supaya
         * inferensi baru langsung memakai fallback, lalu writeLock() menunggu inferensi
         * yang sedang berjalan selesai sebelum closeBlock() dieksekusi. Idempoten.
         */
        internal fun closeWithWriteLock(
            lock: java.util.concurrent.locks.ReentrantReadWriteLock,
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

    // Diset true SEKETIKA saat close() dipanggil: inferensi baru langsung fallback,
    // writeLock menunggu OrtSession.run() yang sedang berjalan agar sesi native
    // tidak ditutup di tengah inferensi (SIGSEGV libonnxruntime.so).
    @Volatile private var closed = false
    private val nativeClosed = java.util.concurrent.atomic.AtomicBoolean(false)

    private val ortEnv = OrtEnvironment.getEnvironment()
    private val sessionOptions = OrtSessionConfig.createLowCpuOptions(dynamicInputShape = true)

    // Sesi yang dipinjam dari OcrProcessor lain TIDAK boleh ditutup saat close() ini dipanggil.
    private val ownsDetectionSession: Boolean = sharedDetectionSession == null
    private val ownsClassificationSession: Boolean = sharedClassificationSession == null

    private lateinit var detectionSession: OrtSession
    private lateinit var recognitionSession: OrtSession
    private var classificationSession: OrtSession? = null

    private lateinit var characterDict: List<String>

    init {
        loadSessions(sharedDetectionSession, sharedClassificationSession)
        loadCharacterDict()
    }

    private fun loadSessions(sharedDet: OrtSession?, sharedCls: OrtSession?) {
        var ownedDetection: OrtSession? = null
        var ownedRecognition: OrtSession? = null
        var ownedClassification: OrtSession? = null
        try {
            if (sharedDet == null) {
                ownedDetection = ortEnv.createSession(modelFiles.detectionModel.absolutePath, sessionOptions)
            }
            ownedRecognition = ortEnv.createSession(modelFiles.recognitionModel.absolutePath, sessionOptions)
            if (useAngleClassification && sharedCls == null) {
                ownedClassification = ortEnv.createSession(modelFiles.classificationModel.absolutePath, sessionOptions)
            }

            detectionSession = sharedDet ?: checkNotNull(ownedDetection)
            recognitionSession = checkNotNull(ownedRecognition)
            classificationSession = if (useAngleClassification) (sharedCls ?: ownedClassification) else null
        } catch (t: Throwable) {
            closeOwnedSessions(
                ownsDet = true,
                ownsCls = true,
                closeDet = { ownedDetection?.close() },
                closeRec = { ownedRecognition?.close() },
                closeCls = { ownedClassification?.close() }
            )
            runCatching { sessionOptions.close() }
            throw t
        }
    }

    /**
     * Buat OcrProcessor kedua (mis. khusus captcha) yang berbagi sesi det & cls dari
     * instance ini sehingga det.onnx & cls.onnx tidak dimuat dua kali ke RAM.
     */
    fun createWithSharedDetCls(
        newModelFiles: ModelFiles,
        cropCollector: OcrCropCollector? = null
    ): OcrProcessor =
        OcrProcessor(
            context = context,
            modelFiles = newModelFiles,
            useAngleClassification = useAngleClassification,
            debugOptions = debugOptions,
            sharedDetectionSession = detectionSession,
            sharedClassificationSession = classificationSession,
            cropCollector = cropCollector,
            sessionLock = sessionLock,
            buildCharacters = buildCharacters
        )

    private fun loadCharacterDict() {
        modelFiles.dictionaryFile.inputStream().use { stream ->
            val characters = stream.bufferedReader().readLines().toMutableList()
            characters.add(" ")
            characterDict = listOf("blank") + characters
        }
    }

    /**
     * Jalankan OCR hanya pada satu [OcrRoiSpec] yang di-crop lalu di-upscale sesuai
     * `roi.scaleFactor`, kemudian petakan seluruh koordinat hasil balik ke ruang piksel
     * bitmap penuh sehingga pemanggil tidak perlu mengubah logika koordinatnya.
     */
    fun processRegion(
        bitmap: Bitmap,
        roi: OcrRoiSpec,
        includeAllConfidenceScores: Boolean = false
    ): OcrResult {
        val srcWidth = bitmap.width
        val srcHeight = bitmap.height
        val info = OcrRoiHelper.computeScaledRoiInfo(srcWidth, srcHeight, roi)
            ?: return OcrResult(emptyList(), emptyList(), emptyList(), emptyList())

        var cropped: Bitmap? = null
        var upscaled: Bitmap? = null
        return try {
            cropped = Bitmap.createBitmap(
                bitmap,
                info.cropRect.left,
                info.cropRect.top,
                info.cropRect.width,
                info.cropRect.height
            )
            val inputBmp = if (info.scaledWidth != info.cropRect.width || info.scaledHeight != info.cropRect.height) {
                Bitmap.createScaledBitmap(cropped, info.scaledWidth, info.scaledHeight, true).also {
                    upscaled = it
                }
            } else {
                cropped
            }
            val roiResult = processImage(
                bitmap = inputBmp,
                includeAllConfidenceScores = includeAllConfidenceScores,
                contextTag = roi.tag
            )
            OcrRoiHelper.remapOcrResultToFullScreen(roiResult, info, srcWidth, srcHeight)
        } finally {
            val u = upscaled
            val c = cropped
            if (u != null && u !== c && u !== bitmap && !u.isRecycled) {
                u.recycle()
            }
            if (c != null && c !== bitmap && !c.isRecycled) {
                c.recycle()
            }
        }
    }

    /** Jalankan OCR terfokus pada beberapa [OcrRoiSpec] dan gabungkan hasilnya dalam koordinat layar penuh. */
    fun processRegions(
        bitmap: Bitmap,
        rois: List<OcrRoiSpec>,
        includeAllConfidenceScores: Boolean = false
    ): OcrResult {
        if (rois.isEmpty()) return OcrResult(emptyList(), emptyList(), emptyList(), emptyList())
        val partials = ArrayList<OcrResult>(rois.size)
        for (roi in rois) {
            partials.add(processRegion(bitmap, roi, includeAllConfidenceScores))
        }
        return OcrRoiHelper.mergeOcrResults(partials)
    }

    fun processImage(
        bitmap: Bitmap,
        includeAllConfidenceScores: Boolean = false,
        contextTag: String = "full"
    ): OcrResult = runWithReadLock(
        sessionLock,
        { closed },
        { OcrResult(emptyList(), emptyList(), emptyList(), emptyList()) }
    ) {
        processImageLocked(bitmap, includeAllConfidenceScores, contextTag)
    }

    private fun processImageLocked(
        bitmap: Bitmap,
        includeAllConfidenceScores: Boolean,
        contextTag: String
    ): OcrResult {
        // Step 1: Text Detection
        val detectionResult = detectText(bitmap)

        if (detectionResult.isEmpty()) {
            return OcrResult(emptyList(), emptyList(), emptyList(), emptyList())
        }

        // Step 2: Crop text regions. Deklarasi di luar try agar seluruh crop yang
        // sudah dibuat tetap di-recycle jika exception terjadi di tengah loop.
        val croppedImages = mutableListOf<Bitmap>()

        try {
            for ((index, box) in detectionResult.withIndex()) {
                val cropped = cropTextRegion(bitmap, box)
                croppedImages.add(cropped)
                saveDebugBitmap(cropped, "crop", index, "raw")
            }

            val classificationMask = BooleanArray(croppedImages.size)
            val rotationStates = BooleanArray(croppedImages.size)

            if (useAngleClassification) {
                val aspectCandidates = croppedImages.mapIndexedNotNull { index, image ->
                    val aspectRatio = image.width.toFloat() / image.height
                    if (aspectRatio < ANGLE_ASPECT_RATIO_THRESHOLD) index else null
                }
                classifyAndRotateIndices(
                    croppedImages,
                    aspectCandidates,
                    classificationMask,
                    rotationStates,
                    "angle_aspect"
                )
            }

            // Step 3: Text recognition
            val recognitionResults = recognizeText(croppedImages).toMutableList()

            if (useAngleClassification && recognitionResults.isNotEmpty()) {
                val lowConfidenceIndices = recognitionResults.mapIndexedNotNull { index, result ->
                    if (!classificationMask[index] && result.confidence < LOW_CONFIDENCE_THRESHOLD) index else null
                }

                if (lowConfidenceIndices.isNotEmpty()) {
                    val rotatedIndices = classifyAndRotateIndices(
                        croppedImages,
                        lowConfidenceIndices,
                        classificationMask,
                        rotationStates,
                        "angle_confidence"
                    )
                    // Hanya jalankan ulang recognizer untuk crop yang benar-benar diputar 180° —
                    // gambar yang tidak diputar identik dengan pass pertama.
                    if (rotatedIndices.isNotEmpty()) {
                        val refreshed = recognizeText(rotatedIndices.map { croppedImages[it] })
                        rotatedIndices.forEachIndexed { refreshedIndex, originalIndex ->
                            val current = recognitionResults[originalIndex]
                            val updated = refreshed[refreshedIndex]
                            recognitionResults[originalIndex] =
                                if (updated.confidence > current.confidence) updated else current
                        }
                    }
                }
            }

            if (debugOptions.logRecognition) {
                logDebug("Detected ${recognitionResults.size} regions")
                recognitionResults.forEachIndexed { index, result ->
                    logDebug("[$index] score=${"%.3f".format(result.confidence)} text=${result.text}")
                }
            }

            if (cropCollector != null) {
                for (i in recognitionResults.indices) {
                    val rec = recognitionResults[i]
                    cropCollector.maybeCollectBitmap(
                        bitmap = croppedImages[i],
                        predictedText = rec.text,
                        score = rec.confidence,
                        contextTag = contextTag
                    )
                }
            }

            val characterBoxesPerDetection = if (buildCharacters) {
                recognitionResults.mapIndexed { index, result ->
                    buildCharacterBoxes(
                        detectionResult[index],
                        result.characterSpans,
                        rotationStates[index]
                    )
                }
            } else {
                null
            }

            // Step 4: Filter by confidence score
            val minThreshold = if (includeAllConfidenceScores) FALLBACK_MIN_RECOGNITION_SCORE else MIN_RECOGNITION_SCORE
            val filteredResults = mutableListOf<TextBox>()
            val filteredTexts = mutableListOf<String>()
            val filteredScores = mutableListOf<Float>()
            val filteredCharacters = mutableListOf<List<CharacterBox>>()

            for (i in recognitionResults.indices) {
                val recognition = recognitionResults[i]
                if (recognition.confidence >= minThreshold) {
                    filteredResults.add(detectionResult[i])
                    filteredTexts.add(recognition.text)
                    filteredScores.add(recognition.confidence)
                    filteredCharacters.add(characterBoxesPerDetection?.get(i) ?: emptyList())
                }
            }
            if (filteredResults.isEmpty()) {
                val bestRecognition = recognitionResults.maxOfOrNull { it.confidence }
                val thresholdString = String.format(Locale.US, "%.2f", minThreshold)
                val bestRecognitionString = bestRecognition?.let { String.format(Locale.US, "%.3f", it) } ?: "none"
                Log.i(
                    DEBUG_TAG,
                    "Recognition produced no results. detections=${detectionResult.size}, " +
                        "includeAllConfidenceScores=$includeAllConfidenceScores, threshold=$thresholdString, " +
                        "bestRecognitionScore=$bestRecognitionString"
                )
            }

            return OcrResult(filteredResults, filteredTexts, filteredScores, filteredCharacters)
        } finally {
            croppedImages.forEach { img ->
                if (img !== bitmap && !img.isRecycled) {
                    img.recycle()
                }
            }
        }
    }

    private fun detectText(bitmap: Bitmap): List<TextBox> {
        val processor = TextDetector(detectionSession, ortEnv)
        return processor.detect(bitmap)
    }

    private fun cropTextRegion(bitmap: Bitmap, box: TextBox): Bitmap {
        val orderedPoints = ImageUtils.orderPointsClockwise(box.points)
        return ImageUtils.cropTextRegion(bitmap, orderedPoints)
    }

    private fun buildCharacterBoxes(
        textBox: TextBox,
        spans: List<CharacterSpan>,
        rotated: Boolean
    ): List<CharacterBox> {
        if (spans.isEmpty()) {
            return emptyList()
        }

        val ordered = ImageUtils.orderPointsClockwise(textBox.points)
        if (ordered.size != 4) {
            return emptyList()
        }

        val topLeft = ordered[0]
        val topRight = ordered[1]
        val bottomRight = ordered[2]
        val bottomLeft = ordered[3]

        val epsilon = 1e-4f

        return spans.mapNotNull { span ->
            var start = span.startRatio
            var end = span.endRatio

            if (rotated) {
                val reversedStart = 1f - end
                val reversedEnd = 1f - start
                start = reversedStart.coerceIn(0f, 1f)
                end = reversedEnd.coerceIn(start + epsilon, 1f)
            }

            val clampedStart = start.coerceIn(0f, 1f)
            val clampedEnd = end.coerceIn(clampedStart + epsilon, 1f)
            if (clampedEnd - clampedStart <= epsilon) {
                return@mapNotNull null
            }

            val topStart = interpolate(topLeft, topRight, clampedStart)
            val topEnd = interpolate(topLeft, topRight, clampedEnd)
            val bottomStart = interpolate(bottomLeft, bottomRight, clampedStart)
            val bottomEnd = interpolate(bottomLeft, bottomRight, clampedEnd)

            CharacterBox(
                text = span.text,
                confidence = span.confidence,
                points = listOf(topStart, topEnd, bottomEnd, bottomStart)
            )
        }
    }

    private fun interpolate(start: PointF, end: PointF, ratio: Float): PointF {
        val clamped = ratio.coerceIn(0f, 1f)
        return PointF(
            start.x + (end.x - start.x) * clamped,
            start.y + (end.y - start.y) * clamped
        )
    }

    private fun classifyAndRotateIndices(
        images: MutableList<Bitmap>,
        indices: List<Int>,
        classificationMask: BooleanArray,
        rotationStates: BooleanArray,
        stageLabel: String
    ): List<Int> {
        if (!useAngleClassification || indices.isEmpty()) {
            return emptyList()
        }

        val session = classificationSession
            ?: throw IllegalStateException("Angle classification requested but model not loaded")

        val classifier = TextClassifier(session, ortEnv)
        val subset = indices.map { images[it] }
        val outputs = classifier.classifyAndRotate(subset)
        val rotatedFlags = ArrayList<Boolean>(outputs.size)

        indices.forEachIndexed { idx, imageIndex ->
            classificationMask[imageIndex] = true
            val output = outputs[idx]
            rotatedFlags.add(output.rotated)
            val old = images[imageIndex]
            if (output.rotated) {
                rotationStates[imageIndex] = !rotationStates[imageIndex]
            }
            images[imageIndex] = output.bitmap
            if (output.rotated && output.bitmap !== old && !old.isRecycled) {
                old.recycle()
            }
            saveDebugBitmap(output.bitmap, "crop", imageIndex, stageLabel)
        }
        return selectRotatedIndices(indices, rotatedFlags)
    }

    private fun recognizeText(images: List<Bitmap>): List<RecognitionResult> {
        val recognizer = TextRecognizer(recognitionSession, ortEnv, characterDict, buildSpans = buildCharacters)
        return recognizer.recognize(images)
    }

    private fun saveDebugBitmap(bitmap: Bitmap, prefix: String, index: Int, stage: String) {
        if (!debugOptions.saveCrops) {
            return
        }

        runCatching {
            val directory = File(context.cacheDir, debugOptions.outputDirectoryName)
            if (!directory.exists()) {
                directory.mkdirs()
            }

            val fileName = String.format(Locale.US, "%s_%03d_%s.png", prefix, index, stage)
            val outputFile = File(directory, fileName)
            FileOutputStream(outputFile).use { stream ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)
            }
        }.onFailure { error ->
            Log.w(DEBUG_TAG, "Failed to save debug bitmap: ${error.message}")
        }
    }

    private fun logDebug(message: String) {
        if (debugOptions.logRecognition) {
            Log.d(DEBUG_TAG, message)
        }
    }

    fun close() {
        closeWithWriteLock(
            lock = sessionLock,
            markClosed = { closed = true },
            alreadyClosed = { !nativeClosed.compareAndSet(false, true) }
        ) {
            closeOwnedSessions(
                ownsDetectionSession,
                ownsClassificationSession,
                { detectionSession.close() },
                { recognitionSession.close() },
                { classificationSession?.close() }
            )
            runCatching { sessionOptions.close() }
        }
    }
}

