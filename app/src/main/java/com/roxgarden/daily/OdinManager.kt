package com.roxgarden.daily

import android.graphics.Bitmap
import android.util.Log
import com.roxgarden.ocr.OcrProcessor
import com.roxgarden.ocr.OcrRoiSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import com.roxgarden.core.HudTopLeftReading
import com.roxgarden.core.ScreenId
import com.roxgarden.core.StaminaRules
import com.roxgarden.core.UiScreenGraph
import com.roxgarden.vision.RoxUiDetector

/**
 * Otomasi pengecekan & pembakaran Odin's Blessing — subsistem terpisah (konstruksi murni
 * dari lambda, tidak pernah mereferensikan GardenService balik).
 *
 * Alasan batas 8400 (permintaan user):
 *   - Kapasitas maksimal Odin = 10000.
 *   - 10 Daily Mission Board memberi 1400–1600 Odin (dengan Double Rewards).
 *   - Kalau Odin sudah >= 8400, menjalankan Daily Mission akan membuat Odin meluap/terbuang.
 *   - Membakar Odin di monster juga menghasilkan Stamina 1:1 (maks 2000), jadi kalau
 *     stamina belum kosong, membakar Odin langsung akan membuang stamina.
 *
 * Alur otomatis:
 *   1. Saat START: baca angka Odin kiri-atas. Jika >= 8400 -> tunda Daily Mission,
 *      gardening dulu sampai stamina habis (INSUFFICIENT_STAMINA).
 *   2. Saat stamina habis di gardening (dan Odin >= 8400): jalankan burnOdin():
 *      - Buka panel Odin's Blessing -> Recommended Training Points -> tap "Go" monster
 *        pertama (level paling dekat/aman, otomatis cocok untuk semua level karakter).
 *      - Pakai Fly Wing kalau ditawarkan, tunggu sampai spot, pastikan auto-fight ON.
 *      - Pantau angka Odin: kalau 45 detik di spot tidak turun sama sekali, buka panel Odin
 *        untuk mengaktifkan toggle Odin's Blessing (maks 1×, tidak perlu menebak arti label ON/OFF).
 *      - Berhenti begitu stamina penuh lagi (Odin turun >= 1950, ATAU sudah turun >= 200 lalu
 *        diam 60 detik karena opsi "Turns off when Stamina is full" mematikannya otomatis,
 *        ATAU Odin mencapai 0).
 *      - Matikan auto-fight sebelum kembali ke gardening / Daily Mission.
 */
data class BurnResult(
    val lastOdin: Int?,
    val burned: Int
)

