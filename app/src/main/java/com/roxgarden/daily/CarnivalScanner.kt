package com.roxgarden.daily

import android.graphics.Bitmap
import android.util.Log
import com.roxgarden.ocr.OcrProcessor
import kotlinx.coroutines.delay
import com.roxgarden.core.BotConfig
import com.roxgarden.core.ScreenId
import com.roxgarden.core.UiScreenGraph

enum class CarnivalTaskId(val label: String) {
    MISSION_BOARD("Mission Board"),
    CHAMBER_OF_COMMERCE("Chamber of Commerce"),
    GUILD_ORDERS("Guild Orders")
}

data class CarnivalTaskStatus(
    val id: CarnivalTaskId,
    val done: Boolean,
    val current: Int?,
    val max: Int?,
    val remaining: Int,
    val cardX: Float?,
    val cardY: Float?
)

data class CarnivalSnapshot(
    val panelOpen: Boolean,
    val tasks: Map<CarnivalTaskId, CarnivalTaskStatus>,
    val dayKey: String,
    val scannedAtMs: Long
) {
    fun isTaskDone(id: CarnivalTaskId): Boolean = tasks[id]?.done == true

    fun remainingFor(id: CarnivalTaskId, defaultMax: Int = 10): Int =
        tasks[id]?.remaining ?: defaultMax
}

/**
 * Pemindai status tugas harian lewat panel Carnival.
 *
 * Membuka panel Carnival sekali lalu membaca status nyata dari server (centang hijau ✓
 * dan hitungan `cur/max`) untuk semua aktivitas harian yang terdaftar (`Mission Board`,
 * `Chamber of Commerce`, dst.), sehingga bot langsung sinkron kalau sebagian misi sudah
 * dikerjakan manual atau setelah server reset pukul 05:00.
 */
