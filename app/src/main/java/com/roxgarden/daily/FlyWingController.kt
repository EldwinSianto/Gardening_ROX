package com.roxgarden.daily

import android.graphics.Bitmap
import android.util.Log
import com.roxgarden.ocr.OcrRoiSpec
import com.roxgarden.vision.RoxUiClass
import com.roxgarden.vision.RoxUiDetector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Kontrol popup Fly Wing / Butterfly Wing — hasil Extract Class dari DailyMissionRunner
 * (skill refactor-moving-features). Seluruh algoritma, koordinat, threshold, timeout,
 * retry, delay, dan log TAG dipindah VERBATIM: nol perubahan perilaku.
 *
 * Dikonstruksi murni dari lambda yang diteruskan DailyMissionRunner (pola sama dengan
 * DailyMissionVision) — TIDAK mereferensikan DailyMissionRunner balik.
 */
internal class FlyWingController(
    private val capture: () -> Bitmap?,
    private val captureStable: suspend (Long) -> Bitmap?,
    private val tap: (Float, Float) -> Unit,
    private val ocrProvider: () -> com.roxgarden.ocr.OcrProcessor?,
    private val hud: (String) -> Unit,
    private val getTemplate: (String) -> Bitmap?,
    private val findTemplate: (Bitmap, Bitmap, FloatArray?, Double) -> Pair<Float, Float>?,
    private val setCanonDims: (Float, Float) -> Unit,
    private val norm: (String) -> String,
    private val uiDetectorProvider: () -> RoxUiDetector? = { null }
) {
    companion object {
        private const val TAG = "DailyMission"

        // Popup item wing muncul di tengah-kanan layar. Dipakai DUA kali: sebagai pembeda
        // (misi Mission Board vs daily lain) dan sebagai tombol yang ditekan.
        private const val WING_Y_MIN = 0.30f
        private const val WING_Y_MAX = 0.75f
        private const val WING_X_MIN = 0.40f

        // Berapa kali mencoba menemukan dialog BUTTERFLY Wing. Fly Wing tidak lagi lewat
        // sini — jalur cepatnya ada di tapFlyWing() yang berbasis template, bukan OCR.
        // Bukan 1: wingVisible() dan tapTextButton("use") memotret layar MASING-MASING, jadi
        // ada jeda ~1 detik di antaranya dan popup bisa berubah persis di celah itu — terlihat
        // di log sebagai "wing muncul" lalu "use tidak ketemu" satu detik berikutnya.
        private const val WING_FIND_TRIES = 3

        // Ikon Fly Wing di popup, terukur di device pada (828,267)..(902,341) kanonik.
        // Pita hanya +-15px dari itu: versi longgar (0.58..0.78) membuat template mendarat
        // di (742,288) dengan SSD 7372 padahal popupnya TIDAK ADA, dan bot mengira ada misi
        // siap terbang.
        internal val FLY_WING_RECT = floatArrayOf(0.635f, 0.351f, 0.717f, 0.497f)

        // Ambang khusus Fly Wing. Terukur: match ASLI 257-320, match PALSU 7372. Ambang umum
        // 14000 meloloskan keduanya; 2000 memberi jarak lebar ke kedua sisi.
        private const val FLY_WING_THRESHOLD = 2000.0

        // Poll popup Fly Wing. 60ms hanyalah jeda TAMBAHAN antar poll: satu poll sendiri
        // sudah memakan ~160ms (capture ~130ms + match ~30ms), jadi reaksi sebenarnya
        // ~220ms. Itu pun sudah jauh di bawah jeda buta 1200ms yang digantikannya.
        private const val WING_POLL_MS = 60L
        // Batas menyimpulkan "entry ini bukan misi papan". 1500ms cukup karena popup ini
        // dipicu tap lokal, bukan loading map.
        private const val WING_APPEAR_TIMEOUT_MS = 1500L
        // Batas menunggu popup tertutup sesudah Use ditekan = bukti tap kena sasaran.
        private const val WING_GONE_TIMEOUT_MS = 1200L
        // Jalankan fallback YOLO hanya berkala di dalam poll 60ms agar tidak memicu
        // 10-15× inferensi YOLO 640×640 berturut-turut saat popup belum muncul.
        internal const val YOLO_FALLBACK_POLL_EVERY = 6

        /**
         * Tentukan apakah poll Fly Wing ke-[pollNumber] boleh memakai fallback YOLO.
         * Template matching (~20ms) selalu jalan tiap poll; YOLO hanya di single-shot
         * (`timeoutMs <= 0`), setiap kelipatan [everyN], atau mendekati akhir timeout.
         */
        internal fun shouldRunYoloOnPoll(
            pollNumber: Int,
            elapsedMs: Long,
            timeoutMs: Long,
            everyN: Int = YOLO_FALLBACK_POLL_EVERY
        ): Boolean {
            if (pollNumber <= 0) return false
            if (timeoutMs <= 0L) return true
            if (everyN > 0 && pollNumber % everyN == 0) return true
            return elapsedMs + WING_POLL_MS * 2 >= timeoutMs
        }
    }

    /**
     * BUTTERFLY WING dan FLY WING adalah DUA BENDA BERBEDA (koreksi user), dan membedakannya
     * butuh kehati-hatian karena string "butterfly wing" MENGANDUNG "fly wing" sebagai
     * substring. Versi sebelumnya juga menerima kata "transport" sebagai penanda Butterfly,
     * padahal KEDUA dialog memakainya — akibatnya Fly Wing salah dilabeli Butterfly di log
     * dan alur berikutnya ikut salah.
     *
     *   BUTTERFLY WING : muncul sesudah Go Now saat karakter di LUAR kota.
     *                    Mengantar ke PAPAN misi. Tombolnya "Confirm".
     *   FLY WING       : muncul sesudah men-tap misi di quest tracker.
     *                    Mengantar ke LOKASI misi. Tombolnya "Use".
     *
     * Fly Wing sekaligus PEMBEDA misi papan: menurut user, misi Mission Board pasti
     * memunculkannya sedangkan quest harian lain (mis. Xavier) tidak.
     *
     * PENJAGA: "Confirm" juga nama tombol di dialog CAPTCHA, jadi Confirm hanya diterima
     * kalau di frame yang SAMA benar-benar ada kata "butterfly".
     */
    enum class WingKind { FLY, BUTTERFLY }

    data class WingHit(val kind: WingKind, val x: Float, val y: Float)

    suspend fun findWingDialog(): WingHit? {
        val ocr = ocrProvider() ?: return null
        val screen = captureStable(1800L) ?: return null
        val w = screen.width.toFloat(); val h = screen.height.toFloat()
        // ROI OCR: hanya area dialog tengah — pangkas >55% piksel,
        // kecualikan chat/minimap/left tracker, tetap cover kedua modal.
        val res = try {
            ocr.processRegion(
                screen,
                OcrRoiSpec(
                    leftFrac = 0.22f,
                    topFrac = 0.22f,
                    rightFrac = 0.85f,
                    bottomFrac = 0.80f,
                    scaleFactor = 1.0f,
                    tag = "wing_dialog"
                ),
                includeAllConfidenceScores = true
            )
        } catch (t: Throwable) {
            Log.e(TAG, "OCR wing error: ${t.message}"); screen.recycle(); return null
        }
        screen.recycle()

        val joined = norm(res.texts.joinToString(" "))
        // URUTAN WAJIB butterfly dulu: "butterflywing" mengandung "flywing".
        val kind = when {
            joined.contains("butterfly") -> WingKind.BUTTERFLY
            joined.contains("flywing") -> WingKind.FLY
            else -> return null
        }

        val wantBtn = if (kind == WingKind.BUTTERFLY) "confirm" else "use"
        for (i in res.texts.indices) {
            if (norm(res.texts[i]) != wantBtn) continue
            val r = res.boxes[i].boundingRect()
            val cy = (r.top + r.bottom) / 2f
            val cx = (r.left + r.right) / 2f
            if (cy < h * WING_Y_MIN || cy > h * WING_Y_MAX) continue
            if (kind == WingKind.FLY && cx < w * WING_X_MIN) continue
            Log.d(TAG, "dialog ${kind.name} WING, tombol '$wantBtn' di (${cx.toInt()},${cy.toInt()})")
            return WingHit(kind, cx, cy)
        }
        Log.d(TAG, "teks ${kind.name} WING terbaca tapi tombol '$wantBtn' tidak ketemu")
        return null
    }

    /**
     * Teks APA PUN di dalam kotak (fraksi layar), beserta isinya. Dipakai untuk tombol yang
     * posisinya tetap tapi labelnya berganti-ganti — teksnya ikut dikembalikan supaya label
     * baru terlihat di log, bukan menghilang diam-diam.
     */
    suspend fun findAnyTextIn(rect: FloatArray): Triple<Float, Float, String>? {
        val ocr = ocrProvider() ?: return null
        val screen = captureStable(1800L) ?: return null
        val w = screen.width.toFloat(); val h = screen.height.toFloat()
        // ROI OCR: hanya area rect yang diminta, pangkas piksel yang tidak relevan.
        val res = try {
            ocr.processRegion(
                screen,
                OcrRoiSpec(
                    leftFrac = (rect[0] - 0.02f).coerceAtLeast(0f),
                    topFrac = (rect[1] - 0.02f).coerceAtLeast(0f),
                    rightFrac = (rect[2] + 0.02f).coerceAtMost(1f),
                    bottomFrac = (rect[3] + 0.02f).coerceAtMost(1f),
                    scaleFactor = 1.5f,
                    tag = "any_rect"
                ),
                includeAllConfidenceScores = true
            )
        } catch (t: Throwable) {
            Log.e(TAG, "OCR rect error: ${t.message}"); screen.recycle(); return null
        }
        screen.recycle()
        setCanonDims(w, h)

        for (i in res.texts.indices) {
            val r = res.boxes[i].boundingRect()
            val cx = (r.left + r.right) / 2f
            val cy = (r.top + r.bottom) / 2f
            if (cx < w * rect[0] || cx > w * rect[2]) continue
            if (cy < h * rect[1] || cy > h * rect[3]) continue
            val txt = res.texts[i].trim()
            if (txt.isEmpty()) continue
            return Triple(cx, cy, txt)
        }
        return null
    }

    // FLY WING JALUR CEPAT — sasaran: tap misi sampai tap "Use" di bawah 1 detik.
    //
    // Versi lama memakan ~4-7 detik untuk SATU popup: jeda buta 1200ms, lalu OCR SATU LAYAR
    // PENUH dua kali (sekali memastikan popupnya Fly Wing, sekali lagi mencari tombol Use)
    // padahal pencarian pertama SUDAH mengembalikan koordinat tombolnya. Tiga sumber
    // pemborosan itu dibuang di sini:
    //
    //   1. Jeda buta 1200ms -> poll. Bot bereaksi saat popup benar-benar muncul, bukan
    //      selalu menunggu selama kasus terburuk.
    //   2. OCR layar penuh -> template ikon Fly Wing. Bukan sekadar lebih murah: SSD asli
    //      257-320 vs palsu 7372 membuatnya pembeda yang lebih TEGAS daripada teks.
    //   3. captureStable -> SATU capture per poll. captureStable ada supaya template tidak
    //      dicocokkan di frame yang masih beranimasi; di dalam poll, frame beranimasi cuma
    //      berarti "belum" dan 60ms lagi diulang. Animasi menaikkan SSD, jadi salahnya
    //      selalu ke arah aman (meleset, bukan match palsu).
    //
    // Sisa OCR-nya dibayar SEKALI SEUMUR PROSES. Popup ini modal berposisi tetap — buktinya
    // FLY_WING_CLOSE_X/Y sudah lama dipakai sebagai koordinat mati — jadi begitu posisi
    // "Use" terbaca sekali, posisi itu berlaku untuk sisa misi hari itu.
    // Nilai awal = hasil kalibrasi TERUKUR di device (log: "kalibrasi tombol Use Fly Wing:
    // (864,417)"), dinyatakan sebagai fraksi supaya tetap benar di ruang kanonik mana pun.
    // Ini hanya TITIK MULAI, bukan kebenaran mati: kalau tap di situ tidak menutup popup,
    // koordinatnya dibuang dan OCR mengkalibrasi ulang. Gunanya cuma satu — misi PERTAMA
    // ikut lewat jalur cepat, tidak perlu membayar satu OCR layar penuh untuk belajar
    // sesuatu yang sudah kita ukur.
    @Volatile internal var flyUseX = 0.675f * 1280f
    @Volatile internal var flyUseY = 0.579f * 720f

    /** Satu capture + template match (dan fallback YOLO opsional pada frame yang sama), TANPA captureStable. */
    private suspend fun detectFlyWingNow(allowYolo: Boolean): Pair<Pair<Float, Float>, Boolean>? {
        // Capture gagal = anggap belum ada; poll berikutnya yang mengulang, bukan retry di sini.
        val screen = capture() ?: return null
        val sw = screen.width.toFloat(); val sh = screen.height.toFloat()
        val tmpl = getTemplate("map_icons/fly_wing.png")
        return try {
            val tmplHit = if (tmpl != null) {
                withContext(Dispatchers.Default) {
                    findTemplate(screen, tmpl, FLY_WING_RECT, FLY_WING_THRESHOLD)
                }
            } else {
                null
            }
            if (tmplHit != null) {
                tmplHit to false
            } else if (allowYolo) {
                val yoloHit = uiDetectorProvider()?.detectFrame(screen)?.best(RoxUiClass.FLY_WING_POPUP, 0.55f)
                if (yoloHit != null) {
                    val center = yoloHit.centerPx(sw, sh)
                    Log.d(TAG, "YOLO fly_wing_popup (conf=${"%.2f".format(yoloHit.confidence)}) di (${center.first.toInt()},${center.second.toInt()})")
                    center to true
                } else {
                    null
                }
            } else {
                null
            }
        } finally {
            screen.recycle()
        }
    }

    /** Satu capture + template match (dan fallback YOLO pada frame yang sama), TANPA captureStable. Inti dari poll. */
    suspend fun flyWingIconNow(allowYolo: Boolean = true): Pair<Float, Float>? =
        detectFlyWingNow(allowYolo)?.first

    // Catat apakah deteksi Fly Wing terakhir berasal dari fallback YOLO (bukan template)
    // supaya flyWingGone() tahu apakah perlu verifikasi YOLO atau cukup template saja.
    @Volatile private var lastDetectedViaYolo = false

    /**
     * Tunggu popup Fly Wing muncul. timeoutMs = 0 berarti "cek sekali, jangan menunggu" —
     * dipakai di jalur yang dilewati berulang-ulang (poll Submit tiap 2 detik), di mana
     * menunggu di sini akan memperlambat semua pemeriksaan lain.
     */
    suspend fun awaitFlyWing(timeoutMs: Long = WING_APPEAR_TIMEOUT_MS): Boolean {
        val start = System.currentTimeMillis()
        var polls = 0
        while (true) {
            polls++
            val elapsed = System.currentTimeMillis() - start
            val allowYolo = shouldRunYoloOnPoll(polls, elapsed, timeoutMs)
            val hit = detectFlyWingNow(allowYolo)
            if (hit != null) {
                lastDetectedViaYolo = hit.second
                if (timeoutMs > 0) Log.d(TAG,
                    "Fly Wing muncul setelah ${System.currentTimeMillis() - start}ms ($polls poll)")
                return true
            }
            if (System.currentTimeMillis() - start >= timeoutMs) return false
            delay(WING_POLL_MS)
        }
    }

    // Sudah ditekan di dalam selectMissionBoardQuest()? Menghindari tekan kedua yang
    // percuma di loop misi.
    @Volatile internal var flyWingTapped = false

    /**
     * Tekan "Use" TANPA memoll dulu — dipakai tepat saat popup baru saja terlihat.
     * Mengembalikan true hanya kalau popup terbukti tertutup sesudahnya.
     */
    suspend fun tapFlyWingNow(): Boolean {
        if (flyUseX <= 0f) return false
        tap(flyUseX, flyUseY)
        val gone = flyWingGone(verifyWithYolo = lastDetectedViaYolo)
        Log.d(TAG, "tap Use seketika (${flyUseX.toInt()},${flyUseY.toInt()}) -> " +
            if (gone) "popup tertutup" else "popup MASIH ada")
        return gone
    }

    /** Popup sudah tertutup? Inilah bukti tap "Use" benar-benar mengenai sasaran. */
    private suspend fun flyWingGone(verifyWithYolo: Boolean = false): Boolean {
        val start = System.currentTimeMillis()
        while (System.currentTimeMillis() - start < WING_GONE_TIMEOUT_MS) {
            if (flyWingIconNow(allowYolo = verifyWithYolo) == null) return true
            delay(WING_POLL_MS)
        }
        return false
    }

    /**
     * Tekan "Use" di popup Fly Wing. false = popupnya memang tidak ada.
     *
     * Koordinat tersimpan TIDAK dipercaya buta: sesudah ditekan, bot memastikan popupnya
     * benar-benar hilang. Kalau masih ada, koordinat dibuang dan OCR mengkalibrasi ulang —
     * jadi koordinat yang salah berongkos satu putaran, bukan misi yang macet diam-diam.
     */
    suspend fun tapFlyWing(timeoutMs: Long = WING_APPEAR_TIMEOUT_MS): Boolean {
        if (!awaitFlyWing(timeoutMs)) return false

        if (flyUseX > 0f) {
            tap(flyUseX, flyUseY)
            if (flyWingGone(verifyWithYolo = lastDetectedViaYolo)) {
                Log.d(TAG, "tap Use Fly Wing lewat koordinat tersimpan -> popup tertutup")
                return true
            }
            Log.w(TAG, "koordinat Use tersimpan tidak menutup popup -> kalibrasi ulang lewat OCR")
            flyUseX = -1f
        }

        val hit = findWingDialog()
        if (hit == null || hit.kind != WingKind.FLY) {
            Log.w(TAG, "ikon Fly Wing terlihat tapi tombol Use tidak terbaca OCR")
            return false
        }
        flyUseX = hit.x; flyUseY = hit.y
        Log.d(TAG, "kalibrasi tombol Use Fly Wing: (${hit.x.toInt()},${hit.y.toInt()})" +
            " -> misi berikutnya lewat jalur cepat")
        tap(hit.x, hit.y)
        return true
    }

    /**
     * Tekan tombol popup wing JENIS TERTENTU, beberapa kali percobaan.
     * Percobaan berulang PENTING: pencarian dan penekanan memakai potret layar yang berbeda,
     * dan popup sempat hilang di celah itu (terlihat di log device).
     */
    suspend fun tapWing(want: WingKind): Boolean {
        repeat(WING_FIND_TRIES) { attempt ->
            val hit = findWingDialog()
            if (hit != null && hit.kind == want) {
                Log.d(TAG, "tap ${want.name} WING -> (${hit.x.toInt()},${hit.y.toInt()})")
                tap(hit.x, hit.y)
                return true
            }
            if (attempt < WING_FIND_TRIES - 1) delay(800)
        }
        return false
    }
}