class OdinManager(
    private val capture: () -> Bitmap?,
    private val tap: (Float, Float) -> Unit,
    private val ocrProvider: () -> OcrProcessor?,
    private val loadAsset: (String) -> Bitmap?,
    private val hud: (String) -> Unit,
    private val checkCaptcha: (Bitmap) -> Boolean,
    private val isCaptchaActive: () -> Boolean,
    private val closePanels: suspend () -> Unit,
    private val markActivity: () -> Unit,
    private val setFloatingPassThrough: (Boolean) -> Unit = {},
    private val uiDetectorProvider: () -> RoxUiDetector? = { null }
) {
    companion object {
        private const val TAG = "OdinManager"

        // Ambang pemicu: 10000 (maks) - 1600 (maks 10 daily + double) = 8400.
        const val ODIN_HIGH_THRESHOLD = 8400
        // Ambang minimal untuk mulai membakar Odin demi mengisi stamina.
        const val ODIN_MIN_FOR_BURN = 10
        const val ODIN_MAX = 10000
        const val STAMINA_FULL_MARGIN = StaminaRules.STAMINA_FULL_MARGIN

        fun isStaminaFull(cur: Int, max: Int, margin: Int = STAMINA_FULL_MARGIN): Boolean =
            StaminaRules.isStaminaFull(cur, max, margin)

        // Kotak crop angka Odin tepat di bawah ikon Odin kiri-atas.
        // Terukur di frame kanonik 1280×720: "9329" berada di tengah (280..360, 68..110);
        // dilebarkan sedikit ke (275..368, 66..112) agar 5 digit "10000" ikut muat bersih.
        private val ODIN_NUM_RECT = floatArrayOf(0.215f, 0.092f, 0.288f, 0.156f)

        // Ikon Odin kiri-atas untuk membuka panel Odin's Blessing, terukur di (317,58).
        private const val ODIN_ICON_X = 0.248f
        private const val ODIN_ICON_Y = 0.081f

        // Panel Odin's Blessing (terukur dari screenshot kanonik 1280×720):
        //   - Tombol ON/OFF besar di tengah : (640, 560)
        //   - Tombol "Recommended Training Points" : (854, 623)
        //   - Tombol X tutup panel : (1018, 92)
        private const val ODIN_TOGGLE_X = 0.500f
        private const val ODIN_TOGGLE_Y = 0.778f
        private const val STAMINA_FULL_CANCEL_X = 0.418f
        private const val STAMINA_FULL_CANCEL_Y = 0.642f
        private const val REC_BTN_X = 0.667f
        private const val REC_BTN_Y = 0.865f
        private const val ODIN_CLOSE_X = 0.795f
        private const val ODIN_CLOSE_Y = 0.128f

        // Panel Recommended Training Points:
        //   - Tombol "Go" kartu kiri-atas (level terendah / paling aman): (546, 250)
        //   - Pita pencarian OCR tombol "Go" kartu kiri-atas: x 0.35..0.52, y 0.26..0.44
        //   - Tombol X tutup panel: (1147, 74)
        private const val FIRST_GO_X = 0.427f
        private const val FIRST_GO_Y = 0.347f
        private const val REC_CLOSE_X = 0.896f
        private const val REC_CLOSE_Y = 0.103f

        // Fly Wing (sama dengan DailyMissionRunner — salinan sendiri agar fitur tetap terpisah).
        private val FLY_WING_RECT = floatArrayOf(0.635f, 0.351f, 0.717f, 0.497f)
        private const val FLY_WING_THRESHOLD = 2000.0
        private const val FLY_USE_X = 0.675f
        private const val FLY_USE_Y = 0.579f
        private const val MAX_FLY_WING_TAPS_PER_TRIP = 2

        // Tombol Auto-Fight & koordinat popup "All Monsters" pindah ke AutoFightController;
        // hanya threshold cyan yang masih dipakai logika pemantauan pembakaran Odin di sini.
        private const val AUTO_FIGHT_CYAN_RATIO = 0.65f

        // Parameter pemantauan pembakaran Odin di spot monster:
        private const val BURN_POLL_MS = 8_000L
        // Pada mode AFK huntMonsters, angka Odin hanya ditampilkan di HUD (bukan kondisi stop),
        // jadi cukup OCR HUD kiri-atas tiap 4 poll (~32 detik) alih-alih tiap 8 detik.
        internal const val HUNT_ODIN_OCR_EVERY = 4

        /**
         * Saat bar HP hijau HUD terlihat (`hasHudHpBar == true`), karakter terbukti hidup sehingga
         * OCR pojok kanan-bawah untuk mencari overlay Valkyrie "Resurrect" tidak perlu dijalankan.
         */
        internal fun shouldCheckDeathResurrectOcr(hasHudHpBar: Boolean): Boolean = !hasHudHpBar

        /**
         * Pada AFK huntMonsters, baca angka Odin kiri-atas pada poll pertama lalu berkala setiap [everyN] poll.
         */
        internal fun shouldReadHuntHudOdin(
            pollNumber: Int,
            everyN: Int = HUNT_ODIN_OCR_EVERY
        ): Boolean = pollNumber <= 1 || (everyN > 0 && (pollNumber - 1) % everyN == 0)
        private const val BURN_MAX_DURATION_MS = 30 * 60_000L   // pagar keras 30 menit
        // Maksimal stamina 2000 -> membakar ~1950 Odin berarti stamina penuh lagi.
        private const val STAMINA_FULL_BURN = 1950
        // Kalau Odin sudah berkurang >= 200 lalu tidak turun selama 60 detik, artinya opsi
        // "Turns off when Stamina is full" sudah otomatis mematikannya -> selesai.
        private const val BURN_STABLE_DONE_MS = 60_000L
        private const val MIN_BURN_FOR_STABLE_DONE = 50
        // Kalau 16 detik di spot monster tapi Odin belum turun & auto-fight mati, nyalakan ulang cepat.
        private const val AUTO_RECHECK_AFTER_MS = 16_000L
        private const val AUTO_RECHECK_GAP_MS = 20_000L
        // Kalau 45 detik di spot monster sambil auto-fight ON tapi Odin belum turun sama sekali,
        // coba aktifkan toggle Odin's Blessing sekali (maks 1× per sesi).
        private const val TOGGLE_RETRY_AFTER_MS = 45_000L
        // Kalau 3 menit penuh tanpa penurunan Odin sama sekali (mis. mati/nyangkut/level terlalu jauh), batal bersih.
        private const val NO_DROP_ABORT_MS = 3 * 60_000L

        private const val D_NAV = 1500L
        private const val D_TRANSPORT = 4500L
        // 3 menit agar perjalanan lintas map jauh (mis. Morroc → Ice Cave 2F) tidak terpotong di tengah jalan.
        private const val ARRIVE_MAX_WAIT_MS = 180_000L
        private const val ARRIVE_POLL_MS = 2500L
        internal const val ARRIVE_POLL_PATHFINDING_MS = 4000L
        // 8 × 2.5s = 20 detik di HUD nyata tanpa loading, tanpa pathfinding, dan tanpa pergerakan minimap.
        internal const val ARRIVE_IDLE_STREAK = 8

        internal const val GO_BTN_YELLOW_RATIO = 0.30f
        private val REC_HEADER_CHECK_ROI = OcrRoiSpec(
            leftFrac = 0f, topFrac = 0f, rightFrac = 1f, bottomFrac = 0.20f,
            scaleFactor = 1.0f, tag = "odin_rec_hdr"
        )

        /**
         * Piksel tombol kuning-emas "Go" pada kartu Recommended Training Points
         * (terukur di screenshot nyata: tombol asli yellowRatio ~0.77, latar/ikon palsu <=0.002).
         */
        internal fun isYellowGoButtonPixel(r: Int, g: Int, b: Int): Boolean =
            r >= 200 && g >= 150 && b <= 110 && (r - b) >= 100 && (g - b) >= 60

        /** True bila header atas layar masih menampilkan panel Recommended Training Points / Odin's Blessing. */
        internal fun isRecommendedPanelHeaderText(joinedNorm: String): Boolean =
            "recommended" in joinedNorm || "trainingpoint" in joinedNorm || "odinsblessing" in joinedNorm

        /**
         * Saat karakter terbukti sedang pathfinding (`sawPathfinding && idleStreak == 0`),
         * longgarkan jeda poll ke 4 detik agar CPU travel turun ~38%; begitu pathfinding hilang
         * (`idleStreak > 0`) kembali ke 2.5 detik supaya deteksi tiba tetap responsif.
         */
        internal fun nextArrivePollDelayMs(sawPathfinding: Boolean, idleStreak: Int): Long =
            if (sawPathfinding && idleStreak == 0) ARRIVE_POLL_PATHFINDING_MS else ARRIVE_POLL_MS

        internal const val MINIMAP_PIXEL_DIFF_THRESH = 12
        internal const val MINIMAP_MOVING_CHANGED_RATIO = 0.14f

        internal enum class ArrivePollOutcome {
            AUTO_FIGHT_ON, LOADING_OR_OFF_HUD, PATHFINDING, MINIMAP_MOVING, IDLE
        }

        /** Toleran terhadap OCR parsial/berkedip di atas latar 3D saat pathfinding. */
        internal fun isPathfindingText(normText: String): Boolean =
            "pathfind" in normText || "autopath" in normText || ("path" in normText && "fnding" in normText)

        /**
         * Rasio piksel minimap yang berubah luminansinya >= [pixelDiffThresh] antar dua poll.
         * Terukur live: diam/bertarung ~0.019 (1.9%), berjalan/pathfinding ~0.53 (53%).
         */
        internal fun computeMinimapChangedRatio(
            prevLum: IntArray,
            curLum: IntArray,
            pixelDiffThresh: Int = MINIMAP_PIXEL_DIFF_THRESH
        ): Float {
            val n = minOf(prevLum.size, curLum.size)
            if (n == 0) return 0f
            var changed = 0
            for (i in 0 until n) {
                if (kotlin.math.abs(prevLum[i] - curLum[i]) >= pixelDiffThresh) changed++
            }
            return changed.toFloat() / n
        }

        /**
         * Keputusan per poll saat menunggu tiba di spot monster.
         * Cek loading/non-HUD didahulukan agar layar transisi/portal tidak pernah salah dianggap
         * sudah sampai atau memicu false-positive cyan auto-fight.
         */
        internal fun evaluateArrivePoll(
            autoFightOn: Boolean,
            hasHudHpBar: Boolean,
            isLoadingOrDark: Boolean,
            pathfindingVisible: Boolean,
            minimapChangedRatio: Float
        ): ArrivePollOutcome = when {
            !hasHudHpBar || isLoadingOrDark -> ArrivePollOutcome.LOADING_OR_OFF_HUD
            autoFightOn -> ArrivePollOutcome.AUTO_FIGHT_ON
            pathfindingVisible -> ArrivePollOutcome.PATHFINDING
            minimapChangedRatio >= MINIMAP_MOVING_CHANGED_RATIO -> ArrivePollOutcome.MINIMAP_MOVING
            else -> ArrivePollOutcome.IDLE
        }

        // Ambang stamina habis: aksi gardening ROX butuh minimal 10 stamina, jadi < 10
        // berarti stamina tidak cukup untuk berkebun dan bot bisa langsung membakar Odin.
        const val STAMINA_EMPTY_THRESHOLD = 10
        internal val STAMINA_FRAC_REGEX = Regex("""(\d+)\s*/\s*(\d+)""")
        internal val LEADING_O_SLASH_REGEX = Regex("""(?i)\bo(?=\s*/)""")

        // Modal Profil Karakter (ketuk avatar kiri-atas):
        //   - Avatar kiri-atas: (0.062, 0.110)
        //   - Tab "Base Stats": (0.585, 0.215)
        //   - Tombol X tutup modal: (0.910, 0.080)
        private const val PROFILE_AVATAR_X = 0.062f
        private const val PROFILE_AVATAR_Y = 0.110f
        private const val PROFILE_BASE_STATS_X = 0.585f
        private const val PROFILE_BASE_STATS_Y = 0.215f
        private const val PROFILE_CLOSE_X = 0.910f
        private const val PROFILE_CLOSE_Y = 0.080f
    }

    private var flyWingTemplate: Bitmap? = null
    private fun getFlyWingTemplate(): Bitmap? {
        if (flyWingTemplate == null) flyWingTemplate = loadAsset("map_icons/fly_wing.png")
        return flyWingTemplate
    }

    private fun norm(s: String) = s.lowercase().filter { it.isLetterOrDigit() }

    private suspend fun captureRetry(): Bitmap? {
        repeat(4) {
            val b = capture()
            if (b != null) return b
            delay(250)
        }
        return null
    }

    // Pembacaan HUD & Profil stamina diekstrak ke HudStaminaReader (Extract Class);
    // delegate 1-baris di bawah menjaga API publik OdinManager tetap 100% kompatibel.
    private val hudStaminaReader: HudStaminaReader by lazy {
        HudStaminaReader(
            captureRetry = { captureRetry() },
            tap = tap,
            ocrProvider = ocrProvider,
            setFloatingPassThrough = setFloatingPassThrough,
            norm = { s -> norm(s) }
        )
    }

    /**
     * Baca angka Odin & bar Stamina (jika sedang di area gardening) dari pojok kiri-atas
     * sebuah bitmap layar yang sudah ada.
     *
     * Penting: fungsi ini TIDAK me-recycle [screen] karena pemanggil mungkin masih memakainya
     * (mis. analyzeScreen); hanya crop internal yang di-recycle di finally.
     */
    fun readTopLeftHudFromBitmap(screen: Bitmap): HudTopLeftReading =
        hudStaminaReader.readTopLeftHudFromBitmap(screen)

    /** Capture layar baru dan baca angka Odin + Stamina di pojok kiri-atas. */
    suspend fun readTopLeftHud(): HudTopLeftReading = hudStaminaReader.readTopLeftHud()

    /** Baca angka Odin dari pojok kiri-atas layar utama. */
    suspend fun readOdinCount(): Int? = hudStaminaReader.readOdinCount()

    /**
     * Buka profil karakter (ketuk avatar kiri-atas), baca Stamina X/4000 di tab Base Stats,
     * lalu tutup modal profil dengan tombol X merah muda.
     */
    suspend fun readStaminaFromProfile(): Pair<Int, Int>? = hudStaminaReader.readStaminaFromProfile()

    /** Parse pecahan "cur/max" untuk bar Stamina; bila label tak terbaca, batasi max kelipatan 500. */
    internal fun parseStaminaFraction(text: String, allowAnyMax: Boolean): Pair<Int, Int>? =
        hudStaminaReader.parseStaminaFraction(text, allowAnyMax)

    /**
     * Buka panel Odin's Blessing, lalu baca angka pasti "(9329/10000)" di bar panel.
     * @return Pair(panelTerbuka, odinDariBar?)
     */
    private suspend fun openOdinPanel(): Pair<Boolean, Int?> {
        repeat(2) { attempt ->
            val s = captureRetry() ?: return false to null
            val w = s.width.toFloat(); val h = s.height.toFloat()
            s.recycle()
            tap(ODIN_ICON_X * w, ODIN_ICON_Y * h)
            delay(D_NAV)

            val check = readOdinPanelStatus()
            if (check.first) return check
            Log.d(TAG, "panel Odin belum terbaca (percobaan ${attempt + 1}/2)")
            delay(800)
        }
        return false to null
    }

    private suspend fun readOdinPanelStatus(): Pair<Boolean, Int?> {
        val ocr = ocrProvider() ?: return false to null
        val screen = captureRetry() ?: return false to null
        val res = try {
            ocr.processImage(screen, includeAllConfidenceScores = true)
        } catch (t: Throwable) {
            Log.w(TAG, "OCR panel Odin error: ${t.message}"); null
        } finally {
            screen.recycle()
        } ?: return false to null

        val joined = norm(res.texts.joinToString(" "))
        val open = joined.contains("odinsblessing") || joined.contains("recommendedtrainingpoints") ||
            joined.contains("obtainblessing")
        var barOdin: Int? = null
        val regex = Regex("""(\d{1,5})\s*/\s*10000""")
        for (txt in res.texts) {
            val m = regex.find(txt)
            if (m != null) {
                val v = m.groupValues[1].toIntOrNull()
                if (v != null && v in 0..ODIN_MAX) { barOdin = v; break }
            }
        }
        return open to barOdin
    }

    private suspend fun tapRecommendedTrainingPoints(): Boolean {
        val ocr = ocrProvider()
        val screen = captureRetry() ?: return false
        val w = screen.width.toFloat(); val h = screen.height.toFloat()
        var pos: Pair<Float, Float>? = null
        if (ocr != null) {
            val res = try {
                ocr.processImage(screen, includeAllConfidenceScores = true)
            } catch (_: Throwable) { null }
            if (res != null) {
                for (i in res.texts.indices) {
                    val n = norm(res.texts[i])
                    if (n.contains("recommended") || n.contains("trainingpoint")) {
                        val r = res.boxes[i].boundingRect()
                        val cx = (r.left + r.right) / 2f
                        val cy = (r.top + r.bottom) / 2f
                        if (cy > h * 0.70f && cx > w * 0.50f) {
                            pos = cx to cy; break
                        }
                    }
                }
            }
        }
        screen.recycle()
        val tx = pos?.first ?: (REC_BTN_X * w)
        val ty = pos?.second ?: (REC_BTN_Y * h)
        Log.d(TAG, "tap Recommended Training Points -> (${tx.toInt()},${ty.toInt()})")
        tap(tx, ty)
        delay(D_NAV)
        return true
    }

    /** Rasio piksel kuning tombol Go di area kecil sekitar (cx, cy) via 1x bulk getPixels(). */
    private fun yellowGoButtonRatio(screen: Bitmap, cx: Float, cy: Float): Float {
        val w = screen.width; val h = screen.height
        if (w <= 0 || h <= 0) return 0f
        val halfW = (w * 0.022f).toInt().coerceAtLeast(12)
        val halfH = (h * 0.022f).toInt().coerceAtLeast(8)
        val x0 = (cx.toInt() - halfW).coerceIn(0, w - 1)
        val x1 = (cx.toInt() + halfW).coerceIn(x0, w - 1)
        val y0 = (cy.toInt() - halfH).coerceIn(0, h - 1)
        val y1 = (cy.toInt() + halfH).coerceIn(y0, h - 1)
        val rw = x1 - x0 + 1; val rh = y1 - y0 + 1
        val pixels = IntArray(rw * rh)
        screen.getPixels(pixels, 0, rw, x0, y0, rw, rh)
        var yel = 0; var total = 0
        var dy = 0
        while (dy < rh) {
            val rowOff = dy * rw
            var dx = 0
            while (dx < rw) {
                val px = pixels[rowOff + dx]
                val r = (px shr 16) and 0xFF
                val g = (px shr 8) and 0xFF
                val b = px and 0xFF
                if (isYellowGoButtonPixel(r, g, b)) yel++
                total++
                dx += 2
            }
            dy += 2
        }
        return if (total > 0) yel.toFloat() / total else 0f
    }

    /** Cek cepat (ROI header atas 20%) apakah panel Recommended Training Points masih terbuka. */
    private fun isRecommendedPanelStillOpen(screen: Bitmap): Boolean {
        val ocr = ocrProvider() ?: return false
        return try {
            val res = ocr.processRegion(screen, REC_HEADER_CHECK_ROI, includeAllConfidenceScores = true)
            isRecommendedPanelHeaderText(norm(res.texts.joinToString(" ")))
        } catch (_: Throwable) {
            false
        }
    }

    private suspend fun tapFirstRecommendedMonsterGo(slotIndex: Int = 0): Boolean {
        val ocr = ocrProvider()
        val screen = captureRetry() ?: return false
        val w = screen.width.toFloat(); val h = screen.height.toFloat()
        var panelOpen = false
        val goCandidates = mutableListOf<Pair<Float, Float>>()
        if (ocr != null) {
            val res = try {
                ocr.processImage(screen, includeAllConfidenceScores = true)
            } catch (_: Throwable) { null }
            if (res != null) {
                val joined = norm(res.texts.joinToString(" "))
                val stillOnOdinOrDialog = joined.contains("obtainblessing") ||
                    joined.contains("yourstamina") ||
                    joined.contains("reactivateodin")
                for (i in res.texts.indices) {
                    if (norm(res.texts[i]) != "go") continue
                    val r = res.boxes[i].boundingRect()
                    val cx = (r.left + r.right) / 2f
                    val cy = (r.top + r.bottom) / 2f
                    if (cx in (w * 0.25f)..(w * 0.90f) && cy in (h * 0.25f)..(h * 0.85f)) {
                        val yel = yellowGoButtonRatio(screen, cx, cy)
                        if (yel >= GO_BTN_YELLOW_RATIO) {
                            goCandidates.add(cx to cy)
                        } else {
                            Log.d(TAG, "abaikan kandidat 'Go' non-tombol di (${cx.toInt()},${cy.toInt()}) yellow=${"%.2f".format(yel)}")
                        }
                    }
                }
                panelOpen = !stillOnOdinOrDialog &&
                    (joined.contains("recommendedtrainingpoints") || goCandidates.isNotEmpty())
            }
        }
        val fallbackYellowOk = yellowGoButtonRatio(screen, FIRST_GO_X * w, FIRST_GO_Y * h) >= GO_BTN_YELLOW_RATIO
        screen.recycle()
        // Urutkan kartu dari kiri-atas ke kanan-bawah sehingga slotIndex 0/1/2 konsisten.
        val sorted = goCandidates.sortedWith(compareBy({ (it.second / (h * 0.14f)).toInt() }, { it.first }))
        val goPos = sorted.getOrNull(slotIndex.coerceIn(0, (sorted.size - 1).coerceAtLeast(0)))
        if (!panelOpen) {
            Log.w(TAG, "panel Recommended Training Points tidak terbuka (masih di panel induk/dialog)")
            return false
        }
        if (goPos == null && !fallbackYellowOk) {
            Log.w(TAG, "tidak ditemukan tombol kuning Go yang valid di panel Recommended Training Points")
            return false
        }
        val tx = goPos?.first ?: (FIRST_GO_X * w)
        val ty = goPos?.second ?: (FIRST_GO_Y * h)
        val coordsSummary = sorted.joinToString(",") { "(${it.first.toInt()},${it.second.toInt()})" }
        for (attempt in 1..2) {
            Log.d(TAG, "tap Go monster rekomendasi #${slotIndex + 1} (ditemukan ${sorted.size} kartu [$coordsSummary], ke-$attempt/2) -> (${tx.toInt()},${ty.toInt()})")
            hud("⚔ berangkat ke spot monster")
            tap(tx, ty)
            delay(1200)
            val verifyShot = captureRetry() ?: return true
            val stillOpen = try { isRecommendedPanelStillOpen(verifyShot) } finally { if (!verifyShot.isRecycled) verifyShot.recycle() }
            if (!stillOpen) return true
            if (attempt == 1) Log.w(TAG, "panel Recommended masih terbuka pasca tap Go (${tx.toInt()},${ty.toInt()}) -> coba ulang")
        }
        Log.w(TAG, "panel Recommended GAGAL tertutup setelah 2x tap Go -> batal berangkat agar tidak menyalakan auto-fight di kota/kebun")
        return false
    }

    /** Cek popup Fly Wing dan tekan Use jika muncul setelah tap Go. */
    private suspend fun tapFlyWingIfShown(windowMs: Long = 3500L): Boolean {
        val tmpl = getFlyWingTemplate() ?: return false
        val start = System.currentTimeMillis()
        while (System.currentTimeMillis() - start < windowMs) {
            val screen = capture()
            if (screen != null) {
                val w = screen.width.toFloat(); val h = screen.height.toFloat()
                val found = withContext(Dispatchers.Default) {
                    findTemplate(screen, tmpl, FLY_WING_RECT, FLY_WING_THRESHOLD) != null
                }
                screen.recycle()
                if (found) {
                    Log.d(TAG, "Fly Wing muncul menuju spot monster -> tap Use")
                    hud("🪽 terbang ke spot monster")
                    tap(FLY_USE_X * w, FLY_USE_Y * h)
                    delay(D_TRANSPORT)
                    return true
                }
            }
            delay(120)
        }
        return false
    }

    private fun findTemplate(
        screen: Bitmap, tmpl: Bitmap, rectFrac: FloatArray, threshold: Double
    ): Pair<Float, Float>? {
        val sw = screen.width; val sh = screen.height
        val tw = tmpl.width; val th = tmpl.height
        if (sw - tw < 0 || sh - th < 0) return null
        val rl = (rectFrac[0] * sw).toInt().coerceIn(0, sw - tw)
        val rt = (rectFrac[1] * sh).toInt().coerceIn(0, sh - th)
        val rr = (rectFrac[2] * sw).toInt().coerceIn(rl + tw, sw)
        val rb = (rectFrac[3] * sh).toInt().coerceIn(rt + th, sh)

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

    // Kontrol Auto-Fight diekstrak ke AutoFightController (Extract Class);
    // delegate 1-baris di bawah menjaga API internal OdinManager tetap 100% kompatibel.
    private val autoFightController: AutoFightController by lazy {
        AutoFightController(
            captureRetry = { captureRetry() },
            tap = tap,
            ocrProvider = ocrProvider,
            norm = { s -> norm(s) },
            uiDetectorProvider = uiDetectorProvider
        )
    }

    private fun autoFightCyanRatio(screen: Bitmap): Float =
        autoFightController.autoFightCyanRatio(screen)

    private fun findAutoAttackAllMonstersY(screen: Bitmap): Float? =
        autoFightController.findAutoAttackAllMonstersY(screen)

    private suspend fun setAutoFight(wantOn: Boolean) {
        autoFightController.setAutoFight(wantOn)
    }

    /** Sampel luminansi minimap kanan-atas (x:0.86..0.98, y:0.09..0.27, step 4) via 1x bulk getPixels(). */
    private fun sampleMinimapLuminance(screen: Bitmap): IntArray {
        val w = screen.width; val h = screen.height
        if (w < 64 || h < 64) return IntArray(0)
        val x0 = (w * 0.86f).toInt().coerceIn(0, w - 1)
        val x1 = (w * 0.98f).toInt().coerceIn(x0 + 1, w)
        val y0 = (h * 0.09f).toInt().coerceIn(0, h - 1)
        val y1 = (h * 0.27f).toInt().coerceIn(y0 + 1, h)
        val rw = x1 - x0; val rh = y1 - y0
        val step = 4
        val pixels = IntArray(rw * rh)
        screen.getPixels(pixels, 0, rw, x0, y0, rw, rh)
        val cols = (rw - 1) / step + 1
        val rows = (rh - 1) / step + 1
        val lum = IntArray(cols * rows)
        var k = 0
        var dy = 0
        while (dy < rh) {
            val rowOff = dy * rw
            var dx = 0
            while (dx < rw) {
                val p = pixels[rowOff + dx]
                lum[k++] = (((p shr 16) and 0xFF) + ((p shr 8) and 0xFF) + (p and 0xFF)) / 3
                dx += step
            }
            dy += step
        }
        return lum
    }

    /**
     * Cek apakah teks "pathfinding" sedang muncul di area tengah-atas layar.
     * Crop dibatasi ke area sekitar ikon kompas pathfinding agar OCR cepat dan tidak false-positive.
     */
    private suspend fun isPathfindingVisible(screen: Bitmap): Boolean {
        val ocr = ocrProvider() ?: return false
        val w = screen.width
        val h = screen.height
        val x0 = (w * 0.24f).toInt().coerceIn(0, w - 1)
        val y0 = (h * 0.14f).toInt().coerceIn(0, h - 1)
        val cw = (w * 0.52f).toInt().coerceAtLeast(1).coerceAtMost(w - x0)
        val ch = (h * 0.38f).toInt().coerceAtLeast(1).coerceAtMost(h - y0)
        val crop = Bitmap.createBitmap(screen, x0, y0, cw, ch)
        return try {
            val res = ocr.processImage(crop, includeAllConfidenceScores = true)
            isPathfindingText(norm(res.texts.joinToString(" ")))
        } catch (t: Throwable) {
            Log.w(TAG, "OCR pathfinding error: ${t.message}")
            false
        } finally {
            crop.recycle()
        }
    }

    /**
     * Tunggu sampai karakter tiba di spot monster sebelum menyalakan auto-fight.
     * Mengetuk auto-fight saat karakter masih pathfinding akan membatalkan pathfinding di tengah jalan.
     * Menggunakan 1 capture per poll (rate limit takeScreenshot ~1x/detik) untuk cek auto-fight,
     * popup Fly Wing susulan, dan teks pathfinding sekaligus.
     */
    private suspend fun waitUntilArrivedAtMonster() {
        val startMs = System.currentTimeMillis()
        var sawPathfinding = false
        var idleStreak = 0
        var flyTapCount = 0
        var prevMinimapLum: IntArray? = null
        while (System.currentTimeMillis() - startMs < ARRIVE_MAX_WAIT_MS) {
            delay(nextArrivePollDelayMs(sawPathfinding, idleStreak))
            val shot = captureRetry() ?: continue
            var done = false
            try {
                val hasHpBar = UiScreenGraph.hasHudHpBar(shot)
                val isLoading = UiScreenGraph.isLoadingOrDarkScreen(shot)
                if (!hasHpBar || isLoading) {
                    idleStreak = 0
                    prevMinimapLum = null
                    Log.d(TAG, "loading/transisi map saat menuju spot monster -> reset idleStreak")
                } else {
                    // Tangani popup Fly Wing susulan jika baru muncul setelah mulai jalan (dibatasi maks 2× per trip).
                    val flyTmpl = if (flyTapCount < MAX_FLY_WING_TAPS_PER_TRIP) getFlyWingTemplate() else null
                    val flyHit = if (flyTmpl != null) {
                        findTemplate(shot, flyTmpl, FLY_WING_RECT, FLY_WING_THRESHOLD)
                    } else null
                    if (flyHit != null) {
                        val w = shot.width.toFloat()
                        val h = shot.height.toFloat()
                        flyTapCount++
                        Log.d(TAG, "Fly Wing susulan ditemukan di (${flyHit.first.toInt()}, ${flyHit.second.toInt()}) -> ketuk Use ($flyTapCount/$MAX_FLY_WING_TAPS_PER_TRIP)")
                        tap(FLY_USE_X * w, FLY_USE_Y * h)
                        delay(D_TRANSPORT)
                        idleStreak = 0
                        prevMinimapLum = null
                    } else {
                        val autoOn = autoFightCyanRatio(shot) >= AUTO_FIGHT_CYAN_RATIO
                        val curMinimap = sampleMinimapLuminance(shot)
                        val mmRatio = prevMinimapLum?.let { computeMinimapChangedRatio(it, curMinimap) } ?: 0f
                        prevMinimapLum = curMinimap
                        val pathVisible = if (!autoOn) isPathfindingVisible(shot) else false
                        when (evaluateArrivePoll(autoOn, hasHpBar, isLoading, pathVisible, mmRatio)) {
                            ArrivePollOutcome.AUTO_FIGHT_ON -> {
                                Log.d(TAG, "auto-fight sudah aktif otomatis, lanjut burn")
                                done = true
                            }
                            ArrivePollOutcome.LOADING_OR_OFF_HUD -> {
                                idleStreak = 0
                                prevMinimapLum = null
                            }
                            ArrivePollOutcome.PATHFINDING -> {
                                sawPathfinding = true
                                idleStreak = 0
                                Log.d(TAG, "masih pathfinding ke spot monster...")
                            }
                            ArrivePollOutcome.MINIMAP_MOVING -> {
                                sawPathfinding = true
                                idleStreak = 0
                                Log.d(TAG, "minimap masih bergeser (ratio=${"%.2f".format(mmRatio)}) -> karakter masih berjalan")
                            }
                            ArrivePollOutcome.IDLE -> {
                                idleStreak++
                                Log.d(TAG, "pathfinding tidak terlihat ($idleStreak/$ARRIVE_IDLE_STREAK, saw=$sawPathfinding, mm=${"%.2f".format(mmRatio)})")
                                if (idleStreak >= ARRIVE_IDLE_STREAK) {
                                    done = true
                                }
                            }
                        }
                    }
                }
            } finally {
                if (!shot.isRecycled) shot.recycle()
            }
            if (done) return
        }
        Log.w(TAG, "timeout menunggu tiba di spot monster (${ARRIVE_MAX_WAIT_MS}ms), lanjutkan")
    }

    /**
     * Baca status tombol toggle ON/OFF di tengah panel Odin's Blessing.
     * Crop dibatasi di y = 0.72..0.875 agar teks "Turns off when Stamina is full" di bawah
     * (y = 0.88..0.93) tidak pernah ikut terbaca dan membuat status ON terlihat seperti OFF.
     * @return true jika ON, false jika OFF, null jika gagal terbaca.
     */
    private suspend fun readOdinToggleState(): Boolean? {
        val ocr = ocrProvider() ?: return null
        val screen = captureRetry() ?: return null
        val w = screen.width
        val h = screen.height
        val x0 = (w * 0.44f).toInt().coerceIn(0, w - 1)
        val y0 = (h * 0.72f).toInt().coerceIn(0, h - 1)
        val cw = (w * 0.12f).toInt().coerceAtLeast(1).coerceAtMost(w - x0)
        val ch = (h * 0.155f).toInt().coerceAtLeast(1).coerceAtMost(h - y0)
        var crop: Bitmap? = null
        var scaled: Bitmap? = null
        val res = try {
            crop = Bitmap.createBitmap(screen, x0, y0, cw, ch)
            scaled = Bitmap.createScaledBitmap(crop, cw * 2, ch * 2, true)
            ocr.processImage(scaled, includeAllConfidenceScores = true)
        } catch (t: Throwable) {
            Log.w(TAG, "readOdinToggleState OCR error: ${t.message}")
            null
        } finally {
            if (scaled != null && scaled !== crop && !scaled.isRecycled) scaled.recycle()
            if (crop != null && !crop.isRecycled) crop.recycle()
            if (!screen.isRecycled) screen.recycle()
        } ?: return null

        val joined = norm(res.texts.joinToString(""))
        Log.d(TAG, "readOdinToggleState: raw='${res.texts.joinToString(" | ")}' norm='$joined'")
        return when {
            "off" in joined -> false
            "on" in joined -> true
            else -> null
        }
    }

    private enum class OdinToggleResult { ON, STAMINA_FULL_CANCELLED, UNKNOWN }

    /**
     * Cek & tutup dialog "Your Stamina is full. Are you sure you want to reactivate Odin's Blessing?"
     * dengan menekan Cancel agar Odin tetap hemat saat stamina 4000/4000 penuh.
     */
    private suspend fun dismissStaminaFullOdinDialogIfShown(): Boolean {
        val ocr = ocrProvider() ?: return false
        val screen = captureRetry() ?: return false
        val w = screen.width; val h = screen.height
        val x0 = (w * 0.25f).toInt().coerceIn(0, w - 1)
        val y0 = (h * 0.28f).toInt().coerceIn(0, h - 1)
        val cw = (w * 0.50f).toInt().coerceAtLeast(1).coerceAtMost(w - x0)
        val ch = (h * 0.46f).toInt().coerceAtLeast(1).coerceAtMost(h - y0)
        var crop: Bitmap? = null
        val res = try {
            crop = Bitmap.createBitmap(screen, x0, y0, cw, ch)
            ocr.processImage(crop, includeAllConfidenceScores = true)
        } catch (_: Throwable) {
            null
        } finally {
            if (crop != null && !crop.isRecycled) crop.recycle()
            if (!screen.isRecycled) screen.recycle()
        } ?: return false

        val joined = res.texts.joinToString(" ").lowercase()
        if (UiScreenGraph.identify(joined).screen != ScreenId.ODIN_STAMINA_FULL_DIALOG) return false

        var cancelPos: Pair<Float, Float>? = null
        for (i in res.texts.indices) {
            if (res.texts[i].lowercase().filter { it.isLetter() } == "cancel") {
                val r = res.boxes[i].boundingRect()
                cancelPos = (x0 + (r.left + r.right) / 2f) to (y0 + (r.top + r.bottom) / 2f)
                break
            }
        }
        val tx = cancelPos?.first ?: (STAMINA_FULL_CANCEL_X * w)
        val ty = cancelPos?.second ?: (STAMINA_FULL_CANCEL_Y * h)
        Log.d(TAG, "Dialog 'Your Stamina is full' muncul -> tap Cancel (${tx.toInt()},${ty.toInt()}) hemat Odin")
        hud("🛑 stamina penuh → Cancel (hemat Odin)")
        tap(tx, ty)
        delay(900)
        return true
    }

    /** Pastikan toggle Odin's Blessing dalam keadaan ON sebelum mulai membakar Odin. */
    private suspend fun ensureOdinToggleOn(): OdinToggleResult {
        if (dismissStaminaFullOdinDialogIfShown()) return OdinToggleResult.STAMINA_FULL_CANCELLED
        repeat(3) { attempt ->
            when (readOdinToggleState()) {
                true -> {
                    Log.d(TAG, "Odin's Blessing sudah ON")
                    return OdinToggleResult.ON
                }
                false -> {
                    val s = captureRetry()
                    val w = s?.width?.toFloat() ?: 1280f
                    val h = s?.height?.toFloat() ?: 720f
                    s?.recycle()
                    Log.d(TAG, "Odin's Blessing masih OFF -> ketuk nyalakan (ke-${attempt + 1}/3)")
                    hud("🔥 nyalakan Odin's Blessing ON")
                    tap(ODIN_TOGGLE_X * w, ODIN_TOGGLE_Y * h)
                    delay(900)
                    if (dismissStaminaFullOdinDialogIfShown()) {
                        return OdinToggleResult.STAMINA_FULL_CANCELLED
                    }
                }
                null -> {
                    Log.d(TAG, "status toggle Odin's Blessing belum terbaca (ke-${attempt + 1}/3)")
                    if (dismissStaminaFullOdinDialogIfShown()) {
                        return OdinToggleResult.STAMINA_FULL_CANCELLED
                    }
                    delay(600)
                }
            }
        }
        return if (readOdinToggleState() == true) OdinToggleResult.ON else OdinToggleResult.UNKNOWN
    }

    /** Buka panel Odin, pastikan toggle ON, lalu tutup panel. */
    private suspend fun toggleOdinBlessingState() {
        Log.d(TAG, "Odin belum berkurang -> cek & pastikan Odin's Blessing ON")
        hud("🔥 aktifkan Odin's Blessing")
        val (open, _) = openOdinPanel()
        if (!open) return
        ensureOdinToggleOn()
        val s = captureRetry()
        val w = s?.width?.toFloat() ?: 1280f
        val h = s?.height?.toFloat() ?: 720f
        s?.recycle()
        tap(ODIN_CLOSE_X * w, ODIN_CLOSE_Y * h)
        delay(1000)
        closePanels()
    }

    /** Matikan auto-fight jika sedang ON agar navigasi pindah map tidak tertahan monster. */
    suspend fun ensureAutoFightOff() {
        setAutoFight(wantOn = false)
    }

    /** Nyalakan auto-fight jika sedang OFF (mis. saat masuk lantai Endless Tower). */
    suspend fun ensureAutoFightOn() {
        setAutoFight(wantOn = true)
    }

    /**
     * Jalankan sesi bakar Odin ke monster lewat Recommended Training Points.
     * @param staminaDeficit sisa stamina yang perlu diisi (null = asumsi penuh 2000).
     * @param monsterSlotIndex indeks kartu monster rekomendasi (0 = kartu ke-1, dst.).
     * @return [BurnResult] berisi nilai Odin terakhir dan total Odin yang berhasil dibakar.
     */
    suspend fun burnOdin(staminaDeficit: Int? = null, monsterSlotIndex: Int = 0): BurnResult {
        val targetBurn = if (staminaDeficit != null) {
            (staminaDeficit - 50).coerceAtLeast(50)
        } else {
            STAMINA_FULL_BURN
        }
        Log.d(TAG, "=== ODIN BURN mulai (staminaDeficit=$staminaDeficit, targetBurn=$targetBurn) ===")
        hud("🔥 bakar Odin ke monster")

        val initialHudOdin = readOdinCount()
        val (panelOpen, barOdin) = openOdinPanel()
        if (!panelOpen) {
            Log.w(TAG, "panel Odin's Blessing gagal dibuka -> batal burnOdin")
            hud("⚠ gagal buka panel Odin")
            closePanels()
            return BurnResult(initialHudOdin, 0)
        }

        val startOdin = barOdin ?: initialHudOdin
        Log.d(TAG, "Odin awal sesi burn: $startOdin (targetBurn=$targetBurn)")

        // Wajib pastikan Odin's Blessing ON sebelum berangkat ke Recommended Training Points.
        if (ensureOdinToggleOn() == OdinToggleResult.STAMINA_FULL_CANCELLED) {
            Log.d(TAG, "Stamina sudah penuh (dialog konfirmasi Odin) -> batal burnOdin, tutup panel")
            closePanels()
            return BurnResult(startOdin, 0)
        }

        if (!tapRecommendedTrainingPoints()) {
            closePanels()
            return BurnResult(startOdin, 0)
        }
        if (!tapFirstRecommendedMonsterGo(monsterSlotIndex)) {
            val s = captureRetry()
            if (s != null) {
                tap(REC_CLOSE_X * s.width, REC_CLOSE_Y * s.height)
                s.recycle()
                delay(800)
            }
            closePanels()
            return BurnResult(startOdin, 0)
        }

        // Pakai Fly Wing kalau langsung ditawarkan, lalu tunggu sampai pathfinding selesai tiba di spot monster.
        tapFlyWingIfShown(4000L)
        hud("🚶 menuju spot monster")
        waitUntilArrivedAtMonster()

        // Pastikan auto-fight ON hanya setelah tiba di area monster agar pathfinding tidak ter-cancel.
        setAutoFight(wantOn = true)

        val sessionStart = System.currentTimeMillis()
        val state = BurnSessionState(startOdin, sessionStart)

        try {
            while (System.currentTimeMillis() - sessionStart < BURN_MAX_DURATION_MS) {
                delay(BURN_POLL_MS)

                if (isCaptchaActive()) {
                    hud("captcha, burn Odin tunggu")
                    continue
                }

                // Satu capture per poll untuk cek captcha, Fly Wing susulan, rasio auto-fight, dan angka Odin.
                val shot = captureRetry()
                var autoRatio: Float? = null
                var deathPos: Pair<Float, Float>? = null
                var onHud = true
                val cur: Int? = if (shot != null) {
                    if (checkCaptcha(shot)) {
                        // checkCaptcha mengambil alih kepemilikan shot saat true; jangan di-recycle.
                        Log.d(TAG, "captcha terdeteksi saat burn Odin")
                        continue
                    }
                    try {
                        val hasHpBar = UiScreenGraph.hasHudHpBar(shot)
                        onHud = hasHpBar || UiScreenGraph.isLoadingOrDarkScreen(shot)
                        val flyTmpl = getFlyWingTemplate()
                        val flyHit = if (flyTmpl != null) {
                            findTemplate(shot, flyTmpl, FLY_WING_RECT, FLY_WING_THRESHOLD)
                        } else null
                        if (flyHit != null) {
                            Log.d(TAG, "Fly Wing susulan saat burn -> ketuk Use")
                            tap(FLY_USE_X * shot.width, FLY_USE_Y * shot.height)
                            delay(D_TRANSPORT)
                        }
                        autoRatio = autoFightCyanRatio(shot)
                        deathPos = if (shouldCheckDeathResurrectOcr(hasHpBar)) findDeathResurrect(shot) else null
                        readTopLeftHudFromBitmap(shot).odin
                    } finally {
                        if (!shot.isRecycled) shot.recycle()
                    }
                } else {
                    null
                }
                if (deathPos != null) {
                    Log.w(TAG, "burnOdin: karakter mati -> tap Resurrect (${deathPos.first.toInt()},${deathPos.second.toInt()}) & hentikan burn")
                    hud("💀 mati saat burn → Resurrect")
                    tap(deathPos.first, deathPos.second)
                    delay(D_TRANSPORT)
                    break
                }
                if (shot != null) {
                    if (onHud) {
                        state.offHudStreak = 0
                    } else {
                        state.offHudStreak++
                        if (state.offHudStreak >= 2) {
                            Log.w(TAG, "panel menutupi HUD saat burnOdin -> closePanels()")
                            hud("🧹 tutup panel nyangkut")
                            closePanels()
                            state.offHudStreak = 0
                            continue
                        }
                    }
                }

                if (cur != null) {
                    state.lastOdin = cur
                    if (state.bestStartOdin == null) {
                        state.bestStartOdin = cur
                        state.lowestOdin = cur
                    }
                    if (cur < state.lowestOdin) {
                        state.lowestOdin = cur
                        state.lastDropMs = System.currentTimeMillis()
                        markActivity()
                    }
                    val burned = (state.bestStartOdin!! - state.lowestOdin).coerceAtLeast(0)
                    hud("🔥 Odin: $cur (-$burned)")
                    Log.d(TAG, "burnOdin: cur=$cur lowest=${state.lowestOdin} burned=$burned")

                    // 1. Odin habis total
                    if (cur <= 0) {
                        Log.d(TAG, "Odin habis (0) -> selesai burnOdin")
                        break
                    }
                    // 2. Sudah membakar >= targetBurn Odin -> stamina sudah penuh lagi
                    if (burned >= targetBurn) {
                        Log.d(TAG, "Odin sudah terbakar $burned (>= $targetBurn) -> stamina penuh, selesai")
                        break
                    }
                    // 3. Sudah terbakar >= stableMinBurn lalu diam 60 detik -> "Turns off when Stamina is full" aktif
                    val sinceDrop = System.currentTimeMillis() - state.lastDropMs
                    val stableMinBurn = minOf(MIN_BURN_FOR_STABLE_DONE, (targetBurn / 2).coerceAtLeast(30))
                    if (burned >= stableMinBurn && sinceDrop >= BURN_STABLE_DONE_MS) {
                        Log.d(TAG, "Odin berhenti turun ${sinceDrop / 1000}s sesudah -$burned -> stamina penuh, selesai")
                        break
                    }
                    // 3b. Cepat nyalakan ulang auto-fight jika mati di spot monster (tanpa buka panel Odin)
                    if (sinceDrop >= AUTO_RECHECK_AFTER_MS &&
                        System.currentTimeMillis() - state.lastAutoRecheckMs >= AUTO_RECHECK_GAP_MS &&
                        autoRatio != null && autoRatio < AUTO_FIGHT_CYAN_RATIO) {
                        state.lastAutoRecheckMs = System.currentTimeMillis()
                        Log.w(TAG, "Odin belum turun & auto-fight mati (ratio=${"%.2f".format(autoRatio)}) -> nyalakan ulang")
                        hud("⚔ nyalakan ulang auto-fight")
                        setAutoFight(wantOn = true)
                        continue
                    }
                    // 4. Belum turun sama sekali setelah 45 detik -> mungkin toggle Odin's Blessing OFF
                    if (burned == 0 && !state.toggledOnce && sinceDrop >= TOGGLE_RETRY_AFTER_MS) {
                        state.toggledOnce = true
                        toggleOdinBlessingState()
                        setAutoFight(wantOn = true)
                        continue
                    }
                    // 5. Pengaman: 3 menit tanpa penurunan apa pun (termasuk dead-zone 1..49) -> batal supaya tidak macet
                    if (sinceDrop >= NO_DROP_ABORT_MS) {
                        Log.w(TAG, "Odin tidak berkurang selama ${NO_DROP_ABORT_MS / 1000}s (burned=$burned) -> berhenti burnOdin")
                        hud("⚠ Odin tak berkurang, stop burn")
                        break
                    }
                }
            }
        } finally {
            // WAJIB matikan auto-fight sebelum kembali ke gardening / Daily Mission!
            setAutoFight(wantOn = false)
            markActivity()
            Log.d(TAG, "=== ODIN BURN selesai (lastOdin=${state.lastOdin}) ===")
        }
        val totalBurned = state.bestStartOdin?.let { (it - state.lowestOdin).coerceAtLeast(0) } ?: 0
        return BurnResult(state.lastOdin, totalBurned)
    }

    /**
     * State mutable sesi burn Odin (dipakai loop polling di [burnOdin]).
     * Menggantikan kumpulan variabel lokal agar [burnOdin] tetap ringkas.
     */
    private class BurnSessionState(startOdin: Int?, sessionStart: Long) {
        var bestStartOdin: Int? = startOdin
        var lowestOdin: Int = startOdin ?: ODIN_MAX
        var lastOdin: Int? = startOdin
        var lastDropMs: Long = sessionStart
        var lastAutoRecheckMs: Long = sessionStart
        var toggledOnce: Boolean = false
        var offHudStreak: Int = 0
    }

    /**
     * Cek apakah overlay Valkyrie "Resurrect" muncul di pojok kanan bawah.
     * Crop khusus area kanan bawah (x >= 0.68, y >= 0.74) agar OCR cepat dan bebas dari chat.
     */
    private fun findDeathResurrect(screen: Bitmap): Pair<Float, Float>? {
        val ocr = ocrProvider() ?: return null
        val w = screen.width; val h = screen.height
        val x0 = (w * UiScreenGraph.RESURRECT_MIN_X).toInt().coerceIn(0, w - 1)
        val y0 = (h * UiScreenGraph.RESURRECT_MIN_Y).toInt().coerceIn(0, h - 1)
        val cw = (w - x0).coerceAtLeast(1)
        val ch = (h - y0).coerceAtLeast(1)
        val crop = try {
            Bitmap.createBitmap(screen, x0, y0, cw, ch)
        } catch (_: Throwable) {
            return null
        }
        return try {
            val res = ocr.processImage(crop, includeAllConfidenceScores = false)
            var found = false
            for (i in res.texts.indices) {
                val lower = res.texts[i].trim().lowercase()
                if (UiScreenGraph.isDeathOverlayText(lower)) {
                    found = true
                    if (lower == "resurrect") {
                        val b = res.boxes[i].boundingRect()
                        return (x0 + (b.left + b.right) / 2f) to (y0 + (b.top + b.bottom) / 2f)
                    }
                }
            }
            if (found) (UiScreenGraph.RESURRECT_BTN_FX * w) to (UiScreenGraph.RESURRECT_BTN_FY * h) else null
        } catch (_: Throwable) {
            null
        } finally {
            if (!crop.isRecycled) crop.recycle()
        }
    }

    /**
     * AFK hunt monster di spot Recommended Training Points selama jeda gardening (luar window G1/G2)
     * atau ketika stamina & Odin sudah habis.
     *
     * Berbeda dari [burnOdin]: tidak berhenti ketika Odin 0 atau berhenti turun, tetap menjaga
     * auto-fight ON & CAPTCHA sampai [durationMs] habis atau [shouldStop] mengembalikan true.
     * Odin's Blessing tetap dibiarkan ON sesuai preferensi user agar stamina terisi jika belum penuh.
     *
     * @return true jika sesi hunt berhasil berjalan di spot monster, false jika gagal berangkat.
     */
    suspend fun huntMonsters(
        durationMs: Long,
        monsterSlotIndex: Int = 0,
        alreadyAtSpot: Boolean = false,
        reason: String = "jeda gardening",
        shouldStop: () -> Boolean = { false }
    ): Boolean {
        Log.d(
            TAG,
            "=== HUNT MONSTER mulai (reason=$reason, dur=${durationMs / 1000}s, " +
                "slot=#${monsterSlotIndex + 1}, alreadyAtSpot=$alreadyAtSpot) ==="
        )
        hud("⚔ hunt monster ($reason)")

        if (!alreadyAtSpot) {
            if (!travelToMonsterSpot(monsterSlotIndex, "huntMonsters", "🚶 menuju spot hunt monster")) {
                return false
            }
        }

        setAutoFight(wantOn = true)
        val endAtMs = System.currentTimeMillis() + durationMs.coerceAtLeast(30_000L)
        var offHudStreak = 0
        var pollCount = 0
        var lastKnownOdin: Int? = null

        try {
            while (System.currentTimeMillis() < endAtMs && !shouldStop()) {
                delay(BURN_POLL_MS)
                if (shouldStop()) break

                if (isCaptchaActive()) {
                    hud("captcha, hunt monster tunggu")
                    continue
                }

                pollCount++
                val shot = captureRetry()
                var autoRatio: Float? = null
                var curOdin: Int? = lastKnownOdin
                var deathPos: Pair<Float, Float>? = null
                var onHud = true
                if (shot != null) {
                    if (checkCaptcha(shot)) {
                        // checkCaptcha mengambil alih kepemilikan shot saat true; jangan di-recycle.
                        Log.d(TAG, "captcha terdeteksi saat hunt monster")
                        continue
                    }
                    try {
                        val hasHpBar = UiScreenGraph.hasHudHpBar(shot)
                        onHud = hasHpBar || UiScreenGraph.isLoadingOrDarkScreen(shot)
                        val flyTmpl = getFlyWingTemplate()
                        val flyHit = if (flyTmpl != null) {
                            findTemplate(shot, flyTmpl, FLY_WING_RECT, FLY_WING_THRESHOLD)
                        } else null
                        if (flyHit != null) {
                            Log.d(TAG, "Fly Wing susulan saat hunt -> ketuk Use")
                            tap(FLY_USE_X * shot.width, FLY_USE_Y * shot.height)
                            delay(D_TRANSPORT)
                        }
                        autoRatio = autoFightCyanRatio(shot)
                        deathPos = if (shouldCheckDeathResurrectOcr(hasHpBar)) findDeathResurrect(shot) else null
                        if (shouldReadHuntHudOdin(pollCount)) {
                            readTopLeftHudFromBitmap(shot).odin?.let {
                                lastKnownOdin = it
                                curOdin = it
                            }
                        }
                    } finally {
                        if (!shot.isRecycled) shot.recycle()
                    }
                }
                if (deathPos != null) {
                    Log.w(TAG, "huntMonsters: karakter mati -> tap Resurrect (${deathPos.first.toInt()},${deathPos.second.toInt()}) & hentikan hunt")
                    hud("💀 mati saat hunt → Resurrect")
                    tap(deathPos.first, deathPos.second)
                    delay(D_TRANSPORT)
                    break
                }
                if (shot != null) {
                    if (onHud) {
                        offHudStreak = 0
                    } else {
                        offHudStreak++
                        if (offHudStreak >= 2) {
                            Log.w(TAG, "panel menutupi HUD saat huntMonsters -> closePanels()")
                            hud("🧹 tutup panel nyangkut")
                            closePanels()
                            offHudStreak = 0
                            continue
                        }
                    }
                }

                val remMin = ((endAtMs - System.currentTimeMillis()).coerceAtLeast(0L) + 59_999L) / 60_000L
                hud("⚔ hunt (${curOdin?.let { "Odin:$it, " } ?: ""}sisa ${remMin}m)")
                markActivity()

                if (autoRatio != null && autoRatio < AUTO_FIGHT_CYAN_RATIO && !shouldStop()) {
                    Log.w(TAG, "huntMonsters: auto-fight mati (ratio=${"%.2f".format(autoRatio)}) -> nyalakan ulang")
                    hud("⚔ nyalakan ulang auto-fight")
                    setAutoFight(wantOn = true)
                }
            }
        } finally {
            // Matikan auto-fight saat selesai agar tidak menahan navigasi balik ke kebun / Daily.
            setAutoFight(wantOn = false)
            markActivity()
            Log.d(TAG, "=== HUNT MONSTER selesai ===")
        }
        return true
    }

    /**
     * Tahap navigasi bersama: buka panel Odin's Blessing, pastikan toggle ON, pilih monster
     * [monsterSlotIndex] di Recommended Training Points, lalu tunggu tiba di spot.
     *
     * @param contextLabel label pemanggil untuk pesan log (mis. "huntMonsters").
     * @param hudMessage pesan HUD saat perjalanan menuju spot monster.
     * @return true jika berhasil tiba di spot monster, false jika gagal berangkat (panel sudah ditutup).
     */
    private suspend fun travelToMonsterSpot(
        monsterSlotIndex: Int,
        contextLabel: String,
        hudMessage: String
    ): Boolean {
        val (panelOpen, _) = openOdinPanel()
        if (!panelOpen) {
            Log.w(TAG, "panel Odin's Blessing gagal dibuka -> batal $contextLabel")
            hud("⚠ gagal buka panel Odin")
            closePanels()
            return false
        }
        // Biarkan Odin ON sesuai preferensi user agar stamina ikut terisi jika belum penuh.
        ensureOdinToggleOn()

        if (!tapRecommendedTrainingPoints()) {
            closePanels()
            return false
        }
        if (!tapFirstRecommendedMonsterGo(monsterSlotIndex)) {
            val s = captureRetry()
            if (s != null) {
                tap(REC_CLOSE_X * s.width, REC_CLOSE_Y * s.height)
                s.recycle()
                delay(800)
            }
            closePanels()
            return false
        }

        tapFlyWingIfShown(4000L)
        hud(hudMessage)
        waitUntilArrivedAtMonster()
        return true
    }
}
