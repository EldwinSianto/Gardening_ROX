package com.roxgarden.daily

import android.graphics.Bitmap
import android.util.Log
import com.roxgarden.ocr.OcrRoiSpec
import com.roxgarden.vision.RoxUiClass
import com.roxgarden.vision.RoxUiDetector
import kotlinx.coroutines.delay

/**
 * Pemindai pita quest tracker — hasil Extract Class dari DailyMissionRunner
 * (skill refactor-moving-features). Seluruh koordinat pita tracker, deteksi `[Daily]`,
 * filter skip quest, swipe/scroll tracker, delay, dan log TAG dipindah VERBATIM:
 * nol perubahan perilaku.
 *
 * Dikonstruksi murni dari lambda yang diteruskan DailyMissionRunner (pola sama dengan
 * FlyWingController) — TIDAK mereferensikan DailyMissionRunner balik.
 */
internal class QuestTrackerScanner(
    private val captureStable: suspend (Long) -> Bitmap?,
    private val ocrProvider: () -> com.roxgarden.ocr.OcrProcessor?,
    private val tap: (Float, Float) -> Unit,
    private val swipeFrac: suspend (Float, Float, Float, Float, Long) -> Unit,
    private val markRegion: (FloatArray) -> Unit,
    private val norm: (String) -> String,
    private val awaitFlyWing: suspend () -> Boolean,
    private val tapFlyWingNow: suspend () -> Boolean,
    private val flyWingTapped: (Boolean) -> Unit,
    private val uiDetectorProvider: () -> RoxUiDetector? = { null }
) {
    companion object {
        private const val TAG = "DailyMission"

        // Quest tracker di kiri layar. Terukur di frame kanonik 1280×720: entry quest
        // terbaca di x≈60..275, y≈205..430.
        private const val TRACKER_X_MIN = 0.03f
        private const val TRACKER_X_MAX = 0.26f
        private const val TRACKER_Y_MIN = 0.20f
        // 0.62 (=446px) bukan lebih rendah: area entry tracker berakhir ~y=440, dan di
        // bawahnya ada JOYSTICK ANALOG (lingkaran x 120..300, y 480..660 kanonik).
        private const val TRACKER_Y_MAX = 0.62f
        // ROI OCR khusus kolom quest tracker kiri (+padding 2-3%) agar tidak scan full-screen 1280x720.
        internal val TRACKER_OCR_ROI = OcrRoiSpec(
            leftFrac = (TRACKER_X_MIN - 0.02f).coerceAtLeast(0f),
            topFrac = (TRACKER_Y_MIN - 0.02f).coerceAtLeast(0f),
            rightFrac = (TRACKER_X_MAX + 0.03f).coerceAtMost(1f),
            bottomFrac = (TRACKER_Y_MAX + 0.02f).coerceAtMost(1f),
            scaleFactor = 1.0f,
            tag = "quest_tracker"
        )
        // Scroll BERHENTI karena daftar terbukti mentok (teks tracker tidak berubah lagi),
        // bukan karena hitungan. Batas tetap sudah dua kali salah tebak: 4 scroll baru
        // sampai kategori [Favor], dan panjang daftar berbeda-beda tiap akun/hari.
        // Angka ini hanya pengaman terakhir supaya tidak pernah jadi loop tak berujung.
        // Quest [Daily] yang PASTI bukan misi Mission Board -> jangan di-tap sama sekali.
        // Keterangan user: "Xavier's Mysterious Item" muncul SETIAP HARI dan bukan misi papan.
        //
        // COCOKKAN JUDULNYA, JANGAN NAMA NPC-NYA. Versi pertama memakai "xavier" dengan
        // alasan lebih tahan terhadap OCR yang berantakan - dan itu SALAH: koreksi user,
        // Xavier kadang memberi daily quest yang justru penting. Menyaring lewat nama NPC
        // ikut membuang quest-quest itu tanpa jejak.
        //
        // "mysterious" dipilih sebagai satu kata dari JUDULNYA: cukup khas untuk quest ini,
        // dan satu kata utuh lebih tahan banting daripada judul lengkap (OCR mengacak tanda
        // kutip pada "Xavier's" dan kerap membaca "Item" jadi "ltem").
        //
        // Arah kesalahannya sengaja dipilih. Gagal menyaring hanya berongkos satu tap dan
        // ~1,5 detik, lalu pemeriksaan Fly Wing - yang memang wasit sebenarnya - mengambil
        // alih. Menyaring terlalu banyak berarti misi papan yang sah TIDAK PERNAH dikerjakan
        // dan tidak ada yang memberi tahu. Kalau ragu, JANGAN saring.
        private val SKIP_QUEST_KEYWORDS = listOf("mysterious")

        // Tab "Quest" vertikal di tepi kiri layar (1280x720 kanonik). Kalau tracker sedang
        // menampilkan tab non-quest (mis. Party), tidak ada satu pun penanda quest yang
        // terbaca — di situ tab ini di-tap untuk kembali ke daftar quest.
        private const val QUEST_TAB_X = 0.018f
        private const val QUEST_TAB_Y = 0.345f

        internal const val EMPTY_TRACKER_STOP_STREAK = 2

        /**
         * True bila penyisiran tracker wajib berhenti:
         * - isi tracker tidak berubah setelah scroll (sudah mentok di bawah), ATAU
         * - tracker kosong berturut-turut >= [maxEmptyStreak] (tertutup cutscene/panel),
         *   agar tidak menggulung layar kosong sampai 40× (~2 menit).
         */
        internal fun shouldStopTrackerScroll(
            currentFp: String,
            previousFp: String,
            emptyStreak: Int,
            maxEmptyStreak: Int = EMPTY_TRACKER_STOP_STREAK
        ): Boolean {
            if (currentFp.isNotEmpty() && currentFp == previousFp) return true
            if (currentFp.isEmpty() && emptyStreak >= maxEmptyStreak) return true
            return false
        }

        private const val TRACKER_SCROLL_HARD_CAP = 40
        // Pengaman jumlah entry yang boleh dicoba dalam satu penyisiran. Sekarang tiap tap
        // diikuti pembacaan ulang, jadi loop bisa berputar tanpa menggulung sama sekali —
        // batas ini yang memastikan ia tetap berakhir.
        private const val MAX_ENTRY_TAPS = 25
        private const val D_SCROLL = 900L

        // Titik swipe untuk menggulung tracker. WAJIB di luar joystick analog pada KEDUA
        // sumbu — versi pertama memakai x=0.145 (186px) dan mulai dari y=0.68 (490px),
        // yang jatuh tepat di dalam lingkaran analog: alih-alih menggulung daftar, swipe
        // itu menyeret joystick dan membuat karakter berjalan (terlihat langsung oleh user).
        // x=0.05 (64px) ada di kolom kiri kotak quest, kiri dari tepi analog (120px);
        // y 0.56..0.30 (403..216px) seluruhnya di atas tepi atas analog (480px).
        private const val TRACKER_SWIPE_X = 0.05f
        private const val TRACKER_SWIPE_Y_BOT = 0.56f
        private const val TRACKER_SWIPE_Y_TOP = 0.30f

        // LANGKAH TURUN saat menyisir daftar — sengaja dipisah dari sapuan reset di atas.
        // Keduanya punya tuntutan yang berlawanan: reset boleh (malah sebaiknya) melewati
        // batas, sedangkan langkah turun TIDAK BOLEH melewatkan apa pun.
        //
        // Versi lama memakai sapuan yang sama, 187px dalam 700ms. Dua hal membuatnya
        // melewati entry (dilaporkan user, dan terlihat di log sebagai entry yang muncul
        // di satu scroll lalu HILANG SAMA SEKALI di scroll berikutnya):
        //   1. 187px sudah lebih dari separuh tinggi pita baca (~300px), jadi sisa
        //      tumpangnya tipis.
        //   2. 267px/detik masih di atas ambang FLING Android, jadi daftar meluncur lebih
        //      jauh daripada jarak jari. Inilah sebab utamanya, dan yang membuat gejalanya
        //      terasa acak: jauhnya luncuran tidak tetap.
        // Entry misi yang teksnya PENDEK paling rentan — tingginya kecil, jadi ia bisa
        // jatuh utuh di dalam celah yang terlewat. Gejalanya paling jelas saat 9/10,
        // ketika tinggal satu entry [Daily] di antara belasan [Side].
        //
        // 200px dalam 2800ms (~72px/detik). KECEPATANNYA yang harus tetap di bawah ambang
        // fling, bukan jaraknya — selama jari bergerak pelan, daftar berhenti persis di
        // tempat jari berhenti berapa pun jauhnya. Jadi jarak dinaikkan 2x (permintaan
        // user) sementara px/detik dibiarkan sama seperti sebelumnya.
        //
        // Yang mahal di tiap langkah BUKAN swipe-nya, melainkan readTracker() sesudahnya
        // (capture + OCR layar penuh, terukur ~2,7 detik). Menggandakan jarak memangkas
        // JUMLAH pembacaan itu jadi separuh; menggandakan durasi swipe hanya menambah 1,4
        // detik. Itulah sumber percepatannya, bukan menyapu lebih cepat.
        //
        // Batas amannya: langkah harus tetap LEBIH KECIL dari tinggi pita baca (~300px,
        // y 144..446), kalau tidak akan ada celah yang tidak pernah terbaca sama sekali.
        // 200px menyisakan 100px tumpang tindih. Versi 187px yang dulu melewatkan entry
        // gagal BUKAN karena jaraknya, tapi karena 267px/detik memicu fling: daftar
        // meluncur lebih jauh daripada jari, dan sejauh apa tidak tetap.
        private const val TRACKER_STEP_Y_FROM = 0.60f
        private const val TRACKER_STEP_Y_TO = 0.32f
        private const val TRACKER_STEP_MS = 2800L

        /**
         * Kunci identitas entry tracker (fungsi murni dari entryKeyText).
         *
         * Pakai TEKS, bukan posisi, karena posisi tidak stabil: begitu sebuah quest dipilih,
         * entry-nya bertambah tinggi (muncul baris "Distance to target"/"Target location") dan
         * seluruh daftar di bawahnya bergeser. Kunci berbasis posisi akan menganggap entry yang
         * bergeser sebagai entry baru, lalu mencobanya lagi.
         *
         * Kalau OCR memecah entri sampai teksnya tinggal "[Daily]" saja, teks itu tidak cukup
         * membedakan satu entry dari yang lain — di situ barulah posisi dipakai, dan kunci
         * posisi sengaja dibuang tiap kali daftar digulung.
         */
        internal fun extractEntryKey(label: String): String? {
            val n = normText(label)
            return if (n.length > 5) n else null
        }

        /** Deteksi tag [Daily] (fungsi murni dari filter readTracker). */
        internal fun isDailyTag(text: String): Boolean = normText(text).contains("daily")

        private val QUEST_MARKERS = listOf(
            "daily", "main", "side", "favor", "tutorial", "target", "talk", "kill",
            "collect", "obtain", "handover", "deliver", "distance", "quest",
            "explore", "gather", "check", "search", "defeat", "npc"
        )

        /**
         * True jika teks tracker TIDAK berisi satu pun penanda quest — artinya tracker
         * sedang menampilkan tab non-quest (mis. Party: "TobatGaes", "145"). Murni JVM.
         */
        internal fun looksLikeNonQuestTab(rawTexts: List<String>): Boolean {
            if (rawTexts.isEmpty()) return false
            return rawTexts.none { raw ->
                val n = normText(raw)
                QUEST_MARKERS.any { it in n }
            }
        }

        // norm() tanpa dependensi instance — DailyMissionVision.norm adalah fungsi murni
        // (lowercase + filter isLetterOrDigit), jadi hasil identik dengan lambda yang
        // diteruskan DailyMissionRunner.
        private fun normText(s: String) = DailyMissionVision.norm(s)
    }

    /** Isi tracker sekali baca: entry [Daily] yang terlihat + sidik teks seluruh pita. */
    data class TrackerEntry(val x: Float, val y: Float, val text: String)

    /** Entry tracker yang sudah dipastikan BUKAN misi papan (lihat SKIP_QUEST_KEYWORDS). */
    fun isSkippedQuest(e: TrackerEntry): Boolean {
        val n = norm(e.text)
        return SKIP_QUEST_KEYWORDS.any { it in n }
    }

    data class TrackerRead(
        val dailyEntries: List<TrackerEntry>,
        val fingerprint: String,
        // Hanya ANGKA dari pita tracker ("Kill Roween 0/20" -> "020"). Inilah sidik yang
        // dipakai sebagai bukti kemajuan, BUKAN fingerprint di atas.
        //
        // Alasannya terukur di device: OCR membaca teks DIAM yang sama dengan sedikit
        // berbeda tiap frame ("Talk to Mor" / "Talk to Mort" / "Talk to Morts."), sehingga
        // fingerprint huruf berubah walau tidak ada apa pun yang terjadi di layar. Bukti
        // palsu itu menahan misi 25 menit penuh pada run 18:03. Angka jauh lebih tenang,
        // dan justru angka-lah yang benar-benar bergerak saat misi maju (hitungan kill,
        // "Distance to target").
        val digits: String,
        // Seluruh teks yang terbaca di pita tracker, apa adanya. WAJIB ikut di-log: tanpa
        // ini "0 entry [Daily] terlihat" tidak bisa dibedakan antara daftar yang memang
        // tidak berisi Daily, tracker yang tertutup panel lain, dan OCR yang gagal baca.
        // Setiap terobosan diagnosis di fitur ini datang dari melihat bacaan MENTAH-nya.
        val rawTexts: List<String>
    )

    /**
     * Baca pita quest tracker SEKALI. Selain titik entry [Daily], kembalikan juga sidik teks
     * seluruh pita — dipakai untuk mendeteksi daftar sudah mentok tanpa capture tambahan.
     */
    // Ukuran layar terakhir yang dibaca — dipakai men-tap tab Quest vertikal di tepi kiri.
    @Volatile private var lastScreenW = 1280f
    @Volatile private var lastScreenH = 720f

    suspend fun readTracker(): TrackerRead {
        val empty = TrackerRead(emptyList(), "", "", emptyList())
        val ocr = ocrProvider() ?: return empty
        val screen = captureStable(1800L) ?: return empty
        val w = screen.width.toFloat(); val h = screen.height.toFloat()
        lastScreenW = w; lastScreenH = h
        val res = try {
            ocr.processRegion(screen, TRACKER_OCR_ROI, includeAllConfidenceScores = true)
        } catch (t: Throwable) {
            Log.e(TAG, "OCR tracker error: ${t.message}"); screen.recycle()
            return empty
        }
        screen.recycle()

        markRegion(floatArrayOf(TRACKER_X_MIN, TRACKER_Y_MIN, TRACKER_X_MAX, TRACKER_Y_MAX))
        val out = mutableListOf<TrackerEntry>()
        val raw = mutableListOf<String>()
        val fp = StringBuilder()
        for (i in res.texts.indices) {
            val r = res.boxes[i].boundingRect()
            val cx = (r.left + r.right) / 2f
            val cy = (r.top + r.bottom) / 2f
            if (cx < w * TRACKER_X_MIN || cx > w * TRACKER_X_MAX) continue
            if (cy < h * TRACKER_Y_MIN || cy > h * TRACKER_Y_MAX) continue
            val txt = res.texts[i].trim()
            raw.add(txt)
            fp.append(norm(txt))
            if (norm(txt).contains("daily")) out.add(TrackerEntry(cx, cy, txt))
        }
        return TrackerRead(
            out.sortedBy { it.y }, fp.toString(),
            fp.toString().filter { it.isDigit() }, raw
        )
    }

    /**
     * Pilih quest Mission Board di tracker.
     *
     * MASALAHNYA (temuan user): tidak semua "[Daily]" berasal dari Mission Board — quest harian
     * lain (mis. "Xavier Mysterious Item") juga berlabel [Daily] tapi bukan bagian dari 10 misi
     * papan. Strukturnya identik di tracker, jadi tidak ada pembeda visual maupun tekstual, dan
     * nama misinya berganti tiap hari sehingga daftar nama pun tidak bisa di-hardcode.
     *
     * PEMBEDANYA PERILAKU (dikonfirmasi user): item wing HANYA muncul untuk misi Mission Board.
     * Jadi: tap satu entry, lihat wing muncul atau tidak, kalau tidak lanjut ke entry berikutnya.
     * Ini kebal terhadap urutan entry maupun nama misi yang berubah tiap hari.
     *
     * Sengaja TIDAK mengandalkan "misi Mission Board selalu berkelompok": di layar user, quest
     * harian lain justru muncul DI ATAS misi papan, jadi asumsi urutan berisiko. Pengelompokan
     * hanya membuat pencarian ini cepat dalam praktik, bukan syarat kebenarannya.
     */
    /**
     * Gulung tracker ke ATAS sampai mentok. Posisi scroll tracker BERTAHAN dari interaksi
     * sebelumnya (user maupun run sebelumnya), jadi tanpa ini pencarian mulai dari titik
     * yang tidak diketahui dan bisa melewatkan [Daily] yang ada di atas posisi awal.
     * Pola yang sama dipakai scrollEncyclopediaToTop() di CityNavigator.
     */
    private suspend fun scrollTrackerToTop() {
        // 10x, bukan 6: melewati batas atas sama sekali tidak berbahaya (daftar berhenti
        // sendiri di puncak), sedangkan BELUM sampai puncak berarti entry teratas tidak
        // pernah disisir. Ongkos salahnya timpang, jadi dilebihkan.
        repeat(10) {
            swipeFrac(TRACKER_SWIPE_X, TRACKER_SWIPE_Y_TOP, TRACKER_SWIPE_X, TRACKER_SWIPE_Y_BOT, 600L)
            delay(350)
        }
        delay(D_SCROLL)
    }

    // Berapa entry [Daily] yang TERLIHAT di sepanjang penyisiran terakhir — beda dari
    // "berapa yang memunculkan Fly Wing". Dipakai memisahkan dua keadaan yang sebelumnya
    // tercampur: "ada misi jalan tapi tak butuh terbang" vs "tidak ada misi sama sekali".
    @Volatile var lastScanDailySeen = 0
        private set

    private fun entryKeyText(e: TrackerEntry): String? {
        val n = norm(e.text)
        return if (n.length > 5) n else null
    }

    suspend fun selectMissionBoardQuest(): Boolean {
        lastScanDailySeen = 0
        flyWingTapped(false)
        var switchedToQuestTab = false
        // Jalur cepat YOLO (~20ms): jika tab Quest terlihat NON-AKTIF (mis. sedang di tab Party),
        // langsung klik tab Quest SEBELUM scroll & OCR tracker.
        val uiDet = uiDetectorProvider()
        if (uiDet != null) {
            val probe = captureStable(800L)
            if (probe != null) {
                val w = probe.width.toFloat(); val h = probe.height.toFloat()
                lastScreenW = w; lastScreenH = h
                val frame = try { uiDet.detectFrame(probe) } finally { probe.recycle() }
                if (frame.isQuestTabActive(0.50f) == false) {
                    val tabBtn = frame.best(RoxUiClass.QUEST_TAB_INACTIVE, 0.50f)
                    val tx = (tabBtn?.cxFrac ?: QUEST_TAB_X) * w
                    val ty = (tabBtn?.cyFrac ?: QUEST_TAB_Y) * h
                    switchedToQuestTab = true
                    Log.d(TAG, "YOLO: tab Quest non-aktif (conf=${"%.2f".format(tabBtn?.confidence ?: 0f)} ${frame.inferenceMs}ms) -> tap tab Quest (${tx.toInt()},${ty.toInt()})")
                    tap(tx, ty)
                    delay(700)
                }
            }
        }
        scrollTrackerToTop()
        // Dua daftar "sudah dicoba" dengan umur berbeda, sesuai keandalan kuncinya:
        // teks bertahan sepanjang penyisiran, posisi hanya sampai gulungan berikutnya.
        val triedText = mutableSetOf<String>()
        val triedPos = mutableSetOf<Int>()
        var prevFp = ""
        var emptyStreak = 0
        var scroll = 0
        var taps = 0
        while (scroll < TRACKER_SCROLL_HARD_CAP && taps < MAX_ENTRY_TAPS) {
            val t = readTracker()
            lastScanDailySeen += t.dailyEntries.size
            Log.d(TAG, "tracker: ${t.dailyEntries.size} entry [Daily] terlihat (scroll $scroll) " +
                "| baca: ${t.rawTexts.joinToString(" | ")}")

            // Tracker sedang menampilkan tab non-quest (mis. Party): tidak ada penanda quest
            // sama sekali. Tap tab "Quest" vertikal di tepi kiri SEKALI, lalu baca ulang.
            if (scroll == 0 && !switchedToQuestTab && t.dailyEntries.isEmpty() &&
                looksLikeNonQuestTab(t.rawTexts)
            ) {
                switchedToQuestTab = true
                Log.d(TAG, "tracker bukan tab Quest -> tap tab Quest di (${(QUEST_TAB_X * lastScreenW).toInt()},${(QUEST_TAB_Y * lastScreenH).toInt()})")
                tap(QUEST_TAB_X * lastScreenW, QUEST_TAB_Y * lastScreenH)
                delay(700)
                scrollTrackerToTop()
                continue
            }

            // SATU tap per pembacaan, lalu BACA ULANG.
            //
            // Versi sebelumnya men-tap semua entry dari SATU pembacaan berturut-turut. Itu
            // sumber ketidaksinkronan yang dilaporkan user: men-tap entry pertama MENGUBAH
            // tata letak daftar (entry terpilih jadi lebih tinggi karena menampilkan jarak
            // ke sasaran), sehingga koordinat entry kedua — yang diambil dari pembacaan
            // SEBELUM tap itu — sudah menunjuk baris yang salah. Tap berikutnya mendarat di
            // quest lain, atau di celah antar-entry.
            //
            // Ongkosnya satu OCR tambahan per kandidat. Itu dibayar demi menghapus seluruh
            // kelas kesalahan "menekan baris yang salah", yang gagalnya diam-diam: bot tetap
            // terlihat bekerja sambil memilih quest yang keliru.
            var target: TrackerEntry? = null
            for (e in t.dailyEntries) {
                val tk = entryKeyText(e)
                val fresh = if (tk != null) triedText.add(tk) else triedPos.add((e.y / 10f).toInt())
                if (!fresh) continue
                if (isSkippedQuest(e)) {
                    Log.d(TAG, "entry [Daily] '${e.text}' ada di daftar lewati -> tidak di-tap")
                    continue
                }
                target = e; break
            }

            if (target != null) {
                taps++
                Log.d(TAG, "coba entry [Daily] '${target.text}' di (${target.x.toInt()},${target.y.toInt()})")
                tap(target.x, target.y)
                if (awaitFlyWing()) {
                    Log.d(TAG, "Fly Wing muncul -> entry ini misi Mission Board")
                    // TEKAN SEKETIKA, di detik yang sama popup terlihat. Popup ini terukur
                    // bisa menutup diri dalam ~150ms (SSD=258 lalu 47680 pada frame 147ms
                    // berikutnya): men-tap entry quest memicu auto-path, dan begitu pathing
                    // jalan game menarik kembali tawaran transportnya. Memoll ulang dulu
                    // sebelum menekan justru yang menciptakan kegagalannya.
                    flyWingTapped(tapFlyWingNow())
                    return true
                }
                Log.d(TAG, "Fly Wing tidak muncul -> bukan misi papan, baca ulang tracker")
                continue   // JANGAN scroll: masih mungkin ada kandidat lain di layar ini
            }

            // Tidak ada kandidat baru di posisi ini -> barulah menggulung.
            emptyStreak = if (t.fingerprint.isEmpty()) emptyStreak + 1 else 0
            if (shouldStopTrackerScroll(t.fingerprint, prevFp, emptyStreak)) {
                if (t.fingerprint.isEmpty()) {
                    Log.w(TAG, "tracker kosong ${emptyStreak}× berturut-turut (tertutup cutscene/panel?) -> hentikan scroll dini")
                } else {
                    Log.d(TAG, "isi tracker tidak berubah setelah scroll -> sudah mentok di bawah")
                }
                break
            }
            prevFp = t.fingerprint
            triedPos.clear()   // kunci posisi tidak berlaku lagi sesudah daftar bergeser

            scroll++
            Log.d(TAG, "belum ketemu misi Mission Board, scroll tracker $scroll")
            swipeFrac(TRACKER_SWIPE_X, TRACKER_STEP_Y_FROM,
                      TRACKER_SWIPE_X, TRACKER_STEP_Y_TO, TRACKER_STEP_MS)
            delay(D_SCROLL)
        }
        if (taps >= MAX_ENTRY_TAPS)
            Log.w(TAG, "berhenti di pengaman $MAX_ENTRY_TAPS tap entry")
        if (scroll >= TRACKER_SCROLL_HARD_CAP)
            Log.w(TAG, "berhenti di pengaman $TRACKER_SCROLL_HARD_CAP scroll")
        Log.w(TAG, "tidak ada entry [Daily] yang memunculkan wing")
        return false
    }
}