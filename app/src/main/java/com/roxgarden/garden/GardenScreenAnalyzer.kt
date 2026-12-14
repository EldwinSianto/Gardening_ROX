package com.roxgarden.garden

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import com.roxgarden.ocr.OcrProcessor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.util.Calendar
import com.roxgarden.ui.DebugOverlayManager
import com.roxgarden.core.PerfStats
import com.roxgarden.core.ScreenId
import com.roxgarden.core.UiScreenGraph
import com.roxgarden.daily.OdinManager

/**
 * Ekstraksi dari GardenService: analisis status layar panen (OCR area gardening, pita tengah,
 * bar maturity fokus, full-screen fallback, cek stamina HUD), audit fast-path 1/10 (readOnly),
 * jadwal window G1/G2, dan template matching orb/region dekat pusat kalibrasi.
 */
class GardenScreenAnalyzer(
    private val context: Context,
    private val scope: CoroutineScope,
    private val perf: PerfStats,
    private val ocrProcessorProvider: () -> OcrProcessor?,
    private val debugOverlayProvider: () -> DebugOverlayManager?,
    private val odinManagerProvider: () -> OdinManager,
    private val looksLikeCaptcha: (String) -> Boolean,
    private val onCaptchaStatusHint: (String) -> Unit,
    private val onInvalidateRootDisplay: () -> Unit,
    private val getNoopTapStreak: () -> Int,
    private val isOdinDrainPending: () -> Boolean,
    private val getLastReadStamina: () -> Int?,
    private val getLastStaminaHudCheckMs: () -> Long,
    private val setLastStaminaHudCheckMs: (Long) -> Unit,
    private val onHudOdinRead: (odin: Int, nowMs: Long) -> Unit,
    private val onHudStaminaRead: (cur: Int, max: Int) -> Unit,
    private val onHud: (String) -> Unit,
    private val enableFastPathAudit: Boolean = false
) {

    enum class GardeningMode { BOTH, G1_ONLY, G2_ONLY }

    enum class StatusType {
        NORMAL,
        CAPTCHA_PRESENT,
        INSUFFICIENT_STAMINA,
        PLANT_NOT_READY,
        UNTIL_MATURITY,
        GATHERING,
        GARDENING_READY,
        GAME_POPUP,        // popup game (mis. "Welcome back to Midgard") → tutup via tombol X
        PANEL_STUCK,       // panel bot sendiri (world map / encyclopedia) nyangkut → tutup via Back
        TOP_TOOLBAR_OPEN,  // toolbar 5 baris kanan atas terbuka di HUD_MAIN menutupi orb Gardening
        CHARACTER_DEAD,    // overlay Valkyrie "Resurrect" saat karakter mati (HP 0)
    }

    data class GameStatus(val type: StatusType, val seconds: Int = 0)

    @Volatile private var observeOcrBusy = false
    private var auditFastPathCount = 0
    private var normalStreak = 0

    val gardeningOrbTmpl: Bitmap? by lazy {
        try { BitmapFactory.decodeStream(context.assets.open("map_icons/gardening_orb.png")) }
        catch (_: Throwable) { null }
    }

    companion object {
        private const val TAG = "GardenService"
        private const val GARDENING_BTN_X = 0.617f
        private const val GARDENING_BTN_Y = 0.447f
        private const val ORB_SEARCH_MARGIN = 0.05f
        private const val DELAY_LOOP = 3000L
        internal const val AUDIT_SAMPLE_EVERY = 10

        private val SEC_REGEX = Regex("""(\d+)\s*s""")

        // Mekanik game: G1 = jam genap menit :01–:39. Pergantian mode terjadi DI menit :40.
        internal fun isG1Window(hour: Int, minute: Int): Boolean =
            hour % 2 == 0 && minute in 1..39

        /** Sampling 1/N mulai dari panggilan ke-1 (callNumber 1, 11, 21, ...). */
        internal fun shouldSampleAudit(callNumber: Int, sampleEvery: Int = AUDIT_SAMPLE_EVERY): Boolean =
            sampleEvery > 0 && (callNumber - 1) % sampleEvery == 0

        internal fun isObtainedToast(lower: String): Boolean =
            "obtained" in lower || "diperoleh" in lower || "didapat" in lower

        internal fun isNoGardenToast(lower: String): Boolean =
            "not fully" in lower || "not grow" in lower ||
            "cannot garden" in lower || "can't garden" in lower ||
            "will not" in lower || "current period" in lower ||
            "insufficient" in lower || "stamina" in lower

        internal fun parseMaturitySeconds(lower: String): Int {
            val sec = SEC_REGEX.find(lower)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            return if (sec in 1..60) sec else 0
        }

        internal fun parseCannotGardenSeconds(lower: String): Int =
            (SEC_REGEX.find(lower)?.groupValues?.get(1)?.toIntOrNull() ?: 60).coerceIn(1, 60)
    }

    fun auditFastPath(shot: Bitmap) {
        if (!enableFastPathAudit) {
            if (!shot.isRecycled) shot.recycle()
            return
        }
        auditFastPathCount++
        if (!shouldSampleAudit(auditFastPathCount)) {
            if (!shot.isRecycled) shot.recycle()
            return
        }
        if (observeOcrBusy) {
            perf.bump("audit-dilewati")
            if (!shot.isRecycled) shot.recycle()
            return
        }
        observeOcrBusy = true
        scope.launch {
            try {
                // readOnly = true: murni mengamati, tidak boleh memutasi normalStreak / lastReadStamina.
                val v = try { perf.time(PerfStats.OCR) { analyzeScreen(shot, readOnly = true) } }
                        catch (_: Throwable) { null }
                when (v?.type) {
                    null -> perf.bump("audit-error")
                    StatusType.GARDENING_READY -> perf.bump("audit-sepakat")
                    StatusType.NORMAL, StatusType.GAME_POPUP, StatusType.PANEL_STUCK,
                    StatusType.TOP_TOOLBAR_OPEN, StatusType.CHARACTER_DEAD ->
                        perf.bump("audit-tak-jelas")
                    else -> {
                        perf.bump("audit-beda")
                        perf.bump("audit-beda-${v.type}")
                        Log.w(TAG, "AUDIT: template=orb siap, OCR=${v.type} → tap tadi kemungkinan no-op")
                        onHud("⚠ template≠OCR: ${v.type}")
                    }
                }
            } finally {
                if (!shot.isRecycled) shot.recycle()
                observeOcrBusy = false
            }
        }
    }

    fun regionPx(id: String, bitmap: Bitmap): IntArray? {
        val ov = debugOverlayProvider()
        ov?.markActive(id)
        val r = ov?.getRegion(id) ?: return null
        val x1 = (bitmap.width * r.x1f.coerceIn(0f, 1f)).toInt()
        val y1 = (bitmap.height * r.y1f.coerceIn(0f, 1f)).toInt()
        val x2 = (bitmap.width * r.x2f.coerceIn(0f, 1f)).toInt()
        val y2 = (bitmap.height * r.y2f.coerceIn(0f, 1f)).toInt()
        return intArrayOf(x1, y1, x2, y2)
    }

    fun gardeningCenter(screenW: Int, screenH: Int): Pair<Float, Float> {
        val r = debugOverlayProvider()?.getRegion("gardening")
        val cxPct = if (r != null) (r.x1f + r.x2f) / 2f else GARDENING_BTN_X
        val cyPct = if (r != null) (r.y1f + r.y2f) / 2f else GARDENING_BTN_Y
        return Pair(cxPct * screenW, cyPct * screenH)
    }

    fun currentMode(): GardeningMode {
        val prefs = context.getSharedPreferences("roxgarden_prefs", Context.MODE_PRIVATE)
        val str = prefs.getString("gardening_mode", "BOTH") ?: "BOTH"
        return try { GardeningMode.valueOf(str) } catch (_: Exception) { GardeningMode.BOTH }
    }

    fun shouldGardenNow(): Boolean {
        val cal = Calendar.getInstance()
        val h = cal.get(Calendar.HOUR_OF_DAY)
        val m = cal.get(Calendar.MINUTE)
        return when (currentMode()) {
            GardeningMode.BOTH -> true
            GardeningMode.G1_ONLY -> isG1Window(h, m)
            GardeningMode.G2_ONLY -> !isG1Window(h, m)
        }
    }

    /** Hitung delay ms sampai window mode aktif berikutnya. Mencari max 150 menit ke depan. */
    fun millisUntilNextWindow(): Long {
        val mode = currentMode()
        if (mode == GardeningMode.BOTH) return DELAY_LOOP
        if (shouldGardenNow()) return DELAY_LOOP

        val now = System.currentTimeMillis()
        val target = Calendar.getInstance()
        for (i in 1..150) {
            target.add(Calendar.MINUTE, 1)
            val h = target.get(Calendar.HOUR_OF_DAY)
            val m = target.get(Calendar.MINUTE)
            val isG1 = isG1Window(h, m)
            val valid = when (mode) {
                GardeningMode.G1_ONLY -> isG1
                GardeningMode.G2_ONLY -> !isG1
                else -> true
            }
            if (valid) {
                target.set(Calendar.SECOND, 0)
                target.set(Calendar.MILLISECOND, 0)
                return (target.timeInMillis - now).coerceAtLeast(DELAY_LOOP)
            }
        }
        return 60 * 60 * 1000L  // fallback 1 jam
    }

    fun analyzeScreen(bitmap: Bitmap, readOnly: Boolean = false): GameStatus {
        val processor = ocrProcessorProvider() ?: return GameStatus(StatusType.NORMAL)

        val statusText = ocrGardeningArea(processor, bitmap)
        if (statusText.isNotEmpty()) Log.d(TAG, "OCR status: '$statusText'")
        val lower = statusText.lowercase()

        if (looksLikeCaptcha(lower)) {
            if (!readOnly) onCaptchaStatusHint(statusText)
            return GameStatus(StatusType.CAPTCHA_PRESENT)
        }

        val state = when {
            "insufficient" in lower || "stamina" in lower ->
                GameStatus(StatusType.INSUFFICIENT_STAMINA)
            "maturity" in lower || "until" in lower -> {
                val sec = parseMaturitySeconds(lower)
                if (sec in 1..60) GameStatus(StatusType.UNTIL_MATURITY, sec)
                else GameStatus(StatusType.NORMAL)
            }
            "will not grow" in lower || "current period" in lower ->
                GameStatus(StatusType.PLANT_NOT_READY)
            "not fully grow" in lower || "not grow" in lower -> {
                val sec = readMaturityBarFocused(processor, bitmap) ?: 15
                GameStatus(StatusType.UNTIL_MATURITY, sec)
            }
            "cannot garden" in lower || "can't garden" in lower -> {
                val sec = parseCannotGardenSeconds(lower)
                Log.d(TAG, "Cannot garden, cooldown ~${sec}s")
                GameStatus(StatusType.UNTIL_MATURITY, sec)
            }
            UiScreenGraph.isGamePopup(lower) -> GameStatus(StatusType.GAME_POPUP)
            "gathering" in lower || "gather" in lower -> GameStatus(StatusType.GATHERING)
            "gardening" in lower -> GameStatus(StatusType.GARDENING_READY)
            else -> {
                if (readOnly) {
                    GameStatus(StatusType.NORMAL)
                } else {
                    normalStreak++
                    if (normalStreak == 3) {
                        Log.d(TAG, "OCR kosong 3× — reset display game, probe ulang")
                        onInvalidateRootDisplay()
                    }
                    if (normalStreak >= 2) {
                        normalStreak = 0
                        val fullText = try {
                            val r = processor.processImage(bitmap, includeAllConfidenceScores = true)
                            val w = bitmap.width.toFloat()
                            val h = bitmap.height.toFloat()
                            r.texts.indices.filter { i ->
                                val b = r.boxes[i].boundingRect()
                                val cx = (b.left + b.right) / 2f
                                val cy = (b.top + b.bottom) / 2f
                                UiScreenGraph.shouldIncludeOcrBox(cx / w, cy / h, r.texts[i].lowercase())
                            }.joinToString(" ") { r.texts[it] }.lowercase()
                        } catch (_: Throwable) { "" }
                        if (UiScreenGraph.identify(fullText).screen == ScreenId.CHARACTER_DEAD) {
                            Log.w(TAG, "Karakter mati (Resurrect) terdeteksi via full-screen OCR")
                            return GameStatus(StatusType.CHARACTER_DEAD)
                        }
                        if (UiScreenGraph.isGamePopup(fullText)) {
                            Log.d(TAG, "Popup game terdeteksi via full-screen OCR")
                            return GameStatus(StatusType.GAME_POPUP)
                        }
                        if (UiScreenGraph.isTopToolbarExpandedOnHud(fullText)) {
                            Log.w(TAG, "Toolbar kanan atas terbuka di HUD_MAIN via full-screen OCR")
                            return GameStatus(StatusType.TOP_TOOLBAR_OPEN)
                        }
                        if (UiScreenGraph.isStuckPanel(fullText)) {
                            Log.w(TAG, "Panel nyangkut terdeteksi via full-screen OCR")
                            return GameStatus(StatusType.PANEL_STUCK)
                        }
                        if (UiScreenGraph.isUnknownModalCoveringHud(bitmap, fullText)) {
                            Log.w(TAG, "Panel tak dikenal menutupi HUD (HP bar hilang) → PANEL_STUCK")
                            return GameStatus(StatusType.PANEL_STUCK)
                        }
                    }
                    GameStatus(StatusType.NORMAL)
                }
            }
        }
        if (getNoopTapStreak() > 0 &&
            (state.type == StatusType.GARDENING_READY || state.type == StatusType.NORMAL)) {
            val sec = readMaturityBarFocused(processor, bitmap)
            if (sec != null) {
                Log.d(TAG, "Maturity via pembacaan fokus: ${sec}s")
                return GameStatus(StatusType.UNTIL_MATURITY, sec)
            }
        }
        if (!readOnly && (state.type == StatusType.GARDENING_READY ||
            state.type == StatusType.PLANT_NOT_READY ||
            state.type == StatusType.UNTIL_MATURITY ||
            state.type == StatusType.NORMAL)) {
            val nowMs = System.currentTimeMillis()
            val needHudCheck = isOdinDrainPending() ||
                (state.type == StatusType.GARDENING_READY && !shouldGardenNow()) ||
                ((getLastReadStamina() ?: Int.MAX_VALUE) <= 50) ||
                (nowMs - getLastStaminaHudCheckMs() >= 15_000L)
            if (needHudCheck) {
                setLastStaminaHudCheckMs(nowMs)
                val hudTop = odinManagerProvider().readTopLeftHudFromBitmap(bitmap)
                if (hudTop.odin != null) {
                    onHudOdinRead(hudTop.odin, nowMs)
                }
                hudTop.stamina?.let { (cur, max) ->
                    onHudStaminaRead(cur, max)
                    if (cur < OdinManager.STAMINA_EMPTY_THRESHOLD) {
                        Log.d(TAG, "Stamina HUD habis ($cur/$max, odin=${hudTop.odin}) -> INSUFFICIENT_STAMINA")
                        return GameStatus(StatusType.INSUFFICIENT_STAMINA)
                    }
                }
            }
        }
        return state
    }

    fun readMaturityBarFocused(processor: OcrProcessor, bitmap: Bitmap): Int? {
        val x1 = (bitmap.width * 0.32f).toInt(); val y1 = (bitmap.height * 0.30f).toInt()
        val w = (bitmap.width * 0.36f).toInt(); val h = (bitmap.height * 0.25f).toInt()
        if (w <= 0 || h <= 0 || x1 + w > bitmap.width || y1 + h > bitmap.height) return null
        var crop: Bitmap? = null; var big: Bitmap? = null; var bin: Bitmap? = null
        return try {
            crop = Bitmap.createBitmap(bitmap, x1, y1, w, h)
            big = Bitmap.createScaledBitmap(crop, w * 3, h * 3, true)
            val px = IntArray(big.width * big.height)
            big.getPixels(px, 0, big.width, 0, 0, big.width, big.height)
            for (i in px.indices) {
                val p = px[i]
                val lum = ((p shr 16 and 0xFF) * 299 + (p shr 8 and 0xFF) * 587 + (p and 0xFF) * 114) / 1000
                px[i] = if (lum >= 180) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
            }
            bin = Bitmap.createBitmap(px, big.width, big.height, Bitmap.Config.ARGB_8888)
            val text = processor.processImage(bin, includeAllConfidenceScores = true)
                .texts.joinToString(" ").lowercase()
            if (text.isNotEmpty()) Log.d(TAG, "OCR bar fokus: '$text'")
            if ("matur" !in text && "until" !in text) return null
            SEC_REGEX.find(text)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in 1..60 }
        } catch (t: Throwable) {
            Log.w(TAG, "OCR bar fokus gagal: ${t.message}")
            null
        } finally {
            crop?.let { if (!it.isRecycled) it.recycle() }
            big?.let { if (!it.isRecycled) it.recycle() }
            bin?.let { if (!it.isRecycled) it.recycle() }
        }
    }

    fun readCenterBand(bitmap: Bitmap): String =
        perf.time(PerfStats.BAND) { readCenterBandImpl(bitmap) }

    private fun readCenterBandImpl(bitmap: Bitmap): String {
        val processor = ocrProcessorProvider() ?: return ""
        val x1 = (bitmap.width * 0.20f).toInt(); val y1 = (bitmap.height * 0.32f).toInt()
        val w = (bitmap.width * 0.60f).toInt(); val h = (bitmap.height * 0.26f).toInt()
        if (w <= 0 || h <= 0) return ""
        var crop: Bitmap? = null
        return try {
            crop = Bitmap.createBitmap(bitmap, x1, y1, w, h)
            processor.processImage(crop, includeAllConfidenceScores = true)
                .texts.joinToString(" ").lowercase()
        } catch (_: Throwable) { "" }
        finally { crop?.let { if (!it.isRecycled) it.recycle() } }
    }

    fun ocrRegion(processor: OcrProcessor, bitmap: Bitmap, regionId: String): String {
        val px = regionPx(regionId, bitmap) ?: return ""
        val w = px[2] - px[0]; val h = px[3] - px[1]
        if (w <= 0 || h <= 0) return ""
        var crop: Bitmap? = null
        return try {
            crop = Bitmap.createBitmap(bitmap, px[0], px[1], w, h)
            processor.processImage(crop, includeAllConfidenceScores = true).texts.joinToString(" ")
        } catch (e: Exception) {
            Log.e(TAG, "OCR $regionId error: ${e.message}")
            ""
        } finally {
            crop?.let { if (!it.isRecycled) it.recycle() }
        }
    }

    fun ocrGardeningArea(processor: OcrProcessor, bitmap: Bitmap): String {
        val gr = debugOverlayProvider()?.getRegion("gardening")
        val x1f = if (gr != null) (gr.x1f - 0.20f).coerceAtLeast(0f) else 0.30f
        val y1f = if (gr != null) (gr.y1f - 0.15f).coerceAtLeast(0f) else 0.20f
        val x2f = if (gr != null) (gr.x2f + 0.05f).coerceAtMost(1f) else 0.80f
        val y2f = if (gr != null) (gr.y2f + 0.25f).coerceAtMost(0.75f) else 0.70f

        val x1 = (bitmap.width * x1f).toInt()
        val y1 = (bitmap.height * y1f).toInt()
        val x2 = (bitmap.width * x2f).toInt()
        val y2 = (bitmap.height * y2f).toInt()
        val w = x2 - x1; val h = y2 - y1
        if (w <= 0 || h <= 0) return ""

        var crop: Bitmap? = null
        return try {
            crop = Bitmap.createBitmap(bitmap, x1, y1, w, h)
            processor.processImage(crop, includeAllConfidenceScores = true).texts.joinToString(" ")
        } catch (e: Exception) {
            Log.e(TAG, "OCR gardening area error: ${e.message}")
            ""
        } finally {
            crop?.let { if (!it.isRecycled) it.recycle() }
        }
    }

    fun findOrb(shot: Bitmap): Pair<Float, Float>? {
        val tmpl = gardeningOrbTmpl ?: return null
        return findGardeningOrb(shot, tmpl, gardeningCenter(shot.width, shot.height))
    }

    fun findGardeningOrb(screen: Bitmap, tmpl: Bitmap, center: Pair<Float, Float>): Pair<Float, Float>? =
        findTemplateNear(screen, tmpl, center, (screen.width * ORB_SEARCH_MARGIN).toInt(), 8000.0, "orb")

    fun findTemplateNear(
        screen: Bitmap, tmpl: Bitmap, center: Pair<Float, Float>,
        margin: Int, threshold: Double, tag: String
    ): Pair<Float, Float>? = perf.time(tag) { findTemplateNearImpl(screen, tmpl, center, margin, threshold, tag) }

    private fun findTemplateNearImpl(
        screen: Bitmap, tmpl: Bitmap, center: Pair<Float, Float>,
        margin: Int, threshold: Double, tag: String
    ): Pair<Float, Float>? {
        val sw = screen.width; val sh = screen.height
        val tw = tmpl.width; val th = tmpl.height
        if (sw - tw < 0 || sh - th < 0) return null
        val rl = (center.first - tw / 2f - margin).toInt().coerceIn(0, sw - tw)
        val rt = (center.second - th / 2f - margin).toInt().coerceIn(0, sh - th)
        val rr = (center.first + tw / 2f + margin).toInt().coerceIn(rl + tw, sw)
        val rb = (center.second + th / 2f + margin).toInt().coerceIn(rt + th, sh)
        val rw = rr - rl; val rh = rb - rt
        val screenPx = IntArray(rw * rh)
        screen.getPixels(screenPx, 0, rw, rl, rt, rw, rh)
        val tmplPx = IntArray(tw * th)
        tmpl.getPixels(tmplPx, 0, tw, 0, 0, tw, th)
        val maxDx = rw - tw; val maxDy = rh - th

        var bestSsd = Long.MAX_VALUE
        var bestDx = -1; var bestDy = -1
        val step = 2
        for (dy in 0..maxDy step step) {
            for (dx in 0..maxDx step step) {
                var ssd = 0L
                outer@ for (ty in 0 until th step step) {
                    for (tx in 0 until tw step step) {
                        val sp = screenPx[(dy + ty) * rw + (dx + tx)]
                        val tp = tmplPx[ty * tw + tx]
                        val dr = (sp shr 16 and 0xff) - (tp shr 16 and 0xff)
                        val dg = (sp shr 8 and 0xff) - (tp shr 8 and 0xff)
                        val db = (sp and 0xff) - (tp and 0xff)
                        ssd += (dr * dr + dg * dg + db * db).toLong()
                        if (ssd >= bestSsd) break@outer
                    }
                }
                if (ssd < bestSsd) { bestSsd = ssd; bestDx = dx; bestDy = dy }
            }
        }
        if (bestDx < 0) return null
        val sampled = ((tw + step - 1) / step) * ((th + step - 1) / step)
        val avg = bestSsd.toDouble() / sampled
        Log.d(TAG, "$tag SSD=${"%.0f".format(avg)} pos=(${rl + bestDx},${rt + bestDy})")
        return if (avg <= threshold) (rl + bestDx + tw / 2f) to (rt + bestDy + th / 2f) else null
    }
}
