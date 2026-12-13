package com.roxgarden

import android.graphics.Bitmap
import android.util.Log
import com.roxgarden.ocr.OcrProcessor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Otomasi misi harian Mission Board (Carnival) — subsistem KEDUA di samping gardening.
 *
 * Dikonstruksi murni dari lambda dan TIDAK PERNAH mereferensikan GardenService balik
 * (pola WeatherScanner/CityNavigator). Hapus file ini + blok pemanggilnya di GardenService
 * = fitur hilang bersih.
 *
 * Bot TIDAK punya kemampuan combat. Fitur ini tetap bisa jalan karena game menyediakan
 * auto-travel + auto-battle lewat item "wing": bot cukup men-tap Use, menunggu dialog
 * Submit muncul sendiri, lalu men-tap Submit. Konsekuensinya bot TIDAK PERLU tahu jenis
 * misi (kill / gather / talk) sama sekali — loopnya identik untuk ketiganya.
 */
class DailyMissionRunner(
    private val capture: () -> Bitmap?,
    private val tap: (Float, Float) -> Unit,
    private val swipe: (Float, Float, Float, Float, Long) -> Unit,
    private val ocrProvider: () -> OcrProcessor?,
    private val loadAsset: (String) -> Bitmap?,
    private val hud: (String) -> Unit,
    // Mengembalikan true kalau captcha ditangani — DAN MENGAMBIL ALIH bitmap.
    // Pemanggil TIDAK BOLEH recycle bitmap itu lagi.
    private val checkCaptcha: (Bitmap) -> Boolean,
    private val isCaptchaActive: () -> Boolean,
    private val closePanels: suspend () -> Unit,
    private val markActivity: () -> Unit,
    // Beri tahu overlay debug region mana yang SEDANG dicari. Default kosong supaya fitur
    // ini tetap bisa dikonstruksi tanpa overlay sama sekali.
    private val markRegion: (FloatArray) -> Unit = {}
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
        private val CARNIVAL_RECT = floatArrayOf(0.60f, 0.0f, 0.80f, 0.16f)

        // JARING PENGAMAN teks untuk ikon Carnival. Pita pencarian label "Carnival" yang
        // ada TEPAT DI BAWAH ikonnya, dan jarak dari label ke titik tengah ikon.
        // Terukur di frame kanonik: ikon (858,18)..(932,69), labelnya di y~56..69.
        private const val CARNIVAL_TEXT_Y_MAX = 0.20f
        private const val CARNIVAL_TEMPLATE_THRESHOLD = 8500.0
        private const val CARNIVAL_FALLBACK_X = 0.698f
        private const val CARNIVAL_FALLBACK_Y = 0.069f
        private const val CARNIVAL_TEXT_X_MIN = 0.55f
        private const val CARNIVAL_LABEL_TO_ICON_DY = 22f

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
        private val MISSION_BOARD_RECT = floatArrayOf(0.44f, 0.52f, 0.58f, 0.72f)
        private const val MISSION_BOARD_THRESHOLD = 7000.0
        private const val MB_LABEL_TO_ICON_DY = 58f

        // Quest tracker di kiri layar. Terukur di frame kanonik 1280×720: entry quest
        // terbaca di x≈60..275, y≈205..430.
        private const val TRACKER_X_MIN = 0.03f
        private const val TRACKER_X_MAX = 0.26f
        private const val TRACKER_Y_MIN = 0.20f
        // 0.62 (=446px) bukan lebih rendah: area entry tracker berakhir ~y=440, dan di
        // bawahnya ada JOYSTICK ANALOG (lingkaran x 120..300, y 480..660 kanonik).
        private const val TRACKER_Y_MAX = 0.62f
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

        // Popup item wing muncul di tengah-kanan layar. Dipakai DUA kali: sebagai pembeda
        // (misi Mission Board vs daily lain) dan sebagai tombol yang ditekan.
        private const val WING_Y_MIN = 0.30f
        private const val WING_Y_MAX = 0.75f
        private const val WING_X_MIN = 0.40f

        // Tombol Skip cutscene, pojok kanan-atas. Terukur dari screenshot device: ~(0.91, 0.05).
        // Misi tipe "bicara ke NPC" memicu cutscene dialog; tanpa Skip bot hanya menunggu
        // sampai timeout. User yang menemukan ini.
        private const val SKIP_Y_MAX = 0.20f
        private const val SKIP_X_MIN = 0.75f

        // Berapa kali mencoba menemukan dialog BUTTERFLY Wing. Fly Wing tidak lagi lewat
        // sini — jalur cepatnya ada di tapFlyWing() yang berbasis template, bukan OCR.
        // Bukan 1: wingVisible() dan tapTextButton("use") memotret layar MASING-MASING, jadi
        // ada jeda ~1 detik di antaranya dan popup bisa berubah persis di celah itu — terlihat
        // di log sebagai "wing muncul" lalu "use tidak ketemu" satu detik berikutnya.
        private const val WING_FIND_TRIES = 3

        // Jeda setelah Confirm wing: animasi terbang + loading map.
        private const val D_TRANSPORT = 4000L

        // Tunggu loading sesudah Butterfly Wing, dihitung sejak Confirm. Loading pindah map di
        // MuMu terukur 11-29 detik (2026-12-13), jadi D_TRANSPORT saja jauh dari cukup: ikon
        // Carnival dicari saat layar masih loading, gagal, lalu papan misi tidak pernah terbuka
        // karena dari luar kota papannya memang tidak terbuka sendiri (keterangan user).
        private const val TRANSPORT_START_MAX_MS = 15_000L
        private const val TRANSPORT_LOAD_MAX_MS = 45_000L
        private const val TRANSPORT_HUD_STREAK = 2
        private const val TRANSPORT_POLL_MS = 1000L

        /**
         * Papan terbuka dan semua misi hari ini sudah selesai? [joinedNorm] = teks layar lewat norm().
         * "Quests refresh" sengaja tidak dipakai: bisa tampil juga di papan yang masih punya misi,
         * dan menyimpulkan "terbuka" terlalu dini membuat Accept All terlewat.
         */
        internal fun isBoardAllDone(joinedNorm: String): Boolean =
            "questshavebeencompleted" in joinedNorm

        internal enum class TransportWait { WAIT, READY, GIVE_UP }

        /**
         * Sudah mendarat atau belum?
         *
         * HUD terlihat saja BUKAN bukti: sesudah Confirm, HUD map lama masih tampil beberapa saat
         * sebelum loading mulai. Jadi loading harus sempat terlihat dulu, baru HUD dipercaya.
         * Dua frame berturut-turut supaya satu salah baca di tengah loading tidak lolos.
         *
         * GIVE_UP bukan kegagalan misi: pemanggil tetap lanjut ke percobaan Go Now seperti biasa.
         */
        internal fun decideTransportWait(sawLoading: Boolean, hudStreak: Int, sinceConfirmMs: Long): TransportWait =
            when {
                sawLoading && hudStreak >= TRANSPORT_HUD_STREAK -> TransportWait.READY
                !sawLoading && sinceConfirmMs >= TRANSPORT_START_MAX_MS -> TransportWait.GIVE_UP
                sinceConfirmMs >= TRANSPORT_LOAD_MAX_MS -> TransportWait.GIVE_UP
                else -> TransportWait.WAIT
            }

        private const val TEMPLATE_RETRY_MS = 1500L
        // Sesudah wing, UI butuh waktu tak tentu untuk kembali; 8x1.5s = sampai ~12 detik.
        private const val NAV_TRIES_AFTER_TRANSPORT = 8

        // Menunggu dialog Submit. Misi TALK butuh MANUSIA melanjutkan obrolan NPC, dan itu
        // tidak bisa dibedakan secara teknis dari "bot nyangkut" — jadi timeoutnya longgar.
        // Timeout yang sama juga menyelamatkan kasus karakter MATI saat auto-battle:
        // respawn di kota, quest tak selesai, Submit tak akan pernah muncul.
        // Batas MENGANGGUR: 5 menit tanpa satu pun tanda kemajuan. BUKAN batas total misi.
        // Terukur di device: misi 5 ("Kill Roween 0/20" di Rachel Plains) dibatalkan pada
        // menit ke-5 padahal log di detik yang SAMA berbunyi "tracker berubah -> misi masih
        // maju" tiga kali berturut-turut. Jam mati membuang bukti kemajuan yang sudah ada
        // di tangan; misi kill wajar berjalan lebih dari 5 menit tanpa ada yang salah.
        private const val SUBMIT_TIMEOUT_MS = 5 * 60_000L
        // Pagar terakhir supaya satu misi tidak bisa menahan seluruh daily selamanya —
        // mis. karakter mati berulang kali sementara tracker tetap bergoyang.
        private const val SUBMIT_HARD_CAP_MS = 25 * 60_000L
        private const val SUBMIT_POLL_MS = 2000L

        // Bot bisa terjebak diam: misi menunjuk map LAIN (terukur di device — karakter di
        // Sograt Desert sedangkan sasarannya Comodo Cave), tapi tidak ada apa pun di layar
        // yang bisa ditekan karena tawaran Fly Wing hanya muncul saat quest di-tap.
        // Kalau sekian lama tidak ada aksi, tap ulang quest untuk memancing tawaran itu.
        // 90 detik, bukan 45: misi tipe KILL wajar tidak menyentuh UI sama sekali selama
        // puluhan detik (terukur di device: "Kill Megalodon 8/10" sementara layar diam).
        // Ambang 45 detik memicu nudge pada misi yang justru sedang berjalan sehat.
        private const val EARLY_NUDGE_AFTER_MS = 25_000L
        private const val BASELINE_RECHECK_MS = 10_000L
        private const val NUDGE_AFTER_MS = 90_000L
        private const val NUDGE_MAX = 4

        internal enum class NudgeDecision { CAPTURE_BASELINE, PROGRESS, DEFER_TO_NORMAL, NUDGE }

        internal fun hasContinueBadge(rawTexts: List<String>): Boolean =
            rawTexts.any { it.lowercase().contains("continue") }

        /**
         * Tentukan tindakan saat timer idle terpicu.
         * Baseline kosong yang baru terisi (`"" -> "..."`) WAJIB dicatat sebagai
         * [NudgeDecision.CAPTURE_BASELINE], bukan [NudgeDecision.PROGRESS], agar tidak
         * membuang satu siklus tunggu penuh hanya karena pembacaan awal belum ada.
         */
        internal fun decideNudge(
            isEarlyCheck: Boolean,
            lastTrackerFp: String,
            curDigits: String,
            hasContinue: Boolean,
            autoFightOn: Boolean
        ): NudgeDecision {
            if (curDigits.isNotEmpty() && lastTrackerFp.isEmpty()) return NudgeDecision.CAPTURE_BASELINE
            if (curDigits.isNotEmpty() && curDigits != lastTrackerFp) return NudgeDecision.PROGRESS
            if (isEarlyCheck && (hasContinue || autoFightOn)) return NudgeDecision.DEFER_TO_NORMAL
            return NudgeDecision.NUDGE
        }

        // Centang hijau di ikon Mission Board = SEMUA misi harian sudah selesai.
        // Terukur di frame kanonik pada (633,469)..(669,503). Saat belum selesai, di tempat
        // itu yang tampil hitungan "(x/10)", bukan centang.
        private val MB_DONE_RECT = floatArrayOf(0.478f, 0.628f, 0.549f, 0.727f)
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
        private val MB_COUNT_RECT = floatArrayOf(0.44f, 0.60f, 0.60f, 0.76f)

        // Tombol X popup Fly Wing, terukur di frame kanonik ~(935,250).
        private const val FLY_WING_CLOSE_X = 0.730f
        private const val FLY_WING_CLOSE_Y = 0.347f

        private const val D_NAV = 2000L      // jeda antar langkah navigasi panel
        private const val D_SETTLE = 1200L   // jeda setelah tap tombol teks

        // Chat ada di dasar layar dan bisa memuat kata apa saja — SEMUA pencarian teks
        // wajib mengecualikan pita ini, kalau tidak "use" di chat bisa memicu tap nyasar.
        private const val CHAT_TOP_FRAC = 0.78f

        // Tombol interaksi misi (lingkaran emas + ikon tangan) dicari lewat POSISI, bukan
        // labelnya. Labelnya berganti tiap misi — terukur di device: "Check" untuk Morning
        // Glory, "Search" untuk sarang Crow, dan dugaan awal "Take" tidak pernah muncul sama
        // sekali. Mengejar daftar kata kerja berarti bot diam tiap kali ketemu label baru.
        //
        // Yang KONSISTEN adalah tempatnya: pada kedua misi tombol itu ada di titik yang sama
        // persis, (866,275) kanonik, dengan labelnya sedikit di bawah. Kotak sempit ini juga
        // aman: di area itu tidak ada elemen UI lain — menu kanan mulai dari x>0.70 dan
        // berada lebih ke bawah.
        // Kotak SANGAT sempit di sumbu x, dan itu disengaja. Baris toolbar atas ("Good
        // Tidings / GVG League / Companion UP Gacha / Amazing Events") berada di pita y YANG
        // SAMA dengan label tombol interaksi, jadi posisi vertikal tidak bisa memisahkan
        // keduanya. Yang memisahkan: item toolbar berjarak ~77px pada x = 737, 814, 892, 968,
        // sedangkan label tombol interaksi selalu terpusat di x=866 — tepat di celah antara
        // 814 dan 892.
        //
        // Riwayat: 0.62 menangkap 'GV' (dari "GVG League"), 0.65 masih menangkap 'npanion'
        // (dari "Companion UP Gacha") dan membuat bot menekan titik yang sama 12x berturut-turut.
        // Pita pencarian ikon tangan: SEMPIT, hanya +-20px di sekitar posisi sebenarnya
        // (ikon di (847,251)..(885,289) kanonik). Versi longgar sebelumnya (0.62..0.75 x
        // 0.28..0.47) membuat template mendarat di ikon toolbar dan bot MEMBUKA panel
        // "Companion UP Gacha".
        private val INTERACT_HAND_RECT = floatArrayOf(0.646f, 0.322f, 0.712f, 0.432f)

        // Ambang KHUSUS ikon tangan, jauh lebih ketat dari TEMPLATE_THRESHOLD umum.
        // Terukur di device: match PALSU menghasilkan SSD 5000-12000, semuanya lolos ambang
        // umum 14000. Template ini kecil (38x38) dan mayoritas putih, jadi ia mudah cocok
        // dengan sembarang area terang kalau ambangnya longgar.
        private const val INTERACT_HAND_THRESHOLD = 2500.0

        // Pengaman: label interaksi yang sama ditemukan berkali-kali tanpa Submit muncul
        // berarti yang terbaca BUKAN tombol interaksi. Berhenti menekannya alih-alih
        // berputar diam-diam sampai timeout 5 menit.
        private const val INTERACT_MAX_REPEAT = 3

        // Titik tap tombol interaksi, BUKAN titik teksnya. Teks yang ditemukan hanyalah LABEL
        // di bawah tombol (terukur: label "Search" di y=304, lingkaran emasnya di y=275) —
        // menekan label tidak memicu apa pun, terlihat di log sebagai 'Search' ditekan 4×
        // berturut-turut tanpa reaksi. Posisi tombolnya sendiri konsisten di semua misi.
        //
        // Pelengkap template interact_hand.png: misi tipe "Explore" memakai ikon tangan
        // MENUNJUK ke kanan-atas (berbeda dari tangan Gather yang menghadap kiri-bawah,
        // terukur SSD=5144 melawan ambang 2500 sehingga tidak terdeteksi). Fallback kata
        // kerja interaksi di kotak label (0.63..0.73 x 0.38..0.48) — dijalankan di dalam
        // pass OCR yang SUDAH ada di waitForSubmit (biaya 0ms) — menangkap Explore dan
        // variasi ikon lain lalu men-tap pusat lingkaran emas (0.677, 0.382).
        private const val INTERACT_BTN_X = 0.677f
        private const val INTERACT_BTN_Y = 0.382f
        private val INTERACT_LABEL_RECT = floatArrayOf(0.63f, 0.38f, 0.73f, 0.48f)
        private val INTERACT_VERBS_PREFIX = listOf(
            "explore", "gather", "check", "search", "inspect",
            "investigate", "collect", "harvest", "examine"
        )
        private val INTERACT_VERBS_EXACT = setOf("take", "dig", "open", "pick", "touch", "pray", "read")
        private val INTERACT_BLOCKED_WORDS = listOf(
            "collection", "achievem", "companion", "pack", "event", "gacha"
        )

        /** True jika teks merupakan label tombol interaksi misi (bukan ikon toolbar/promo). */
        internal fun isInteractActionLabel(normalized: String): Boolean {
            if (normalized.isEmpty()) return false
            if (INTERACT_BLOCKED_WORDS.any { normalized.contains(it) }) return false
            return normalized in INTERACT_VERBS_EXACT ||
                INTERACT_VERBS_PREFIX.any { normalized.startsWith(it) }
        }

        // Batas kiri untuk tombol "Hand Over ...". WAJIB mengecualikan quest tracker kiri
        // (x 0.03..0.26): terukur di device, misi "Hand Over Mysterious Package" terbaca di
        // tracker pada (136,236) dan berulang kali di-tap sebagai tombol serah-terima sampai
        // menghabiskan batas HANDOVER_MAX_REPEAT sebelum tombol hijau aslinya sempat ditekan.
        private const val HANDOVER_X_MIN = 0.35f

        // Ikon Fly Wing di popup, terukur di device pada (828,267)..(902,341) kanonik.
        // Pita hanya +-15px dari itu: versi longgar (0.58..0.78) membuat template mendarat
        // di (742,288) dengan SSD 7372 padahal popupnya TIDAK ADA, dan bot mengira ada misi
        // siap terbang.
        private val FLY_WING_RECT = floatArrayOf(0.635f, 0.351f, 0.717f, 0.497f)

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

        // Jendela poll Fly Wing SESUDAH Submit. Temuan user: begitu satu misi di-submit,
        // game langsung menawarkan Fly Wing ke misi berikutnya.
        //
        // Harus berupa JENDELA, bukan satu jepretan. Popup ini terukur bisa menutup diri
        // dalam ~150ms (SSD=258 lalu 47680 pada frame 147ms berikutnya), sedangkan waktu
        // munculnya sesudah Submit tidak tetap. Selain itu, banner toast "Obtained Zeny /
        // Job EXP" sempat menimpa tepi kiri ikon Fly Wing tepat setelah Submit — dinaikkan
        // ke 4500ms supaya toast sempat naik dan template match kembali bersih tanpa
        // menambah jeda saat popup sudah langsung terbaca.
        private const val WING_AFTER_SUBMIT_MS = 4500L

        // Menunggu papan Bounty Quest terbuka sesudah Go Now. Terukur di Prontera: karakter
        // butuh >5 detik pathfinding jalan kaki ke papan sebelum panel terbuka. Tanpa poll,
        // satu cek "Accept All" setelah 2 detik gagal dan salah dianggap "sudah ter-accept".
        private const val BOARD_OPEN_TIMEOUT_MS = 25_000L
        private const val BOARD_POLL_MS = 1200L
        // Tombol X putih pojok kanan-atas papan Bounty Quest, terukur di (1224,58) kanonik.
        private const val BOARD_CLOSE_X = 0.956f
        private const val BOARD_CLOSE_Y = 0.081f

        // Tap tombol modal (Submit / Accept bonus) bisa "ketelan" saat karakter sedang aktif
        // combat (terukur langsung di Misi 6, Misi 10, dan popup bonus Sell fishing yield).
        // Verifikasi lewat beda piksel di badan dialog + tombol (~0.3ms, tanpa OCR ulang
        // yang bisa memakan 2.7 detik dan melewatkan jendela Fly Wing pasca-Submit).
        private const val MODAL_TAP_MAX_TRIES = 4
        private const val MODAL_TAP_SETTLE_MS = 650L
        private const val MODAL_DISMISS_DIFF = 12.0

        // Pita tombol "Accept" pada popup bonus pasca 10/10 (mis. "Sell fishing yield").
        // Terukur di posisi yang sama dengan Submit: ~(655,558) kanonik (0.51, 0.775).
        private const val BONUS_ACCEPT_X_MIN = 0.35f
        private const val BONUS_ACCEPT_X_MAX = 0.65f
        private const val BONUS_ACCEPT_Y_MIN = 0.65f
        private const val BONUS_ACCEPT_Y_MAX = 0.88f

        // Tombol Auto-Fight (pedang silang + label "auto") di bawah-tengah, ~(820,547) kanonik.
        // Terukur langsung di Kokomo Beach (1280×720) pada kotak (800..840, 525..565):
        //   ON  (biru terang menyala): Avg RGB=(146.5, 194.2, 238.5), piksel B>160&G>130 = 411/441 (93%)
        //   OFF (gelap redup)        : Avg RGB=( 90.2, 118.7, 127.3), piksel B>160&G>130 = 145/441 (33%)
        // Ambang 0.65 berada lebar di tengah kedua kelompok. WAJIB dicek sebelum di-tap supaya
        // tidak malah MENYALAKAN auto-fight ketika misi terakhir bukan tipe kill.
        private const val AUTO_FIGHT_X = 0.641f
        private const val AUTO_FIGHT_Y = 0.760f
        private val AUTO_FIGHT_RECT = floatArrayOf(0.625f, 0.729f, 0.656f, 0.785f)
        private const val AUTO_FIGHT_CYAN_RATIO = 0.65f
        private const val AUTO_FIGHT_OFF_TRIES = 3
    }

    /**
     * Region pencarian fitur ini, untuk digambar overlay debug.
     *
     * Mengembalikan data POLOS (id, label, warna, fraksi) dan TIDAK menyebut tipe milik
     * DebugOverlayManager sama sekali — pemanggil yang menerjemahkannya. Itu menjaga aturan
     * fitur-terpisah: hapus file ini + blok pemanggilnya di GardenService, dan tidak ada
     * sisa apa pun di file overlay.
     */
    fun debugRegions(): List<Triple<String, String, FloatArray>> = listOf(
        Triple("dm_carnival", "Carnival", CARNIVAL_RECT),
        Triple("dm_board", "Mission Board", MISSION_BOARD_RECT),
        Triple("dm_done", "Centang selesai", MB_DONE_RECT),
        Triple("dm_count", "Hitungan x/10", MB_COUNT_RECT),
        Triple("dm_flywing", "Fly Wing", FLY_WING_RECT),
        Triple("dm_hand", "Tombol interaksi", INTERACT_HAND_RECT),
        Triple("dm_tracker", "Pita tracker quest",
            floatArrayOf(TRACKER_X_MIN, TRACKER_Y_MIN, TRACKER_X_MAX, TRACKER_Y_MAX))
    )

    private val templateCache = mutableMapOf<String, Bitmap?>()

    private fun getTemplate(path: String): Bitmap? = templateCache.getOrPut(path) {
        loadAsset(path).also {
            if (it != null) Log.d(TAG, "template '$path' loaded: ${it.width}×${it.height}")
            else Log.w(TAG, "template '$path' TIDAK ADA di assets/")
        }
    }

    private suspend fun captureRetry(): Bitmap? {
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
    private suspend fun captureStable(maxWaitMs: Long = 1800L): Bitmap? {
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
        val step = 24
        var sum = 0L; var n = 0
        var y = 0
        while (y < h) {
            var x = 0
            while (x < w) {
                val pa = a.getPixel(x, y); val pb = b.getPixel(x, y)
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
    private fun findTemplate(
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
    private suspend fun tapTemplate(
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
    private suspend fun locateTemplate(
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

    // Normalisasi teks OCR: huruf/angka saja, lowercase. "Go Now" → "gonow".
    private fun norm(s: String) = s.lowercase().filter { it.isLetterOrDigit() }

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
    private suspend fun findSubmitOrHandOver(preCaptured: Bitmap? = null): Pair<String, Pair<Float, Float>>? {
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
                isInteractActionLabel(n)) {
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

    private suspend fun findTextBox(
        needle: String,
        minYFrac: Float = 0f,
        maxYFrac: Float = CHAT_TOP_FRAC,
        minXFrac: Float = 0f
    ): Pair<Float, Float>? {
        val ocr = ocrProvider() ?: run { Log.w(TAG, "OCR belum ready"); return null }
        val screen = captureStable() ?: return null
        val w = screen.width.toFloat(); val h = screen.height.toFloat()
        val res = try {
            ocr.processImage(screen, includeAllConfidenceScores = true)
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

    private suspend fun tapTextButton(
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
        val x0 = (cx.toInt() - 110).coerceIn(0, w - 1)
        val x1 = (cx.toInt() + 110).coerceIn(x0, w - 1)
        val y0 = (cy.toInt() - 180).coerceIn(0, h - 1)
        val y1 = (cy.toInt() + 20).coerceIn(y0, h - 1)
        val step = 8
        val cols = (x1 - x0) / step + 1
        val rows = (y1 - y0) / step + 1
        val out = IntArray(cols * rows)
        var k = 0
        var y = y0
        while (y <= y1) {
            var x = x0
            while (x <= x1) {
                out[k++] = bmp.getPixel(x, y)
                x += step
            }
            y += step
        }
        return out
    }

    private fun patchMeanDiff(a: IntArray, b: IntArray): Double {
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

    /**
     * Tap tombol modal (Submit / Accept) dengan verifikasi tertutup dan retry.
     *
     * Saat karakter sedang aktif combat (mis. misi kill), tap pertama pada modal sering
     * ketelan oleh game sehingga dialog tidak menutup. Verifikasi memakai beda piksel
     * (bukan OCR ulang ~2.7s) agar tidak melewatkan jendela Fly Wing sesudah Submit.
     */
    private suspend fun tapModalButtonReliable(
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
            ocr.processImage(screen, includeAllConfidenceScores = true)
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
    private suspend fun acceptBonusQuestIfAny() {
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
    private fun autoFightCyanRatio(screen: Bitmap): Float {
        val w = screen.width; val h = screen.height
        val x0 = (AUTO_FIGHT_RECT[0] * w).toInt().coerceIn(0, w - 1)
        val y0 = (AUTO_FIGHT_RECT[1] * h).toInt().coerceIn(0, h - 1)
        val x1 = (AUTO_FIGHT_RECT[2] * w).toInt().coerceIn(x0, w - 1)
        val y1 = (AUTO_FIGHT_RECT[3] * h).toInt().coerceIn(y0, h - 1)
        var cyan = 0; var total = 0
        var y = y0
        while (y <= y1) {
            var x = x0
            while (x <= x1) {
                val p = screen.getPixel(x, y)
                val g = p shr 8 and 0xff
                val b = p and 0xff
                if (b > 160 && g > 130) cyan++
                total++
                x += 2
            }
            y += 2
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
    private suspend fun turnOffAutoFightIfOn() {
        repeat(AUTO_FIGHT_OFF_TRIES) { attempt ->
            val screen = captureRetry() ?: return
            val w = screen.width.toFloat(); val h = screen.height.toFloat()
            val ratio = autoFightCyanRatio(screen)
            screen.recycle()
            if (ratio < AUTO_FIGHT_CYAN_RATIO) {
                Log.d(TAG, "auto-fight sudah mati (cyan=${"%.2f".format(ratio)})")
                return
            }
            val tx = AUTO_FIGHT_X * w; val ty = AUTO_FIGHT_Y * h
            Log.d(TAG, "auto-fight aktif (cyan=${"%.2f".format(ratio)}) -> matikan (ke-${attempt + 1}/$AUTO_FIGHT_OFF_TRIES)")
            hud("⚔ matikan auto-fight")
            tap(tx, ty)
            delay(900)
        }
    }

    /** Swipe memakai fraksi layar; lambda swipe sendiri menerima piksel kanonik. */
    private suspend fun swipeFrac(x1: Float, y1: Float, x2: Float, y2: Float, dur: Long) {
        val s = captureRetry() ?: return
        val w = s.width.toFloat(); val h = s.height.toFloat()
        s.recycle()
        swipe(x1 * w, y1 * h, x2 * w, y2 * h, dur)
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
    private enum class WingKind { FLY, BUTTERFLY }

    private data class WingHit(val kind: WingKind, val x: Float, val y: Float)

    private suspend fun findWingDialog(): WingHit? {
        val ocr = ocrProvider() ?: return null
        val screen = captureStable() ?: return null
        val w = screen.width.toFloat(); val h = screen.height.toFloat()
        val res = try {
            ocr.processImage(screen, includeAllConfidenceScores = true)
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

    // Dimensi kanonik terakhir yang terlihat — dipakai mengubah fraksi jadi piksel tanpa
    // memotret ulang. Diisi tiap findAnyTextIn/findTextBox berjalan.
    @Volatile private var lastW = 1280f
    @Volatile private var lastH = 720f
    private fun canonW() = lastW
    private fun canonH() = lastH

    /**
     * Teks APA PUN di dalam kotak (fraksi layar), beserta isinya. Dipakai untuk tombol yang
     * posisinya tetap tapi labelnya berganti-ganti — teksnya ikut dikembalikan supaya label
     * baru terlihat di log, bukan menghilang diam-diam.
     */
    private suspend fun findAnyTextIn(rect: FloatArray): Triple<Float, Float, String>? {
        val ocr = ocrProvider() ?: return null
        val screen = captureStable() ?: return null
        val w = screen.width.toFloat(); val h = screen.height.toFloat()
        val res = try {
            ocr.processImage(screen, includeAllConfidenceScores = true)
        } catch (t: Throwable) {
            Log.e(TAG, "OCR rect error: ${t.message}"); screen.recycle(); return null
        }
        screen.recycle()
        lastW = w; lastH = h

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
    @Volatile private var flyUseX = 0.675f * 1280f
    @Volatile private var flyUseY = 0.579f * 720f

    /** Satu capture + satu template match, TANPA captureStable. Inti dari poll. */
    private suspend fun flyWingIconNow(): Pair<Float, Float>? {
        val tmpl = getTemplate("map_icons/fly_wing.png") ?: return null
        // Capture gagal = anggap belum ada; poll berikutnya yang mengulang, bukan retry di sini.
        val screen = capture() ?: return null
        val pos = withContext(Dispatchers.Default) {
            findTemplate(screen, tmpl, FLY_WING_RECT, FLY_WING_THRESHOLD)
        }
        screen.recycle()
        return pos
    }

    /**
     * Tunggu popup Fly Wing muncul. timeoutMs = 0 berarti "cek sekali, jangan menunggu" —
     * dipakai di jalur yang dilewati berulang-ulang (poll Submit tiap 2 detik), di mana
     * menunggu di sini akan memperlambat semua pemeriksaan lain.
     */
    private suspend fun awaitFlyWing(timeoutMs: Long = WING_APPEAR_TIMEOUT_MS): Boolean {
        val start = System.currentTimeMillis()
        var polls = 0
        while (true) {
            polls++
            if (flyWingIconNow() != null) {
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
    @Volatile private var flyWingTapped = false

    /**
     * Tekan "Use" TANPA memoll dulu — dipakai tepat saat popup baru saja terlihat.
     * Mengembalikan true hanya kalau popup terbukti tertutup sesudahnya.
     */
    private suspend fun tapFlyWingNow(): Boolean {
        if (flyUseX <= 0f) return false
        tap(flyUseX, flyUseY)
        val gone = flyWingGone()
        Log.d(TAG, "tap Use seketika (${flyUseX.toInt()},${flyUseY.toInt()}) -> " +
            if (gone) "popup tertutup" else "popup MASIH ada")
        return gone
    }

    /** Popup sudah tertutup? Inilah bukti tap "Use" benar-benar mengenai sasaran. */
    private suspend fun flyWingGone(): Boolean {
        val start = System.currentTimeMillis()
        while (System.currentTimeMillis() - start < WING_GONE_TIMEOUT_MS) {
            if (flyWingIconNow() == null) return true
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
    private suspend fun tapFlyWing(timeoutMs: Long = WING_APPEAR_TIMEOUT_MS): Boolean {
        if (!awaitFlyWing(timeoutMs)) return false

        if (flyUseX > 0f) {
            tap(flyUseX, flyUseY)
            if (flyWingGone()) {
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
    private suspend fun tapWing(want: WingKind): Boolean {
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

    /**
     * Lewati cutscene dialog kalau tombol Skip terlihat (temuan user).
     * Misi tipe "bicara ke NPC" memicu cutscene yang tidak selesai sendiri; tanpa ini bot
     * hanya menunggu sampai timeout 5 menit.
     */
    private suspend fun skipCutsceneIfAny(): Boolean {
        val pos = findTextBox("skip", 0f, SKIP_Y_MAX, SKIP_X_MIN) ?: return false
        Log.d(TAG, "cutscene: tap Skip -> (${pos.first.toInt()},${pos.second.toInt()})")
        hud("lewati cutscene")
        tap(pos.first, pos.second)
        return true
    }

    /** Isi tracker sekali baca: entry [Daily] yang terlihat + sidik teks seluruh pita. */
    private data class TrackerEntry(val x: Float, val y: Float, val text: String)

    /** Entry tracker yang sudah dipastikan BUKAN misi papan (lihat SKIP_QUEST_KEYWORDS). */
    private fun isSkippedQuest(e: TrackerEntry): Boolean {
        val n = norm(e.text)
        return SKIP_QUEST_KEYWORDS.any { it in n }
    }

    private data class TrackerRead(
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
    private suspend fun readTracker(): TrackerRead {
        val empty = TrackerRead(emptyList(), "", "", emptyList())
        val ocr = ocrProvider() ?: return empty
        val screen = captureStable() ?: return empty
        val w = screen.width.toFloat(); val h = screen.height.toFloat()
        val res = try {
            ocr.processImage(screen, includeAllConfidenceScores = true)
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
    @Volatile private var lastScanDailySeen = 0

    /**
     * Kunci identitas entry tracker.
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
    private fun entryKeyText(e: TrackerEntry): String? {
        val n = norm(e.text)
        return if (n.length > 5) n else null
    }

    private suspend fun selectMissionBoardQuest(): Boolean {
        lastScanDailySeen = 0
        flyWingTapped = false
        scrollTrackerToTop()
        // Dua daftar "sudah dicoba" dengan umur berbeda, sesuai keandalan kuncinya:
        // teks bertahan sepanjang penyisiran, posisi hanya sampai gulungan berikutnya.
        val triedText = mutableSetOf<String>()
        val triedPos = mutableSetOf<Int>()
        var prevFp = ""
        var scroll = 0
        var taps = 0
        while (scroll < TRACKER_SCROLL_HARD_CAP && taps < MAX_ENTRY_TAPS) {
            val t = readTracker()
            lastScanDailySeen += t.dailyEntries.size
            Log.d(TAG, "tracker: ${t.dailyEntries.size} entry [Daily] terlihat (scroll $scroll) " +
                "| baca: ${t.rawTexts.joinToString(" | ")}")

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
                    flyWingTapped = tapFlyWingNow()
                    return true
                }
                Log.d(TAG, "Fly Wing tidak muncul -> bukan misi papan, baca ulang tracker")
                continue   // JANGAN scroll: masih mungkin ada kandidat lain di layar ini
            }

            // Tidak ada kandidat baru di posisi ini -> barulah menggulung.
            if (t.fingerprint.isNotEmpty() && t.fingerprint == prevFp) {
                Log.d(TAG, "isi tracker tidak berubah setelah scroll -> sudah mentok di bawah")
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

    /**
     * Tunggu dialog Submit muncul SENDIRI (auto-battle / auto-interact selesai).
     * Captcha tetap dicek tiap poll — ongkosnya murah lewat template yang sudah ada, jadi
     * tidak diasumsikan captcha mustahil muncul di luar konteks gardening.
     */
    // Pelacak label interaksi — direset tiap misi, dipakai pengaman anti-tekan-berulang.
    private var interactRepeats = 0

    // Pengaman tombol Hand Over. Misi serah-terima butuh DUA tekan yang sah: tombol hijau
    // di dekat NPC membuka panel "Submit Item", lalu tombol biru di dalam panel itu yang
    // benar-benar menyerahkan. Jadi batasnya tidak boleh 1 atau 2.
    //
    // Batas ini ada karena satu jalur gagal yang berbahaya: kalau itemnya TIDAK otomatis
    // terpilih di panel, menekan "Hand Over" tidak melakukan apa pun — dan karena tiap
    // tekan me-reset penanda kemajuan, timer menganggur 5 menit tidak akan pernah habis.
    // Misi macet itu akan membakar pagar keras 25 menit sambil terlihat sibuk.
    private var handOverRepeats = 0
    private val HANDOVER_MAX_REPEAT = 4

    private suspend fun waitForSubmit(missionNo: Int): Boolean {
        interactRepeats = 0
        handOverRepeats = 0
        val start = System.currentTimeMillis()
        var lastAction = start
        var nudges = 0
        // Sidik teks tracker awal untuk baseline, agar transisi "" -> "angka" tidak salah
        // dianggap kemajuan saat pengecekan mandek pertama kali berjalan.
        val initTracker = readTracker()
        var lastTrackerFp = initTracker.digits
        if (lastTrackerFp.isNotEmpty()) {
            Log.d(TAG, "baseline tracker awal misi $missionNo: '$lastTrackerFp'")
        }
        var earlyCheckDone = false
        var lastAutoFightOn = false
        var resurrectCount = 0
        var stuckPanelStreak = 0
        val maxResurrectPerMission = 2
        // lastAction diperbarui setiap ada BUKTI kemajuan (sidik tracker berubah, Fly Wing
        // ditekan, tombol interaksi ditekan, cutscene dilewati) — jadi hitungannya adalah
        // "sudah berapa lama TIDAK ada kemajuan", bukan "sudah berapa lama misi berjalan".
        while (System.currentTimeMillis() - lastAction < SUBMIT_TIMEOUT_MS &&
               System.currentTimeMillis() - start < SUBMIT_HARD_CAP_MS) {
            delay(SUBMIT_POLL_MS)

            // Captcha sedang ditangani GardenService -> tunggu bersih, jangan menyela.
            if (isCaptchaActive()) {
                Log.d(TAG, "captcha aktif, daily mission menunggu")
                hud("captcha, misi menunggu")
                continue
            }
            // SATU capture dipakai bersama untuk SEMUA cek di iterasi poll ini:
            //   1. checkCaptcha(shot)
            //   2. Fly Wing di tengah misi (template)
            //   3. Tombol interaksi tangan (template)
            //   4. OCR Submit / Hand Over / Skip / Interact verb / Pathfinding
            //
            // Alasan KRITIS (terukur di device non-root): Android 11+ takeScreenshot()
            // membatasi 1 capture per detik (error code=3 = INTERVAL_TIME_SHORT). Versi lama
            // mengambil 4 capture terpisah dalam satu iterasi -> capture ke-2 (tapFlyWing)
            // SELALU gagal code=3 2ms sesudah checkCaptcha, sehingga popup "Use Fly Wings"
            // yang menutupi tombol interaksi tidak pernah terlihat selama ber menit-menit.
            val shot = captureRetry()
            if (shot == null) continue
            var ownsShot = true
            try {
                // 1. Captcha — checkCaptcha MENGAMBIL ALIH bitmap kalau true (jangan recycle).
                if (checkCaptcha(shot)) {
                    ownsShot = false
                    Log.d(TAG, "captcha terdeteksi saat menunggu Submit")
                    continue
                }
                // Catat status tombol auto-fight setelah dipastikan shot masih milik kita.
                lastAutoFightOn = autoFightCyanRatio(shot) >= AUTO_FIGHT_CYAN_RATIO

                // 2. FLY WING DI TENGAH MISI (dicek langsung di frame yang sama, 0ms capture).
                val flyTmpl = getTemplate("map_icons/fly_wing.png")
                val flyPos = if (flyTmpl == null) null else withContext(Dispatchers.Default) {
                    findTemplate(shot, flyTmpl, FLY_WING_RECT, FLY_WING_THRESHOLD)
                }
                if (flyPos != null) {
                    Log.d(TAG, "Fly Wing di tengah misi -> tap Use (${flyUseX.toInt()},${flyUseY.toInt()})")
                    hud("🪽 terbang ke titik berikutnya")
                    tap(flyUseX, flyUseY)
                    lastAction = System.currentTimeMillis()
                    earlyCheckDone = false
                    // Tunggu >1.1s (di atas batas rate-limit takeScreenshot) lalu pastikan popup tutup;
                    // kalau masih ada, kalibrasi ulang koordinat Use via OCR.
                    delay(1100)
                    if (flyWingIconNow() != null) {
                        val hit = findWingDialog()
                        if (hit != null && hit.kind == WingKind.FLY) {
                            flyUseX = hit.x; flyUseY = hit.y
                            tap(hit.x, hit.y)
                        }
                    }
                    delay(D_TRANSPORT)
                    continue
                }

                // 3. TOMBOL INTERAKSI (template ikon tangan, dicek langsung di frame yang sama).
                val handTmpl = getTemplate("map_icons/interact_hand.png")
                val btn = if (handTmpl == null) null else withContext(Dispatchers.Default) {
                    findTemplate(shot, handTmpl, INTERACT_HAND_RECT, INTERACT_HAND_THRESHOLD)
                }
                if (btn != null) {
                    interactRepeats++
                    if (interactRepeats > INTERACT_MAX_REPEAT) {
                        if (interactRepeats == INTERACT_MAX_REPEAT + 1) {
                            Log.w(TAG, "tombol interaksi ditekan ${INTERACT_MAX_REPEAT}x tanpa hasil -> berhenti menekannya")
                            hud("interaksi tak bereaksi, berhenti menekan")
                        }
                    } else {
                        Log.d(TAG, "tombol interaksi (ke-$interactRepeats) -> tap (${btn.first.toInt()},${btn.second.toInt()})")
                        hud("interaksi objek misi")
                        tap(btn.first, btn.second)
                        lastAction = System.currentTimeMillis()
                        earlyCheckDone = false
                        delay(D_SETTLE)
                        continue
                    }
                }

                // 4. OCR tunggal di frame yang sama: Submit / Hand Over / Skip / Interact verb / Pathfinding.
                when (val hit = findSubmitOrHandOver(shot)) {
                    null -> { stuckPanelStreak = 0 }
                    else -> {
                        if (hit.first != "stuck_panel") stuckPanelStreak = 0
                        if (hit.first == "stuck_panel") {
                            stuckPanelStreak++
                            if (stuckPanelStreak >= 2) {
                                Log.w(TAG, "panel nyangkut terdeteksi di tengah Daily Mission → tutup paksa")
                                hud("🧹 tutup panel nyangkut")
                                closePanels()
                                collapseTopToolbarIfOpen()
                                stuckPanelStreak = 0
                                lastAction = System.currentTimeMillis()
                            }
                            continue
                        }
                        if (hit.first == "resurrect") {
                            resurrectCount++
                            Log.w(TAG, "karakter mati di misi $missionNo (ke-$resurrectCount/$maxResurrectPerMission) -> tap Resurrect (${hit.second.first.toInt()},${hit.second.second.toInt()})")
                            hud("💀 mati → Resurrect")
                            tap(hit.second.first, hit.second.second)
                            delay(D_TRANSPORT)
                            if (resurrectCount >= maxResurrectPerMission) {
                                Log.w(TAG, "mati ${resurrectCount}x di misi $missionNo -> hentikan misi agar tidak death-loop")
                                return false
                            }
                            lastAction = System.currentTimeMillis()
                            earlyCheckDone = false
                            val t = readTracker()
                            val e = t.dailyEntries.firstOrNull { !isSkippedQuest(it) }
                            if (e != null) {
                                tap(e.x, e.y)
                                delay(D_SETTLE)
                                tapFlyWing(2500L)
                            }
                            continue
                        }
                        if (hit.first == "submit") {
                            Log.d(TAG, "dialog Submit muncul (misi $missionNo, ${System.currentTimeMillis() - start}ms)")
                            return true
                        }
                        if (hit.first == "skip") {
                            Log.d(TAG, "cutscene: tap Skip -> (${hit.second.first.toInt()},${hit.second.second.toInt()})")
                            hud("lewati cutscene")
                            tap(hit.second.first, hit.second.second)
                            lastAction = System.currentTimeMillis()
                            earlyCheckDone = false
                            delay(D_SETTLE)
                            continue
                        }
                        if (hit.first.startsWith("interact:")) {
                            val lbl = hit.first.removePrefix("interact:")
                            interactRepeats++
                            if (interactRepeats > INTERACT_MAX_REPEAT) {
                                if (interactRepeats == INTERACT_MAX_REPEAT + 1) {
                                    Log.w(TAG, "tombol interaksi '$lbl' ditekan ${INTERACT_MAX_REPEAT}x tanpa hasil -> berhenti menekannya")
                                    hud("interaksi '$lbl' tak bereaksi")
                                }
                            } else {
                                Log.d(TAG, "tombol interaksi via teks '$lbl' (ke-$interactRepeats) -> tap (${hit.second.first.toInt()},${hit.second.second.toInt()})")
                                hud("interaksi: $lbl")
                                tap(hit.second.first, hit.second.second)
                                lastAction = System.currentTimeMillis()
                                delay(D_SETTLE)
                            }
                            continue
                        }
                        if (hit.first == "pathfinding") {
                            lastAction = System.currentTimeMillis()
                            earlyCheckDone = false
                            hud("misi $missionNo: sedang jalan...")
                            continue
                        }
                        // MISI TIPE HAND OVER (temuan user): NPC minta item diserahkan lewat
                        // tombol hijau berlabel "Hand Over <nama item>".
                        handOverRepeats++
                        if (handOverRepeats > HANDOVER_MAX_REPEAT) {
                            Log.w(TAG, "'${hit.first}' sudah ditekan ${handOverRepeats}x tanpa Submit -> berhenti menekan")
                            hud("misi $missionNo: Hand Over tak bereaksi")
                        } else {
                            Log.d(TAG, "tombol '${hit.first}' -> serahkan item (${hit.second.first.toInt()},${hit.second.second.toInt()})")
                            hud("misi $missionNo: serahkan item")
                            tap(hit.second.first, hit.second.second)
                            lastAction = System.currentTimeMillis()
                            earlyCheckDone = false
                            delay(D_SETTLE)
                        }
                        continue
                    }
                }
            } finally {
                if (ownsShot && !shot.isRecycled) shot.recycle()
            }

            // Tidak ada aksi sekian lama -> cek apakah misi benar-benar maju atau auto-path terputus.
            // Cek dini (25s) cepat memulihkan karakter yang diam pasca Fly Wing tanpa badge continue/auto-fight.
            val now = System.currentTimeMillis()
            val idleMs = now - lastAction
            val shouldNormalCheck = idleMs >= NUDGE_AFTER_MS
            val shouldEarlyCheck = !earlyCheckDone && idleMs >= EARLY_NUDGE_AFTER_MS
            if (nudges < NUDGE_MAX && (shouldNormalCheck || shouldEarlyCheck)) {
                val isEarly = !shouldNormalCheck
                val t = readTracker()
                val hasContinue = hasContinueBadge(t.rawTexts)

                when (decideNudge(isEarly, lastTrackerFp, t.digits, hasContinue, lastAutoFightOn)) {
                    NudgeDecision.CAPTURE_BASELINE -> {
                        Log.d(TAG, "catat baseline tracker tertunda: '${t.digits}'")
                        lastTrackerFp = t.digits
                        earlyCheckDone = false
                        // Beri jeda verifikasi singkat (10s) sebelum cek dini berikutnya.
                        val recheckStart = now - (EARLY_NUDGE_AFTER_MS - BASELINE_RECHECK_MS)
                        if (recheckStart > lastAction) lastAction = recheckStart
                        continue
                    }
                    NudgeDecision.PROGRESS -> {
                        Log.d(TAG, "angka tracker berubah ('$lastTrackerFp' -> '${t.digits}') -> misi maju")
                        lastTrackerFp = t.digits
                        lastAction = now
                        earlyCheckDone = false
                        continue
                    }
                    NudgeDecision.DEFER_TO_NORMAL -> {
                        Log.d(TAG, "cek dini ${EARLY_NUDGE_AFTER_MS / 1000}s ditunda " +
                            "(continue=$hasContinue, autoFight=$lastAutoFightOn) -> tunggu cek normal ${NUDGE_AFTER_MS / 1000}s")
                        earlyCheckDone = true
                        continue
                    }
                    NudgeDecision.NUDGE -> {
                        if (t.digits.isNotEmpty()) lastTrackerFp = t.digits
                        nudges++
                        val e = t.dailyEntries.firstOrNull { !isSkippedQuest(it) }
                        if (e != null) {
                            val kindLabel = if (isEarly) "cek dini ${EARLY_NUDGE_AFTER_MS / 1000}s" else "diam ${NUDGE_AFTER_MS / 1000}s"
                            Log.d(TAG, "$kindLabel -> tap ulang quest (nudge $nudges/$NUDGE_MAX)")
                            hud("misi $missionNo: pancing tujuan berikutnya")
                            tap(e.x, e.y)
                            lastAction = System.currentTimeMillis()
                            earlyCheckDone = false
                            delay(D_SETTLE)

                            val w = findWingDialog()
                            if (w != null && w.kind == WingKind.FLY) {
                                Log.d(TAG, "Fly Wing muncul akibat nudge -> TIDAK dipakai, ditutup")
                                hud("lewati Fly Wing (map terkunci?)")
                                tap(FLY_WING_CLOSE_X * canonW(), FLY_WING_CLOSE_Y * canonH())
                                delay(D_SETTLE)
                            }
                            continue
                        }
                        Log.d(TAG, "nudge $nudges: tidak ada entry [Daily] terlihat")
                        lastAction = System.currentTimeMillis()
                        earlyCheckDone = false
                    }
                }
            }
            val waited = (System.currentTimeMillis() - start) / 1000
            hud("misi $missionNo - menunggu ${waited}s")
        }
        val idleS = (System.currentTimeMillis() - lastAction) / 1000
        val totalS = (System.currentTimeMillis() - start) / 1000
        Log.w(TAG, "TIMEOUT menunggu Submit misi $missionNo " +
            "(${idleS}s tanpa kemajuan, total ${totalS}s)")
        return false
    }

    /**
     * Loop misi. TERMINASI BERBASIS PERILAKU, bukan hitungan 10: kalau wing tidak muncul lagi,
     * berarti tidak ada misi tersisa -> SELESAI, bukan error. Benar baik untuk 10 misi penuh
     * maupun sisa sebagian (mis. sebagian sudah dikerjakan manual).
     */
    private suspend fun runMissionLoop(maxMissions: Int): Int {
        var done = 0
        // Jalur "sudah di lokasi" hanya dicoba SEKALI per run: kalau ternyata memang tidak ada
        // misi berjalan, mengulanginya berarti membakar 5 menit timeout tiap putaran.
        var submitWaitedOnce = false
        // Putaran sebelumnya berakhir dengan Submit yang berhasil? Menentukan seberapa lama
        // Fly Wing ditunggui di awal putaran ini.
        var justSubmitted = false
        while (done < maxMissions) {
            val no = done + 1

            // JALUR CEPAT (permintaan user): sesudah Submit, popup Fly Wing untuk misi
            // berikutnya MUNCUL SENDIRI — terlihat langsung di device pada akhir misi 1.
            // Kalau popupnya sudah ada, seluruh pencarian tracker tidak perlu dijalankan.
            //
            // Cek awalnya TEMPLATE (~30ms), bukan OCR (~1-2 detik): satu-satunya pertanyaan
            // di sini adalah "popupnya ada atau tidak", dan template menjawabnya jauh lebih
            // murah. Latarnya kotak putih solid, jadi SSD-nya stabil — beda dari ikon
            // Carnival yang semi-transparan di atas adegan 3D dan nilainya bergoyang.
            // Sesudah Submit, tunggui popupnya sebentar; di luar itu cukup satu jepretan.
            // Membedakan keduanya penting: menunggu 3 detik di SETIAP putaran akan menambah
            // 3 detik mati pada putaran yang memang tidak akan pernah memunculkan wing.
            val wingWindow = if (justSubmitted) WING_AFTER_SUBMIT_MS else 0L
            justSubmitted = false
            hud("misi $no: cek Fly Wing")
            var flying = false
            if (tapFlyWing(wingWindow)) {
                Log.d(TAG, "popup Fly Wing sudah ada -> langsung terbang, lewati pencarian tracker")
                flying = true
            }

            if (!flying) {
                // TERMINASI BERBASIS PERILAKU: tidak ada entry [Daily] yang memunculkan wing =
                // tidak ada misi papan tersisa = SELESAI, bukan error. Benar untuk 10 misi penuh
                // maupun sisa sebagian (mis. sebagian sudah dikerjakan manual).
                hud("misi $no: pilih quest")
                var selected = selectMissionBoardQuest()
                if (!selected && lastScanDailySeen == 0) {
                    // Kemungkinan panel promo (Companion Special Pack / Chat) terbuka dan
                    // menutupi quest tracker; tutup paksa sekali lalu coba pilih quest lagi.
                    Log.d(TAG, "tracker kosong -> tutup panel/toolbar tak terduga lalu cek ulang quest")
                    closePanels()
                    collapseTopToolbarIfOpen()
                    delay(D_SETTLE)
                    selected = selectMissionBoardQuest()
                }
                if (!selected) {
                    // Tidak ada entry yang memunculkan Fly Wing. Itu BELUM tentu berarti misi
                    // habis: wing hanya muncul kalau perlu berpindah map, sedangkan misi yang
                    // karakternya SUDAH di lokasi (terlihat di tracker sebagai "Distance to
                    // target: 19 m", kill 8/10) tidak memunculkannya sama sekali.
                    //
                    // Jadi sebelum menyerah, tunggu Submit sekali untuk quest yang sedang
                    // terpilih. Kalau memang tidak ada misi berjalan, timeout yang menutupnya.
                    // ...TAPI kalau di seluruh penyisiran TIDAK ADA SATU PUN entry [Daily],
                    // tidak ada misi yang bisa sedang berjalan, jadi tidak ada yang perlu
                    // ditunggu. Terukur di device (run 18:03): tracker hanya berisi [Side],
                    // dan menunggu Submit tetap dijalankan sampai pagar 25 menit — 25 menit
                    // untuk misi yang memang tidak ada.
                    if (lastScanDailySeen == 0) {
                        Log.d(TAG, "tidak ada entry [Daily] sama sekali di tracker -> " +
                            "tidak ada misi berjalan, tidak perlu menunggu Submit")
                        return done
                    }
                    if (done == 0 || !submitWaitedOnce) {
                        submitWaitedOnce = true
                        Log.d(TAG, "tidak ada wing -> mungkin misi sudah berjalan di lokasi, tunggu Submit")
                        hud("misi $no: sudah di lokasi?")
                        if (waitForSubmit(no)) {
                            hud("misi $no: Submit")
                            if (tapModalButtonReliable("submit", 0.30f, 0.95f, 0.30f, 0.70f, "Submit")) {
                                done++; markActivity()
                                Log.d(TAG, "misi $no SELESAI via jalur sudah-di-lokasi (total $done)")
                                justSubmitted = true
                                continue
                            }
                        }
                    }
                    Log.d(TAG, "tidak ada misi Mission Board tersisa -> SELESAI ($done misi)")
                    return done
                }
                if (!flyWingTapped) {
                    hud("misi $no: Fly Wing")
                    // Gagal menekan Fly Wing BUKAN alasan membatalkan seluruh daily.
                    //
                    // Versi sebelumnya membatalkan di sini, dengan anggapan "dialognya baru
                    // saja dipastikan ada, jadi gagal berarti benar-benar tak terduga".
                    // Anggapan itu salah dua kali: popupnya bisa menutup diri, DAN misi yang
                    // sasarannya di map yang sama memang tidak butuh terbang sama sekali
                    // (terukur: "54 Jokers, Distance to target: 63 m" — karakter sudah di
                    // Clock Tower, tinggal jalan kaki).
                    //
                    // Quest-nya sendiri SUDAH terpilih oleh tap sebelumnya, jadi auto-path
                    // kemungkinan besar sudah berjalan. Melanjutkan ke waitForSubmit jauh
                    // lebih baik: kalau memang macet, timeout menganggur yang menutupnya —
                    // satu misi, bukan sembilan misi sisanya.
                    if (!tapFlyWing()) {
                        Log.w(TAG, "Fly Wing tak bisa ditekan misi $no -> lanjut tanpa terbang " +
                            "(sasaran mungkin di map yang sama)")
                        hud("misi $no: tanpa Fly Wing, jalan kaki")
                    }
                }
            }
            delay(D_TRANSPORT)

            if (!waitForSubmit(no)) { abort("timeout menunggu Submit misi $no"); return done }

            hud("misi $no: Submit")
            if (!tapModalButtonReliable("submit", 0.30f, 0.95f, 0.30f, 0.70f, "Submit")) {
                abort("Submit tak bisa di-tap misi $no"); return done
            }

            done++
            markActivity()
            Log.d(TAG, "misi $no SELESAI (total $done)")
            // TIDAK ADA delay(D_NAV) di sini lagi. Tawaran Fly Wing untuk misi berikutnya
            // muncul TEPAT sesudah Submit, dan umurnya pendek — tidur buta 2 detik dulu bisa
            // melewatinya utuh. Poll di awal putaran berikutnya yang menjadi penantiannya,
            // dan poll itu bereaksi begitu popupnya ada, bukan sesudah waktu habis.
            justSubmitted = true
        }
        Log.d(TAG, "batas maxMissions=$maxMissions tercapai")
        return done
    }

    /** Batal bersih: tutup panel yang terlanjur terbuka supaya tidak memicu PANEL_STUCK nanti. */
    private suspend fun abort(reason: String): Boolean {
        Log.w(TAG, "BATAL: $reason")
        hud("⚠ daily mission batal: $reason")
        closePanels()
        return false
    }

    /**
     * Navigasi Carnival → Mission Board → Go Now → Accept All, lalu tutup panel.
     * Dipisah dari run() supaya bisa diuji sendiri dengan maxMissions = 0.
     */
    /**
     * Carnival -> Mission Board -> Go Now.
     *
     * Dipakai DUA KALI dalam satu siklus misi, dan itu bukan pemborosan: langkah yang sama
     * yang di awal membuka daftar misi, juga yang MEMULAI misi setelah Butterfly Wing
     * mendaratkan karakter (temuan user). Wing mengantar ke PAPANNYA, bukan ke sasaran misi.
     *
     * Pita Go Now sengaja turun sampai 0.95, MELEWATI CHAT_TOP_FRAC: tombolnya ada di
     * y=0.839 (terukur di device), dan saat panel modal terbuka chat justru tertutup panel —
     * jadi pengecualian chat tidak berlaku di konteks ini. Uji pertama gagal persis karena
     * pita 0.45..0.78 memotong tombolnya.
     */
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
        if (tapTemplate("map_icons/carnival.png", "Carnival", CARNIVAL_RECT, tries, CARNIVAL_TEMPLATE_THRESHOLD)) return true

        Log.d(TAG, "template Carnival gagal -> jaring pengaman: cari teks 'Carnival'")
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

    private suspend fun openCarnival(tries: Int): Boolean {
        if (isCarnivalOpen()) return true
        if (findAndTapCarnival(1)) {
            delay(D_NAV)
            if (isCarnivalOpen()) return true
        }

        // Toolbar kanan-atas bisa sedang terlipat (terukur di device: Carnival tersembunyi
        // di balik tombol poring biru (1043,46)). Buka lalu pastikan panel Carnival benar-benar terbuka.
        Log.d(TAG, "Carnival belum terbuka -> coba buka toolbar kanan-atas")
        hud("📂 buka toolbar menu")
        val s = captureRetry()
        val w = s?.width?.toFloat() ?: canonW()
        val h = s?.height?.toFloat() ?: canonH()
        s?.recycle()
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
        if (tapTemplate("map_icons/mission_board.png", "Mission Board",
                MISSION_BOARD_RECT, tries, MISSION_BOARD_THRESHOLD)) return true
        // Jaring pengaman OCR: cari label "Mission Board" di dalam panel Carnival lalu tap ikon di atasnya.
        val pos = findTextBox("mission board", 0.62f, 0.82f, 0.40f) ?: return false
        val ty = pos.second - MB_LABEL_TO_ICON_DY
        Log.d(TAG, "teks 'Mission Board' di (${pos.first.toInt()},${pos.second.toInt()}) -> tap ikon (${pos.first.toInt()},${ty.toInt()})")
        tap(pos.first, ty)
        return true
    }

    // Hasil openMissionBoardGoNow: GAGAL, LANGSUNG (di dalam kota), atau TERBANG (pakai Butterfly Wing).
    private enum class GoNowResult { FAILED, IN_TOWN, FLEW_BUTTERFLY }

    private suspend fun openMissionBoardGoNow(tries: Int = 1): GoNowResult {
        var mbTapped = false
        for (attempt in 1..2) {
            hud("🎪 buka Carnival")
            if (!openCarnival(tries)) {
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
        if (!tapTextButton("go now", 0.45f, 0.95f)) {
            Log.w(TAG, "tombol Go Now tak ketemu"); return GoNowResult.FAILED
        }
        delay(D_NAV)

        // Di LUAR kota, Go Now memunculkan dialog Butterfly Wing untuk mengantar ke kota/papan
        // (koreksi user). Di dalam kota dialog ini tidak muncul, jadi tidak ketemu BUKAN
        // kegagalan.
        if (tapWing(WingKind.BUTTERFLY)) {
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
            when (decideTransportWait(sawLoading, hudStreak, elapsed)) {
                TransportWait.READY -> {
                    Log.d(TAG, "loading sesudah Butterfly Wing selesai (${elapsed}ms sejak Confirm)")
                    return
                }
                TransportWait.GIVE_UP -> {
                    Log.w(TAG, "tunggu loading berhenti di ${elapsed}ms (loading terlihat=$sawLoading) -> tetap coba Go Now")
                    return
                }
                TransportWait.WAIT -> delay(TRANSPORT_POLL_MS)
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
            isBoardAllDone(joined)) {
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
                    if (isBoardAllDone(joined)) {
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

    private suspend fun openAndAcceptMissions(): Boolean {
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
     * @param maxMissions batas ATAS pengaman; 0 = hanya navigasi + Accept All (untuk pengetesan).
     *   Terminasi sebenarnya BERBASIS PERILAKU, bukan hitungan — lihat runMissionLoop.
     * @return true kalau selesai tanpa error.
     */
    /**
     * Apakah SEMUA misi harian sudah selesai? Dibaca dari centang hijau di ikon Mission
     * Board (permintaan user: bot memeriksa sendiri, bukan lewat tombol manual).
     *
     * Mengembalikan false kalau tidak bisa dipastikan — mis. panel Carnival gagal dibuka.
     * Sengaja begitu: menganggap "belum selesai" hanya berisiko satu run yang berakhir
     * dengan "tidak ada misi tersisa", sedangkan menganggap "sudah selesai" secara keliru
     * berarti misi hari itu dilewati diam-diam.
     */
    // Sisa misi menurut hitungan "(6/10)" di ikon Mission Board. -1 = belum/tidak terbaca.
    @Volatile private var remainingFromCounter = -1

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
     * Baca "(6/10)" jadi sisa misi. -1 kalau tidak masuk akal.
     *
     * Sanity check-nya bukan formalitas: OCR pada teks sekecil ini gampang menyisipkan atau
     * menghilangkan digit ("6/10" -> "6110"), dan angka sisa yang salah langsung menentukan
     * berapa misi yang dikerjakan hari itu.
     */
    private fun parseRemaining(counter: String?): Int {
        if (counter == null) return -1
        val m = Regex("""(\d{1,2})\s*/\s*(\d{1,2})""").find(counter) ?: return -1
        val done = m.groupValues[1].toIntOrNull() ?: return -1
        val total = m.groupValues[2].toIntOrNull() ?: return -1
        if (total !in 1..20 || done !in 0..total) return -1
        return total - done
    }

    private data class BoardStatus(
        val panelOpen: Boolean,     // panel Carnival benar-benar terbuka
        val checkmark: Boolean,     // centang hijau terlihat
        val counter: String?        // hitungan "x/10" kalau masih ada misi tersisa
    )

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

        val tmpl = getTemplate("map_icons/mission_board_done.png")
        val check = if (tmpl == null) null else withContext(Dispatchers.Default) {
            findTemplate(screen, tmpl, MB_DONE_RECT, MB_DONE_THRESHOLD)
        }

        var panelOpen = false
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
        return BoardStatus(panelOpen, check != null, counter)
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
    suspend fun dailyMissionsDone(): Boolean {
        hud("🎪 cek status daily")
        if (!openCarnival(3)) {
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

    /**
     * @param skipNav lewati navigasi Carnival -> Mission Board -> Go Now -> Accept All dan
     *   langsung ke loop misi. ALAT UJI: misi hari ini biasanya sudah ter-accept, dan bagian
     *   yang masih disetel ada di tracker ke bawah — melewati navigasi memangkas ~60 detik
     *   per percobaan. Jangan dipakai di jalur normal: kalau misi belum di-accept, tracker
     *   tidak akan berisi apa pun.
     */
    data class DailyMissionResult(
        val completed: Int,
        val target: Int,
        val hitBlocker: Boolean
    )

    suspend fun run(maxMissions: Int = 10, skipNav: Boolean = false): DailyMissionResult {
        Log.d(TAG, "=== DAILY MISSION mulai (maxMissions=$maxMissions skipNav=$skipNav) ===")
        hud("🎯 daily mission mulai")
        if (!skipNav) {
            if (!openAndAcceptMissions()) return DailyMissionResult(0, maxMissions, hitBlocker = true)
        } else {
            Log.d(TAG, "skipNav: langsung ke loop misi, navigasi papan dilewati")
        }
        if (maxMissions <= 0) {
            Log.d(TAG, "maxMissions=0 → berhenti setelah Accept All (mode uji navigasi)")
            hud("✅ navigasi OK (mode uji)")
            return DailyMissionResult(0, 0, hitBlocker = false)
        }
        var done = 0
        try {
            done = runMissionLoop(maxMissions)
        } finally {
            // 1. Terima popup bonus pasca semua daily selesai (mis. "Sell fishing yield").
            if (done > 0) acceptBonusQuestIfAny()
            // 2. Matikan auto-fight sebelum kembali ke tugas selanjutnya (gardening) —
            //    tetap dijalankan di finally agar misi kill yang batal/timeout tidak
            //    meninggalkan auto-fight menyala saat navigasi balik ke kebun.
            turnOffAutoFightIfOn()
            // 3. Lipat toolbar kanan atas jika masih terbuka agar tidak menutupi tombol Gardening.
            collapseTopToolbarIfOpen()
        }
        // Sebut "$done dari $maxMissions": pesan lama ("selesai: 1 misi") terbaca seperti
        // KEBERHASILAN padahal bisa jadi hasil pembatalan di misi kedua — user membacanya
        // persis begitu dan mengira misinya salah dianggap tuntas.
        Log.d(TAG, "=== DAILY MISSION berakhir: $done dari $maxMissions misi ===")
        hud("daily mission: $done/$maxMissions misi")
        return DailyMissionResult(done, maxMissions, hitBlocker = done < maxMissions)
    }

    /**
     * Lipat toolbar kanan atas jika masih terbuka di HUD_MAIN setelah rangkaian daily selesai,
     * agar tidak menutupi tombol/orb Gardening saat kembali ke kebun.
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
            Log.d(TAG, "Toolbar kanan atas masih terbuka pasca daily → tap toggle untuk melipat")
            tap(w * UiScreenGraph.TOP_TOOLBAR_TOGGLE_FX, h * UiScreenGraph.TOP_TOOLBAR_TOGGLE_FY)
            delay(800)
        }
    }
}
