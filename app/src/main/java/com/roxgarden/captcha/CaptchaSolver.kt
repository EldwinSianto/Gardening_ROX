package com.roxgarden.captcha

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.RectF
import android.os.Environment
import android.os.Handler
import android.util.Log
import com.roxgarden.ocr.OcrProcessor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import com.roxgarden.MainActivity

/**
 * Ekstraksi dari GardenService: deteksi CAPTCHA (template Confirm self-learning + OCR region
 * kecil/lebar), pembacaan soal matematika (model rec khusus + fallback OCR), deteksi & tap
 * numpad, verifikasi penutupan popup, serta pembatalan aman saat STOP (`cancel()`).
 */
class CaptchaSolver(
    private val context: Context,
    private val scope: CoroutineScope,
    private val handler: Handler,
    private val isRunning: () -> Boolean,
    private val isOcrReady: () -> Boolean,
    private val ocrProcessorProvider: () -> OcrProcessor?,
    private val captchaOcrProvider: () -> OcrProcessor?,
    private val getLoopGeneration: () -> Long,
    private val getScreenWidth: () -> Int,
    private val getScreenHeight: () -> Int,
    private val getCaptchaStatusHint: () -> String,
    private val captureScreen: () -> Bitmap?,
    private val performTap: (Float, Float, String) -> Unit,
    private val regionPx: (String, Bitmap) -> IntArray?,
    private val ocrRegion: (OcrProcessor, Bitmap, String) -> String,
    private val ocrGardeningArea: (OcrProcessor, Bitmap) -> String,
    private val findTemplateNear: (Bitmap, Bitmap, Pair<Float, Float>, Int, Double, String) -> Pair<Float, Float>?,
    private val onInterceptTriggered: () -> Unit,
    private val onHud: (String) -> Unit,
    private val onIncrementFail: () -> Unit,
    private val onResetFail: () -> Unit,
    private val onResumeAfterDelay: (Long) -> Unit,
    private val onResumeAfterDelayOrStop: (Long) -> Unit
) {

    @Volatile private var captchaJob: Job? = null
    @Volatile private var captchaConfirmTmpl: Bitmap? = null
    @Volatile private var captchaTmplLoaded = false
    @Volatile private var captchaTmplSuppressedUntil = 0L
    private var numpadTemplateCache: Map<Char, Bitmap>? = null

    // Fallback hardcoded untuk 1280x720 jika template matching gagal.
    private val numpadFallback: Map<Char, Pair<Float, Float>> = mapOf(
        '1' to Pair(831f, 410f), '2' to Pair(907f, 410f), '3' to Pair(983f, 410f),
        '4' to Pair(831f, 484f), '5' to Pair(907f, 484f), '6' to Pair(983f, 484f), '0' to Pair(1059f, 484f),
        '7' to Pair(831f, 558f), '8' to Pair(907f, 558f), '9' to Pair(983f, 558f), '✓' to Pair(1059f, 558f)
    )

    companion object {
        private const val TAG = "GardenService"
        private const val DELAY_CAPTCHA_TIMEOUT = 35_000L
        private const val NUMPAD_TEMPLATE_THRESHOLD = 2500.0

        private val TIMER_REGEX = Regex("""\d{2}:\d{2}""")
        private val MULT_X_REGEX = Regex("""[xX](?=\s*\d)""")
        private val CAPTCHA_MATH_PATTERN = Regex("""(?<!\d)\d{1,2}\s*[+\-*/]\s*\d{1,2}(?!\d)""")
        private val MATH_EXPR_REGEX = Regex("""(?<!\d)(\d{1,2})\s*([+\-*/])\s*(\d{1,2})(?!\d)""")
        private val STANDALONE_J_REGEX = Regex("""(?<![a-zA-Z])j(?![a-zA-Z])""")
        private val NO_OP_REGEX = Regex("""(?<=\d)\s*no\s*(?=\d)""")
        private val EQ_OP_REGEX = Regex("""(?<=\d)\s*=\s*(?=\d)""")
        private val CAPTCHA_KEYWORDS = listOf("activity", "verify", "playing", "question", "answer")

        internal fun normalizeMathSymbols(s: String): String = s
            .replace(TIMER_REGEX, " ")   // timer popup "00:14" bukan soal
            .replace("×", "*").replace("÷", "/")
            .replace("•", "*").replace("·", "*")
            .replace(MULT_X_REGEX, "*")
            .replace("—", "-").replace("–", "-").replace("一", "-")

        // Butuh ≥2 SINYAL INDEPENDEN agar OCR acak di scene game (mis. "4-4") tidak memicu false alarm.
        internal fun looksLikeCaptcha(text: String): Boolean {
            val norm = normalizeMathSymbols(text)
            var signals = 0
            if (CAPTCHA_MATH_PATTERN.containsMatchIn(norm)) signals++
            if ("confirm" in norm) signals++
            signals += CAPTCHA_KEYWORDS.count { it in norm }
            return signals >= 2
        }

        internal fun extractMathQuestion(text: String): Triple<Int, String, Int>? {
            val m = MATH_EXPR_REGEX.find(text) ?: return null
            return Triple(m.groupValues[1].toInt(), m.groupValues[2], m.groupValues[3].toInt())
        }

        internal fun evaluateMath(a: Int, op: String, b: Int): Int = when (op) {
            "+" -> a + b
            "-" -> a - b
            "*" -> a * b
            "/" -> if (b != 0) a / b else -1
            else -> -1
        }
    }

    fun cancel() {
        captchaJob?.cancel()
        captchaJob = null
    }

    fun looksLikeCaptchaText(text: String): Boolean = looksLikeCaptcha(text)

    fun detectCaptchaPopup(bitmap: Bitmap): Boolean {
        val processor = ocrProcessorProvider() ?: return false
        val lower = normalizeMathSymbols(ocrRegion(processor, bitmap, "captcha").lowercase())
        return CAPTCHA_MATH_PATTERN.containsMatchIn(lower) || "confirm" in lower ||
            CAPTCHA_KEYWORDS.any { it in lower }
    }

    fun detectCaptchaWide(bitmap: Bitmap): Boolean {
        val processor = ocrProcessorProvider() ?: return false
        return looksLikeCaptcha(ocrGardeningArea(processor, bitmap).lowercase())
    }

    internal fun confirmTemplate(): Bitmap? {
        if (!captchaTmplLoaded) {
            captchaTmplLoaded = true
            captchaConfirmTmpl = try {
                val f = File(context.filesDir, "captcha_confirm.png")
                if (f.exists()) BitmapFactory.decodeFile(f.absolutePath) else null
            } catch (_: Throwable) { null }
            captchaConfirmTmpl?.let { Log.d(TAG, "template Confirm captcha dimuat ${it.width}×${it.height}") }
        }
        return captchaConfirmTmpl
    }

    private fun saveConfirmTemplate(cropped: Bitmap, box: RectF, cxAbs: Float, cyAbs: Float) {
        try {
            val sh = getScreenHeight()
            val sw = getScreenWidth()
            val cyFrac = cyAbs / sh
            if (cyFrac !in 0.55f..0.85f) {
                Log.w(TAG, "abaikan simpan template Confirm: posisi Y tidak wajar (${"%.3f".format(cyFrac)})")
                return
            }
            val pad = 4
            val l = (box.left.toInt() - pad).coerceAtLeast(0)
            val t = (box.top.toInt() - pad).coerceAtLeast(0)
            val r = (box.right.toInt() + pad).coerceAtMost(cropped.width)
            val b = (box.bottom.toInt() + pad).coerceAtMost(cropped.height)
            if (r - l < 20 || b - t < 10) return
            val tmpl = Bitmap.createBitmap(cropped, l, t, r - l, b - t)
            FileOutputStream(File(context.filesDir, "captcha_confirm.png")).use {
                tmpl.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
            context.getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE).edit()
                .putFloat("captcha_confirm_cx", cxAbs / sw)
                .putFloat("captcha_confirm_cy", cyAbs / sh)
                .apply()
            captchaConfirmTmpl = tmpl   // langsung aktif; dipegang cache, jangan recycle
            captchaTmplLoaded = true
            Log.d(TAG, "template Confirm captcha disimpan ${tmpl.width}×${tmpl.height} @ (${cxAbs.toInt()},${cyAbs.toInt()})")
        } catch (t: Throwable) {
            Log.w(TAG, "gagal simpan template confirm: ${t.message}")
        }
    }

    private fun captchaConfirmHit(shot: Bitmap): Boolean {
        val tmpl = confirmTemplate() ?: return false
        val prefs = context.getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE)
        val cx = prefs.getFloat("captcha_confirm_cx", -1f)
        val cy = prefs.getFloat("captcha_confirm_cy", -1f)
        if (cx < 0 || cy < 0) return false
        val center = cx * shot.width to cy * shot.height
        return findTemplateNear(shot, tmpl, center, (shot.width * 0.03f).toInt(), 6000.0, "captchaConfirm") != null
    }

    /**
     * PENJAGA CAPTCHA untuk jendela buta + cek murah di loop utama.
     * Return true = bitmap DISERAHKAN ke handleCaptcha (caller JANGAN recycle & harus berhenti).
     */
    fun interceptCaptcha(shot: Bitmap, forceOcr: Boolean = false): Boolean {
        val hit = captchaConfirmHit(shot)
        if (!hit && !forceOcr) return false
        val trusted = System.currentTimeMillis() >= captchaTmplSuppressedUntil
        if (!(hit && trusted) && !detectCaptchaPopup(shot) && !detectCaptchaWide(shot)) return false
        Log.w(TAG, "PENJAGA: captcha terdeteksi di jendela buta → tangani sekarang")
        onHud("🔢 CAPTCHA terdeteksi (penjaga)")
        if (!isRunning()) {
            if (!shot.isRecycled) shot.recycle()
            return false
        }
        onInterceptTriggered()
        handleCaptcha(shot)
        return true
    }

    private fun saveCaptchaCrop(bitmap: Bitmap) {
        val cp = regionPx("captcha", bitmap) ?: run {
            val dir = File(context.getExternalFilesDir(null), "captcha_crops")
            dir.mkdirs()
            val file = File(dir, "captcha_${System.currentTimeMillis()}.png")
            try {
                FileOutputStream(file).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                Log.d(TAG, "Captcha crop saved (full): ${file.absolutePath}")
            } catch (e: Exception) {
                Log.w(TAG, "Captcha crop save gagal: ${e.message}")
            }
            return
        }
        val w = cp[2] - cp[0]; val h = cp[3] - cp[1]
        if (w <= 0 || h <= 0) return
        val crop = try {
            Bitmap.createBitmap(bitmap, cp[0], cp[1], w, h)
        } catch (_: Exception) { return }
        val dir = File(context.getExternalFilesDir(null), "captcha_crops")
        dir.mkdirs()
        val file = File(dir, "captcha_${System.currentTimeMillis()}.png")
        try {
            FileOutputStream(file).use { crop.compress(Bitmap.CompressFormat.PNG, 100, it) }
            Log.d(TAG, "Captcha crop saved: ${file.absolutePath}")
        } catch (e: Exception) {
            Log.w(TAG, "Captcha crop save gagal: ${e.message}")
        } finally {
            crop.recycle()
        }
    }

    private fun parseMathQuestion(bitmap: Bitmap): Triple<Int, String, Int>? {
        val processor = ocrProcessorProvider() ?: return null

        // 0. PRIMARY: model rec khusus captcha (shared det+cls + rec captcha-rec-v1).
        val capProcessor = captchaOcrProvider()
        if (capProcessor != null) {
            val cp0 = regionPx("captcha", bitmap)
            if (cp0 != null) {
                val cw0 = cp0[2] - cp0[0]; val ch0 = cp0[3] - cp0[1]
                if (cw0 > 0 && ch0 > 0) {
                    val crop0 = try { Bitmap.createBitmap(bitmap, cp0[0], cp0[1], cw0, ch0) } catch (_: Throwable) { null }
                    if (crop0 != null) {
                        val up0 = Bitmap.createScaledBitmap(crop0, cw0 * 3, ch0 * 3, true)
                        try {
                            val texts = capProcessor.processImage(up0, includeAllConfidenceScores = true).texts
                            Log.d(TAG, "CAPTCHA model rec: ${texts.joinToString(" | ")}")
                            for (t in texts) {
                                val norm = t.replace("·", "*").replace("×", "*").replace(" ", "")
                                extractMathQuestion(norm)?.let { q ->
                                    Log.d(TAG, "CAPTCHA soal dari model rec: ${q.first} ${q.second} ${q.third}")
                                    if (!up0.isRecycled) try { up0.recycle() } catch (_: Throwable) {}
                                    if (!crop0.isRecycled) try { crop0.recycle() } catch (_: Throwable) {}
                                    return q
                                }
                            }
                        } catch (e: Throwable) {
                            Log.e(TAG, "CAPTCHA model rec error: ${e.message}")
                        }
                        if (!up0.isRecycled) try { up0.recycle() } catch (_: Throwable) {}
                        if (!crop0.isRecycled) try { crop0.recycle() } catch (_: Throwable) {}
                    }
                }
            }
        }

        // 1. Direct OCR dari region "captcha" yang dikalibrasi — upscale 2×
        val cp = regionPx("captcha", bitmap)
        if (cp != null) {
            val cw = cp[2] - cp[0]; val ch2 = cp[3] - cp[1]
            if (cw > 0 && ch2 > 0) {
                val cropped = try { Bitmap.createBitmap(bitmap, cp[0], cp[1], cw, ch2) } catch (_: Throwable) { null }
                if (cropped != null) {
                    val upscaled = Bitmap.createScaledBitmap(cropped, cw * 2, ch2 * 2, true)
                    val variants = mutableListOf<Pair<String, Bitmap>>()
                    variants.add("raw2x" to upscaled)

                    var found: Triple<Int, String, Int>? = null
                    for ((label, img) in variants) {
                        if (found != null) break
                        try {
                            val t = processor.processImage(img, includeAllConfidenceScores = true).texts.joinToString(" ")
                            Log.d(TAG, "CAPTCHA OCR [$label]: '$t'")
                            val normalized = t.replace("·", "*").replace("×", "*").replace("÷", "/")
                                .replace(STANDALONE_J_REGEX, "1")
                                .replace(TIMER_REGEX, " ")
                            extractMathQuestion(normalized)?.let { q ->
                                Log.d(TAG, "CAPTCHA soal dari OCR [$label]: ${q.first} ${q.second} ${q.third}")
                                found = q
                            }
                        } catch (_: Throwable) {}
                    }
                    for ((_, img) in variants) { if (img !== cropped && img !== upscaled && !img.isRecycled) try { img.recycle() } catch (_: Throwable) {} }
                    if (!upscaled.isRecycled) try { upscaled.recycle() } catch (_: Throwable) {}
                    if (!cropped.isRecycled) try { cropped.recycle() } catch (_: Throwable) {}
                    if (found != null) return found
                }
            }
        }

        // 3. Hint OCR dari status text popup
        val hint = getCaptchaStatusHint()
        if (hint.isNotEmpty()) {
            extractMathQuestion(hint)?.let { q ->
                Log.d(TAG, "CAPTCHA soal dari hint: ${q.first} ${q.second} ${q.third}")
                return q
            }
        }

        // 4. Fallback: multi-crop OCR
        val cpFb = regionPx("captcha", bitmap) ?: return null
        val chFb = cpFb[3] - cpFb[1]
        val cropRegions = listOf(
            intArrayOf(cpFb[0], cpFb[1] + (chFb * 0.30f).toInt(), cpFb[2], cpFb[1] + (chFb * 0.65f).toInt()),
            intArrayOf(cpFb[0], cpFb[1], cpFb[2], cpFb[3])
        )

        for ((idx, a) in cropRegions.withIndex()) {
            val w = a[2] - a[0]; val h = a[3] - a[1]
            if (w <= 0 || h <= 0) continue
            val cropped = try {
                Bitmap.createBitmap(bitmap, a[0], a[1], w, h)
            } catch (_: Throwable) { continue }

            val candidates = mutableListOf<String>()
            val forOcr = preprocessForOcr(cropped)
            try {
                val t = processor.processImage(forOcr, includeAllConfidenceScores = true).texts.joinToString(" ")
                if (t.isNotEmpty()) candidates.add(t)
            } catch (_: Throwable) {} finally {
                if (!forOcr.isRecycled) try { forOcr.recycle() } catch (_: Throwable) {}
            }
            try {
                val t = processor.processImage(cropped, includeAllConfidenceScores = true).texts.joinToString(" ")
                if (t.isNotEmpty() && t !in candidates) candidates.add(t)
            } catch (_: Throwable) {}

            if (!cropped.isRecycled) try { cropped.recycle() } catch (_: Throwable) {}
            if (candidates.isEmpty()) continue

            for (candidate in candidates) {
                Log.d(TAG, "CAPTCHA OCR [crop=$idx]: '$candidate'")
                val normalized = candidate
                    .replace(TIMER_REGEX, " ")
                    .replace("#", "+")
                    .replace("•", "*").replace("·", "*")
                    .replace(NO_OP_REGEX, "-")
                    .replace("×", "*").replace("÷", "/")
                    .replace(MULT_X_REGEX, "*")
                    .replace("米", "*")
                    .replace("—", "-").replace("–", "-").replace("一", "-")
                    .replace(EQ_OP_REGEX, "-")
                    .replace("=", " ")
                    .replace(STANDALONE_J_REGEX, "1")

                val q = extractMathQuestion(normalized) ?: continue
                Log.d(TAG, "CAPTCHA soal: ${q.first} ${q.second} ${q.third}")
                return q
            }
        }
        return null
    }

    fun handleCaptcha(bitmap: Bitmap) {
        if (!isRunning()) {
            if (!bitmap.isRecycled) bitmap.recycle()
            return
        }
        if (!isOcrReady() || ocrProcessorProvider() == null) {
            if (!bitmap.isRecycled) bitmap.recycle()
            Log.e(TAG, "OCR belum ready, tunggu 10s")
            onResumeAfterDelay(10000)
            return
        }

        val capGen = getLoopGeneration()
        captchaJob?.cancel()
        captchaJob = scope.launch outer@{
            val bmpH = bitmap.height   // simpan dimensi — bitmap di-recycle sebelum callback bersarang
            var retryBitmap: Bitmap = bitmap
            try {
                saveCaptchaCrop(bitmap)
                if (!isRunning() || capGen != getLoopGeneration()) return@outer
                var question = parseMathQuestion(bitmap)
                var retryCount = 0
                while (question == null && retryCount < 3) {
                    retryCount++
                    Log.d(TAG, "CAPTCHA: OCR gagal, retry $retryCount/3 dalam 1500ms...")
                    delay(1500)
                    if (!isRunning() || capGen != getLoopGeneration()) return@outer
                    val fresh = captureScreen()
                    if (fresh != null) {
                        if (retryBitmap !== bitmap) retryBitmap.recycle()
                        retryBitmap = fresh
                        question = parseMathQuestion(retryBitmap)
                    }
                }
                if (question == null) {
                    val stillThere = detectCaptchaPopup(retryBitmap) || detectCaptchaWide(retryBitmap)
                    if (!isRunning() || capGen != getLoopGeneration()) return@outer
                    if (stillThere && confirmTemplate() == null) findAndLearnConfirm(retryBitmap)
                    if (retryBitmap !== bitmap && !retryBitmap.isRecycled) retryBitmap.recycle()
                    if (!bitmap.isRecycled) bitmap.recycle()
                    if (!stillThere) {
                        Log.w(TAG, "CAPTCHA: false alarm (soal tak terbaca & popup tak terkonfirmasi) → lanjut normal")
                        onHud("↩ false alarm captcha, lanjut")
                        captchaTmplSuppressedUntil = System.currentTimeMillis() + 60_000L
                        handler.post { onResumeAfterDelay(3000) }
                        return@outer
                    }
                    Log.d(TAG, "CAPTCHA: soal tidak terbaca setelah $retryCount retry, tunggu ${DELAY_CAPTCHA_TIMEOUT}ms")
                    onIncrementFail()
                    handler.post { onResumeAfterDelayOrStop(DELAY_CAPTCHA_TIMEOUT) }
                    return@outer
                }

                if (!isRunning() || capGen != getLoopGeneration()) return@outer
                val (confirmX, confirmY) = findAndLearnConfirm(bitmap)

                val (a, op, b) = question
                val answer = evaluateMath(a, op, b)

                saveCaptchaScreenshot(retryBitmap, a, op, b, answer)
                if (retryBitmap !== bitmap && !retryBitmap.isRecycled) retryBitmap.recycle()
                if (!bitmap.isRecycled) bitmap.recycle()

                if (answer < 0) {
                    Log.d(TAG, "CAPTCHA: gagal solve, tunggu ${DELAY_CAPTCHA_TIMEOUT}ms")
                    onIncrementFail()
                    handler.post { onResumeAfterDelayOrStop(DELAY_CAPTCHA_TIMEOUT) }
                    return@outer
                }

                Log.d(TAG, "CAPTCHA: $a $op $b = $answer")

                val fConfirmX = confirmX; val fConfirmY = confirmY

                if (!isRunning() || capGen != getLoopGeneration()) return@outer
                handler.post {
                    if (!isRunning() || capGen != getLoopGeneration()) return@post
                    try {
                        // Tap input field (~13% di atas Confirm)
                        val inputX = fConfirmX + (-6..6).random()
                        val inputY = fConfirmY - (bmpH * 0.13f) + (-6..6).random()
                        Log.d(TAG, "Tap input field ($inputX, $inputY)")
                        performTap(inputX, inputY, "Captcha:input")

                        handler.postDelayed({
                            if (!isRunning() || capGen != getLoopGeneration()) return@postDelayed
                            captchaJob = scope.launch inner@{
                                try {
                                    if (!isRunning() || capGen != getLoopGeneration()) return@inner
                                    val numpadBitmap = captureScreen()
                                    if (numpadBitmap == null) {
                                        onIncrementFail()
                                        handler.post { onResumeAfterDelayOrStop(DELAY_CAPTCHA_TIMEOUT) }
                                        return@inner
                                    }
                                    if (!isRunning() || capGen != getLoopGeneration()) {
                                        if (!numpadBitmap.isRecycled) numpadBitmap.recycle()
                                        return@inner
                                    }
                                    detectAndTapNumpad(answer.toString(), numpadBitmap, fConfirmX, fConfirmY)
                                } catch (ce: CancellationException) {
                                    throw ce
                                } catch (t: Throwable) {
                                    Log.e(TAG, "Numpad handling crash: ${t.javaClass.simpleName}: ${t.message}")
                                    onIncrementFail()
                                    handler.post { onResumeAfterDelayOrStop(DELAY_CAPTCHA_TIMEOUT) }
                                }
                            }
                        }, 1200)
                    } catch (t: Throwable) {
                        Log.e(TAG, "Captcha input tap crash: ${t.javaClass.simpleName}: ${t.message}")
                        onIncrementFail()
                        onResumeAfterDelayOrStop(DELAY_CAPTCHA_TIMEOUT)
                    }
                }

            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.e(TAG, "CAPTCHA error: ${t.javaClass.simpleName}: ${t.message}")
                onIncrementFail()
                handler.post { onResumeAfterDelayOrStop(DELAY_CAPTCHA_TIMEOUT) }
            } finally {
                if (retryBitmap !== bitmap && !retryBitmap.isRecycled) retryBitmap.recycle()
                if (!bitmap.isRecycled) bitmap.recycle()
            }
        }
    }

    private fun findAndLearnConfirm(bitmap: Bitmap): Pair<Float, Float> {
        val cp = regionPx("captcha", bitmap) ?: intArrayOf(
            (bitmap.width * 0.330).toInt(), (bitmap.height * 0.280).toInt(),
            (bitmap.width * 0.720).toInt(), (bitmap.height * 0.850).toInt()
        )
        val x1 = cp[0]; val y1 = cp[1]; val x2 = cp[2]; val y2 = cp[3]
        val prefs = context.getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE)
        val savedCx = prefs.getFloat("captcha_confirm_cx", -1f)
        val savedCy = prefs.getFloat("captcha_confirm_cy", -1f)
        var confirmX = if (savedCx in 0.30f..0.70f) bitmap.width * savedCx else bitmap.width * 0.500f
        var confirmY = if (savedCy in 0.55f..0.85f) bitmap.height * savedCy else bitmap.height * 0.695f
        val processor = ocrProcessorProvider() ?: return confirmX to confirmY
        val searchY2 = minOf(bitmap.height, y2 + (bitmap.height * 0.30f).toInt())
        var cropped: Bitmap? = null
        try {
            cropped = Bitmap.createBitmap(bitmap, x1, y1, x2 - x1, searchY2 - y1)
            val result = processor.processImage(cropped, includeAllConfidenceScores = true)
            for (i in result.texts.indices) {
                if (result.texts[i].lowercase().contains("confirm")) {
                    val box = result.boxes[i].boundingRect()
                    confirmX = box.centerX() + x1
                    confirmY = box.centerY() + y1
                    Log.d(TAG, "Found 'Confirm' at ($confirmX, $confirmY)")
                    saveConfirmTemplate(cropped, box, confirmX, confirmY)
                    break
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "cari Confirm gagal: ${t.message}")
        } finally {
            cropped?.let { if (!it.isRecycled) it.recycle() }
        }
        return confirmX to confirmY
    }

    private fun getNumpadTemplates(): Map<Char, Bitmap> {
        numpadTemplateCache?.let { return it }
        val paths = mapOf(
            '0' to "numpad/btn_0.png", '1' to "numpad/btn_1.png",
            '2' to "numpad/btn_2.png", '3' to "numpad/btn_3.png",
            '4' to "numpad/btn_4.png", '5' to "numpad/btn_5.png",
            '6' to "numpad/btn_6.png", '7' to "numpad/btn_7.png",
            '8' to "numpad/btn_8.png", '9' to "numpad/btn_9.png",
            '✓' to "numpad/btn_check.png"
        )
        val loaded = paths.mapNotNull { (ch, path) ->
            try {
                val bm = context.assets.open(path).use { BitmapFactory.decodeStream(it) }
                ch to bm
            } catch (_: Exception) {
                Log.w(TAG, "Template load gagal: $path")
                null
            }
        }.toMap()
        numpadTemplateCache = loaded
        Log.d(TAG, "Numpad templates loaded: ${loaded.keys.sorted()}")
        return loaded
    }

    private fun findNumpadByTemplate(screen: Bitmap, needed: Set<Char>): Map<Char, Pair<Float, Float>> {
        val templates = getNumpadTemplates()
        val result = mutableMapOf<Char, Pair<Float, Float>>()

        val rx = (screen.width * 0.50f).toInt()
        val ry = (screen.height * 0.42f).toInt()
        val rw = screen.width - rx
        val rh = (screen.height * 0.90f).toInt() - ry
        if (rw <= 0 || rh <= 0) return result

        val regionPixels = IntArray(rw * rh)
        screen.getPixels(regionPixels, 0, rw, rx, ry, rw, rh)

        for (ch in needed) {
            val tmpl = templates[ch] ?: continue
            val tw = tmpl.width; val th = tmpl.height
            val maxDx = rw - tw; val maxDy = rh - th
            if (maxDx < 0 || maxDy < 0) continue

            val tPixels = IntArray(tw * th)
            tmpl.getPixels(tPixels, 0, tw, 0, 0, tw, th)

            var bestSad = Long.MAX_VALUE
            var bestDx = -1; var bestDy = -1
            val step = 2

            for (dy in 0..maxDy step step) {
                for (dx in 0..maxDx step step) {
                    var sad = 0L
                    outer@ for (ty in 0 until th step step) {
                        for (tx in 0 until tw step step) {
                            val sp = regionPixels[(dy + ty) * rw + (dx + tx)]
                            val tp = tPixels[ty * tw + tx]
                            val dr = (sp shr 16 and 0xff) - (tp shr 16 and 0xff)
                            val dg = (sp shr 8 and 0xff) - (tp shr 8 and 0xff)
                            val db = (sp and 0xff) - (tp and 0xff)
                            sad += (dr * dr + dg * dg + db * db).toLong()
                            if (sad >= bestSad) break@outer
                        }
                    }
                    if (sad < bestSad) { bestSad = sad; bestDx = dx; bestDy = dy }
                }
            }

            if (bestDx < 0) continue
            val sampledPx = ((tw + step - 1) / step) * ((th + step - 1) / step)
            val avgSad = bestSad.toDouble() / sampledPx
            Log.d(TAG, "Template '$ch': pos=(${rx + bestDx},${ry + bestDy}) avgSAD=${"%.0f".format(avgSad)}")
            if (avgSad <= NUMPAD_TEMPLATE_THRESHOLD) {
                result[ch] = Pair((rx + bestDx + tw / 2).toFloat(), (ry + bestDy + th / 2).toFloat())
            }
        }

        Log.d(TAG, "Template match result: ${result.keys.sorted()} / needed: ${needed.sorted()}")
        return result
    }

    private fun detectAndTapNumpad(answer: String, bitmap: Bitmap, confirmX: Float, confirmY: Float) {
        if (!isRunning()) {
            if (!bitmap.isRecycled) bitmap.recycle()
            return
        }
        captchaJob = scope.launch {
            try {
                val needed = answer.toSet() + '✓'
                val matched = findNumpadByTemplate(bitmap, needed)
                if (!bitmap.isRecycled) bitmap.recycle()
                if (!isRunning()) return@launch
                if (matched.isEmpty()) {
                    Log.w(TAG, "Numpad tidak terdeteksi di layar — batalkan tap agar tidak nyasar ke menu kanan")
                    onIncrementFail()
                    handler.post { onResumeAfterDelayOrStop(DELAY_CAPTCHA_TIMEOUT) }
                    return@launch
                }
                val allFound = needed.all { it in matched }
                if (allFound) {
                    Log.d(TAG, "Numpad: template matching OK — pakai hardcoded positions (template hanya untuk verifikasi)")
                } else {
                    Log.w(TAG, "Numpad: template matching tidak lengkap (${matched.keys}), pakai hardcoded fallback")
                }
                val positions: Map<Char, Pair<Float, Float>> = numpadFallback

                handler.post {
                    if (!isRunning()) return@post
                    var delayMs = 0L
                    for (digit in answer) {
                        val pos = positions[digit] ?: run {
                            Log.e(TAG, "Numpad: digit '$digit' tidak ditemukan")
                            onIncrementFail()
                            onResumeAfterDelayOrStop(DELAY_CAPTCHA_TIMEOUT)
                            return@post
                        }
                        handler.postDelayed({
                            if (!isRunning()) return@postDelayed
                            val jitter = (-5..5).random().toFloat()
                            performTap(pos.first + jitter, pos.second + jitter, "Captcha:digit")
                            Log.d(TAG, "Tap digit '$digit' at (${pos.first.toInt()}, ${pos.second.toInt()})")
                        }, delayMs)
                        delayMs += (300..700).random().toLong()
                    }
                    delayMs += (400..800).random().toLong()
                    val checkPos = positions['✓'] ?: numpadFallback['✓']!!
                    handler.postDelayed({
                        if (!isRunning()) return@postDelayed
                        val j = (-5..5).random().toFloat()
                        performTap(checkPos.first + j, checkPos.second + j, "Captcha:check")
                        Log.d(TAG, "Tap numpad checkmark at (${checkPos.first.toInt()}, ${checkPos.second.toInt()})")
                    }, delayMs)
                    delayMs += (400..600).random().toLong()
                    tapConfirmUntilDone(confirmX, confirmY, 0, delayMs)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.e(TAG, "detectAndTapNumpad crash: ${t.javaClass.simpleName}: ${t.message}", t)
                onIncrementFail()
                handler.post { onResumeAfterDelayOrStop(DELAY_CAPTCHA_TIMEOUT) }
            } finally {
                if (!bitmap.isRecycled) bitmap.recycle()
            }
        }
    }

    private fun tapConfirmUntilDone(confirmX: Float, confirmY: Float, attempt: Int, delayMs: Long) {
        if (attempt >= 4) {
            Log.e(TAG, "CAPTCHA: max attempts, resume")
            onIncrementFail()
            onResumeAfterDelayOrStop(2000)
            return
        }
        handler.postDelayed({
            if (!isRunning()) return@postDelayed
            performTap(confirmX + (-8..8).random(), confirmY + (-8..8).random(), "Captcha:confirm")
            Log.d(TAG, "CAPTCHA: Tap Confirm #${attempt + 1}")

            handler.postDelayed(object : Runnable {
                override fun run() {
                    if (!isRunning()) return
                    captchaJob = scope.launch verify@{
                        if (!isRunning()) return@verify
                        val bitmap = captureScreen() ?: run {
                            if (isRunning()) {
                                onIncrementFail()
                                handler.post { onResumeAfterDelayOrStop(2000) }
                            }
                            return@verify
                        }
                        if (!isRunning()) {
                            if (!bitmap.isRecycled) bitmap.recycle()
                            return@verify
                        }
                        val stillCaptcha = detectCaptchaPopup(bitmap)
                        if (!bitmap.isRecycled) bitmap.recycle()
                        handler.post {
                            if (!isRunning()) return@post
                            if (!stillCaptcha) {
                                Log.d(TAG, "CAPTCHA: Sukses! Popup hilang setelah ${attempt + 1} tap")
                                onResetFail()
                                onResumeAfterDelay(1000)
                                return@post
                            }
                            tapConfirmUntilDone(confirmX, confirmY, attempt + 1, 800)
                        }
                    }
                }
            }, 1200)
        }, delayMs)
    }

    private fun saveCaptchaScreenshot(bitmap: Bitmap, a: Int, op: String, b: Int, answer: Int) {
        try {
            val dir = File(context.getExternalFilesDir(Environment.DIRECTORY_PICTURES), "captcha")
            if (!dir.exists()) dir.mkdirs()
            val opName = when (op) { "+" -> "add"; "-" -> "sub"; "*" -> "mul"; "/" -> "div"; else -> "unk" }
            val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val file = File(dir, "captcha_${ts}_${a}${opName}${b}_ans${answer}.png")
            FileOutputStream(file).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            Log.d(TAG, "Captcha screenshot saved: ${file.name}")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to save captcha screenshot: ${e.message}")
        }
    }

    private fun preprocessForOcr(bitmap: Bitmap, scaleFactor: Float = 3.0f): Bitmap {
        val w = (bitmap.width * scaleFactor).toInt().coerceAtLeast(1)
        val h = (bitmap.height * scaleFactor).toInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(bitmap, w, h, true)
        val pixels = IntArray(w * h)
        scaled.getPixels(pixels, 0, w, 0, 0, w, h)
        if (!scaled.sameAs(bitmap)) scaled.recycle()

        var sum = 0L
        for (p in pixels) {
            val r = (p shr 16) and 0xFF; val g = (p shr 8) and 0xFF; val b = p and 0xFF
            sum += (0.299f * r + 0.587f * g + 0.114f * b).toLong()
        }
        val threshold = (sum / pixels.size).toInt()
        for (i in pixels.indices) {
            val p = pixels[i]; val r = (p shr 16) and 0xFF; val g = (p shr 8) and 0xFF; val b = p and 0xFF
            val gray = (0.299f * r + 0.587f * g + 0.114f * b).toInt()
            pixels[i] = if (gray > threshold) 0xFFFFFFFF.toInt() else 0xFF000000.toInt()
        }
        val output = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        output.setPixels(pixels, 0, w, 0, 0, w, h)
        return output
    }
}
