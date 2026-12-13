package com.roxgarden.daily

import android.graphics.Bitmap
import android.util.Log
import com.roxgarden.ocr.OcrProcessor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import com.roxgarden.core.UiScreenGraph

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

        // (Ambang SSD TEMPLATE_THRESHOLD pindah ke DailyMissionVision — nilai tidak berubah.)

        // (Pita pencarian Carnival/Mission Board + ambang + fallback koordinat sudah pindah
        // ke MissionBoardNavigator — lihat companion object-nya; nilai TIDAK berubah.)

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
        // (SKIP_Y_MAX / SKIP_X_MIN pindah ke DailyMissionVision — nilai tidak berubah.)

        // Berapa kali mencoba menemukan dialog BUTTERFLY Wing. Fly Wing tidak lagi lewat
        // sini — jalur cepatnya ada di tapFlyWing() yang berbasis template, bukan OCR.
        // Bukan 1: wingVisible() dan tapTextButton("use") memotret layar MASING-MASING, jadi
        // ada jeda ~1 detik di antaranya dan popup bisa berubah persis di celah itu — terlihat
        // di log sebagai "wing muncul" lalu "use tidak ketemu" satu detik berikutnya.
        private const val WING_FIND_TRIES = 3
        private const val D_TRANSPORT = MissionBoardNavigator.D_TRANSPORT
        private const val TRANSPORT_START_MAX_MS = 15_000L
        private const val TRANSPORT_LOAD_MAX_MS = 45_000L
        private const val TRANSPORT_HUD_STREAK = 2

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

        // (TEMPLATE_RETRY_MS pindah ke DailyMissionVision — nilai tidak berubah.)
        // (NAV_TRIES_AFTER_TRANSPORT sudah pindah ke MissionBoardNavigator — nilai tidak berubah.)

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

        // (MB_DONE_RECT / MB_DONE_THRESHOLD / MB_COUNT_RECT sudah pindah ke
        // MissionBoardNavigator — nilai tidak berubah; debugRegions() mengambilnya dari sana.)

        // Tombol X popup Fly Wing, terukur di frame kanonik ~(935,250).
        private const val FLY_WING_CLOSE_X = 0.730f
        private const val FLY_WING_CLOSE_Y = 0.347f

        private const val D_NAV = 2000L      // jeda antar langkah navigasi panel
        private const val D_SETTLE = 1200L   // jeda setelah tap tombol teks

        // Chat ada di dasar layar dan bisa memuat kata apa saja — SEMUA pencarian teks
        // wajib mengecualikan pita ini, kalau tidak "use" di chat bisa memicu tap nyasar.
        // (CHAT_TOP_FRAC pindah ke DailyMissionVision — nilai tidak berubah.)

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
        // (INTERACT_BTN_X / INTERACT_BTN_Y / INTERACT_LABEL_RECT pindah ke
        // DailyMissionVision — nilai tidak berubah.)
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
        // (HANDOVER_X_MIN pindah ke DailyMissionVision — nilai tidak berubah.)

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
        // (MODAL_TAP_MAX_TRIES / MODAL_TAP_SETTLE_MS / MODAL_DISMISS_DIFF pindah ke
        // DailyMissionVision — nilai tidak berubah.)

        // Pita tombol "Accept" pada popup bonus pasca 10/10 (mis. "Sell fishing yield").
        // Terukur di posisi yang sama dengan Submit: ~(655,558) kanonik (0.51, 0.775).
        // (BONUS_ACCEPT_* pindah ke DailyMissionVision — nilai tidak berubah.)

        // Tombol Auto-Fight (pedang silang + label "auto") di bawah-tengah, ~(820,547) kanonik.
        // Terukur langsung di Kokomo Beach (1280×720) pada kotak (800..840, 525..565):
        //   ON  (biru terang menyala): Avg RGB=(146.5, 194.2, 238.5), piksel B>160&G>130 = 411/441 (93%)
        //   OFF (gelap redup)        : Avg RGB=( 90.2, 118.7, 127.3), piksel B>160&G>130 = 145/441 (33%)
        // Ambang 0.65 berada lebar di tengah kedua kelompok. WAJIB dicek sebelum di-tap supaya
        // tidak malah MENYALAKAN auto-fight ketika misi terakhir bukan tipe kill.
        // (AUTO_FIGHT_* pindah ke DailyMissionVision — nilai tidak berubah.)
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
        Triple("dm_carnival", "Carnival", MissionBoardNavigator.CARNIVAL_RECT),
        Triple("dm_board", "Mission Board", MissionBoardNavigator.MISSION_BOARD_RECT),
        Triple("dm_done", "Centang selesai", MissionBoardNavigator.MB_DONE_RECT),
        Triple("dm_count", "Hitungan x/10", MissionBoardNavigator.MB_COUNT_RECT),
        Triple("dm_flywing", "Fly Wing", FLY_WING_RECT),
        Triple("dm_hand", "Tombol interaksi", INTERACT_HAND_RECT),
        Triple("dm_tracker", "Pita tracker quest",
            floatArrayOf(TRACKER_X_MIN, TRACKER_Y_MIN, TRACKER_X_MAX, TRACKER_Y_MAX))
    )

    // Lapisan vision/capture/template/OCR/modal-tap pindah ke DailyMissionVision (apa
    // adanya, tanpa perubahan algoritma/koordinat/threshold/log). Delegate di bawah
    // menjaga SEMUA pemanggil di file ini tetap tanpa perubahan.
    private val vision: DailyMissionVision by lazy {
        DailyMissionVision(capture, tap, swipe, ocrProvider, loadAsset, hud, markRegion)
    }

    private fun getTemplate(path: String): Bitmap? = vision.getTemplate(path)

    private suspend fun captureRetry(): Bitmap? = vision.captureRetry()

    private suspend fun captureStable(maxWaitMs: Long = 1800L): Bitmap? = vision.captureStable(maxWaitMs)

    private fun findTemplate(
        screen: Bitmap, tmpl: Bitmap, rectFrac: FloatArray? = null,
        threshold: Double = DailyMissionVision.TEMPLATE_THRESHOLD
    ): Pair<Float, Float>? = vision.findTemplate(screen, tmpl, rectFrac, threshold)

    private suspend fun tapTemplate(
        assetPath: String, label: String, rectFrac: FloatArray? = null, tries: Int = 1,
        threshold: Double = DailyMissionVision.TEMPLATE_THRESHOLD
    ): Boolean = vision.tapTemplate(assetPath, label, rectFrac, tries, threshold)

    private suspend fun locateTemplate(
        assetPath: String, label: String, rectFrac: FloatArray? = null,
        threshold: Double = DailyMissionVision.TEMPLATE_THRESHOLD
    ): Pair<Float, Float>? = vision.locateTemplate(assetPath, label, rectFrac, threshold)

    // Normalisasi teks OCR: huruf/angka saja, lowercase. "Go Now" → "gonow".
    private fun norm(s: String) = DailyMissionVision.norm(s)

    private suspend fun findSubmitOrHandOver(preCaptured: Bitmap? = null): Pair<String, Pair<Float, Float>>? =
        vision.findSubmitOrHandOver(preCaptured)

    private suspend fun findTextBox(
        needle: String,
        minYFrac: Float = 0f,
        maxYFrac: Float = DailyMissionVision.CHAT_TOP_FRAC,
        minXFrac: Float = 0f
    ): Pair<Float, Float>? = vision.findTextBox(needle, minYFrac, maxYFrac, minXFrac)

    private suspend fun tapTextButton(
        needle: String,
        minYFrac: Float = 0f,
        maxYFrac: Float = DailyMissionVision.CHAT_TOP_FRAC,
        minXFrac: Float = 0f
    ): Boolean = vision.tapTextButton(needle, minYFrac, maxYFrac, minXFrac)

    private suspend fun tapModalButtonReliable(
        needle: String,
        minYFrac: Float,
        maxYFrac: Float,
        minXFrac: Float = 0f,
        maxXFrac: Float = 1f,
        label: String = needle
    ): Boolean = vision.tapModalButtonReliable(needle, minYFrac, maxYFrac, minXFrac, maxXFrac, label)

    private suspend fun acceptBonusQuestIfAny() = vision.acceptBonusQuestIfAny()

    private fun autoFightCyanRatio(screen: Bitmap): Float = vision.autoFightCyanRatio(screen)

    private suspend fun turnOffAutoFightIfOn() = vision.turnOffAutoFightIfOn()

    private suspend fun swipeFrac(x1: Float, y1: Float, x2: Float, y2: Float, dur: Long) =
        vision.swipeFrac(x1, y1, x2, y2, dur)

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
    // memotret ulang. Diisi tiap findAnyTextIn/findTextBox berjalan. Disimpan di vision
    // supaya canonW()/canonH() tetap sinkron dengan pemegang state-nya.
    private fun canonW() = vision.lastW
    private fun canonH() = vision.lastH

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
        vision.lastW = w; vision.lastH = h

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
        val pos = findTextBox("skip", 0f, DailyMissionVision.SKIP_Y_MAX, DailyMissionVision.SKIP_X_MIN) ?: return false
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
    private val MAX_RESURRECT_PER_MISSION = 2

    // State loop waitForSubmit. lastTrackerFp / lastAction / earlyCheckDone / stuckPanelStreak
    // dimutasi antar-iterasi; helper mengembalikan nilai baru untuk yang lain.
    private class SubmitWaitState(
        val start: Long,
        var lastAction: Long,
        var nudges: Int,
        var lastTrackerFp: String,
        var earlyCheckDone: Boolean,
        var lastAutoFightOn: Boolean,
        var resurrectCount: Int,
        var stuckPanelStreak: Int
    )

    // Hasil satu iterasi poll: tidak ada hit OCR (lanjut ke nudge), aksi ditangani (continue), hentikan misi (false), atau Submit muncul (true).
    private enum class SubmitIteration { NONE, CONTINUE, STOP_MISSION, SUBMIT }

    private suspend fun waitForSubmit(missionNo: Int): Boolean {
        interactRepeats = 0
        handOverRepeats = 0
        val start = System.currentTimeMillis()
        // Sidik teks tracker awal untuk baseline, agar transisi "" -> "angka" tidak salah
        // dianggap kemajuan saat pengecekan mandek pertama kali berjalan.
        val initTracker = readTracker()
        val lastTrackerFp = initTracker.digits
        if (lastTrackerFp.isNotEmpty()) {
            Log.d(TAG, "baseline tracker awal misi $missionNo: '$lastTrackerFp'")
        }
        val st = SubmitWaitState(
            start = start,
            lastAction = start,
            nudges = 0,
            lastTrackerFp = lastTrackerFp,
            earlyCheckDone = false,
            lastAutoFightOn = false,
            resurrectCount = 0,
            stuckPanelStreak = 0
        )
        // lastAction diperbarui setiap ada BUKTI kemajuan (sidik tracker berubah, Fly Wing
        // ditekan, tombol interaksi ditekan, cutscene dilewati) — jadi hitungannya adalah
        // "sudah berapa lama TIDAK ada kemajuan", bukan "sudah berapa lama misi berjalan".
        while (System.currentTimeMillis() - st.lastAction < SUBMIT_TIMEOUT_MS &&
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
                st.lastAutoFightOn = autoFightCyanRatio(shot) >= DailyMissionVision.AUTO_FIGHT_CYAN_RATIO

                // 2. FLY WING DI TENGAH MISI (dicek langsung di frame yang sama, 0ms capture).
                if (tryTapMidMissionFlyWing(shot, st)) continue

                // 3. TOMBOL INTERAKSI (template ikon tangan, dicek langsung di frame yang sama).
                if (tryTapInteractHand(shot, st)) continue

                // 4. OCR tunggal di frame yang sama: Submit / Hand Over / Skip / Interact verb / Pathfinding.
                when (tryHandleSubmitOcr(shot, st, missionNo)) {
                    SubmitIteration.NONE -> Unit
                    SubmitIteration.CONTINUE -> continue
                    SubmitIteration.STOP_MISSION -> return false
                    SubmitIteration.SUBMIT -> return true
                }
            } finally {
                if (ownsShot && !shot.isRecycled) shot.recycle()
            }

            // Tidak ada aksi sekian lama -> cek apakah misi benar-benar maju atau auto-path terputus.
            if (evaluateMissionNudge(st, missionNo)) continue
            val waited = (System.currentTimeMillis() - start) / 1000
            hud("misi $missionNo - menunggu ${waited}s") // iterasi tanpa aksi
        }
        val idleS = (System.currentTimeMillis() - st.lastAction) / 1000
        val totalS = (System.currentTimeMillis() - start) / 1000
        Log.w(TAG, "TIMEOUT menunggu Submit misi $missionNo " +
            "(${idleS}s tanpa kemajuan, total ${totalS}s)")
        return false
    }

    // 2. Fly Wing di tengah misi. True = aksi dilakukan, pemanggil lanjut ke iterasi berikutnya.
    private suspend fun tryTapMidMissionFlyWing(shot: Bitmap, st: SubmitWaitState): Boolean {
        val flyTmpl = getTemplate("map_icons/fly_wing.png")
        val flyPos = if (flyTmpl == null) null else withContext(Dispatchers.Default) {
            findTemplate(shot, flyTmpl, FLY_WING_RECT, FLY_WING_THRESHOLD)
        }
        if (flyPos == null) return false
        Log.d(TAG, "Fly Wing di tengah misi -> tap Use (${flyUseX.toInt()},${flyUseY.toInt()})")
        hud("🪽 terbang ke titik berikutnya")
        tap(flyUseX, flyUseY)
        st.lastAction = System.currentTimeMillis()
        st.earlyCheckDone = false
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
        return true
    }

    // 3. Tombol interaksi (template ikon tangan). True = aksi dilakukan, pemanggil lanjut.
    private suspend fun tryTapInteractHand(shot: Bitmap, st: SubmitWaitState): Boolean {
        val handTmpl = getTemplate("map_icons/interact_hand.png")
        val btn = if (handTmpl == null) null else withContext(Dispatchers.Default) {
            findTemplate(shot, handTmpl, INTERACT_HAND_RECT, INTERACT_HAND_THRESHOLD)
        }
        if (btn == null) return false
        interactRepeats++
        if (interactRepeats > INTERACT_MAX_REPEAT) {
            if (interactRepeats == INTERACT_MAX_REPEAT + 1) {
                Log.w(TAG, "tombol interaksi ditekan ${INTERACT_MAX_REPEAT}x tanpa hasil -> berhenti menekannya")
                hud("interaksi tak bereaksi, berhenti menekan")
            }
            return false
        }
        Log.d(TAG, "tombol interaksi (ke-$interactRepeats) -> tap (${btn.first.toInt()},${btn.second.toInt()})")
        hud("interaksi objek misi")
        tap(btn.first, btn.second)
        st.lastAction = System.currentTimeMillis()
        st.earlyCheckDone = false
        delay(D_SETTLE)
        return true
    }

    // 4. OCR tunggal di frame yang sama: Submit / Hand Over / Skip / Interact verb / Pathfinding.
    private suspend fun tryHandleSubmitOcr(
        shot: Bitmap,
        st: SubmitWaitState,
        missionNo: Int
    ): SubmitIteration {
        val hit = findSubmitOrHandOver(shot) ?: run {
            st.stuckPanelStreak = 0
            return SubmitIteration.NONE
        }
        if (hit.first != "stuck_panel") st.stuckPanelStreak = 0
        if (hit.first == "stuck_panel") {
            st.stuckPanelStreak++
            if (st.stuckPanelStreak >= 2) {
                Log.w(TAG, "panel nyangkut terdeteksi di tengah Daily Mission → tutup paksa")
                hud("🧹 tutup panel nyangkut")
                closePanels()
                collapseTopToolbarIfOpen()
                st.stuckPanelStreak = 0
                st.lastAction = System.currentTimeMillis()
            }
            return SubmitIteration.CONTINUE
        }
        if (hit.first == "resurrect") {
            st.resurrectCount++
            Log.w(TAG, "karakter mati di misi $missionNo (ke-${st.resurrectCount}/$MAX_RESURRECT_PER_MISSION) -> tap Resurrect (${hit.second.first.toInt()},${hit.second.second.toInt()})")
            hud("💀 mati → Resurrect")
            tap(hit.second.first, hit.second.second)
            delay(D_TRANSPORT)
            if (st.resurrectCount >= MAX_RESURRECT_PER_MISSION) {
                Log.w(TAG, "mati ${st.resurrectCount}x di misi $missionNo -> hentikan misi agar tidak death-loop")
                return SubmitIteration.STOP_MISSION
            }
            st.lastAction = System.currentTimeMillis()
            st.earlyCheckDone = false
            val t = readTracker()
            val e = t.dailyEntries.firstOrNull { !isSkippedQuest(it) }
            if (e != null) {
                tap(e.x, e.y)
                delay(D_SETTLE)
                tapFlyWing(2500L)
            }
            return SubmitIteration.CONTINUE
        }
        if (hit.first == "submit") {
            Log.d(TAG, "dialog Submit muncul (misi $missionNo, ${System.currentTimeMillis() - st.start}ms)")
            return SubmitIteration.SUBMIT
        }
        if (hit.first == "skip") {
            Log.d(TAG, "cutscene: tap Skip -> (${hit.second.first.toInt()},${hit.second.second.toInt()})")
            hud("lewati cutscene")
            tap(hit.second.first, hit.second.second)
            st.lastAction = System.currentTimeMillis()
            st.earlyCheckDone = false
            delay(D_SETTLE)
            return SubmitIteration.CONTINUE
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
                st.lastAction = System.currentTimeMillis()
                delay(D_SETTLE)
            }
            return SubmitIteration.CONTINUE
        }
        if (hit.first == "pathfinding") {
            st.lastAction = System.currentTimeMillis()
            st.earlyCheckDone = false
            hud("misi $missionNo: sedang jalan...")
            return SubmitIteration.CONTINUE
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
            st.lastAction = System.currentTimeMillis()
            st.earlyCheckDone = false
            delay(D_SETTLE)
        }
        return SubmitIteration.CONTINUE
    }

    // Cek dini (25s) cepat memulihkan karakter yang diam pasca Fly Wing tanpa badge continue/auto-fight.
    // True = ada aksi nudge/baseline/progress, pemanggil lanjut ke iterasi berikutnya.
    private suspend fun evaluateMissionNudge(st: SubmitWaitState, missionNo: Int): Boolean {
        val now = System.currentTimeMillis()
        val idleMs = now - st.lastAction
        val shouldNormalCheck = idleMs >= NUDGE_AFTER_MS
        val shouldEarlyCheck = !st.earlyCheckDone && idleMs >= EARLY_NUDGE_AFTER_MS
        if (st.nudges >= NUDGE_MAX || !(shouldNormalCheck || shouldEarlyCheck)) return false

        val isEarly = !shouldNormalCheck
        val t = readTracker()
        val hasContinue = hasContinueBadge(t.rawTexts)

        when (decideNudge(isEarly, st.lastTrackerFp, t.digits, hasContinue, st.lastAutoFightOn)) {
            NudgeDecision.CAPTURE_BASELINE -> {
                Log.d(TAG, "catat baseline tracker tertunda: '${t.digits}'")
                st.lastTrackerFp = t.digits
                st.earlyCheckDone = false
                // Beri jeda verifikasi singkat (10s) sebelum cek dini berikutnya.
                val recheckStart = now - (EARLY_NUDGE_AFTER_MS - BASELINE_RECHECK_MS)
                if (recheckStart > st.lastAction) st.lastAction = recheckStart
                return true
            }
            NudgeDecision.PROGRESS -> {
                Log.d(TAG, "angka tracker berubah ('${st.lastTrackerFp}' -> '${t.digits}') -> misi maju")
                st.lastTrackerFp = t.digits
                st.lastAction = now
                st.earlyCheckDone = false
                return true
            }
            NudgeDecision.DEFER_TO_NORMAL -> {
                Log.d(TAG, "cek dini ${EARLY_NUDGE_AFTER_MS / 1000}s ditunda " +
                    "(continue=$hasContinue, autoFight=${st.lastAutoFightOn}) -> tunggu cek normal ${NUDGE_AFTER_MS / 1000}s")
                st.earlyCheckDone = true
                return true
            }
            NudgeDecision.NUDGE -> {
                if (t.digits.isNotEmpty()) st.lastTrackerFp = t.digits
                st.nudges++
                val e = t.dailyEntries.firstOrNull { !isSkippedQuest(it) }
                if (e != null) {
                    val kindLabel = if (isEarly) "cek dini ${EARLY_NUDGE_AFTER_MS / 1000}s" else "diam ${NUDGE_AFTER_MS / 1000}s"
                    Log.d(TAG, "$kindLabel -> tap ulang quest (nudge ${st.nudges}/$NUDGE_MAX)")
                    hud("misi $missionNo: pancing tujuan berikutnya")
                    tap(e.x, e.y)
                    st.lastAction = System.currentTimeMillis()
                    st.earlyCheckDone = false
                    delay(D_SETTLE)

                    val w = findWingDialog()
                    if (w != null && w.kind == WingKind.FLY) {
                        Log.d(TAG, "Fly Wing muncul akibat nudge -> TIDAK dipakai, ditutup")
                        hud("lewati Fly Wing (map terkunci?)")
                        tap(FLY_WING_CLOSE_X * canonW(), FLY_WING_CLOSE_Y * canonH())
                        delay(D_SETTLE)
                    }
                    return true
                }
                Log.d(TAG, "nudge ${st.nudges}: tidak ada entry [Daily] terlihat")
                st.lastAction = System.currentTimeMillis()
                st.earlyCheckDone = false
            }
        }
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
        var wingWindow = 0L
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
                                wingWindow = WING_AFTER_SUBMIT_MS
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
            wingWindow = WING_AFTER_SUBMIT_MS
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

    private val boardNavigator: MissionBoardNavigator by lazy {
        MissionBoardNavigator(
            captureRetry = { captureRetry() },
            captureStable = { captureStable() },
            tap = { x, y -> tap(x, y) },
            ocrProvider = ocrProvider,
            hud = hud,
            closePanels = closePanels,
            markRegion = markRegion,
            getTemplate = { path -> getTemplate(path) },
            findTemplate = { screen, tmpl, rect, thr -> findTemplate(screen, tmpl, rect, thr) },
            tapTemplate = { assetPath, label, rect, tries, thr -> tapTemplate(assetPath, label, rect, tries, thr) },
            findTextBox = { needle, yMin, yMax, xMin -> findTextBox(needle, yMin, yMax, xMin) },
            tapTextButton = { needle, yMin, yMax, xMin -> tapTextButton(needle, yMin, yMax, xMin) },
            tapButterflyWing = { tapWing(WingKind.BUTTERFLY) },
            abort = { reason -> abort(reason) },
            collapseTopToolbarIfOpen = { collapseTopToolbarIfOpen() },
            canonW = { canonW() },
            canonH = { canonH() }
        )
    }

    fun missionsRemaining(fallback: Int = 10): Int = boardNavigator.missionsRemaining(fallback)

    suspend fun dailyMissionsDone(): Boolean = boardNavigator.dailyMissionsDone()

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
            if (!boardNavigator.openAndAcceptMissions()) return DailyMissionResult(0, maxMissions, hitBlocker = true)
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