class CarnivalScanner(
    private val capture: () -> Bitmap?,
    private val tap: (Float, Float) -> Unit,
    private val ocrProvider: () -> OcrProcessor?,
    private val loadAsset: (String) -> Bitmap?,
    private val hud: (String) -> Unit,
    private val closePanels: suspend () -> Unit
) {
    companion object {
        private const val TAG = "CarnivalScanner"

        // Konstanta terkalibrasi dari DailyMissionRunner (ruang kanonik 1280×720):
        private val CARNIVAL_RECT = floatArrayOf(0.60f, 0.0f, 0.80f, 0.16f)
        private const val CARNIVAL_TEXT_Y_MAX = 0.20f
        private const val CARNIVAL_TEXT_X_MIN = 0.55f
        private const val CARNIVAL_LABEL_TO_ICON_DY = 22f
        // Threshold 8500 (bukan 25000) agar langit/background kosong tak pernah false-match saat toolbar terlipat.
        private const val CARNIVAL_TEMPLATE_THRESHOLD = 8500.0
        private const val CARNIVAL_FALLBACK_X = 0.698f
        private const val CARNIVAL_FALLBACK_Y = 0.069f
        private const val TOOLBAR_TOGGLE_X = 0.815f
        private const val TOOLBAR_TOGGLE_Y = 0.064f

        private val MB_DONE_RECT = floatArrayOf(0.478f, 0.628f, 0.549f, 0.727f)
        private const val MB_DONE_THRESHOLD = 6000.0
        private val MB_COUNT_RECT = floatArrayOf(0.44f, 0.60f, 0.60f, 0.76f)

        private const val D_SETTLE = 1200L
        private const val D_OPEN = 1600L
        private const val CACHE_TTL_MS = 15 * 60_000L
        internal val FRAC_REGEX = Regex("""(\d{1,2})\s*/\s*(\d{1,2})""")

        // Terukur di screenshot Carnival asli: centang hijau ✓ = ~6.40% piksel kotak badge,
        // sedangkan kartu yang belum selesai = 0.00%.
        internal const val GREEN_CHECK_RATIO_THRESHOLD = 0.020

        /** Hitung rasio piksel hijau cerah (centang ✓) pada area [x0, x1) × [y0, y1). */
        internal fun computeVividGreenRatio(
            pixels: IntArray,
            w: Int,
            h: Int,
            x0: Int,
            y0: Int,
            x1: Int,
            y1: Int
        ): Double {
            if (w <= 0 || h <= 0) return 0.0
            val cl = x0.coerceIn(0, w)
            val ct = y0.coerceIn(0, h)
            val cr = x1.coerceIn(cl, w)
            val cb = y1.coerceIn(ct, h)
            val total = (cr - cl) * (cb - ct)
            if (total <= 0) return 0.0
            var greenCount = 0
            for (y in ct until cb) {
                val rowOff = y * w
                for (x in cl until cr) {
                    val px = pixels[rowOff + x]
                    val r = (px shr 16) and 0xff
                    val g = (px shr 8) and 0xff
                    val b = px and 0xff
                    if (g >= 130 && (g - r) >= 45 && (g - b) >= 45) {
                        greenCount++
                    }
                }
            }
            return greenCount.toDouble() / total.toDouble()
        }
    }

    private val tmplCache = mutableMapOf<String, Bitmap?>()
    @Volatile private var cachedSnapshot: CarnivalSnapshot? = null

    internal fun norm(s: String): String = s.lowercase().filter { it.isLetterOrDigit() }

    private fun getTemplate(path: String): Bitmap? =
        tmplCache.getOrPut(path) { loadAsset(path) }

    private suspend fun captureRetry(): Bitmap? {
        repeat(4) {
            val b = capture()
            if (b != null) return b
            delay(250)
        }
        return null
    }

    private fun findTemplate(
        screen: Bitmap,
        tmpl: Bitmap,
        rectFrac: FloatArray,
        threshold: Double
    ): Pair<Float, Float>? {
        val sw = screen.width; val sh = screen.height
        val tw = tmpl.width; val th = tmpl.height
        val rl = (rectFrac[0] * sw).toInt().coerceIn(0, sw - 1)
        val rt = (rectFrac[1] * sh).toInt().coerceIn(0, sh - 1)
        val rr = (rectFrac[2] * sw).toInt().coerceIn(rl, sw)
        val rb = (rectFrac[3] * sh).toInt().coerceIn(rt, sh)
        if (rr - rl < tw || rb - rt < th) return null

        // Baca piksel HANYA kotak pencarian. Dulu satu layar penuh (IntArray 3.7MB per
        // panggilan) padahal kotaknya kecil, jadi GC ikut bekerja di tiap poll.
        val rw = rr - rl; val rh = rb - rt
        val screenPx = IntArray(rw * rh)
        screen.getPixels(screenPx, 0, rw, rl, rt, rw, rh)
        val tmplPx = IntArray(tw * th)
        tmpl.getPixels(tmplPx, 0, tw, 0, 0, tw, th)

        var bestSsd = Long.MAX_VALUE
        var bestDx = -1; var bestDy = -1
        val step = 2
        for (dy in rt..(rb - th) step step) {
            for (dx in rl..(rr - tw) step step) {
                var ssd = 0L
                outer@ for (ty in 0 until th step step) {
                    for (tx in 0 until tw step step) {
                        val sp = screenPx[(dy - rt + ty) * rw + (dx - rl + tx)]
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
        return if (avg <= threshold) (bestDx + tw / 2f) to (bestDy + th / 2f) else null
    }

    /** Deteksi ikon centang hijau (✓) tepat di atas teks label kartu Carnival. */
    private fun hasGreenCheckmark(screen: Bitmap, cardX: Float, cardY: Float, label: String): Boolean {
        val sw = screen.width; val sh = screen.height
        val rx0 = (cardX - sw * 0.035f).toInt().coerceIn(0, sw - 1)
        val ry0 = (cardY - sh * 0.095f).toInt().coerceIn(0, sh - 1)
        val rx1 = (cardX + sw * 0.035f).toInt().coerceIn(rx0 + 1, sw)
        val ry1 = (cardY - sh * 0.015f).toInt().coerceIn(ry0 + 1, sh)
        val cw = rx1 - rx0; val ch = ry1 - ry0
        val buf = IntArray(cw * ch)
        screen.getPixels(buf, 0, cw, rx0, ry0, cw, ch)
        val ratio = computeVividGreenRatio(buf, cw, ch, 0, 0, cw, ch)
        val hit = ratio >= GREEN_CHECK_RATIO_THRESHOLD
        Log.d(TAG, "$label greenCheck=${"%.2f".format(ratio * 100)}% (hit=$hit)")
        return hit
    }

    private suspend fun findAndTapCarnival(tries: Int): Boolean {
        val tmpl = getTemplate("map_icons/carnival.png")
        if (tmpl != null) {
            repeat(tries) {
                val screen = captureRetry()
                if (screen != null) {
                    val hit = findTemplate(screen, tmpl, CARNIVAL_RECT, CARNIVAL_TEMPLATE_THRESHOLD)
                    screen.recycle()
                    if (hit != null) {
                        tap(hit.first, hit.second)
                        return true
                    }
                }
                if (it + 1 < tries) delay(500)
            }
        }

        val ocr = ocrProvider() ?: return false
        val screen = captureRetry() ?: return false
        val w = screen.width.toFloat(); val h = screen.height.toFloat()
        val res = try {
            ocr.processImage(screen, includeAllConfidenceScores = true)
        } catch (_: Throwable) { null } finally {
            if (!screen.isRecycled) screen.recycle()
        } ?: return false

        for (i in res.texts.indices) {
            if (!norm(res.texts[i]).contains("carnival")) continue
            val r = res.boxes[i].boundingRect()
            val cx = (r.left + r.right) / 2f
            val cy = (r.top + r.bottom) / 2f
            if (cy <= h * CARNIVAL_TEXT_Y_MAX && cx >= w * CARNIVAL_TEXT_X_MIN) {
                val ty = cy - CARNIVAL_LABEL_TO_ICON_DY
                Log.d(TAG, "Carnival via teks (${cx.toInt()},${ty.toInt()})")
                tap(cx, ty)
                return true
            }
        }
        return false
    }

    private suspend fun isCarnivalPanelOpen(): Boolean {
        val ocr = ocrProvider() ?: return false
        val screen = captureRetry() ?: return false
        val h = screen.height.toFloat()
        val joined = try {
            val res = ocr.processImage(screen, includeAllConfidenceScores = true)
            res.texts.indices.filter { i ->
                val b = res.boxes[i].boundingRect()
                (b.top + b.bottom) / 2f <= h * UiScreenGraph.CHAT_TOP_FRAC
            }.joinToString(" ") { res.texts[it] }.lowercase()
        } catch (_: Throwable) {
            ""
        } finally {
            if (!screen.isRecycled) screen.recycle()
        }
        return UiScreenGraph.identify(joined).screen == ScreenId.CARNIVAL
    }

    private suspend fun openCarnival(): Boolean {
        if (isCarnivalPanelOpen()) return true
        if (findAndTapCarnival(1)) {
            delay(D_OPEN)
            if (isCarnivalPanelOpen()) return true
        }
        Log.d(TAG, "Carnival belum terbuka -> buka toolbar kanan-atas")
        val s = captureRetry()
        val w = s?.width?.toFloat() ?: 1280f
        val h = s?.height?.toFloat() ?: 720f
        s?.recycle()
        tap(TOOLBAR_TOGGLE_X * w, TOOLBAR_TOGGLE_Y * h)
        delay(D_SETTLE)
        if (!findAndTapCarnival(1)) {
            Log.d(TAG, "Carnival fallback koordinat terkalibrasi (${(CARNIVAL_FALLBACK_X * w).toInt()},${(CARNIVAL_FALLBACK_Y * h).toInt()})")
            tap(CARNIVAL_FALLBACK_X * w, CARNIVAL_FALLBACK_Y * h)
        }
        delay(D_OPEN)
        return isCarnivalPanelOpen()
    }

    /**
     * Parse seluruh status kartu yang terlihat dari SATU frame panel Carnival.
     * Tidak me-recycle [screen] karena pemanggil yang memegangnya.
     */
    private fun parseCarnivalFrame(screen: Bitmap): CarnivalSnapshot {
        val w = screen.width.toFloat()
        val h = screen.height.toFloat()
        val nowMs = System.currentTimeMillis()
        val dayKey = BotConfig.dailyResetKey(nowMs)
        val ocr = ocrProvider() ?: return CarnivalSnapshot(false, emptyMap(), dayKey, nowMs)

        val res = try {
            ocr.processImage(screen, includeAllConfidenceScores = true)
        } catch (t: Throwable) {
            Log.w(TAG, "OCR panel Carnival error: ${t.message}")
            null
        } ?: return CarnivalSnapshot(false, emptyMap(), dayKey, nowMs)

        val joined = norm(res.texts.joinToString(" "))
        val panelOpen = joined.contains("missionboard") ||
            joined.contains("chamberofcommerce") ||
            joined.contains("carnival") ||
            joined.contains("guildorder") ||
            joined.contains("trialillusion")
        if (!panelOpen) {
            return CarnivalSnapshot(false, emptyMap(), dayKey, nowMs)
        }

        val doneTmpl = getTemplate("map_icons/mission_board_done.png")
        val tasks = mutableMapOf<CarnivalTaskId, CarnivalTaskStatus>()

        // 1. Mission Board (pakai region/template terkalibrasi + fallback centang hijau warna)
        var mbCur: Int? = null; var mbMax: Int? = null
        var mbX: Float? = null; var mbY: Float? = null
        for (i in res.texts.indices) {
            val raw = res.texts[i].trim()
            val n = norm(raw)
            val r = res.boxes[i].boundingRect()
            val cx = (r.left + r.right) / 2f
            val cy = (r.top + r.bottom) / 2f
            if (n.contains("missionboard")) {
                mbX = cx; mbY = cy
            }
            if (cx in (w * MB_COUNT_RECT[0])..(w * MB_COUNT_RECT[2]) &&
                cy in (h * MB_COUNT_RECT[1])..(h * MB_COUNT_RECT[3])) {
                FRAC_REGEX.find(raw)?.let { m ->
                    val c = m.groupValues[1].toIntOrNull()
                    val mx = m.groupValues[2].toIntOrNull()
                    if (c != null && mx != null && mx in 1..20 && c in 0..mx) {
                        mbCur = c; mbMax = mx
                    }
                }
            }
        }
        val mbCheck = (doneTmpl != null && findTemplate(screen, doneTmpl, MB_DONE_RECT, MB_DONE_THRESHOLD) != null) ||
            (mbX != null && mbY != null && hasGreenCheckmark(screen, mbX, mbY, "MissionBoard"))
        val mbDone = if (mbCur != null && mbMax != null && mbCur!! < mbMax!!) false
        else mbCheck || (mbCur != null && mbMax != null && mbCur!! >= mbMax!!)
        val mbRem = when {
            mbDone -> 0
            mbCur != null && mbMax != null -> (mbMax!! - mbCur!!).coerceAtLeast(0)
            else -> 10
        }
        tasks[CarnivalTaskId.MISSION_BOARD] = CarnivalTaskStatus(
            id = CarnivalTaskId.MISSION_BOARD,
            done = mbDone,
            current = mbCur,
            max = mbMax,
            remaining = mbRem,
            cardX = mbX,
            cardY = mbY
        )

        // 2. Chamber of Commerce (CoC) — deteksi kartu & hitungannya untuk Fase 4
        var cocX: Float? = null; var cocY: Float? = null
        for (i in res.texts.indices) {
            val n = norm(res.texts[i])
            if (n.contains("chamberofcommerce") || n.contains("chamber") || n.contains("commerce")) {
                val r = res.boxes[i].boundingRect()
                val cx = (r.left + r.right) / 2f
                val cy = (r.top + r.bottom) / 2f
                if (cy in (h * 0.18f)..(h * 0.84f)) {
                    cocX = cx; cocY = cy
                    break
                }
            }
        }
        if (cocX != null && cocY != null) {
            var cocCur: Int? = null; var cocMax: Int? = null
            for (i in res.texts.indices) {
                val raw = res.texts[i].trim()
                val m = FRAC_REGEX.find(raw) ?: continue
                val r = res.boxes[i].boundingRect()
                val cx = (r.left + r.right) / 2f
                val cy = (r.top + r.bottom) / 2f
                if (kotlin.math.abs(cx - cocX) <= w * 0.10f &&
                    (cy - cocY) in (-h * 0.16f)..(h * 0.06f)) {
                    val c = m.groupValues[1].toIntOrNull()
                    val mx = m.groupValues[2].toIntOrNull()
                    if (c != null && mx != null && mx in 1..20 && c in 0..mx) {
                        cocCur = c; cocMax = mx
                        break
                    }
                }
            }
            val cocCheck = hasGreenCheckmark(screen, cocX, cocY, "CoC")
            val cocCurVal = cocCur
            val cocMaxVal = cocMax
            val cocDone = if (cocCurVal != null && cocMaxVal != null && cocCurVal < cocMaxVal) false
            else cocCheck || (cocCurVal != null && cocMaxVal != null && cocCurVal >= cocMaxVal)
            val cocRem = when {
                cocDone -> 0
                cocCurVal != null && cocMaxVal != null -> (cocMaxVal - cocCurVal).coerceAtLeast(0)
                else -> 10
            }
            tasks[CarnivalTaskId.CHAMBER_OF_COMMERCE] = CarnivalTaskStatus(
                id = CarnivalTaskId.CHAMBER_OF_COMMERCE,
                done = cocDone,
                current = cocCur,
                max = cocMax,
                remaining = cocRem,
                cardX = cocX,
                cardY = cocY
            )
            Log.d(TAG, "CoC terdeteksi di (${cocX.toInt()},${cocY.toInt()}) check=$cocCheck count=${cocCur ?: "-"}/${cocMax ?: "-"}")
        }

        // 3. Guild Orders — deteksi kartu & hitungannya (x/8) di panel Carnival
        var goX: Float? = null; var goY: Float? = null
        for (i in res.texts.indices) {
            val n = norm(res.texts[i])
            if (n.contains("guildorder")) {
                val r = res.boxes[i].boundingRect()
                val cx = (r.left + r.right) / 2f
                val cy = (r.top + r.bottom) / 2f
                if (cy in (h * 0.18f)..(h * 0.84f)) {
                    goX = cx; goY = cy
                    break
                }
            }
        }
        if (goX != null && goY != null) {
            var goCur: Int? = null; var goMax: Int? = null
            for (i in res.texts.indices) {
                val raw = res.texts[i].trim()
                val m = FRAC_REGEX.find(raw) ?: continue
                val r = res.boxes[i].boundingRect()
                val cx = (r.left + r.right) / 2f
                val cy = (r.top + r.bottom) / 2f
                if (kotlin.math.abs(cx - goX) <= w * 0.10f &&
                    (cy - goY) in (-h * 0.16f)..(h * 0.06f)) {
                    val c = m.groupValues[1].toIntOrNull()
                    val mx = m.groupValues[2].toIntOrNull()
                    if (c != null && mx != null && mx in 1..20 && c in 0..mx) {
                        goCur = c; goMax = mx
                        break
                    }
                }
            }
            val goCheck = hasGreenCheckmark(screen, goX, goY, "GuildOrders")
            val goCurVal = goCur
            val goMaxVal = goMax
            val goDone = if (goCurVal != null && goMaxVal != null && goCurVal < goMaxVal) false
            else goCheck || (goCurVal != null && goMaxVal != null && goCurVal >= goMaxVal)
            val goRem = when {
                goDone -> 0
                goCurVal != null && goMaxVal != null -> (goMaxVal - goCurVal).coerceAtLeast(0)
                else -> 8
            }
            tasks[CarnivalTaskId.GUILD_ORDERS] = CarnivalTaskStatus(
                id = CarnivalTaskId.GUILD_ORDERS,
                done = goDone,
                current = goCur,
                max = goMax,
                remaining = goRem,
                cardX = goX,
                cardY = goY
            )
            Log.d(TAG, "Guild Orders terdeteksi di (${goX.toInt()},${goY.toInt()}) check=$goCheck count=${goCur ?: "-"}/${goMax ?: "-"}")
        }

        Log.d(TAG, "Carnival scan: MB=${if (mbDone) "DONE" else "${mbCur ?: "-"}/${mbMax ?: 10}"} (check=$mbCheck)")
        return CarnivalSnapshot(true, tasks, dayKey, nowMs)
    }

    suspend fun scan(forceRefresh: Boolean = false): CarnivalSnapshot {
        val nowMs = System.currentTimeMillis()
        val todayKey = BotConfig.dailyResetKey(nowMs)
        val cached = cachedSnapshot
        if (!forceRefresh && cached != null && cached.panelOpen &&
            cached.dayKey == todayKey && (nowMs - cached.scannedAtMs < CACHE_TTL_MS)) {
            Log.d(TAG, "pakai cache Carnival (${(nowMs - cached.scannedAtMs) / 1000}s lalu)")
            return cached
        }

        hud("🎪 cek status Carnival")
        if (!openCarnival()) {
            Log.w(TAG, "ikon Carnival tidak ditemukan")
            return CarnivalSnapshot(false, emptyMap(), todayKey, nowMs)
        }

        try {
            delay(400L)
            var snap = captureRetry()?.let { s ->
                try { parseCarnivalFrame(s) } finally { if (!s.isRecycled) s.recycle() }
            } ?: CarnivalSnapshot(false, emptyMap(), todayKey, nowMs)

            if (!snap.panelOpen) {
                delay(1400)
                snap = captureRetry()?.let { s ->
                    try { parseCarnivalFrame(s) } finally { if (!s.isRecycled) s.recycle() }
                } ?: snap
            }

            if (snap.panelOpen) cachedSnapshot = snap
            return snap
        } finally {
            closePanels()
            delay(1200)
            collapseTopToolbarIfOpen()
        }
    }

    /**
     * Saat membuka Carnival, toolbar kanan atas bisa ikut terbuka dan tetap menempel di HUD_MAIN
     * setelah panel Carnival ditutup — menutupi tombol/orb Gardening. Tutup kembali jika terdeteksi.
     */
    private suspend fun collapseTopToolbarIfOpen() {
        val ocr = ocrProvider() ?: return
        val screen = captureRetry() ?: return
        val w = screen.width.toFloat()
        val h = screen.height.toFloat()
        val joined = try {
            val res = ocr.processImage(screen, includeAllConfidenceScores = true)
            res.texts.indices.filter { i ->
                val b = res.boxes[i].boundingRect()
                (b.top + b.bottom) / 2f <= h * UiScreenGraph.CHAT_TOP_FRAC
            }.joinToString(" ") { res.texts[it] }.lowercase()
        } catch (_: Throwable) {
            ""
        } finally {
            if (!screen.isRecycled) screen.recycle()
        }
        if (UiScreenGraph.isTopToolbarExpandedOnHud(joined)) {
            Log.d(TAG, "Toolbar kanan atas masih terbuka pasca Carnival → tap toggle untuk melipat")
            tap(w * TOOLBAR_TOGGLE_X, h * TOOLBAR_TOGGLE_Y)
            delay(800)
        }
    }

    fun invalidateCache() {
        cachedSnapshot = null
    }

    fun lastSummary(): String {
        val snap = cachedSnapshot ?: return "belum di-scan"
        val mb = snap.tasks[CarnivalTaskId.MISSION_BOARD]
        val coc = snap.tasks[CarnivalTaskId.CHAMBER_OF_COMMERCE]
        val go = snap.tasks[CarnivalTaskId.GUILD_ORDERS]
        val mbStr = when {
            mb == null -> "?"
            mb.done -> "SELESAI"
            else -> "sisa ${mb.remaining}"
        }
        val cocStr = when {
            coc == null -> "tak terlihat"
            coc.done -> "SELESAI"
            else -> "sisa ${coc.remaining}"
        }
        val goStr = when {
            go == null -> "tak terlihat"
            go.done -> "SELESAI"
            else -> "sisa ${go.remaining}"
        }
        return "MB=$mbStr, GO=$goStr, CoC=$cocStr (${(System.currentTimeMillis() - snap.scannedAtMs) / 1000}s lalu)"
    }
}
