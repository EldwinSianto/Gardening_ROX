package com.roxgarden.daily

import android.graphics.Bitmap
import android.util.Log
import com.roxgarden.ocr.OcrProcessor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import com.roxgarden.core.ScreenId
import com.roxgarden.core.UiScreenGraph
import com.roxgarden.vision.RoxUiClass
import com.roxgarden.vision.RoxUiDetector

/**
 * Modul navigasi & papan misi Mission Board (Carnival), diekstrak dari [DailyMissionRunner].
 *
 * Dikonstruksi murni dari lambda dan TIDAK PERNAH mereferensikan [DailyMissionRunner] balik
 * (pola WeatherScanner/CityNavigator). Semua ketergantungan (capture, tap, OCR, template,
 * HUD, dsb.) diterima lewat parameter constructor.
 *
 * Logika, koordinat, threshold, keyword OCR, urutan aksi, dan format log dipindah VERBATIM
 * dari DailyMissionRunner — nol perubahan perilaku.
 */
internal class MissionBoardNavigator(
    private val captureRetry: suspend () -> Bitmap?,
    private val captureStable: suspend () -> Bitmap?,
    private val tap: (Float, Float) -> Unit,
    private val ocrProvider: () -> OcrProcessor?,
    private val hud: (String) -> Unit,
    private val closePanels: suspend () -> Unit,
    private val markRegion: (FloatArray) -> Unit,
    private val getTemplate: (String) -> Bitmap?,
    private val findTemplate: (Bitmap, Bitmap, FloatArray?, Double) -> Pair<Float, Float>?,
    private val tapTemplate: suspend (String, String, FloatArray?, Int, Double) -> Boolean,
    private val findTextBox: suspend (String, Float, Float, Float) -> Pair<Float, Float>?,
    private val tapTextButton: suspend (String, Float, Float, Float) -> Boolean,
    private val tapButterflyWing: suspend () -> Boolean,
    private val abort: suspend (String) -> Boolean,
    private val collapseTopToolbarIfOpen: suspend () -> Unit,
    private val canonW: () -> Float,
    private val canonH: () -> Float,
    private val uiDetectorProvider: () -> RoxUiDetector? = { null }
) {
    companion object {
        private const val TAG = "DailyMission"

        // Ambang SSD LONGGAR — sengaja, dan hanya aman karena tiap pencarian DIBATASI ke
        // pita kecil di sekitar posisi ikon yang sudah diketahui (lihat *_RECT di bawah).
        // Alasan: ikon toolbar semi-transparan di atas adegan 3D yang HIDUP, jadi latar
        // yang berubah ikut terhitung. Terukur di device: match benar yang sama menghasilkan
        // SSD 5561 lalu 6301 pada dua run berbeda — ambang 6000 memotongnya di tengah.
        private const val TEMPLATE_THRESHOLD = 14000.0

        // Pita pencarian (fraksi layar) — membuat ambang longgar di atas tetap aman karena
        // tidak ada kandidat lain di dalam kotak sekecil ini.
        // Carnival: toolbar kanan-atas, terukur di (858,18)..(932,68).
        internal val CARNIVAL_RECT = floatArrayOf(0.60f, 0.0f, 0.80f, 0.16f)

        // JARING PENGAMAN teks untuk ikon Carnival. Pita pencarian label "Carnival" yang
        // ada TEPAT DI BAWAH ikonnya, dan jarak dari label ke titik tengah ikon.
        // Terukur di frame kanonik: ikon (858,18)..(932,69), labelnya di y~56..69.
        private const val CARNIVAL_TEXT_Y_MAX = 0.20f
        private const val CARNIVAL_TEMPLATE_THRESHOLD = 8500.0
        private const val CARNIVAL_FALLBACK_X = 0.698f
        private const val CARNIVAL_FALLBACK_Y = 0.069f
        private const val CARNIVAL_TEXT_X_MIN = 0.55f
        private const val CARNIVAL_LABEL_TO_ICON_DY = 22f

        // ROI cepat 2x untuk label "Carnival" di toolbar kanan-atas (jauh lebih murah dari
        // OCR layar penuh saat template menyerah).
        internal val CARNIVAL_TEXT_ROI = com.roxgarden.ocr.OcrRoiSpec(0.62f, 0.00f, 0.78f, 0.14f, scaleFactor = 2.0f, tag = "mb_carnival_icon")
        private const val CARNIVAL_ICON_FALLBACK_Y = 0.052f

        /**
         * Putuskan apakah toolbar kanan-atas SUDAH ter-expansi (ikon Carnival + labelnya
         * terlihat) atau masih terlipat. Murni JVM untuk unit test.
         */
        internal fun decideCarnivalToolbarAction(joinedHudLower: String): ToolbarAction {
            val toolbarLabels = listOf(
                "exchange center", "exchangecenter",
                "academy handbook", "academyhandbook",
                "carnival",
                "kingdom pass", "kingdompass"
            )
            return if (UiScreenGraph.isTopToolbarExpandedOnHud(joinedHudLower) ||
                toolbarLabels.any { it in joinedHudLower }
            ) ToolbarAction.TAP_CARNIVAL_DIRECTLY else ToolbarAction.OPEN_TOOLBAR_THEN_TAP
        }

        // Tombol buka/tutup toolbar kanan-atas (ikon poring biru di kiri minimap).
        // Terukur di device (1280×720): (1043,46). Kalau toolbar sedang terlipat, ikon
        // maupun label "Carnival" sama sekali tidak tampil di layar; openCarnival() akan
        // men-tap titik ini SEKALI hanya ketika pencarian template + teks keduanya gagal.
        private const val TOOLBAR_TOGGLE_X = 0.815f
        private const val TOOLBAR_TOGGLE_Y = 0.064f
        // Mission Board: di dalam panel Carnival (latar DIAM, bukan 3D hidup), terukur
        // konsisten di (610,412)..(684,484) kanonik -> pusat (647,448).
        // Pita SEMPIT + ambang 7000 (bukan 14000): versi longgar [0.30..0.75, 0.42..0.85]
        // pernah false-match mesin gacha Prontera di (418,328) dengan SSD=12464 saat panel
        // Carnival belum sempat terbuka.
        internal val MISSION_BOARD_RECT = floatArrayOf(0.44f, 0.52f, 0.58f, 0.72f)
        private const val MISSION_BOARD_THRESHOLD = 7000.0
        private const val MB_LABEL_TO_ICON_DY = 58f

        // Centang hijau di ikon Mission Board = SEMUA misi harian sudah selesai.
        // Terukur di frame kanonik pada (633,469)..(669,503). Saat belum selesai, di tempat
        // itu yang tampil hitungan "(x/10)", bukan centang.
        internal val MB_DONE_RECT = floatArrayOf(0.478f, 0.628f, 0.549f, 0.727f)
        // Ambang ini SEKARANG diturunkan dari pengukuran, bukan dari perbandingan dengan
        // template lain. Nilai lama 2500 ditebak dari pelajaran ikon tangan/Fly Wing yang
        // match palsu di 5000+ — padahal keduanya melayang di atas adegan 3D yang HIDUP,
        // sedangkan centang ini duduk di panel Carnival yang latarnya DIAM. Nilainya jadi
        // jauh lebih stabil, dan menyalin ambang ketat dari kasus yang tidak sebanding
        // justru memotong tepat di bawah match yang benar (meleset 155 dari 2655).
        //
        // Terukur di device, 7 run, dua kelompok yang terpisah 4,5x:
        //   centang ADA        : 2655  (persis sama 4x berturut-turut, pos 633,470)
        //   centang TIDAK ada  : 11892 .. 11954              (pos 633,468)
        // 6000 kira-kira di tengah secara geometris: 2,26x di atas match asli dan 1,98x di
        // bawah yang palsu, jadi longgar ke kedua arah.
        private const val MB_DONE_THRESHOLD = 6000.0

        // Kotak teks hitungan "(x/10)" pada ikon Mission Board. Sengaja LEBIH LONGGAR dari
        // MB_DONE_RECT: keduanya menempati tempat yang sama (yang satu menggantikan yang
        // lain), tapi titik tengah kotak teks OCR tidak selalu jatuh persis di tengah ikon.
        internal val MB_COUNT_RECT = floatArrayOf(0.44f, 0.60f, 0.60f, 0.76f)

        private const val D_NAV = 2000L      // jeda antar langkah navigasi panel
        private const val D_SETTLE = 1200L   // jeda setelah tap tombol teks

        // Jeda setelah Confirm wing: animasi terbang + loading map.
        internal const val D_TRANSPORT = 4000L

        // Tunggu loading sesudah Butterfly Wing, dihitung sejak Confirm. Loading pindah map di
        // MuMu terukur 11-29 detik (2026-12-13), jadi D_TRANSPORT saja jauh dari cukup: ikon
        // Carnival dicari saat layar masih loading, gagal, lalu papan misi tidak pernah terbuka
        // karena dari luar kota papannya memang tidak terbuka sendiri (keterangan user).
        private const val TRANSPORT_POLL_MS = 1000L

        // Sesudah wing, UI butuh waktu tak tentu untuk kembali; 8x1.5s = sampai ~12 detik.
        private const val NAV_TRIES_AFTER_TRANSPORT = 8

        // Menunggu papan Bounty Quest terbuka sesudah Go Now. Terukur di Prontera: karakter
        // butuh >5 detik pathfinding jalan kaki ke papan sebelum panel terbuka. Tanpa poll,
        // satu cek "Accept All" setelah 2 detik gagal dan salah dianggap "sudah ter-accept".
        private const val BOARD_OPEN_TIMEOUT_MS = 25_000L
        private const val BOARD_POLL_MS = 1200L
        // Tombol X putih pojok kanan-atas papan Bounty Quest, terukur di (1224,58) kanonik.
        private const val BOARD_CLOSE_X = 0.956f
        private const val BOARD_CLOSE_Y = 0.081f

        /**
         * Baca "(6/10)" jadi sisa misi. -1 kalau tidak masuk akal.
         *
         * Sanity check-nya bukan formalitas: OCR pada teks sekecil ini gampang menyisipkan atau
         * menghilangkan digit ("6/10" -> "6110"), dan angka sisa yang salah langsung menentukan
         * berapa misi yang dikerjakan hari itu.
         */
        internal fun parseRemaining(counter: String?): Int {
            if (counter == null) return -1
            val m = Regex("""(\d{1,2})\s*/\s*(\d{1,2})""").find(counter) ?: return -1
            val done = m.groupValues[1].toIntOrNull() ?: return -1
            val total = m.groupValues[2].toIntOrNull() ?: return -1
            if (total !in 1..20 || done !in 0..total) return -1
            return total - done
        }

        /**
         * SUDAH selesai hanya kalau TIGA sinyal sepakat: panel terbuka, centang ada, dan tidak
         * ada lagi hitungan "x/10". Semua ketidakjelasan jatuh ke "BELUM".
         *
         * Kenapa seketat itu: kedua arah kesalahan TIDAK setara. Salah bilang "belum" hanya
         * berongkos satu putaran yang langsung berakhir sendiri (loop misi berhenti begitu tak
         * ada entry [Daily] yang memunculkan Fly Wing). Salah bilang "sudah" membuang misi
         * sehari penuh TANPA JEJAK, dan baru ketahuan besok.
         *
         * Syarat panelOpen adalah perbaikan atas kegagalan nyata yang dilaporkan user: bot
         * kadang menyimpulkan "sudah selesai" padahal belum. Tanpa syarat itu, centang dicari
         * di kotak layar tetap — dan kalau panelnya ternyata TIDAK terbuka, kotak itu berisi
         * dunia 3D yang hidup. Template centang hijau di atas rumput hijau adalah persis jenis
         * match palsu yang sudah dua kali menggigit fitur ini (lihat catatan ambang pada
         * INTERACT_HAND_THRESHOLD dan FLY_WING_THRESHOLD).
         */
        internal fun computeMissionsRemaining(status: BoardStatus?, fallback: Int = 10): Int {
            if (status == null) return fallback
            val remaining = parseRemaining(status.counter)
            val done = status.panelOpen && (status.checkmark || remaining == 0)
            return if (done) 0 else if (remaining in 1..fallback) remaining else fallback
        }
    }

    // Hasil openMissionBoardGoNow: GAGAL, LANGSUNG (di dalam kota), atau TERBANG (pakai Butterfly Wing).
    private enum class GoNowResult { FAILED, IN_TOWN, FLEW_BUTTERFLY }

    internal enum class ToolbarAction { TAP_CARNIVAL_DIRECTLY, OPEN_TOOLBAR_THEN_TAP }

    internal data class BoardStatus(
        val panelOpen: Boolean,     // panel Carnival benar-benar terbuka
        val checkmark: Boolean,     // centang hijau terlihat
        val counter: String?        // hitungan "x/10" kalau masih ada misi tersisa
    )

    // Sisa misi menurut hitungan "(6/10)" di ikon Mission Board. -1 = belum/tidak terbaca.
    @Volatile private var remainingFromCounter = -1

    /**
     * Buka panel Carnival: template dulu, teks sebagai jaring pengaman.
     *
     * Template SENDIRIAN tidak cukup andal untuk ikon ini, dan alasannya terukur. Ikon
     * Carnival punya DUA sumber variasi sekaligus:
     *   1. BERANIMASI - balonnya berganti warna (template menyimpan balon merah muda,
     *      di layar bisa biru+kuning).
     *   2. semi-transparan di atas adegan 3D yang HIDUP - latar ikut terhitung.
     *
     * Terukur 30 Agustus di Payon (latar kayu terang): SSD=20035 melawan ambang 14000,
     * tiga run berturut-turut gagal dan seluruh Daily Mission batal. Sebelumnya di Morroc
     * (latar gurun) match yang benar menghasilkan 4717-6519. Jadi sebarannya ditentukan
     * MAP TEMPAT KARAKTER BERDIRI, bukan oleh ikonnya.
     *
     * Menaikkan ambang ke >20000 bukan jawabannya: template 74x51 dengan ambang selonggar
     * itu akan mulai cocok dengan apa saja.
     *
     * Peta selisih per blok antara template dan layar Payon menunjukkan jalan keluarnya:
     * tepi kiri/kanan (latar murni) 37-73k, area balon 25-36k, tapi LABEL TEKS "Carnival"
     * di bawah ikon hanya 0-3k. Label itu teks UI yang opak dan tidak beranimasi, jadi ia
     * kebal terhadap kedua sumber variasi tadi.
     *
     * Urutannya tetap template dulu: ~30ms saat berhasil, dan OCR (~2,7 detik) hanya
     * dibayar ketika template menyerah.
     */
    private suspend fun findAndTapCarnival(tries: Int): Boolean {
        // Jalur cepat YOLO (~20ms): kebal animasi warna balon, red dot, news ticker, dan latar terang.
        val uiDet = uiDetectorProvider()
        if (uiDet != null) {
            val screen = captureRetry()
            if (screen != null) {
                val sw = screen.width.toFloat(); val sh = screen.height.toFloat()
                val frame = try { uiDet.detectFrame(screen) } finally { screen.recycle() }
                val carnHit = frame.best(RoxUiClass.CARNIVAL_ICON, 0.45f)
                if (carnHit != null) {
                    val (tx, ty) = carnHit.centerPx(sw, sh)
                    Log.d(TAG, "YOLO Carnival (conf=${"%.2f".format(carnHit.confidence)} ${frame.inferenceMs}ms) -> tap (${tx.toInt()},${ty.toInt()})")
                    hud("🎪 Carnival (YOLO)")
                    tap(tx, ty)
                    return true
                }
                if (frame.toolbarExpanded(0.50f) == false) {
                    Log.d(TAG, "YOLO: toolbar kanan-atas terlipat (${frame.inferenceMs}ms) -> langsung buka toolbar tanpa OCR penuh")
                    return false
                }
            }
        }

        if (tapTemplate("map_icons/carnival.png", "Carnival", CARNIVAL_RECT, tries, CARNIVAL_TEMPLATE_THRESHOLD)) return true

        Log.d(TAG, "template Carnival gagal -> coba ROI OCR 2x di pojok kanan-atas")
        val ocr = ocrProvider()
        if (ocr != null) {
            val screen = captureRetry()
            if (screen != null) {
                try {
                    val res = ocr.processRegion(screen, CARNIVAL_TEXT_ROI, includeAllConfidenceScores = true)
                    for (i in res.texts.indices) {
                        if (norm(res.texts[i]).contains("carnival")) {
                            val b = res.boxes[i].boundingRect()
                            val cx = (b.left + b.right) / 2f
                            val cy = (b.top + b.bottom) / 2f
                            val ty = (cy - CARNIVAL_LABEL_TO_ICON_DY).coerceAtLeast(12f)
                            Log.d(TAG, "ROI OCR 'Carnival' di (${cx.toInt()},${cy.toInt()}) -> tap ikon (${cx.toInt()},${ty.toInt()})")
                            hud("Carnival via teks")
                            tap(cx, ty)
                            return true
                        }
                    }
                } catch (_: Throwable) {
                } finally {
                    if (!screen.isRecycled) screen.recycle()
                }
            }
        }

        Log.d(TAG, "ROI OCR gagal -> jaring pengaman: cari teks 'Carnival'")
        val pos = findTextBox("carnival", 0f, CARNIVAL_TEXT_Y_MAX, CARNIVAL_TEXT_X_MIN)
        if (pos == null) return false
        // Yang ditekan IKONNYA, bukan labelnya. Menekan label belum tentu memicu apa pun -
        // pelajaran yang sama sudah didapat pada tombol interaksi misi, di mana label
        // ditekan 4x berturut-turut tanpa reaksi karena tombol aslinya ada di atasnya.
        val ty = pos.second - CARNIVAL_LABEL_TO_ICON_DY
        Log.d(TAG, "teks 'Carnival' di (${pos.first.toInt()},${pos.second.toInt()}) -> tap ikon (${pos.first.toInt()},${ty.toInt()})")
        hud("Carnival via teks")
        tap(pos.first, ty)
        return true
    }

    private suspend fun isCarnivalOpen(): Boolean {
        val screen = captureRetry() ?: return false
        val uiDet = uiDetectorProvider()
        if (uiDet != null) {
            val frame = uiDet.detectFrame(screen)
            val mbCard = frame.best(RoxUiClass.MISSION_BOARD_CARD, 0.55f)
            if (mbCard != null) {
                Log.d(TAG, "YOLO: panel Carnival terbuka (mission_board_card conf=${"%.2f".format(mbCard.confidence)} ${frame.inferenceMs}ms)")
                screen.recycle()
                return true
            }
        }
        val ocr = ocrProvider() ?: run { screen.recycle(); return false }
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

    /**
     * Baca teks HUD (di atas garis chat) SEKALI: identifikasi layar + teks tergabung.
     * Dipakai openCarnival() untuk memutuskan apakah toolbar kanan-atas sudah ter-expansi
     * TANPA men-tap TOOLBAR_TOGGLE secara membabi buta (bug: toggle menutup toolbar yang
     * sudah terbuka, membuat ikon Carnival tak terlihat).
     */
    private suspend fun readHudScreenText(): Pair<ScreenId, String> {
        val ocr = ocrProvider() ?: return ScreenId.UNKNOWN to ""
        val screen = captureRetry() ?: return ScreenId.UNKNOWN to ""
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
        return UiScreenGraph.identify(joined).screen to joined
    }

    private suspend fun openCarnival(): Boolean {
        // Jalur cepat YOLO (~20ms): bedakan langsung panel sudah terbuka vs Carnival terlihat
        // vs toolbar terlipat (tanpa mengorbankan 2x OCR layar penuh).
        val uiDet = uiDetectorProvider()
        if (uiDet != null) {
            val shot0 = captureRetry()
            if (shot0 != null) {
                val w0 = shot0.width.toFloat(); val h0 = shot0.height.toFloat()
                val f0 = try { uiDet.detectFrame(shot0) } finally { shot0.recycle() }
                if (f0.has(RoxUiClass.MISSION_BOARD_CARD, 0.55f)) return true
                val carnHit = f0.best(RoxUiClass.CARNIVAL_ICON, 0.45f)
                if (carnHit != null) {
                    val (tx, ty) = carnHit.centerPx(w0, h0)
                    Log.d(TAG, "openCarnival YOLO: tap Carnival (${tx.toInt()},${ty.toInt()}) conf=${"%.2f".format(carnHit.confidence)} (${f0.inferenceMs}ms)")
                    hud("🎪 Carnival (YOLO)")
                    tap(tx, ty)
                    delay(D_NAV)
                    if (isCarnivalOpen()) return true
                } else {
                    when (f0.toolbarExpanded(0.45f)) {
                        false -> {
                            val toggle = f0.best(RoxUiClass.TOOLBAR_TOGGLE_CLOSED, 0.45f)
                            val (tx, ty) = toggle?.centerPx(w0, h0) ?: (TOOLBAR_TOGGLE_X * w0 to TOOLBAR_TOGGLE_Y * h0)
                            Log.d(TAG, "openCarnival YOLO: toolbar terlipat -> buka toolbar (${tx.toInt()},${ty.toInt()})")
                            hud("📂 buka toolbar menu")
                            tap(tx, ty)
                            delay(D_SETTLE)
                            if (!findAndTapCarnival(1)) {
                                tap(CARNIVAL_FALLBACK_X * w0, CARNIVAL_ICON_FALLBACK_Y * h0)
                            }
                            delay(D_NAV)
                            if (isCarnivalOpen()) return true
                        }
                        true -> {
                            Log.d(TAG, "openCarnival YOLO: toolbar terbuka -> tap Carnival terkalibrasi langsung")
                            hud("🎪 tap Carnival (toolbar terbuka)")
                            tap(CARNIVAL_FALLBACK_X * w0, CARNIVAL_ICON_FALLBACK_Y * h0)
                            delay(D_NAV)
                            if (isCarnivalOpen()) return true
                        }
                        null -> Unit // lanjut ke jalur OCR fallback di bawah
                    }
                }
            }
        }

        val (screen0, _) = readHudScreenText()
        if (screen0 == ScreenId.CARNIVAL) return true
        if (findAndTapCarnival(1)) {
            delay(D_NAV)
            if (isCarnivalOpen()) return true
        }

        // Toolbar kanan-atas bisa sedang terlipat (terukur di device: Carnival tersembunyi
        // di balik tombol poring biru (1043,46)). Buka lalu pastikan panel Carnival benar-benar terbuka.
        Log.d(TAG, "Carnival belum terbuka -> cek status toolbar kanan-atas")
        val (scr, hudJoined) = readHudScreenText()
        if (scr == ScreenId.CARNIVAL) return true

        val s = captureRetry()
        val w = s?.width?.toFloat() ?: canonW()
        val h = s?.height?.toFloat() ?: canonH()
        s?.recycle()

        if (decideCarnivalToolbarAction(hudJoined) == ToolbarAction.TAP_CARNIVAL_DIRECTLY) {
            // Toolbar SUDAH ter-expansi: JANGAN tap TOOLBAR_TOGGLE (itu justru MENUTUP-
            // NYA). Tap ikon Carnival terkalibrasi langsung.
            Log.d(TAG, "toolbar kanan-atas sudah terbuka -> tap ikon Carnival langsung")
            hud("🎪 tap Carnival (toolbar terbuka)")
            tap(CARNIVAL_FALLBACK_X * w, CARNIVAL_ICON_FALLBACK_Y * h)
            delay(D_NAV)
            if (isCarnivalOpen()) return true
            // Kalau masih belum terbuka (toolbar sebenarnya terlipat / tap meleset),
            // coba sekali lagi lewat tombol toggle toolbar.
            Log.d(TAG, "tap langsung gagal -> coba buka toolbar kanan-atas")
        }
        Log.d(TAG, "toolbar terlipat -> buka toolbar kanan-atas")
        hud("📂 buka toolbar menu")
        tap(TOOLBAR_TOGGLE_X * w, TOOLBAR_TOGGLE_Y * h)
        delay(D_SETTLE)
        if (!findAndTapCarnival(1)) {
            Log.d(TAG, "Carnival fallback koordinat terkalibrasi (${(CARNIVAL_FALLBACK_X * w).toInt()},${(CARNIVAL_FALLBACK_Y * h).toInt()})")
            tap(CARNIVAL_FALLBACK_X * w, CARNIVAL_FALLBACK_Y * h)
        }
        delay(D_NAV)
        if (isCarnivalOpen()) return true
        Log.w(TAG, "Panel Carnival tetap tidak terbuka sesudah buka toolbar")
        return false
    }

    private suspend fun tapMissionBoardIcon(tries: Int): Boolean {
        val uiDet = uiDetectorProvider()
        if (uiDet != null) {
            val screen = captureStable()
            if (screen != null) {
                val sw = screen.width.toFloat(); val sh = screen.height.toFloat()
                val frame = try { uiDet.detectFrame(screen) } finally { screen.recycle() }
                val card = frame.best(RoxUiClass.MISSION_BOARD_CARD, 0.45f)
                if (card != null) {
                    val (tx, ty) = card.centerPx(sw, sh)
                    Log.d(TAG, "YOLO Mission Board card (conf=${"%.2f".format(card.confidence)} ${frame.inferenceMs}ms) -> tap (${tx.toInt()},${ty.toInt()})")
                    tap(tx, ty)
                    return true
                }
            }
        }
        if (tapTemplate("map_icons/mission_board.png", "Mission Board",
                MISSION_BOARD_RECT, tries, MISSION_BOARD_THRESHOLD)) return true
        // Jaring pengaman OCR: cari label "Mission Board" di dalam panel Carnival lalu tap ikon di atasnya.
        val pos = findTextBox("mission board", 0.62f, 0.82f, 0.40f) ?: return false
        val ty = pos.second - MB_LABEL_TO_ICON_DY
        Log.d(TAG, "teks 'Mission Board' di (${pos.first.toInt()},${pos.second.toInt()}) -> tap ikon (${pos.first.toInt()},${ty.toInt()})")
        tap(pos.first, ty)
        return true
    }

    private suspend fun openMissionBoardGoNow(tries: Int = 1): GoNowResult {
        var mbTapped = false
        for (attempt in 1..2) {
            hud("🎪 buka Carnival")
            if (!openCarnival()) {
                Log.w(TAG, "ikon Carnival tak ketemu"); return GoNowResult.FAILED
            }
            delay(D_NAV)

            hud("📋 buka Mission Board")
            if (tapMissionBoardIcon(tries)) {
                mbTapped = true
                break
            }
            if (attempt == 1) {
                Log.w(TAG, "Mission Board belum terlihat sesudah tap Carnival -> coba buka Carnival lagi")
            }
        }
        if (!mbTapped) {
            Log.w(TAG, "ikon Mission Board tak ketemu"); return GoNowResult.FAILED
        }
        delay(D_NAV)

        hud("▶ Go Now")
        if (!tapTextButton("go now", 0.45f, 0.95f, 0f)) {
            Log.w(TAG, "tombol Go Now tak ketemu"); return GoNowResult.FAILED
        }
        delay(D_NAV)

        // Di LUAR kota, Go Now memunculkan dialog Butterfly Wing untuk mengantar ke kota/papan
        // (koreksi user). Di dalam kota dialog ini tidak muncul, jadi tidak ketemu BUKAN
        // kegagalan.
        if (tapButterflyWing()) {
            hud("terbang ke papan misi")
            delay(D_TRANSPORT)
            waitTransportLoading()
            return GoNowResult.FLEW_BUTTERFLY
        }
        return GoNowResult.IN_TOWN
    }

    /**
     * Tunggu map baru selesai dimuat sesudah Butterfly Wing (lihat [decideTransportWait]).
     * Hanya memotret layar, TIDAK men-tap apa pun: tap saat loading bisa mendarat di HUD yang
     * baru muncul. Dipanggil sesudah delay(D_TRANSPORT), jadi waktu itu ikut dihitung.
     */
    private suspend fun waitTransportLoading() {
        val start = System.currentTimeMillis() - D_TRANSPORT
        var sawLoading = false
        var hudStreak = 0
        hud("⏳ tunggu loading map")
        while (true) {
            val shot = captureRetry()
            if (shot != null) {
                val hudVisible = try { UiScreenGraph.hasHudHpBar(shot) } finally { shot.recycle() }
                if (hudVisible) hudStreak++ else { sawLoading = true; hudStreak = 0 }
            }
            val elapsed = System.currentTimeMillis() - start
            when (DailyMissionRunner.decideTransportWait(sawLoading, hudStreak, elapsed)) {
                DailyMissionRunner.Companion.TransportWait.READY -> {
                    Log.d(TAG, "loading sesudah Butterfly Wing selesai (${elapsed}ms sejak Confirm)")
                    return
                }
                DailyMissionRunner.Companion.TransportWait.GIVE_UP -> {
                    Log.w(TAG, "tunggu loading berhenti di ${elapsed}ms (loading terlihat=$sawLoading) -> tetap coba Go Now")
                    return
                }
                DailyMissionRunner.Companion.TransportWait.WAIT -> delay(TRANSPORT_POLL_MS)
            }
        }
    }

    /** Cek cepat 1 frame: apakah papan Bounty Quest sudah terbuka atau karakter sedang pathfinding? */
    private suspend fun isBoardOrPathfindingVisible(): Boolean {
        val ocr = ocrProvider() ?: return false
        val screen = captureStable() ?: return false
        val w = screen.width.toFloat(); val h = screen.height.toFloat()
        val res = try {
            ocr.processImage(screen, includeAllConfidenceScores = true)
        } catch (_: Throwable) { null }
        screen.recycle()
        if (res == null) return false
        val joined = norm(res.texts.joinToString(" "))
        if (joined.contains("acceptall") || joined.contains("completeimmediately") ||
            joined.contains("bountyquest") || joined.contains("todaysmissionprogress") ||
            DailyMissionRunner.isBoardAllDone(joined)) {
            return true
        }
        for (i in res.texts.indices) {
            val n = norm(res.texts[i])
            val r = res.boxes[i].boundingRect()
            val cx = (r.left + r.right) / 2f
            val cy = (r.top + r.bottom) / 2f
            if (n.contains("pathfinding") &&
                cx in (w * 0.30f)..(w * 0.75f) && cy in (h * 0.20f)..(h * 0.45f)) return true
            if (n == "immediately" &&
                cx in (w * 0.35f)..(w * 0.68f) && cy in (h * 0.78f)..(h * 0.99f)) return true
            if (n == "bounty" && cx < w * 0.25f && cy < h * 0.22f) return true
        }
        return false
    }

    /**
     * Tunggu papan Bounty Quest terbuka sesudah Go Now, lalu tekan "Accept All" kalau ada.
     *
     * Di dalam kota (mis. Prontera), sesudah Go Now karakter berjalan kaki ("pathfinding")
     * beberapa detik dulu sebelum papan misi terbuka. Cek sekali setelah 2 detik dulu sering
     * meleset dan salah menyimpulkan "misi sudah ter-accept".
     *
     * "Accept All" tetap dicocokkan PERSIS ("acceptall"): kalau sudah ter-accept, tombolnya
     * berganti jadi "Complete Immediately" (dua baris: "Complete" / "Immediately") yang
     * membakar item. Kalau itu terlihat, misi SUDAH diambil -> langsung keluar dari papan
     * dan mulai mengerjakan tugas.
     *
     * @return true kalau papan Bounty Quest terbukti terbuka (baik baru di-Accept All maupun
     *   sudah Complete Immediately), false jika timeout.
     */
    private suspend fun waitForMissionBoardAndAccept(): Boolean {
        val ocr = ocrProvider()
        if (ocr == null) {
            Log.w(TAG, "OCR belum ready saat tunggu papan misi")
            return false
        }
        val start = System.currentTimeMillis()
        while (System.currentTimeMillis() - start < BOARD_OPEN_TIMEOUT_MS) {
            val screen = captureStable()
            if (screen != null) {
                val w = screen.width.toFloat(); val h = screen.height.toFloat()
                val res = try {
                    ocr.processImage(screen, includeAllConfidenceScores = true)
                } catch (t: Throwable) {
                    Log.e(TAG, "OCR papan misi error: ${t.message}"); null
                }
                screen.recycle()

                if (res != null) {
                    var acceptPos: Pair<Float, Float>? = null
                    var alreadyAccepted = false
                    var boardOpen = false
                    var walking = false
                    val joined = norm(res.texts.joinToString(" "))
                    if (joined.contains("completeimmediately")) {
                        alreadyAccepted = true
                        boardOpen = true
                    }
                    if (joined.contains("bountyquest") || joined.contains("todaysmissionprogress")) {
                        boardOpen = true
                    }
                    if (DailyMissionRunner.isBoardAllDone(joined)) {
                        Log.d(TAG, "papan misi: semua misi hari ini sudah selesai")
                        boardOpen = true
                    }
                    for (i in res.texts.indices) {
                        val n = norm(res.texts[i])
                        val r = res.boxes[i].boundingRect()
                        val cx = (r.left + r.right) / 2f
                        val cy = (r.top + r.bottom) / 2f
                        if (n == "acceptall" && cy in (h * 0.45f)..(h * 0.98f)) {
                            acceptPos = cx to cy
                        }
                        // "Complete Immediately" tampil 2 baris ("Complete" / "Immediately")
                        // sehingga tiap kotak OCR hanya memuat satu kata. Cek "immediately"
                        // di pita tombol bawah-tengah supaya langsung dikenali walau terpisah.
                        if (n == "immediately" &&
                            cx in (w * 0.35f)..(w * 0.68f) && cy in (h * 0.78f)..(h * 0.99f)) {
                            alreadyAccepted = true
                            boardOpen = true
                        }
                        // Judul "Bounty Quest" di pojok kiri-atas (2 baris; bubble melayang
                        // kadang menutupi "Quest" sehingga hanya "Bounty" yang terbaca).
                        if ((n == "bounty" || n.contains("bountyquest")) &&
                            cx < w * 0.25f && cy < h * 0.22f) {
                            boardOpen = true
                        }
                        if (n.contains("pathfinding") &&
                            cx in (w * 0.30f)..(w * 0.75f) && cy in (h * 0.20f)..(h * 0.45f)) {
                            walking = true
                        }
                    }

                    if (acceptPos != null) {
                        Log.d(TAG, "Accept All ketemu di (${acceptPos.first.toInt()},${acceptPos.second.toInt()}) -> tap")
                        hud("✅ Accept All")
                        tap(acceptPos.first, acceptPos.second)
                        delay(D_NAV)
                        return true
                    }
                    if (alreadyAccepted || boardOpen) {
                        Log.d(TAG, "papan Bounty Quest terbuka (completeImmediately=$alreadyAccepted) -> tugas sudah diambil, langsung keluar papan")
                        hud("✅ tugas sudah diambil")
                        return true
                    }
                    if (walking) {
                        Log.d(TAG, "masih pathfinding menuju papan misi...")
                        hud("🚶 jalan ke papan misi")
                    }
                }
            }
            delay(BOARD_POLL_MS)
        }
        Log.w(TAG, "papan misi tidak terbuka dalam ${BOARD_OPEN_TIMEOUT_MS / 1000}s -> lanjut ke tracker")
        return false
    }

    suspend fun openAndAcceptMissions(): Boolean {
        val nav = openMissionBoardGoNow()
        if (nav == GoNowResult.FAILED) return abort("navigasi ke Mission Board gagal")

        // Sesudah Butterfly Wing mendaratkan karakter di kota, game sering berhenti berdiri
        // tanpa otomatis berjalan atau membuka papan misi (terukur di device 16:46:09 ->
        // 25 detik papan tidak terbuka). Kalau papan belum terbuka dan tidak sedang pathfinding,
        // ulangi Carnival -> Mission Board -> Go Now sekali lagi sekarang karakter sudah di kota.
        if (nav == GoNowResult.FLEW_BUTTERFLY && !isBoardOrPathfindingVisible()) {
            Log.d(TAG, "sesudah Butterfly Wing papan belum terbuka -> ulang Carnival -> Mission Board -> Go Now")
            hud("📋 buka papan misi")
            if (openMissionBoardGoNow(tries = NAV_TRIES_AFTER_TRANSPORT) == GoNowResult.FAILED) {
                Log.w(TAG, "ulang Go Now sesudah Butterfly Wing gagal -> tetap cek papan/tracker")
            }
        }

        hud("⏳ tunggu papan misi")
        val boardOpened = waitForMissionBoardAndAccept()

        hud("🚪 tutup panel")
        if (boardOpened) {
            // Tutup langsung lewat tombol X papan Bounty Quest (1224,58) — lebih cepat dan
            // tidak bergantung pada PANEL_MARKERS di CityNavigator.closePanels() yang bisa
            // tertutup HUD/bubble melayang.
            val s = captureRetry()
            val w = s?.width?.toFloat() ?: canonW()
            val h = s?.height?.toFloat() ?: canonH()
            s?.recycle()
            tap(BOARD_CLOSE_X * w, BOARD_CLOSE_Y * h)
            delay(D_SETTLE)
        }
        closePanels()
        collapseTopToolbarIfOpen()
        delay(D_NAV)
        return true
    }

    /**
     * Berapa misi yang MASIH perlu dikerjakan, menurut papan itu sendiri.
     *
     * Sebelumnya bot selalu disuruh mengejar 10 dan berhenti karena kehabisan misi di
     * tracker — jalan yang mahal: tiap "misi" yang tidak ada tetap membayar satu penyisiran
     * tracker penuh sebelum menyerah. Papannya sendiri sudah menyimpan angkanya (keterangan
     * user), jadi lebih baik ditanya daripada ditebak.
     *
     * Kembali ke `fallback` kalau hitungannya tidak terbaca — arah aman: mengerjakan lebih
     * banyak dari perlu hanya membuang waktu, sedangkan kekurangan berarti misi hari itu
     * tidak selesai.
     */
    fun missionsRemaining(fallback: Int = 10): Int =
        if (remainingFromCounter in 1..fallback) remainingFromCounter else fallback

    /**
     * Baca ketiga sinyal status Mission Board dari SATU frame.
     *
     * Satu frame, bukan tiga pemeriksaan terpisah: kalau panel sempat tertutup di antara
     * pemeriksaan, sinyal-sinyalnya berasal dari keadaan layar yang berbeda dan
     * kesimpulannya jadi campuran yang tidak pernah benar-benar ada.
     */
    private suspend fun readMissionBoardStatus(): BoardStatus {
        val screen = captureStable() ?: return BoardStatus(false, false, null)
        val w = screen.width.toFloat(); val h = screen.height.toFloat()

        val uiFrame = uiDetectorProvider()?.detectFrame(screen)
        val yoloPanelOpen = uiFrame?.has(RoxUiClass.MISSION_BOARD_CARD, 0.50f) == true
        val yoloCheck = yoloPanelOpen && (uiFrame?.bestInRect(RoxUiClass.MISSION_DONE_CHECK, MB_DONE_RECT, 0.50f) != null)

        val tmpl = getTemplate("map_icons/mission_board_done.png")
        val check = if (tmpl == null) null else withContext(Dispatchers.Default) {
            findTemplate(screen, tmpl, MB_DONE_RECT, MB_DONE_THRESHOLD)
        }

        var panelOpen = yoloPanelOpen
        var counter: String? = null
        val ocr = ocrProvider()
        if (ocr != null) {
            val res = try {
                ocr.processImage(screen, includeAllConfidenceScores = true)
            } catch (t: Throwable) {
                Log.e(TAG, "OCR status board error: ${t.message}"); null
            }
            if (res != null) for (i in res.texts.indices) {
                val raw = res.texts[i].trim()
                if (norm(raw).contains("missionboard")) panelOpen = true
                // Hitungan hanya diakui kalau letaknya di ikon Mission Board. Tanpa batas
                // posisi, "x/10" milik misi lain di panel yang sama ikut terhitung.
                if (!raw.contains("/")) continue
                val r = res.boxes[i].boundingRect()
                val cx = (r.left + r.right) / 2f
                val cy = (r.top + r.bottom) / 2f
                markRegion(MB_COUNT_RECT)
                if (cx < w * MB_COUNT_RECT[0] || cx > w * MB_COUNT_RECT[2]) continue
                if (cy < h * MB_COUNT_RECT[1] || cy > h * MB_COUNT_RECT[3]) continue
                counter = raw
            }
        }
        screen.recycle()
        return BoardStatus(panelOpen, check != null || yoloCheck, counter)
    }

    suspend fun dailyMissionsDone(): Boolean {
        hud("🎪 cek status daily")
        if (!openCarnival()) {
            Log.w(TAG, "cek status: ikon Carnival tak ketemu -> anggap BELUM selesai")
            return false
        }
        delay(D_NAV)

        var st = readMissionBoardStatus()
        if (!st.panelOpen) {
            // Panel bisa saja masih beranimasi. Mencoba ulang sekali lebih jujur daripada
            // menaikkan D_NAV: jeda tetap hanya tebakan, percobaan ulang menyesuaikan diri.
            Log.d(TAG, "panel Carnival belum terbaca, coba sekali lagi")
            delay(D_NAV)
            st = readMissionBoardStatus()
        }

        // CENTANG = SELESAI, titik (keterangan user). Centang muncul justru MENGGANTIKAN
        // hitungan x/10 begitu semua misi beres, jadi keduanya tidak pernah ada bersamaan.
        //
        // Hitungan tetap dibaca dan di-log — ia keterangan diagnosis terbaik saat verdict
        // salah — tapi TIDAK lagi jadi syarat. Sebagai syarat, satu teks ber-"/" yang salah
        // terbaca OCR akan memaksa satu putaran daily sia-sia di SETIAP START, dan
        // pemeriksaan ini berjalan tiap kali bot dinyalakan.
        //
        // panelOpen tetap WAJIB. Itulah yang memperbaiki kegagalan nyata sebelumnya: tanpa
        // bukti panel terbuka, centang hijau dicari di dunia 3D yang hidup, dan rumput
        // hijau lolos ambang.
        remainingFromCounter = parseRemaining(st.counter)
        if (remainingFromCounter >= 0)
            Log.d(TAG, "hitungan papan '${st.counter}' -> sisa ${remainingFromCounter} misi")

        // Hitungan "(10/10)" adalah bukti positif kedua, setara centang: keduanya sama-sama
        // menyatakan papan sudah habis, hanya lewat tanda yang berbeda. Menerimanya di sini
        // menutup kasus di mana centangnya gagal dibaca padahal angkanya jelas.
        val done = st.panelOpen && (st.checkmark || remainingFromCounter == 0)
        Log.d(TAG, "cek status daily: panel=${st.panelOpen} centang=${st.checkmark} " +
            "hitungan='${st.counter ?: "-"}' -> ${if (done) "SUDAH selesai" else "BELUM selesai"}")
        if (!st.panelOpen) Log.w(TAG, "panel Carnival tidak terbukti terbuka -> verdict TIDAK dipercaya")
        // Keduanya muncul bersamaan itu MUSTAHIL menurut cara game menggambarnya, jadi kalau
        // terjadi, salah satu pembacaannya bohong — hampir pasti centangnya match palsu.
        if (st.checkmark && st.counter != null)
            Log.w(TAG, "JANGGAL: centang DAN hitungan '${st.counter}' terbaca bersamaan -> " +
                "curigai match palsu template centang (turunkan MB_DONE_THRESHOLD)")
        closePanels()
        delay(D_NAV)
        return done
    }

    // Normalisasi teks OCR: huruf/angka saja, lowercase. "Go Now" → "gonow".
    private fun norm(s: String) = s.lowercase().filter { it.isLetterOrDigit() }
}