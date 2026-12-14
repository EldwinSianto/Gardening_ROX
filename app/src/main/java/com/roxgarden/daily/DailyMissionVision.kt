package com.roxgarden.daily

import android.graphics.Bitmap
import android.util.Log
import com.roxgarden.ocr.OcrProcessor
import com.roxgarden.ocr.OcrRoiSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import com.roxgarden.core.UiScreenGraph
import com.roxgarden.vision.RoxUiClass
import com.roxgarden.vision.RoxUiDetector

/**
 * Lapisan vision/capture/template/OCR/modal-tap dari DailyMissionRunner — DIPINDAHKAN
 * apa adanya (baris 411-924 DailyMissionRunner.kt lama), TANPA perubahan algoritma,
 * koordinat, threshold, keyword OCR, konstanta delay, maupun format log.
 *
 * Dikonstruksi murni dari lambda (pola sama dengan DailyMissionRunner sendiri).
 */
internal class DailyMissionVision(
    private val capture: () -> Bitmap?,
    private val tap: (Float, Float) -> Unit,
    private val swipe: (Float, Float, Float, Float, Long) -> Unit,
    private val ocrProvider: () -> OcrProcessor?,
    private val loadAsset: (String) -> Bitmap?,
    private val hud: (String) -> Unit,
    private val markRegion: (FloatArray) -> Unit,
    private val uiDetectorProvider: () -> RoxUiDetector? = { null }
) {
    companion object {
        private const val TAG = "DailyMission"

        // Ambang SSD LONGGAR — sengaja, dan hanya aman karena tiap pencarian DIBATASI ke
        // pita kecil di sekitar posisi ikon yang sudah diketahui (lihat *_RECT di bawah).
        // Alasan: ikon toolbar semi-transparan di atas adegan 3D yang HIDUP, jadi latar
        // yang berubah ikut terhitung. Terukur di device: match benar yang sama menghasilkan
        // SSD 5561 lalu 6301 pada dua run berbeda — ambang 6000 memotongnya di tengah.
        internal const val TEMPLATE_THRESHOLD = 14000.0

        internal const val TEMPLATE_RETRY_MS = 1500L

        internal const val CHAT_TOP_FRAC = 0.78f

        internal const val SKIP_Y_MAX = 0.20f
        internal const val SKIP_X_MIN = 0.75f

        internal const val INTERACT_BTN_X = 0.677f
        internal const val INTERACT_BTN_Y = 0.382f
        internal val INTERACT_LABEL_RECT = floatArrayOf(0.63f, 0.38f, 0.73f, 0.48f)

        internal const val HANDOVER_X_MIN = 0.35f

        internal const val MODAL_TAP_MAX_TRIES = 4
        internal const val MODAL_TAP_SETTLE_MS = 650L
        internal const val MODAL_DISMISS_DIFF = 12.0

        internal const val D_SETTLE = 1200L   // jeda setelah tap tombol teks

        internal const val BONUS_ACCEPT_X_MIN = 0.35f
        internal const val BONUS_ACCEPT_X_MAX = 0.65f
        internal const val BONUS_ACCEPT_Y_MIN = 0.65f
        internal const val BONUS_ACCEPT_Y_MAX = 0.88f

        internal const val AUTO_FIGHT_X = 0.641f
        internal const val AUTO_FIGHT_Y = 0.760f
        internal val AUTO_FIGHT_RECT = floatArrayOf(0.625f, 0.729f, 0.656f, 0.785f)
        internal const val AUTO_FIGHT_CYAN_RATIO = 0.65f
        internal const val AUTO_FIGHT_OFF_TRIES = 3

        // Normalisasi teks OCR: huruf/angka saja, lowercase. "Go Now" → "gonow".
        internal fun norm(s: String) = s.lowercase().filter { it.isLetterOrDigit() }

        internal fun patchMeanDiff(a: IntArray, b: IntArray): Double {
            val n = minOf(a.size, b.size)
            if (n == 0) return 0.0
            var sum = 0L
            for (i in 0 until n) {
                val pa = a[i]; val pb = b[i]
                sum += Math.abs((pa shr 16 and 0xff) - (pb shr 16 and 0xff))
                sum += Math.abs((pa shr 8 and 0xff) - (pb shr 8 and 0xff))
                sum += Math.abs((pa and 0xff) - (pb and 0xff))
            }
            return sum.toDouble() / (n * 3)
        }
    }

    // Dimensi kanonik terakhir yang terlihat — dipakai mengubah fraksi jadi piksel tanpa
    // memotret ulang. Diisi tiap findAnyTextIn/findTextBox berjalan.
    @Volatile var lastW = 1280f
    @Volatile var lastH = 720f

    private val templateCache = mutableMapOf<String, Bitmap?>()

    internal fun getTemplate(path: String): Bitmap? = templateCache.getOrPut(path) {
        loadAsset(path).also {
            if (it != null) Log.d(TAG, "template '$path' loaded: ${it.width}×${it.height}")
            else Log.w(TAG, "template '$path' TIDAK ADA di assets/")
        }
    }

    internal suspend fun captureRetry(): Bitmap? {
        repeat(5) {
            val b = capture()
            if (b != null) return b
            delay(250)
        }
        Log.w(TAG, "captureRetry gagal 5×")
        return null
    }

    // Tunggu layar berhenti bergerak sebelum capture final → hindari match di frame
    // yang masih beranimasi (panel Carnival punya animasi buka/tutup).
    internal suspend fun captureStable(maxWaitMs: Long = 1800L): Bitmap? {
        var prev: Bitmap? = null
        val start = System.currentTimeMillis()
        while (System.currentTimeMillis() - start < maxWaitMs) {
            val cur = captureRetry() ?: return prev
            if (prev != null) {
                val stable = framesSimilar(prev, cur)
                prev.recycle()
                if (stable) return cur
            }
            prev = cur
            delay(130)
        }
        Log.d(TAG, "captureStable timeout ${maxWaitMs}ms → pakai frame terakhir")
        return prev
    }

    private fun framesSimilar(a: Bitmap, b: Bitmap, threshold: Double = 6.0): Boolean {
        if (a.width != b.width || a.height != b.height) return false
        val w = a.width; val h = a.height
        if (w <= 0 || h <= 0) return false
        val step = 24
        var sum = 0L; var n = 0
        val rowA = IntArray(w); val rowB = IntArray(w)
        var y = 0
        while (y < h) {
            a.getPixels(rowA, 0, w, 0, y, w, 1)
            b.getPixels(rowB, 0, w, 0, y, w, 1)
            var x = 0
            while (x < w) {
                val pa = rowA[x]; val pb = rowB[x]
                val la = (pa shr 16 and 0xff) + (pa shr 8 and 0xff) + (pa and 0xff)
                val lb = (pb shr 16 and 0xff) + (pb shr 8 and 0xff) + (pb and 0xff)
                sum += Math.abs(la - lb).toLong(); n++
                x += step
            }
            y += step
        }
        if (n == 0) return false
        return sum.toDouble() / n / 3.0 <= threshold
    }

    // SSD template matching. Salinan sendiri — SENGAJA: CityNavigator.findTemplate dan
    // WeatherScanner.findTemplateOnScreen juga masing-masing punya salinannya. Itu
    // konsekuensi aturan "fitur terpisah = hapus file + blok pemanggil = hilang bersih".
    // JANGAN diekstrak jadi util bersama.
    internal fun findTemplate(
        screen: Bitmap, tmpl: Bitmap, rectFrac: FloatArray? = null,
        threshold: Double = TEMPLATE_THRESHOLD
    ): Pair<Float, Float>? {
        val sw = screen.width; val sh = screen.height
        val tw = tmpl.width;  val th = tmpl.height
        if (sw - tw < 0 || sh - th < 0) return null
        // Satu kait di sini mencakup SEMUA pencarian template fitur ini: Carnival, Mission
        // Board, centang, Fly Wing, tombol interaksi.
        if (rectFrac != null) markRegion(rectFrac)

        // Batas pencarian dalam piksel kanonik. Tanpa rectFrac = seluruh layar.
        val rl = ((rectFrac?.get(0) ?: 0f) * sw).toInt().coerceIn(0, sw - tw)
        val rt = ((rectFrac?.get(1) ?: 0f) * sh).toInt().coerceIn(0, sh - th)
        val rr = ((rectFrac?.get(2) ?: 1f) * sw).toInt().coerceIn(rl + tw, sw)
        val rb = ((rectFrac?.get(3) ?: 1f) * sh).toInt().coerceIn(rt + th, sh)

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
                        val dg = (sp shr 8  and 0xff) - (tp shr 8  and 0xff)
                        val db = (sp        and 0xff) - (tp        and 0xff)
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
        Log.d(TAG, "SSD=${"%.0f".format(avg)} pos=($bestDx,$bestDy)")
        return if (avg <= threshold) (bestDx + tw / 2f) to (bestDy + th / 2f) else null
    }

    /**
     * @param tries berapa kali mencoba sebelum menyerah. >1 dipakai saat UI game mungkin
     *   belum siap — mis. tepat setelah Butterfly Wing: layar masih animasi terbang/loading
     *   dan toolbar belum terpasang, sehingga ikon Carnival belum ada (terlihat di log
     *   device sebagai SSD=20704, jauh dari match). Menambah jeda tetap hanya tebakan lain;
     *   percobaan berulang menyesuaikan diri dengan lama loading yang berubah-ubah.
     */
    internal suspend fun tapTemplate(
        assetPath: String, label: String, rectFrac: FloatArray? = null, tries: Int = 1,
        threshold: Double = TEMPLATE_THRESHOLD
    ): Boolean {
        val tmpl = getTemplate(assetPath) ?: return false
        repeat(tries) { attempt ->
            val screen = captureStable()
            if (screen != null) {
                val pos = withContext(Dispatchers.Default) { findTemplate(screen, tmpl, rectFrac, threshold) }
                screen.recycle()
                if (pos != null) {
                    Log.d(TAG, "tap '$label' → (${pos.first.toInt()},${pos.second.toInt()})")
                    tap(pos.first, pos.second)
                    return true
                }
            }
            if (attempt < tries - 1) {
                Log.d(TAG, "tapTemplate '$label': belum ketemu, coba lagi (${attempt + 1}/$tries)")
                delay(TEMPLATE_RETRY_MS)
            }
        }
        Log.w(TAG, "tapTemplate '$label': tidak ketemu setelah $tries percobaan")
        return false
    }

    /**
     * Cari template TANPA men-tap — dipakai sebagai pengecekan "ada/tidak" yang murah
     * (~30ms) menggantikan OCR (~1-2 detik) di jalur yang sering dilewati.
     */
    internal suspend fun locateTemplate(
        assetPath: String, label: String, rectFrac: FloatArray? = null,
        threshold: Double = TEMPLATE_THRESHOLD
    ): Pair<Float, Float>? {
        val tmpl = getTemplate(assetPath) ?: return null
        val screen = captureStable() ?: return null
        val pos = withContext(Dispatchers.Default) { findTemplate(screen, tmpl, rectFrac, threshold) }
        screen.recycle()
        if (pos != null) Log.d(TAG, "template '$label' ada di (${pos.first.toInt()},${pos.second.toInt()})")
        return pos
    }

    /**
     * Cari tombol berupa TEKS lalu tap tengah kotaknya. Dipakai untuk Go Now / Accept All /
     * Use / Submit — semuanya teks, jadi tidak perlu aset template dan tahan terhadap
     * pergeseran posisi tombol.
     *
     * Cocok PERSIS (bukan substring): "use" harus berdiri sendiri sebagai satu kotak teks.
     * Substring akan kena "House"/"Reuse" dan sejenisnya.
     *
     * minYFrac/maxYFrac membatasi pita pencarian. Pita default mengecualikan chat
     * (CHAT_TOP_FRAC) yang isinya tidak terkendali.
     */
    /** Cari kotak teks, kembalikan titik tengahnya TANPA men-tap. null kalau tak ada. */
    /**
     * Satu pass OCR di waitForSubmit, dengan urutan prioritas KETAT:
     *   1. "submit"      — menutup misi (tertinggi).
     *   2. "handover..." — tombol hijau/biru serah-terima (WAJIB cx >= HANDOVER_X_MIN agar
     *                      tidak men-tap teks quest di tracker kiri, dan WAJIB DI ATAS "skip"
     *                      karena di layar dialog NPC keduanya tampil bersamaan; menekan Skip
     *                      justru menutup dialog tanpa menyerahkan item).
     *   3. "skip"        — lewati cutscene dialog NPC (pojok kanan-atas). Digabung ke pass
     *                      ini sekaligus memangkas separuh jumlah OCR tiap poll (~2.7s hemat).
     *   4. "interact:.." — label tombol interaksi di kotak kanan-tengah ("Explore", dll.)
     *                      untuk ikon yang tidak cocok dengan template interact_hand.png;
     *                      koordinat yang dikembalikan adalah pusat lingkaran emas (866,275).
     *   5. "pathfinding" — karakter sedang aktif jalan kaki (reset timer idle).
     */
    internal suspend fun findSubmitOrHandOver(preCaptured: Bitmap? = null): Pair<String, Pair<Float, Float>>? {
        val ocr = ocrProvider() ?: return null
        val screen = preCaptured ?: captureStable() ?: return null
        val w = screen.width.toFloat(); val h = screen.height.toFloat()
        val res = try {
            ocr.processImage(screen, includeAllConfidenceScores = true)
        } catch (t: Throwable) {
            Log.e(TAG, "OCR submit/handover error: ${t.message}")
            if (preCaptured == null) screen.recycle()
            return null
        }
        var handOver: Pair<String, Pair<Float, Float>>? = null
        var skipPos: Pair<Float, Float>? = null
        var interactHit: Pair<String, Pair<Float, Float>>? = null
        var pathfinding: Pair<Float, Float>? = null
        var resurrectPos: Pair<Float, Float>? = null
        val nonChatLower = res.texts.indices.filter { idx ->
            val b = res.boxes[idx].boundingRect()
            ((b.top + b.bottom) / 2f) <= h * CHAT_TOP_FRAC
        }.joinToString(" ") { res.texts[it] }.lowercase()
        val toolbarExpanded = UiScreenGraph.isTopToolbarLabelsPresent(nonChatLower)
        for (i in res.texts.indices) {
            val raw = res.texts[i].trim()
            val n = norm(raw)
            val r = res.boxes[i].boundingRect()
            val cx = (r.left + r.right) / 2f
            val cy = (r.top + r.bottom) / 2f

            if (skipPos == null && n == "skip" &&
                cy <= h * SKIP_Y_MAX && cx >= w * SKIP_X_MIN) {
                skipPos = cx to cy
            }
            if (!toolbarExpanded && interactHit == null &&
                cx in (w * INTERACT_LABEL_RECT[0])..(w * INTERACT_LABEL_RECT[2]) &&
                cy in (h * INTERACT_LABEL_RECT[1])..(h * INTERACT_LABEL_RECT[3]) &&
                DailyMissionRunner.isInteractActionLabel(n)) {
                interactHit = "interact:$raw" to (INTERACT_BTN_X * w to INTERACT_BTN_Y * h)
            }
            if (pathfinding == null && n.contains("pathfinding") &&
                cx in (w * 0.30f)..(w * 0.75f) && cy in (h * 0.20f)..(h * 0.45f)) {
                pathfinding = cx to cy
            }
            if (resurrectPos == null &&
                cx >= w * UiScreenGraph.RESURRECT_MIN_X &&
                cy >= h * UiScreenGraph.RESURRECT_MIN_Y &&
                UiScreenGraph.isDeathOverlayText(raw.lowercase())) {
                resurrectPos = if (n == "resurrect") cx to cy
                               else UiScreenGraph.RESURRECT_BTN_FX * w to UiScreenGraph.RESURRECT_BTN_FY * h
            }
            if (cy < h * 0.30f || cy > h * 0.95f) continue
            if (n == "submit") {
                if (preCaptured == null) screen.recycle()
                return "submit" to (cx to cy)
            }
            if (handOver == null && cx >= w * HANDOVER_X_MIN && n.startsWith("handover")) {
                handOver = raw to (cx to cy)
            }
        }
        val unknownCovering = UiScreenGraph.isUnknownModalCoveringHud(screen, nonChatLower)
        if (preCaptured == null) screen.recycle()

        if (resurrectPos != null) return "resurrect" to resurrectPos
        if (handOver != null) return handOver
        if (skipPos != null) return "skip" to skipPos
        if (interactHit != null) return interactHit
        if (pathfinding != null) return "pathfinding" to pathfinding
        if (UiScreenGraph.isStuckPanel(nonChatLower) || unknownCovering) {
            return "stuck_panel" to (0f to 0f)
        }
        return null
    }

    internal suspend fun findTextBox(
        needle: String,
        minYFrac: Float = 0f,
        maxYFrac: Float = CHAT_TOP_FRAC,
        minXFrac: Float = 0f
    ): Pair<Float, Float>? {
        val ocr = ocrProvider() ?: run { Log.w(TAG, "OCR belum ready"); return null }
        val screen = captureStable() ?: return null
        val w = screen.width.toFloat(); val h = screen.height.toFloat()
        val res = try {
            // ROI OCR: batasi area scan sesuai pita teks yang dicari
            ocr.processRegion(
                screen,
                OcrRoiSpec(
                    leftFrac = (minXFrac - 0.02f).coerceAtLeast(0f),
                    topFrac = (minYFrac - 0.02f).coerceAtLeast(0f),
                    rightFrac = 1.0f,
                    bottomFrac = (maxYFrac + 0.02f).coerceAtMost(1f),
                    scaleFactor = 1.0f,
                    tag = "text_box"
                ),
                includeAllConfidenceScores = true
            )
        } catch (t: Throwable) {
            Log.e(TAG, "OCR error: ${t.message}"); screen.recycle(); return null
        }
        screen.recycle()

        val target = norm(needle)
        for (i in res.texts.indices) {
            if (norm(res.texts[i]) != target) continue
            val r = res.boxes[i].boundingRect()
            val cy = (r.top + r.bottom) / 2f
            val cx = (r.left + r.right) / 2f
            if (cy < h * minYFrac || cy > h * maxYFrac) continue
            if (cx < w * minXFrac) continue
            return cx to cy
        }
        return null
    }

    internal suspend fun tapTextButton(
        needle: String,
        minYFrac: Float = 0f,
        maxYFrac: Float = CHAT_TOP_FRAC,
        minXFrac: Float = 0f
    ): Boolean {
        val pos = findTextBox(needle, minYFrac, maxYFrac, minXFrac)
        if (pos == null) {
            Log.w(TAG, "teks '$needle' tidak ketemu di pita ${minYFrac}..${maxYFrac}")
            return false
        }
        Log.d(TAG, "tap teks '$needle' → (${pos.first.toInt()},${pos.second.toInt()})")
        tap(pos.first, pos.second)
        return true
    }

    /**
     * Ambil sampel piksel di area badan dialog + tombol (cx-110..cx+110, cy-180..cy+20).
     * Sengaja mencakup badan dialog di atas tombol — bukan hanya tombolnya: di akhir misi 10,
     * Submit langsung digantikan popup bonus "Sell fishing yield" yang tombol "Accept"-nya
     * duduk di posisi PERSIS SAMA, sementara isi kartu di atasnya berubah total. Mencakup
     * badan dialog memastikan transisi Submit -> popup bonus terdeteksi sebagai berubah,
     * sehingga tombol Accept tidak ikut ter-tap secara tidak sengaja sebagai retry Submit.
     */
    private fun sampleModalPatch(bmp: Bitmap, cx: Float, cy: Float): IntArray {
        val w = bmp.width; val h = bmp.height
        if (w <= 0 || h <= 0) return IntArray(0)
        val x0 = (cx.toInt() - 110).coerceIn(0, w - 1)
        val x1 = (cx.toInt() + 110).coerceIn(x0, w - 1)
        val y0 = (cy.toInt() - 180).coerceIn(0, h - 1)
        val y1 = (cy.toInt() + 20).coerceIn(y0, h - 1)
        val step = 8
        val rw = x1 - x0 + 1
        val rh = y1 - y0 + 1
        val pixels = IntArray(rw * rh)
        bmp.getPixels(pixels, 0, rw, x0, y0, rw, rh)
        val cols = (rw - 1) / step + 1
        val rows = (rh - 1) / step + 1
        val out = IntArray(cols * rows)
        var k = 0
        var dy = 0
        while (dy < rh) {
            var dx = 0
            while (dx < rw) {
                out[k++] = pixels[dy * rw + dx]
                dx += step
            }
            dy += step
        }
        return out
    }

    /**
     * Tap tombol modal (Submit / Accept) dengan verifikasi tertutup dan retry.
     *
     * Saat karakter sedang aktif combat (mis. misi kill), tap pertama pada modal sering
     * ketelan oleh game sehingga dialog tidak menutup. Verifikasi memakai beda piksel
     * (bukan OCR ulang ~2.7s) agar tidak melewatkan jendela Fly Wing sesudah Submit.
     */
    internal suspend fun tapModalButtonReliable(
        needle: String,
        minYFrac: Float,
        maxYFrac: Float,
        minXFrac: Float = 0f,
        maxXFrac: Float = 1f,
        label: String = needle
    ): Boolean {
        val ocr = ocrProvider() ?: run { Log.w(TAG, "OCR belum ready"); return false }
        val screen = captureStable() ?: return false
        val w = screen.width.toFloat(); val h = screen.height.toFloat()
        val res = try {
            // ROI OCR: batasi area scan ke sekitar tombol modal saja
            ocr.processRegion(
                screen,
                OcrRoiSpec(
                    leftFrac = (minXFrac - 0.03f).coerceAtLeast(0f),
                    topFrac = (minYFrac - 0.03f).coerceAtLeast(0f),
                    rightFrac = (maxXFrac + 0.03f).coerceAtMost(1f),
                    bottomFrac = (maxYFrac + 0.03f).coerceAtMost(1f),
                    scaleFactor = 1.0f,
                    tag = "modal_btn"
                ),
                includeAllConfidenceScores = true
            )
        } catch (t: Throwable) {
            Log.e(TAG, "OCR modal '$label' error: ${t.message}"); screen.recycle(); return false
        }

        val target = norm(needle)
        var hit: Pair<Float, Float>? = null
        for (i in res.texts.indices) {
            if (norm(res.texts[i]) != target) continue
            val r = res.boxes[i].boundingRect()
            val cx = (r.left + r.right) / 2f
            val cy = (r.top + r.bottom) / 2f
            if (cy < h * minYFrac || cy > h * maxYFrac) continue
            if (cx < w * minXFrac || cx > w * maxXFrac) continue
            hit = cx to cy
            break
        }
        if (hit == null) {
            screen.recycle()
            Log.d(TAG, "tombol modal '$label' tidak ketemu di pita x=${minXFrac}..${maxXFrac} y=${minYFrac}..${maxYFrac}")
            return false
        }
        val before = sampleModalPatch(screen, hit.first, hit.second)
        screen.recycle()

        for (attempt in 1..MODAL_TAP_MAX_TRIES) {
            Log.d(TAG, "tap modal '$label' (ke-$attempt/$MODAL_TAP_MAX_TRIES) -> (${hit.first.toInt()},${hit.second.toInt()})")
            tap(hit.first, hit.second)
            delay(MODAL_TAP_SETTLE_MS)
            val afterBmp = capture() ?: return true
            val after = sampleModalPatch(afterBmp, hit.first, hit.second)
            afterBmp.recycle()
            val diff = patchMeanDiff(before, after)
            if (diff >= MODAL_DISMISS_DIFF) {
                Log.d(TAG, "modal '$label' berubah/tertutup (diff=${"%.1f".format(diff)}, ke-$attempt)")
                return true
            }
            Log.w(TAG, "modal '$label' masih diam (diff=${"%.1f".format(diff)}) -> tap ketelan combat, ulang")
        }
        Log.w(TAG, "modal '$label' sudah ditekan ${MODAL_TAP_MAX_TRIES}x")
        return true
    }

    /**
     * Terima popup misi bonus yang muncul otomatis tepat setelah semua daily mission selesai
     * (mis. "Sell fishing yield" dengan tombol "Accept"). Tidak ketemu = bukan error.
     */
    internal suspend fun acceptBonusQuestIfAny() {
        delay(D_SETTLE)
        hud("🎁 cek popup bonus")
        val accepted = tapModalButtonReliable(
            needle = "accept",
            minYFrac = BONUS_ACCEPT_Y_MIN,
            maxYFrac = BONUS_ACCEPT_Y_MAX,
            minXFrac = BONUS_ACCEPT_X_MIN,
            maxXFrac = BONUS_ACCEPT_X_MAX,
            label = "Accept bonus"
        )
        if (accepted) {
            Log.d(TAG, "popup bonus pasca-daily berhasil di-Accept")
            hud("✅ bonus daily di-Accept")
            delay(D_SETTLE)
        } else {
            Log.d(TAG, "tidak ada popup bonus pasca-daily")
        }
    }

    /** Rasio piksel biru-cyan terang pada tombol Auto-Fight. Tinggi (>=0.65) = sedang ON. */
    internal fun autoFightCyanRatio(screen: Bitmap): Float {
        val w = screen.width; val h = screen.height
        if (w <= 0 || h <= 0) return 0f
        val x0 = (AUTO_FIGHT_RECT[0] * w).toInt().coerceIn(0, w - 1)
        val y0 = (AUTO_FIGHT_RECT[1] * h).toInt().coerceIn(0, h - 1)
        val x1 = (AUTO_FIGHT_RECT[2] * w).toInt().coerceIn(x0, w - 1)
        val y1 = (AUTO_FIGHT_RECT[3] * h).toInt().coerceIn(y0, h - 1)
        val rw = x1 - x0 + 1
        val rh = y1 - y0 + 1
        val pixels = IntArray(rw * rh)
        screen.getPixels(pixels, 0, rw, x0, y0, rw, rh)
        var cyan = 0; var total = 0
        var dy = 0
        while (dy < rh) {
            var dx = 0
            while (dx < rw) {
                val p = pixels[dy * rw + dx]
                val g = p shr 8 and 0xff
                val b = p and 0xff
                if (b > 160 && g > 130) cyan++
                total++
                dx += 2
            }
            dy += 2
        }
        return if (total == 0) 0f else cyan.toFloat() / total
    }

    /**
     * Matikan Auto-Fight kalau sedang menyala, sebelum karakter diarahkan balik ke gardening.
     *
     * Dicek lewat warna biru terang tombol "auto" di (820,547) — tidak langsung tap buta
     * karena jika misi terakhir tipe Talk/Gather, auto-fight sudah mati dan tap buta malah
     * akan MENYALAKANNYA.
     */
    internal suspend fun turnOffAutoFightIfOn() {
        repeat(AUTO_FIGHT_OFF_TRIES) { attempt ->
            val screen = captureRetry() ?: return
            val w = screen.width.toFloat(); val h = screen.height.toFloat()
            val uiFrame = uiDetectorProvider()?.detectFrame(screen)
            val yoloOn = uiFrame?.autoFightOn(0.50f)
            val ratio = if (yoloOn == null) autoFightCyanRatio(screen) else 0f
            screen.recycle()
            val isOn = yoloOn ?: (ratio >= AUTO_FIGHT_CYAN_RATIO)
            if (!isOn) {
                Log.d(TAG, if (yoloOn != null) "auto-fight sudah mati (YOLO ${uiFrame.inferenceMs}ms)" else "auto-fight sudah mati (cyan=${"%.2f".format(ratio)})")
                return
            }
            val onBtn = uiFrame?.best(RoxUiClass.AUTO_FIGHT_ON, 0.50f)
            val (tx, ty) = onBtn?.centerPx(w, h) ?: (AUTO_FIGHT_X * w to AUTO_FIGHT_Y * h)
            Log.d(TAG, "auto-fight aktif (${if (yoloOn != null) "YOLO" else "cyan=${"%.2f".format(ratio)}"}) -> matikan (ke-${attempt + 1}/$AUTO_FIGHT_OFF_TRIES)")
            hud("⚔ matikan auto-fight")
            tap(tx, ty)
            delay(900)
        }
    }

    /** Swipe memakai fraksi layar; lambda swipe sendiri menerima piksel kanonik. */
    internal suspend fun swipeFrac(x1: Float, y1: Float, x2: Float, y2: Float, dur: Long) {
        val s = captureRetry() ?: return
        val w = s.width.toFloat(); val h = s.height.toFloat()
        s.recycle()
        swipe(x1 * w, y1 * h, x2 * w, y2 * h, dur)
    }
}