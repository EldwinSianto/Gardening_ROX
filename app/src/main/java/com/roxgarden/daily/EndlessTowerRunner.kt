package com.roxgarden.daily

import android.graphics.Bitmap
import android.graphics.Color
import android.util.Log
import com.roxgarden.ocr.OcrProcessor
import com.roxgarden.ocr.OcrResult
import com.roxgarden.ocr.OcrRoiSpec
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/** Hasil eksekusi satu sesi [EndlessTowerRunner]. */
data class EndlessTowerResult(
    val highestFloor: Int,
    val floorsCleared: Int,
    val angelingBought: Int,
    val deaths: Int,
    val hitBlocker: Boolean,
    val stopReason: String
)

/** Klasifikasi ruangan/event Endless Tower berdasarkan HUD Objective & modal. */
internal enum class EtRoomType {
    BLESSING_MODAL,
    REST_SHOP_FLOOR,
    CHOICE_TOTEM,
    CHOICE_CHEST,
    BOSS_ACTIVE,
    BOSS_PORTAL,
    NORMAL_MOB,
    DEATH_DIALOG,
    UNKNOWN
}

/** Hasil pembacaan HUD Endless Tower per tick. */
internal data class EtHudState(
    val inTower: Boolean,
    val floor: Int?,
    val roomType: EtRoomType,
    val blueCoins: Int?,
    val rawTexts: List<OcrTextHit>
)

/** Titik terdeteksi pada fraksi layar (0..1). */
internal data class PortalPoint(
    val xFrac: Float,
    val yFrac: Float,
    val pixelCount: Int,
    val colorTag: String
)

/** Perintah swipe joystick terhitung (fraksi layar + durasi ms). */
internal data class JoystickMove(
    val startX: Float,
    val startY: Float,
    val endX: Float,
    val endY: Float,
    val durationMs: Long
)

/**
 * Otomasi **Endless Tower** (siklus lengkap Lantai 1–21+ terverifikasi live di MuMu 1280×720):
 *  - Navigasi masuk via Carnival -> `Endless Tower` -> `Go Now` (termasuk konfirmasi Butterfly Wing)
 *  - Auto-Party solo & pilih lantai awal
 *  - Pembelian opsional `Tower Key` (50.000 Zeny) di Sundries Store samping tower bila key = 0
 *  - Penyelesaian 5 tipe ruangan/event:
 *    1. **Normal Mob (`Defeated X/Y`)**: Auto-Battle ON hingga auto-teleport
 *    2. **Special Choice (`Choose and defeat` -> `Opened 0/1`)**: T-junction -> Target Lock + Attack totem -> Minimap Red-Dot Steering ke peti
 *    3. **Boss MVP (`Exterminate` -> `Claimed`)**: Jalan Utara masuk jarak aggro -> Auto-Battle ON -> setelah `Claimed`, Auto-Battle OFF & berdiri tepat di pusat portal berwarna (Biru/Merah/Oranye/Hijau) selama ~5 detik
 *    4. **`Blessing of God` (kelipatan 10)**: Prioritas `Freyr - Heal` -> `Vidar - Blood Thirst` -> baris 1
 *    5. **Rest & Merchant Shop (`Players ready 0/1`, kelipatan 20+1 seperti Lantai 21, 41, 61...)**: NPC Louis (`Mysterious Endless Merchant`) -> scroll bawah -> borong **`Angeling's Blessing`** (`HP Regen +5%`, 20 koin biru/stack) -> keluar lewat portal ujung Timur.
 */
class EndlessTowerRunner(
    private val capture: () -> Bitmap?,
    private val tap: (Float, Float) -> Unit,
    private val swipe: (Float, Float, Float, Float, Long) -> Unit,
    private val ocrProvider: () -> OcrProcessor?,
    private val hud: (String) -> Unit,
    private val closePanels: suspend () -> Unit,
    private val markActivity: () -> Unit,
    private val ensureAutoFightOn: suspend () -> Unit = {},
    private val ensureAutoFightOff: suspend () -> Unit = {},
    private val visionDetector: () -> EtVisionDetector? = { null },
    private val isRunning: () -> Boolean = { true },
    private val touchDown: ((Float, Float) -> Boolean)? = null,
    private val touchMove: ((Float, Float) -> Boolean)? = null,
    private val touchUp: (() -> Boolean)? = null
) {
    companion object {
        private const val TAG = "EndlessTower"

        // Interval polling loop analog (samakan dengan delay(80) pada loop analog HOLD)
        // agar fastColor maupun fallback detectFrame tidak busy-spin 100% CPU tanpa tidur.
        internal const val ANALOG_PORTAL_POLL_MS = 80L

        // --- Koordinat kanonik 1280x720 (terverifikasi live di MuMu) ---
        private const val CARNIVAL_X = 0.697f          // 892 / 1280
        private const val CARNIVAL_Y = 0.060f          // 43 / 720
        private const val TOOLBAR_TOGGLE_X = 0.815f
        private const val TOOLBAR_TOGGLE_Y = 0.064f

        private const val ET_CARNIVAL_X = 0.359f       // 460 / 1280
        private const val ET_CARNIVAL_Y = 0.344f       // 248 / 720
        private const val GO_NOW_X = 0.500f            // 640 / 1280
        private const val GO_NOW_Y = 0.838f            // 603 / 720
        private const val BW_CONFIRM_X = 0.581f        // 744 / 1280
        private const val BW_CONFIRM_Y = 0.674f        // 485 / 720

        // NPC Endless Stone (Byalan Island)
        private const val NPC_BTN_X = 0.863f           // 1105 / 1280
        private const val NPC_CHECK_PROGRESS_Y = 0.413f // 297 / 720
        private const val NPC_ENTER_Y = 0.508f          // 366 / 720
        private const val NPC_SUNDRIES_Y = 0.604f       // 435 / 720
        private const val NPC_MERCHANT_Y = 0.701f       // 505 / 720

        // Floor picker & Auto-Party (slot 1, 21, 41, 61)
        private const val FLOOR_1_BTN_X = 0.870f       // 1113 / 1280
        private const val FLOOR_1_BTN_Y = 0.264f       // 190 / 720
        private val FLOOR_PICKER_YS = floatArrayOf(0.264f, 0.396f, 0.528f, 0.660f)
        private const val PARTY_CONFIRM_X = 0.500f     // 640 / 1280
        private const val PARTY_CONFIRM_Y = 0.644f     // 464 / 720
        private const val PARTY_CLOSE_X = 0.954f       // 1221 / 1280
        private const val PARTY_CLOSE_Y = 0.071f       // 51 / 720

        // Sundries Store (Tower Key 50k Zeny)
        private const val SUNDRIES_KEY_BUY_X = 0.883f  // 1130 / 1280
        private const val SUNDRIES_KEY_BUY_Y = 0.369f  // 266 / 720

        // Combat & Joystick
        private const val JOY_CX = 0.168f              // 215 / 1280
        private const val JOY_CY = 0.778f              // 560 / 720
        private const val TARGET_LOCK_X = 0.833f       // 1066 / 1280
        private const val TARGET_LOCK_Y = 0.926f       // 667 / 720
        private const val ATTACK_BTN_X = 0.898f        // 1150 / 1280
        private const val ATTACK_BTN_Y = 0.778f        // 560 / 720
        private const val LEAVE_BTN_X = 0.815f         // 1043 / 1280
        private const val LEAVE_BTN_Y = 0.257f         // 185 / 720

        // Blessing of God (3 baris Select)
        private const val BLESSING_SELECT_X = 0.742f   // 950 / 1280
        private val BLESSING_SELECT_YS = floatArrayOf(
            0.317f, // 228 / 720
            0.500f, // 360 / 720
            0.685f  // 493 / 720
        )

        // Floor 21 Rest & Mysterious Endless Merchant (Louis)
        private const val MERCHANT_NPC_TAP_X = 0.645f  // 825 / 1280
        private const val MERCHANT_NPC_TAP_Y = 0.424f  // 305 / 720
        private const val STORE_SCROLL_X = 0.750f      // 960 / 1280
        private const val STORE_SCROLL_START_Y = 0.800f
        private const val STORE_SCROLL_END_Y = 0.250f
        private const val ANGELING_PRICE_X = 0.883f    // 1130 / 1280
        private const val ANGELING_PRICE_Y = 0.878f    // 632 / 720
        private const val MODAL_PLUS_X = 0.507f        // 649 / 1280
        private const val MODAL_PLUS_Y = 0.683f        // 492 / 720
        private const val MODAL_PURCHASE_X = 0.479f    // 613 / 1280
        private const val MODAL_PURCHASE_Y = 0.844f    // 608 / 720
        private const val STORE_CLOSE_X = 0.948f       // 1214 / 1280
        private const val STORE_CLOSE_Y = 0.089f       // 64 / 720

        // Minimap & Region Map (terukur langsung dari screenshot 1280x720)
        private const val MINIMAP_TAP_X = 0.922f       // 1180 / 1280
        private const val MINIMAP_TAP_Y = 0.181f       // 130 / 720
        private const val MAP_CLOSE_X = 0.970f         // 1242 / 1280 (terukur langsung di pusat X pink)
        private const val MAP_CLOSE_Y = 0.115f         // 83 / 720
        private const val FLOOR21_MAP_MERCHANT_X = 0.777f // 995 / 1280 (depan meja Louis / ceruk Selatan)
        private const val FLOOR21_MAP_MERCHANT_Y = 0.505f // 364 / 720
        private const val FLOOR21_MAP_EAST_X = 0.928f  // 1188 / 1280 (masuk dalam lengkung pintu portal Timur Floor 21/41/61)
        private const val FLOOR21_MAP_EAST_Y = 0.467f  // 336 / 720
        private const val BOSS_MAP_CENTER_X = 0.785f   // 1005 / 1280 (tengah arena Boss terukur dari f25_se.png)
        private const val BOSS_MAP_CENTER_Y = 0.455f   // 328 / 720
        private const val TOTEM_MAP_JUNCTION_X = 0.785f // 1005 / 1280 (pusat persimpangan T sebelum barrier biru!)
        private const val TOTEM_MAP_JUNCTION_Y = 0.493f // 355 / 720
        private const val TOTEM_MAP_CHEST_X = 0.691f   // 885 / 1280 (ruang peti sisi kiri pasca totem hancur)
        private const val TOTEM_MAP_CHEST_Y = 0.493f   // 355 / 720
        private val BOSS_MAP_QUADRANTS = arrayOf(
            0.785f to 0.455f, // Center (overview semua sisi arena, terbukti langsung lihat portal di 2.5D & 3D)
            0.811f to 0.413f, // NE inner portal ring (1038, 297)
            0.811f to 0.497f, // SE inner portal ring (1038, 358)
            0.759f to 0.497f, // SW inner portal ring (972, 358)
            0.759f to 0.413f  // NW inner portal ring (972, 297)
        )

        // Kaki karakter (titik acuan berdiri di atas portal berwarna)
        private const val CHAR_FEET_X = 0.500f         // 640 / 1280
        private const val CHAR_FEET_Y = 0.604f         // 435 / 720
        private const val PORTAL_CENTER_TOLERANCE = 0.055f

        const val ANGELING_COIN_COST = 20
        const val ANGELING_MAX_STACK = 20
        private const val STUCK_TIMEOUT_MS = 180_000L

        private val FLOOR_REGEX = Regex("""(?:fl[o0a]{1,2}r?|fi[o0]{2}r|foor)\s*(\d{1,3})""", RegexOption.IGNORE_CASE)
        private val PURE_INT_REGEX = Regex("""^\d{1,4}$""")

        /**
         * 3 ROI HUD Endless Tower yang diproses cepat tiap tick utama (tanpa noise tombol/skill/combat):
         * - `et_header`: banner kanan-atas `"Endless Tower | Floor 124"` di-upscale 2.0x (~28px)
         * - `et_objective`: panel objective kanan + koin biru di-upscale 1.6x (menghindari Leave/Backpack)
         * - `et_boss_hp`: bar HP Boss tengah-atas (`100%`, `x30`, menghindari ikon buff Odin/Vali)
         * Modal `Blessing of God` menutup `et_objective` sehingga otomatis jatuh ke `UNKNOWN` -> fallback full-frame!
         */
        internal val ET_HUD_ROIS: List<OcrRoiSpec> = listOf(
            OcrRoiSpec(0.83f, 0.00f, 1.00f, 0.075f, scaleFactor = 2.0f, tag = "et_header"),
            OcrRoiSpec(0.635f, 0.28f, 0.865f, 0.45f, scaleFactor = 1.6f, tag = "et_objective"),
            OcrRoiSpec(0.40f, 0.04f, 0.68f, 0.15f, scaleFactor = 1.0f, tag = "et_boss_hp")
        )

        /**
         * Tentukan apakah pembacaan ROI cepat perlu dilengkapi fallback full-frame pada bitmap yang sama
         * (mis. saat di luar tower, modal Blessing 3 baris, dialog Death, atau HP kosong/kritis).
         */
        internal fun shouldFallbackToFullFrame(
            inTower: Boolean,
            roomType: EtRoomType,
            hpBarEmpty: Boolean
        ): Boolean =
            !inTower ||
                roomType == EtRoomType.UNKNOWN ||
                roomType == EtRoomType.BLESSING_MODAL ||
                roomType == EtRoomType.DEATH_DIALOG ||
                hpBarEmpty

        /**
         * Cek cepat (<1ms) apakah bar HP hijau kiri-atas (`x: 0.115..0.225, y: 0.052..0.076`) kosong/mati.
         * Area y sengaja dimulai >= 0.052 agar ikon Wi-Fi/ping hijau (`y < 0.045`) tidak ikut terhitung.
         */
        internal fun isHpBarDepleted(bmp: Bitmap): Boolean {
            val w = bmp.width
            val h = bmp.height
            if (w < 64 || h < 64) return false
            val x0 = (w * 0.115f).toInt().coerceIn(0, w - 1)
            val x1 = (w * 0.225f).toInt().coerceIn(x0 + 1, w)
            val y0 = (h * 0.052f).toInt().coerceIn(0, h - 1)
            val y1 = (h * 0.076f).toInt().coerceIn(y0 + 1, h)
            val rw = x1 - x0; val rh = y1 - y0
            if (rw <= 0 || rh <= 0) return false
            val pixels = IntArray(rw * rh)
            bmp.getPixels(pixels, 0, rw, x0, y0, rw, rh)
            var greenCnt = 0
            for (dy in 0 until rh step 2) {
                for (dx in 0 until rw step 2) {
                    val px = pixels[dy * rw + dx]
                    val r = (px shr 16) and 0xFF
                    val g = (px shr 8) and 0xFF
                    val b = px and 0xFF
                    if (g >= 100 && (g - b) >= 40 && g >= r + 10) {
                        greenCnt++
                        if (greenCnt >= 12) return false
                    }
                }
            }
            return true
        }

        // ---- Helper murni (internal agar mudah diuji unit test JVM) ----

        internal fun norm(s: String): String = s.lowercase().filter { it.isLetterOrDigit() }

        /** Ekstrak nomor lantai dari teks OCR banner kanan-atas (`"Floor 20"` -> 20). */
        internal fun parseFloorNumber(texts: List<OcrTextHit>): Int? {
            for (hit in texts) {
                if (hit.cxFrac < 0.80f || hit.cyFrac > 0.14f) continue
                val m = FLOOR_REGEX.find(hit.text)
                if (m != null) {
                    val f = m.groupValues[1].toIntOrNull()
                    if (f != null && f in 1..200) return f
                }
            }
            // Fallback: kadang OCR memecah "Floor" (atau terbaca "Flo"/"Floar"/"Floa"/"Foor") dan "100" menjadi dua kotak di kanan-atas.
            val hasFloorHeader = isEndlessTowerBannerVisible(texts) || texts.any {
                it.cxFrac >= 0.85f && it.cyFrac <= 0.12f &&
                    (norm(it.text).contains("floor") || norm(it.text).contains("floar") ||
                        norm(it.text).contains("floa") || norm(it.text).contains("flor") ||
                        norm(it.text).contains("foor"))
            }
            if (hasFloorHeader) {
                for (hit in texts) {
                    if (hit.cxFrac < 0.91f || hit.cyFrac > 0.10f) continue
                    val trimmed = hit.text.trim()
                    if (PURE_INT_REGEX.matches(trimmed)) {
                        val f = trimmed.toIntOrNull()
                        if (f != null && f in 1..200) return f
                    }
                }
            }
            return null
        }

        /**
         * Cek apakah perpindahan [prev] -> [next] menandakan progres nyata (mis. mob selesai masuk Boss,
         * Boss mati masuk Portal, Portal masuk lantai baru) sehingga timer watchdog stuck harus di-reset
         * meski OCR sempat gagal membaca nomor lantai orange kecil (`94..100`).
         */
        internal fun isRealRoomProgress(prev: EtRoomType, next: EtRoomType): Boolean {
            if (prev == next) return false
            if (prev == EtRoomType.UNKNOWN || next == EtRoomType.UNKNOWN) return false
            return true
        }

        /**
         * Nomor lantai dalam satu sesi Endless Tower selalu monoton naik (`1 -> 2 -> ... -> 200`).
         * Tolak regresi palsu akibat OCR terpotong/animasi fade (mis. `"Floor 121"` terbaca `"Floor 2"`)
         * agar `shopVisitedFloor` & watchdog tidak ter-reset palsu.
         */
        internal fun resolveMonotonicFloor(parsedFloor: Int?, lastFloor: Int): Int {
            if (parsedFloor == null || parsedFloor <= 0) return lastFloor
            if (lastFloor > 0 && parsedFloor < lastFloor) return lastFloor
            return parsedFloor
        }

        /** Cek apakah banner `"Endless Tower"` tampil di kanan-atas. */
        internal fun isEndlessTowerBannerVisible(texts: List<OcrTextHit>): Boolean {
            return texts.any {
                it.cxFrac >= 0.78f && it.cyFrac <= 0.12f &&
                    (norm(it.text).contains("endlesstower") || norm(it.text).contains("endless"))
            }
        }

        /**
         * Baca jumlah koin biru Endless Tower dari area objective kanan (`x: 0.66..0.84, y: 0.33..0.46`)
         * atau pojok kiri-atas toko (`x: 0.03..0.16, y: 0.01..0.10`).
         */
        internal fun parseBlueCoins(texts: List<OcrTextHit>, inStorePanel: Boolean = false): Int? {
            for (hit in texts) {
                val inBox = if (inStorePanel) {
                    hit.cxFrac in 0.03f..0.16f && hit.cyFrac in 0.01f..0.10f
                } else {
                    hit.cxFrac in 0.66f..0.85f && hit.cyFrac in 0.35f..0.46f
                }
                if (!inBox) continue
                val t = hit.text.trim()
                if (PURE_INT_REGEX.matches(t)) {
                    val v = t.toIntOrNull()
                    if (v != null && v in 0..5000) return v
                }
            }
            return null
        }

        /** Cek apakah panel Carnival benar-benar terbuka (jangan pakai 'endlesstower' tunggal karena ada label batu di Byalan Island). */
        internal fun isCarnivalPanelOpen(texts: List<OcrTextHit>): Boolean {
            val keys = texts.map { norm(it.text) }
            return keys.any {
                it.contains("missionboard") ||
                    it.contains("guildorders") ||
                    it.contains("cocmission") ||
                    it.contains("infiniteshowdown") ||
                    it.contains("oblivionrealm")
            }
        }

        /** Cek apakah dialog konfirmasi Butterfly Wing tampil (jangan cocokkan kata 'teleport' bebas seperti Self-Teleport). */
        internal fun isButterflyWingDialogVisible(texts: List<OcrTextHit>): Boolean {
            val keys = texts.map { norm(it.text) }
            val hasButterfly = keys.any { it.contains("butterflywing") || it.contains("butterfly") }
            val hasConfirm = keys.any { it == "confirm" || it.contains("confirm") }
            return hasButterfly && hasConfirm
        }

        /** Klasifikasikan tipe ruangan/event dari seluruh teks OCR di layar saat ini. */
        internal fun classifyRoom(texts: List<OcrTextHit>): EtRoomType {
            val allNorm = texts.map { norm(it.text) }
            if (allNorm.any { it.contains("blessingofgod") || it.contains("selectoneblessing") }) {
                return EtRoomType.BLESSING_MODAL
            }
            if (allNorm.any {
                    it.contains("returntosavepoint") || it.contains("resurrect") ||
                        (it.contains("revive") && !it.contains("revived"))
                }) {
                return EtRoomType.DEATH_DIALOG
            }
            val objHits = texts.filter { it.cxFrac in 0.62f..0.95f && it.cyFrac in 0.25f..0.50f }
            val objNorm = objHits.map { norm(it.text) }

            if (objNorm.any {
                    it.contains("playersread") || it.contains("playerread") ||
                        it.contains("yersread") || it.contains("ersread") || it.contains("ready")
                } ||
                allNorm.any { it.contains("mysteriousend") || it.contains("endlessmerch") }) {
                return EtRoomType.REST_SHOP_FLOOR
            }
            if (objNorm.any { it.contains("defeated") }) {
                return EtRoomType.NORMAL_MOB
            }
            val bossHpBarVisible = texts.any {
                it.cxFrac in 0.42f..0.72f && it.cyFrac in 0.04f..0.16f &&
                    (it.text.contains("%") || Regex("""^x\d{1,3}$""", RegexOption.IGNORE_CASE).matches(it.text.trim()))
            }
            if (bossHpBarVisible) {
                return EtRoomType.BOSS_ACTIVE
            }
            if (objNorm.any { it.contains("claimed") || it.contains("laimed") || it.contains("laimec") }) {
                return EtRoomType.BOSS_PORTAL
            }
            if (objNorm.any { it.contains("exterminate") }) {
                return EtRoomType.BOSS_ACTIVE
            }
            if (objNorm.any {
                    it.contains("chooseanddefeat") || it.contains("greatestgeneral") ||
                        it.contains("choosea") || it.contains("greatestg")
                }) {
                return EtRoomType.CHOICE_TOTEM
            }
            if (objNorm.any {
                    it.contains("opened") || it.contains("openec") || it.contains("opene") ||
                        it.contains("oened")
                } || objHits.any { it.text.trim() == "0/1" || it.text.trim() == "0/@" }) {
                return EtRoomType.CHOICE_CHEST
            }
            return EtRoomType.UNKNOWN
        }

        /**
         * Pilih indeks baris terbaik (0, 1, atau 2) pada modal `Blessing of God`.
         * Prioritas:
         *  1. `Freyr - Heal` / kata kunci `"heal"`
         *  2. `Vidar - Blood Thirst` / kata kunci `"bloodthirst"` atau `"recover"`
         *  3. Kata kunci `"hp"` / `"regen"`
         *  4. Fallback baris 0 (atas).
         */
        internal fun chooseBlessingRow(texts: List<OcrTextHit>): Int {
            fun rowTexts(yMin: Float, yMax: Float): String =
                texts.filter { it.cxFrac in 0.28f..0.72f && it.cyFrac in yMin..yMax }
                    .joinToString(" ") { norm(it.text) }

            val rows = listOf(
                rowTexts(0.20f, 0.41f),
                rowTexts(0.41f, 0.59f),
                rowTexts(0.59f, 0.78f)
            )
            rows.indexOfFirst { it.contains("heal") || it.contains("freyr") }.let { if (it >= 0) return it }
            rows.indexOfFirst { it.contains("bloodthirst") || it.contains("recover") || it.contains("vidar") }
                .let { if (it >= 0) return it }
            rows.indexOfFirst { it.contains("regen") || it.contains("maxhp") }.let { if (it >= 0) return it }
            return 0
        }

        /**
         * Cari lingkaran lantai tertinggi yang sudah terbuka (angka biru cerah) pada panel
         * `"Please select starting floor."` (slot 1, 21, 41, 61). Fallback ke Lantai 1.
         */
        internal fun findHighestUnlockedFloorY(bmp: Bitmap): Float {
            val w = bmp.width
            val h = bmp.height
            if (w < 64 || h < 64) return FLOOR_1_BTN_Y
            val cx = (w * FLOOR_1_BTN_X).toInt()
            val halfW = (w * 0.025f).toInt().coerceAtLeast(8)
            val halfH = (h * 0.032f).toInt().coerceAtLeast(8)
            var bestY = FLOOR_1_BTN_Y
            for (yFrac in FLOOR_PICKER_YS) {
                val cy = (h * yFrac).toInt()
                val sx0 = (cx - halfW).coerceAtLeast(0); val sx1 = (cx + halfW).coerceAtMost(w)
                val sy0 = (cy - halfH).coerceAtLeast(0); val sy1 = (cy + halfH).coerceAtMost(h)
                val rw = sx1 - sx0; val rh = sy1 - sy0
                if (rw <= 0 || rh <= 0) continue
                val pixels = IntArray(rw * rh)
                bmp.getPixels(pixels, 0, rw, sx0, sy0, rw, rh)
                var blueCnt = 0
                for (dy in 0 until rh step 2) {
                    for (dx in 0 until rw step 2) {
                        val px = pixels[dy * rw + dx]
                        val r = (px shr 16) and 0xFF
                        val b = px and 0xFF
                        if (b >= 145 && (b - r) >= 45) blueCnt++
                    }
                }
                if (blueCnt >= 10) bestY = yFrac
            }
            return bestY
        }

        /** Cek apakah label stok Tower Key di Sundries Store sudah habis (`Remaining: 0`). */
        internal fun isTowerKeyOutOfStock(texts: List<OcrTextHit>): Boolean {
            return texts.any {
                it.cxFrac in 0.60f..0.95f && it.cyFrac in 0.25f..0.42f &&
                    Regex("""remaining\s*:?\s*0\b""", RegexOption.IGNORE_CASE).containsMatchIn(it.text)
            }
        }

        /** Cek apakah toolbar ikon kanan-atas (Season/Carnival/Exchange Center) sedang terbuka penuh. */
        internal fun isTopRightToolbarExpanded(texts: List<OcrTextHit>): Boolean {
            return texts.any {
                it.cxFrac in 0.52f..0.82f && it.cyFrac <= 0.16f &&
                    (norm(it.text) == "season" || norm(it.text) == "carnival" || norm(it.text).contains("exchangecenter"))
            }
        }

        /** Cari koordinat tap NPC Louis (Mysterious Endless Merchant) di Lantai 21/41/61 lewat OCR. */
        internal fun findMerchantNpcTapPoint(texts: List<OcrTextHit>): Pair<Float, Float>? {
            val label = texts.firstOrNull {
                it.cyFrac in 0.16f..0.62f &&
                    (norm(it.text).contains("mysteriousend") || norm(it.text).contains("endlessmerch"))
            } ?: return null
            // Geser sedikit ke kanan bila label terpotong di kiri tombol Leave, lalu tap tubuh NPC di bawah label
            return label.cxFrac.coerceIn(0.45f, 0.78f) to (label.cyFrac + 0.12f).coerceAtMost(0.75f)
        }

        /** Cari koordinat tombol harga '20' pada baris Angeling's Blessing di panel Store via OCR. */
        internal fun findAngelingPriceTapY(texts: List<OcrTextHit>): Float? {
            val row = texts.firstOrNull {
                it.cxFrac in 0.60f..0.88f && it.cyFrac in 0.25f..0.95f &&
                    (norm(it.text).contains("angeling") || norm(it.text).contains("hpregen"))
            } ?: return null
            return (row.cyFrac + 0.03f).coerceIn(0.30f, 0.92f)
        }

        /** Cari koordinat tap NPC Sundries Store (Vienna Lindra) lewat label overhead OCR. */
        internal fun findSundriesNpcTapPoint(texts: List<OcrTextHit>): Pair<Float, Float>? {
            val label = texts.firstOrNull {
                it.cyFrac in 0.18f..0.62f &&
                    (norm(it.text).contains("sundries") ||
                        (norm(it.text).contains("store") && !norm(it.text).contains("diamond")))
            } ?: return null
            return label.cxFrac to (label.cyFrac + 0.11f).coerceAtMost(0.75f)
        }

        /** Hitung berapa stack `Angeling's Blessing` (20 koin/stack) yang bisa dibeli. */
        internal fun computeAngelingStacks(blueCoins: Int, remainingStock: Int = ANGELING_MAX_STACK): Int {
            if (blueCoins < ANGELING_COIN_COST || remainingStock <= 0) return 0
            return min(blueCoins / ANGELING_COIN_COST, remainingStock)
        }

        /** Konversi RGB (0..255) ke HSV (hue 0..360, sat 0..1, val 0..1) tanpa JNI Color.RGBToHSV. */
        internal fun rgbToHsv(r: Int, g: Int, b: Int, out: FloatArray) {
            val maxC = maxOf(r, g, b)
            val minC = minOf(r, g, b)
            val delta = maxC - minC
            out[2] = maxC / 255f
            out[1] = if (maxC == 0) 0f else delta.toFloat() / maxC
            if (delta == 0) {
                out[0] = 0f
                return
            }
            var h = when (maxC) {
                r -> 60f * ((g - b).toFloat() / delta)
                g -> 60f * (2f + (b - r).toFloat() / delta)
                else -> 60f * (4f + (r - g).toFloat() / delta)
            }
            if (h < 0f) h += 360f
            out[0] = h
        }

        /**
         * Deteksi pusat portal berwarna (Biru, Merah, Oranye, Hijau) di arena 3D Boss Floor.
         * Mengembalikan centroid klaster piksel portal terbesar dalam fraksi layar (0..1),
         * atau null bila tidak ada portal terlihat.
         */
        internal fun findColoredPortalCenter(
            bmp: Bitmap,
            allowedColors: Set<String>? = null
        ): PortalPoint? {
            val w = bmp.width
            val h = bmp.height
            if (w < 64 || h < 64) return null

            val x0 = (w * 0.04f).toInt()
            val x1 = (w * 0.92f).toInt()
            val y0 = (h * 0.24f).toInt()
            val y1 = (h * 0.88f).toInt()
            val step = max(2, w / 320)

            val rw = x1 - x0
            if (rw <= 0) return null
            val row = IntArray(rw)
            val invW = 1f / w; val invH = 1f / h

            var blueSumX = 0L; var blueSumY = 0L; var blueCnt = 0
            var redSumX = 0L; var redSumY = 0L; var redCnt = 0
            var orangeSumX = 0L; var orangeSumY = 0L; var orangeCnt = 0
            var greenSumX = 0L; var greenSumY = 0L; var greenCnt = 0

            val hsv = FloatArray(3)
            var y = y0
            while (y < y1) {
                val fy = y * invH
                if (fy <= 0.28f) {
                    y += step
                    continue
                }
                bmp.getPixels(row, 0, rw, x0, y, rw, 1)
                var x = x0
                while (x < x1) {
                    // Lewati area kotak objective kanan-tengah, minimap, banner news, tubuh/aura karakter, bar HP/SP, chat & skill wheel
                    val fx = x * invW
                    val inObjectiveBox = fx >= 0.65f && fy <= 0.44f
                    val inMinimapArea = fx >= 0.80f && fy <= 0.31f
                    val inCharBodyAura = fx in 0.43f..0.57f && fy in 0.40f..0.585f
                    val inCharHpSpBar = fx in 0.44f..0.56f && fy in 0.61f..0.68f
                    val inChatBox = fx in 0.34f..0.66f && fy >= 0.74f
                    val inSkillWheel = fx >= 0.72f && fy >= 0.56f
                    val inBottomLeftBtn = fx <= 0.07f && fy >= 0.74f
                    if (!inObjectiveBox && !inMinimapArea && !inCharBodyAura &&
                        !inCharHpSpBar && !inChatBox && !inSkillWheel && !inBottomLeftBtn) {
                        val px = row[x - x0]
                        val r = (px shr 16) and 0xFF
                        val g = (px shr 8) and 0xFF
                        val b = px and 0xFF
                        if (maxOf(r, g, b) >= 158) {
                            rgbToHsv(r, g, b, hsv)
                            val hue = hsv[0]
                            val sat = hsv[1]
                            val v = hsv[2]
                            if (sat >= 0.58f && v >= 0.62f) {
                                when {
                                    // Biru-cyan / biru-ungu bercahaya (portal biru Boss & portal keluar lantai 21/41/61)
                                    hue in 192f..255f && b >= 190 && v >= 0.68f -> {
                                        blueSumX += x; blueSumY += y; blueCnt++
                                    }
                                    // Oranye bercahaya (portal oranye — ketat agar TIDAK kena peti harta emas kuning g>=170)
                                    hue in 12f..26f && r >= 225 && g in 70..150 && b <= 65 && sat >= 0.72f -> {
                                        orangeSumX += x; orangeSumY += y; orangeCnt++
                                    }
                                    // Hijau bercahaya (portal hijau)
                                    hue in 95f..155f && g >= 180 -> {
                                        greenSumX += x; greenSumY += y; greenCnt++
                                    }
                                    // Merah cerah (portal merah — lebih ketat agar tidak kena karpet merah gelap)
                                    (hue <= 12f || hue >= 348f) && r >= 215 && sat >= 0.72f && v >= 0.78f -> {
                                        redSumX += x; redSumY += y; redCnt++
                                    }
                                }
                            }
                        }
                    }
                    x += step
                }
                y += step
            }

            val candidates = listOf(
                PortalPoint(if (blueCnt > 0) (blueSumX.toFloat() / blueCnt) / w else 0f,
                    if (blueCnt > 0) (blueSumY.toFloat() / blueCnt) / h else 0f, blueCnt, "BLUE"),
                PortalPoint(if (orangeCnt > 0) (orangeSumX.toFloat() / orangeCnt) / w else 0f,
                    if (orangeCnt > 0) (orangeSumY.toFloat() / orangeCnt) / h else 0f, orangeCnt, "ORANGE"),
                PortalPoint(if (greenCnt > 0) (greenSumX.toFloat() / greenCnt) / w else 0f,
                    if (greenCnt > 0) (greenSumY.toFloat() / greenCnt) / h else 0f, greenCnt, "GREEN"),
                PortalPoint(if (redCnt > 0) (redSumX.toFloat() / redCnt) / w else 0f,
                    if (redCnt > 0) (redSumY.toFloat() / redCnt) / h else 0f, redCnt, "RED")
            ).filter { allowedColors == null || it.colorTag in allowedColors }
            val best = candidates.maxByOrNull { it.pixelCount } ?: return null
            return if (best.pixelCount >= 18) best else null
        }

        /**
         * Urutan langkah patroli 4 kuadran arena Boss (dimulai dari tengah `(0,0)`):
         *  - Langkah 0: ke NE (`+1, -1`)
         *  - Langkah 1: ke Selatan (`+1, +1` -> SE)
         *  - Langkah 2: ke Barat (`-1, +1` -> SW)
         *  - Langkah 3: ke Utara (`-1, -1` -> NW)
         *  - Langkah 4+: ulangi perimeter E -> S -> W -> N agar seluruh 4 kuadran tersapu rata.
         */
        internal fun portalPatrolStep(stepIdx: Int): Triple<Float, Float, Long> = when {
            stepIdx == 0 -> Triple(0.09f, -0.14f, 1100L) // Tengah -> NE
            else -> when ((stepIdx - 1) % 4) {
                0 -> Triple(0.00f, 0.16f, 1600L)  // NE -> SE
                1 -> Triple(-0.11f, 0.00f, 1600L) // SE -> SW
                2 -> Triple(0.00f, -0.16f, 1600L) // SW -> NW
                else -> Triple(0.11f, 0.00f, 1600L) // NW -> NE
            }
        }

        /**
         * Hitung swipe joystick untuk melangkah dari kaki karakter `(CHAR_FEET_X, CHAR_FEET_Y)`
         * ke pusat portal. Return null bila sudah cukup dekat (tinggal berdiri diam 5 detik).
         */
        internal fun computePortalJoystickSwipe(
            portalXFrac: Float,
            portalYFrac: Float,
            tolerance: Float = PORTAL_CENTER_TOLERANCE
        ): JoystickMove? = computeFloorAwareJoystickSwipe(portalXFrac, portalYFrac, tolerance, isWalkable = null)

        /**
         * Hitung swipe joystick menuju target `(targetXFrac, targetYFrac)` dengan koreksi arah
         * berbasis mask `WALKABLE_FLOOR` agar karakter tetap meluncur mulus di atas lantai/jembatan
         * tanpa menabrak pagar, jurang, atau air mancur.
         */
        internal fun computeFloorAwareJoystickSwipe(
            targetXFrac: Float,
            targetYFrac: Float,
            tolerance: Float = PORTAL_CENTER_TOLERANCE,
            isWalkable: ((Float, Float) -> Boolean)? = null
        ): JoystickMove? {
            val dx = targetXFrac - CHAR_FEET_X
            val dy = targetYFrac - CHAR_FEET_Y
            val dist = hypot(dx.toDouble(), dy.toDouble()).toFloat()
            if (dist <= tolerance) return null

            val (nx, ny) = if (isWalkable != null) {
                EtVisionDetector.chooseWalkableDirection(CHAR_FEET_X, CHAR_FEET_Y, dx, dy, isWalkable)
            } else {
                (dx / dist) to (dy / dist)
            }
            val fineScale = if (dist < 0.14f) 0.45f else 1.0f
            val radiusX = 0.085f * fineScale
            val radiusY = 0.145f * fineScale
            val durationMs = (dist * 980f).toLong().coerceIn(70L, 1200L)
            return JoystickMove(
                startX = JOY_CX,
                startY = JOY_CY,
                endX = (JOY_CX + nx * radiusX).coerceIn(0.03f, 0.32f),
                endY = (JOY_CY + ny * radiusY).coerceIn(0.55f, 0.96f),
                durationMs = durationMs
            )
        }

        /**
         * Hitung posisi jari pada cincin analog joystick `(endX, endY)` untuk mode tahan-kontinu
         * (jari tidak diangkat sampai karakter tiba di target). Return `null` bila sudah masuk [stopDist].
         */
        internal fun computeAnalogStickTarget(
            targetXFrac: Float,
            targetYFrac: Float,
            stopDist: Float = PORTAL_CENTER_TOLERANCE,
            isWalkable: ((Float, Float) -> Boolean)? = null
        ): Pair<Float, Float>? {
            val dx = targetXFrac - CHAR_FEET_X
            val dy = targetYFrac - CHAR_FEET_Y
            val dist = hypot(dx.toDouble(), dy.toDouble()).toFloat()
            if (dist <= stopDist) return null

            val (nx, ny) = if (isWalkable != null) {
                EtVisionDetector.chooseWalkableDirection(CHAR_FEET_X, CHAR_FEET_Y, dx, dy, isWalkable)
            } else {
                (dx / dist) to (dy / dist)
            }
            val scale = if (dist < 0.12f) 0.60f else 1.0f
            val endX = (JOY_CX + nx * 0.095f * scale).coerceIn(0.03f, 0.32f)
            val endY = (JOY_CY + ny * 0.160f * scale).coerceIn(0.54f, 0.96f)
            return endX to endY
        }

        /**
         * Hitung arah dari panah kuning karakter ke titik merah target di minimap kanan-atas
         * (`x: 0.85..0.99, y: 0.07..0.29`). Dipakai di lantai peti/totem (`Opened 0/1`).
         */
        internal fun computeMinimapRedDotMove(bmp: Bitmap): JoystickMove? {
            val w = bmp.width
            val h = bmp.height
            if (w < 64 || h < 64) return null

            val x0 = (w * 0.855f).toInt()
            val x1 = (w * 0.985f).toInt()
            val y0 = (h * 0.075f).toInt()
            val y1 = (h * 0.285f).toInt()

            val rw = x1 - x0; val rh = y1 - y0
            if (rw <= 0 || rh <= 0) return null
            val pixels = IntArray(rw * rh)
            bmp.getPixels(pixels, 0, rw, x0, y0, rw, rh)

            var yelX = 0L; var yelY = 0L; var yelCnt = 0
            var redX = 0L; var redY = 0L; var redCnt = 0

            for (dy in 0 until rh step 2) {
                for (dx in 0 until rw step 2) {
                    val px = pixels[dy * rw + dx]
                    val r = (px shr 16) and 0xFF
                    val g = (px shr 8) and 0xFF
                    val b = px and 0xFF
                    val x = x0 + dx; val y = y0 + dy
                    if (r >= 210 && g >= 180 && b <= 90) {
                        yelX += x; yelY += y; yelCnt++
                    } else if (r >= 195 && g <= 70 && b <= 70) {
                        redX += x; redY += y; redCnt++
                    }
                }
            }
            if (yelCnt < 4 || redCnt < 4) return null
            val dx = (redX.toFloat() / redCnt) - (yelX.toFloat() / yelCnt)
            val dy = (redY.toFloat() / redCnt) - (yelY.toFloat() / yelCnt)
            val dist = hypot(dx.toDouble(), dy.toDouble()).toFloat()
            if (dist < 6f) return null

            val nx = dx / dist
            val ny = dy / dist
            val durationMs = (dist * 32f).toLong().coerceIn(300L, 1400L)
            return JoystickMove(
                startX = JOY_CX,
                startY = JOY_CY,
                endX = (JOY_CX + nx * 0.085f).coerceIn(0.03f, 0.32f),
                endY = (JOY_CY + ny * 0.145f).coerceIn(0.55f, 0.96f),
                durationMs = durationMs
            )
        }

        /**
         * Gabungkan hasil deteksi portal YOLO-seg dan detektor warna agar aura api / lingkaran kaki karakter
         * di tengah layar `(0.50, 0.60)` tidak pernah membajak navigasi saat portal asli terlihat di samping.
         */
        internal fun selectBestPortal(
            visionPortal: PortalPoint?,
            visionConf: Float,
            colorPortal: PortalPoint?
        ): PortalPoint? {
            if (visionPortal != null) {
                val vDist = hypot(
                    (visionPortal.xFrac - CHAR_FEET_X).toDouble(),
                    (visionPortal.yFrac - CHAR_FEET_Y).toDouble()
                ).toFloat()
                val underFeet = vDist <= 0.085f
                val colorOffCenter = colorPortal != null && hypot(
                    (colorPortal.xFrac - CHAR_FEET_X).toDouble(),
                    (colorPortal.yFrac - CHAR_FEET_Y).toDouble()
                ).toFloat() > PORTAL_CENTER_TOLERANCE * 1.4f
                // Jika YOLO hanya mendeteksi di bawah kaki karakter (rawan false positive aura api Mage)
                // sementara portal warna asli masih terlihat di samping, ikuti portal warna asli!
                if (underFeet && colorOffCenter && visionConf < 0.85f) {
                    return colorPortal
                }
                val minReqConf = if (underFeet) 0.78f else 0.60f
                if (visionConf >= minReqConf) return visionPortal
            }
            return colorPortal
        }

        /**
         * Pada re-clear Boss Floor mingguan, label `Claimed` langsung tampil sejak masuk lantai
         * walau Boss masih hidup di tengah arena (di luar jarak aggro). Pastikan tengah arena
         * di-engage sekali per Boss Floor sebelum mencari portal.
         */
        internal fun shouldEngageBossCenterFirst(floor: Int, bossEngagedFloor: Int): Boolean =
            floor > 0 && bossEngagedFloor != floor

        /**
         * Tunggu sampai penyedia (mis. `ocrProvider`) selesai inisialisasi async sebelum membaca HUD awal.
         * Mencegah race condition saat tombol ET ditekan dari kondisi OFF dan `initOcr()` masih loading (~200-400ms).
         */
        internal suspend fun waitUntilReady(
            maxWaitMs: Long = 8_000L,
            pollMs: Long = 100L,
            isRunning: () -> Boolean = { true },
            isReady: () -> Boolean
        ): Boolean {
            var elapsed = 0L
            while (elapsed < maxWaitMs && isRunning()) {
                if (isReady()) return true
                delay(pollMs)
                elapsed += pollMs
            }
            return isReady()
        }
    }

    /**
     * Jalankan sesi Endless Tower:
     * @param targetFloor Batas lantai berhenti (`0` = panjat terus sampai batas mati).
     * @param maxDeaths Batas jumlah kematian sebelum otomatis tap `Leave`.
     * @param autoBuyKey Bila true dan Tower Key habis, coba beli 1 key (50k Zeny) di Sundries Store.
     */
    suspend fun run(
        targetFloor: Int = 0,
        maxDeaths: Int = 2,
        autoBuyKey: Boolean = false
    ): EndlessTowerResult {
        Log.d(TAG, "=== START EndlessTowerRunner (targetFloor=$targetFloor, maxDeaths=$maxDeaths, autoBuyKey=$autoBuyKey) ===")
        hud("🗼 Endless Tower: mulai...")

        var highestFloor = 0
        var startFloor: Int? = null
        var angelingBought = 0
        var deaths = 0

        try {
            // 0. Tunggu RapidOCR selesai init async sebelum cek HUD awal (hindari false inTower=false saat start dari OFF)
            val ocrReady = waitUntilReady(maxWaitMs = 8_000L, pollMs = 100L, isRunning = isRunning) {
                ocrProvider() != null
            }
            if (!ocrReady) {
                Log.w(TAG, "RapidOCR belum siap setelah 8 detik -> batal start ET")
                return EndlessTowerResult(0, 0, 0, 0, hitBlocker = true, stopReason = "ocr_not_ready")
            }
            val visionReady = visionDetector() != null
            Log.d(TAG, "Detector siap: OCR=true, YOLO11-seg=$visionReady")

            // 1. Cek apakah karakter SUDAH berada di dalam Endless Tower (mis. resume langsung dari Lantai 21/24!)
            var initialState = readHudState()
            if (!initialState.inTower && initialState.rawTexts.isEmpty() && isRunning()) {
                delay(400)
                initialState = readHudState()
            }
            if (!initialState.inTower) {
                Log.d(TAG, "Belum di dalam Endless Tower (texts=${initialState.rawTexts.size}) -> navigasi masuk")
                val entered = navigateAndEnterTower(autoBuyKey)
                if (!entered) {
                    return EndlessTowerResult(0, 0, 0, 0, hitBlocker = true, stopReason = "failed_enter_tower")
                }
            } else {
                Log.d(TAG, "Sudah berada di dalam Endless Tower (Floor ${initialState.floor}, room=${initialState.roomType})")
            }

            // 2. Main State-Machine Loop di dalam Endless Tower
            var lastFloor = initialState.floor ?: 0
            var lastRoomType = initialState.roomType
            var lastProgressMs = System.currentTimeMillis()
            var shopVisitedFloor = -1
            var bossEngagedFloor = -1
            var totemReachedFloor = -1
            var chestReachedFloor = -1
            var portalSearchIdx = 0
            var portalWaitStreak = 0

            while (isRunning()) {
                markActivity()
                val state = readHudState()
                val floor = resolveMonotonicFloor(state.floor, lastFloor)

                if (!state.inTower && state.roomType != EtRoomType.BLESSING_MODAL && state.roomType != EtRoomType.DEATH_DIALOG) {
                    // Verifikasi ulang 1 kali agar tidak false-exit saat transisi loading screen antar lantai
                    delay(2000)
                    val retry = readHudState()
                    if (!retry.inTower && retry.roomType == EtRoomType.UNKNOWN) {
                        Log.d(TAG, "Keluar dari Endless Tower (terakhir Floor $highestFloor)")
                        return EndlessTowerResult(
                            highestFloor = highestFloor,
                            floorsCleared = if (startFloor != null) (highestFloor - startFloor).coerceAtLeast(0) else highestFloor,
                            angelingBought = angelingBought,
                            deaths = deaths,
                            hitBlocker = false,
                            stopReason = "exited_tower"
                        )
                    }
                    continue
                }

                if (floor > 0) {
                    if (startFloor == null) startFloor = floor
                    if (floor > highestFloor) highestFloor = floor
                    if (floor != lastFloor) {
                        Log.d(TAG, "Naik lantai: Floor $lastFloor -> Floor $floor")
                        lastFloor = floor
                        lastProgressMs = System.currentTimeMillis()
                        portalSearchIdx = 0
                        portalWaitStreak = 0
                    }
                }

                // Progres nyata antar tipe ruangan (mis. NORMAL_MOB -> BOSS_ACTIVE -> BOSS_PORTAL -> NORMAL_MOB)
                // wajib me-reset timer watchdog & state Boss baru walau OCR sempat gagal baca nomor lantai (mis. F94..F100)
                if (isRealRoomProgress(lastRoomType, state.roomType)) {
                    Log.d(TAG, "Transisi ruangan: $lastRoomType -> ${state.roomType} (F$floor) -> reset watchdog")
                    lastProgressMs = System.currentTimeMillis()
                    if (state.roomType == EtRoomType.BOSS_ACTIVE && lastRoomType != EtRoomType.BOSS_PORTAL) {
                        bossEngagedFloor = -1
                        portalSearchIdx = 0
                        portalWaitStreak = 0
                    } else if (state.roomType == EtRoomType.BOSS_PORTAL) {
                        portalSearchIdx = 0
                        portalWaitStreak = 0
                    }
                }
                if (state.roomType != EtRoomType.UNKNOWN) {
                    lastRoomType = state.roomType
                }

                // Cek targetFloor
                if (targetFloor > 0 && floor >= targetFloor) {
                    hud("🗼 Target Floor $targetFloor tercapai -> keluar")
                    leaveTower()
                    return EndlessTowerResult(
                        highestFloor = highestFloor,
                        floorsCleared = (highestFloor - (startFloor ?: floor)).coerceAtLeast(0),
                        angelingBought = angelingBought,
                        deaths = deaths,
                        hitBlocker = false,
                        stopReason = "target_floor_reached"
                    )
                }

                // Watchdog stuck per lantai: JANGAN tap Leave agar jatah Tower Key mingguan (3x) tidak hangus!
                if (System.currentTimeMillis() - lastProgressMs > STUCK_TIMEOUT_MS) {
                    Log.w(TAG, "Stuck di Floor $floor > ${STUCK_TIMEOUT_MS / 1000}s -> berhenti di dalam tower (TIDAK Leave)")
                    hud("⚠ ET macet di F$floor — berhenti (Key aman, tidak Leave)")
                    return EndlessTowerResult(
                        highestFloor = highestFloor,
                        floorsCleared = (highestFloor - (startFloor ?: 1)).coerceAtLeast(0),
                        angelingBought = angelingBought,
                        deaths = deaths,
                        hitBlocker = true,
                        stopReason = "stuck_floor_$floor"
                    )
                }

                when (state.roomType) {
                    EtRoomType.BLESSING_MODAL -> {
                        val row = chooseBlessingRow(state.rawTexts)
                        val selectY = BLESSING_SELECT_YS[row.coerceIn(0, 2)]
                        hud("🗼 F$floor: pilih Blessing #${row + 1}")
                        Log.d(TAG, "Blessing of God -> pilih baris #${row + 1} (y=$selectY)")
                        tap(BLESSING_SELECT_X, selectY)
                        lastProgressMs = System.currentTimeMillis()
                        delay(1500)
                    }

                    EtRoomType.DEATH_DIALOG -> {
                        deaths++
                        Log.w(TAG, "Mati di Floor $floor ($deaths/$maxDeaths)")
                        hud("💀 ET mati ($deaths/$maxDeaths) di F$floor")
                        if (deaths >= maxDeaths) {
                            tapConfirmOrReturn(state.rawTexts)
                            delay(2500)
                            leaveTower()
                            return EndlessTowerResult(
                                highestFloor = highestFloor,
                                floorsCleared = (highestFloor - (startFloor ?: 1)).coerceAtLeast(0),
                                angelingBought = angelingBought,
                                deaths = deaths,
                                hitBlocker = true,
                                stopReason = "max_deaths_reached"
                            )
                        }
                        tapReviveIfPresent(state.rawTexts)
                        delay(3000)
                    }

                    EtRoomType.REST_SHOP_FLOOR -> {
                        if (shopVisitedFloor != floor) {
                            val coinsNow = state.blueCoins
                            if (coinsNow != null && coinsNow < ANGELING_COIN_COST) {
                                Log.d(TAG, "F$floor Rest Room: koin biru=$coinsNow (< $ANGELING_COIN_COST) -> skip toko, langsung portal Timur")
                                shopVisitedFloor = floor
                            } else {
                                hud("🗼 F$floor: belanja Angeling's Blessing...")
                                val bought = handleMerchantShopFloor(coinsNow)
                                angelingBought += bought
                                shopVisitedFloor = floor
                                lastProgressMs = System.currentTimeMillis()
                            }
                        }
                        hud("🗼 F$floor: jalan ke portal Timur...")
                        walkToFloor21ExitPortal()
                        delay(4500)
                    }

                    EtRoomType.CHOICE_TOTEM -> {
                        hud("🗼 F$floor: ke totem persimpangan")
                        val visibleTotemNow = detectBestVisionPoint(EtVisionClass.TOTEM, 0.40f)
                        if (totemReachedFloor != floor && visibleTotemNow == null) {
                            Log.d(TAG, "F$floor: Auto-walk Minimap ke persimpangan T ($TOTEM_MAP_JUNCTION_X,$TOTEM_MAP_JUNCTION_Y)")
                            autoWalkOnRegionMap(TOTEM_MAP_JUNCTION_X, TOTEM_MAP_JUNCTION_Y, walkWaitMs = 3000L)
                            totemReachedFloor = floor
                        } else if (visibleTotemNow != null) {
                            totemReachedFloor = floor
                        }
                        handleChoiceTotemAttack()
                        delay(1000)
                    }

                    EtRoomType.CHOICE_CHEST -> {
                        hud("🗼 F$floor: menuju peti harta")
                        if (chestReachedFloor != floor) {
                            Log.d(TAG, "F$floor: Auto-walk Minimap ke ruang peti kiri ($TOTEM_MAP_CHEST_X,$TOTEM_MAP_CHEST_Y)")
                            autoWalkOnRegionMap(TOTEM_MAP_CHEST_X, TOTEM_MAP_CHEST_Y, walkWaitMs = 2400L)
                            chestReachedFloor = floor
                            handleChoiceChestAttack(allowJoystickFallback = false)
                        } else {
                            handleChoiceChestAttack(allowJoystickFallback = true)
                        }
                        delay(1000)
                    }

                    EtRoomType.BOSS_ACTIVE -> {
                        hud("🗼 F$floor: lawan Boss MVP")
                        if (bossEngagedFloor != floor) {
                            ensureAutoFightOn()
                            // Jalan mulus ke tengah arena Boss via Minimap Auto-Walk (tanpa patah-patah)
                            autoWalkOnRegionMap(BOSS_MAP_CENTER_X, BOSS_MAP_CENTER_Y, walkWaitMs = 2000L)
                            tap(TARGET_LOCK_X, TARGET_LOCK_Y)
                            tap(ATTACK_BTN_X, ATTACK_BTN_Y)
                            bossEngagedFloor = floor
                        } else {
                            tap(TARGET_LOCK_X, TARGET_LOCK_Y)
                            tap(ATTACK_BTN_X, ATTACK_BTN_Y)
                        }
                        delay(2500)
                    }

                    EtRoomType.BOSS_PORTAL -> {
                        if (shouldEngageBossCenterFirst(floor, bossEngagedFloor)) {
                            hud("🗼 F$floor: cek/lawan Boss di tengah...")
                            Log.d(TAG, "F$floor: Claimed tampil tapi Boss belum di-engage -> ke tengah & aktifkan Auto-Fight dulu")
                            ensureAutoFightOn()
                            autoWalkOnRegionMap(BOSS_MAP_CENTER_X, BOSS_MAP_CENTER_Y, walkWaitMs = 2200L)
                            tap(TARGET_LOCK_X, TARGET_LOCK_Y)
                            tap(ATTACK_BTN_X, ATTACK_BTN_Y)
                            bossEngagedFloor = floor
                            delay(3000)
                        } else {
                            hud("🗼 F$floor: cek lokasi portal & jalan...")
                            ensureAutoFightOff()
                            when (scan360AndSteerToPortal(blueOnly = false)) {
                                PortalSteerResult.CENTERED -> {
                                    portalWaitStreak++
                                    if (portalWaitStreak <= 2) {
                                        Log.d(TAG, "Tepat di pusat portal -> tunggu 5.5s (ke-$portalWaitStreak)")
                                        delay(5500)
                                    } else {
                                        // Sudah tunggu 2x tapi belum pindah -> pindah ke kuadran berikutnya via Minimap Auto-Walk
                                        portalWaitStreak = 0
                                        val (qx, qy) = BOSS_MAP_QUADRANTS[portalSearchIdx % BOSS_MAP_QUADRANTS.size]
                                        portalSearchIdx++
                                        Log.d(TAG, "Auto-walk Minimap ke kuadran Boss #$portalSearchIdx ($qx,$qy)")
                                        autoWalkOnRegionMap(qx, qy, walkWaitMs = 2200L)
                                    }
                                }
                                PortalSteerResult.APPROACHING -> {
                                    // Portal masih terlihat & karakter sedang mendekat — JANGAN tinggalkan via Region Map!
                                    portalWaitStreak = 0
                                    delay(250)
                                }
                                PortalSteerResult.NOT_VISIBLE -> {
                                    // Setelah putar kamera 360° tetap belum terlihat (mis. mode 2.5D) -> geser via Minimap
                                    portalWaitStreak = 0
                                    val (qx, qy) = BOSS_MAP_QUADRANTS[portalSearchIdx % BOSS_MAP_QUADRANTS.size]
                                    portalSearchIdx++
                                    Log.d(TAG, "Portal belum terlihat pasca scan 360° -> Auto-walk Minimap kuadran #$portalSearchIdx ($qx,$qy)")
                                    autoWalkOnRegionMap(qx, qy, walkWaitMs = 2200L)
                                }
                            }
                        }
                    }

                    EtRoomType.NORMAL_MOB -> {
                        hud("🗼 F$floor: Auto-Battle mob")
                        ensureAutoFightOn()
                        delay(3500)
                    }

                    EtRoomType.UNKNOWN -> {
                        if (state.rawTexts.any { norm(it.text).contains("mapinfo") }) {
                            Log.d(TAG, "Region Map masih terbuka -> tap X ($MAP_CLOSE_X,$MAP_CLOSE_Y)")
                            tap(MAP_CLOSE_X, MAP_CLOSE_Y)
                            delay(800)
                        } else {
                            val sample = state.rawTexts
                                .filter { it.cxFrac >= 0.55f && it.cyFrac <= 0.52f }
                                .joinToString(" | ") { "${it.text}@(${"%.2f".format(it.cxFrac)},${"%.2f".format(it.cyFrac)})" }
                            Log.d(TAG, "UNKNOWN F$floor sample=[$sample]")
                            delay(1500)
                        }
                    }
                }
            }
        } finally {
            try { touchUp?.invoke() } catch (_: Throwable) {}
            try { closePanels() } catch (_: Throwable) {}
            Log.d(TAG, "=== END EndlessTowerRunner (highest=$highestFloor, angeling=$angelingBought, deaths=$deaths) ===")
        }

        return EndlessTowerResult(
            highestFloor = highestFloor,
            floorsCleared = if (startFloor != null) (highestFloor - startFloor).coerceAtLeast(0) else 0,
            angelingBought = angelingBought,
            deaths = deaths,
            hitBlocker = false,
            stopReason = "stopped"
        )
    }

    // ---- Navigasi Masuk & Pra-Syarat ----

    private suspend fun dismissLeaveGameModalIfPresent(hits: List<OcrTextHit>): Boolean {
        if (hits.any { norm(it.text).contains("leavethegame") }) {
            val cancel = hits.firstOrNull { norm(it.text) == "cancel" && it.cyFrac in 0.55f..0.75f }
            Log.w(TAG, "Modal 'leave the game' terdeteksi -> tap Cancel")
            tap(cancel?.cxFrac ?: 0.422f, cancel?.cyFrac ?: 0.644f)
            delay(800)
            return true
        }
        return false
    }

    private suspend fun navigateAndEnterTower(autoBuyKey: Boolean): Boolean {
        var preHits = runOcrHits()
        if (dismissLeaveGameModalIfPresent(preHits)) {
            preHits = runOcrHits()
        }
        // Jika sudah berdiri di Byalan Island (di sebelah batu Endless Stone), langsung tap batunya dulu tanpa closePanels()
        val alreadyOnByalan = preHits.any { it.cxFrac >= 0.80f && it.cyFrac <= 0.12f && norm(it.text).contains("byalan") }
        val alreadyAtStoneDialog = preHits.any {
            norm(it.text).contains("endlessstone") || norm(it.text).contains("checkprogress") ||
                norm(it.text).contains("pleaseselectstartingfloor")
        }
        if (alreadyOnByalan && !alreadyAtStoneDialog) {
            // Prioritas 1: YOLO11n-seg (ENDLESS_STONE) + putar kamera bila tertutup tebing (!hasWalkableFloor)
            var stonePt = detectBestVisionPoint(EtVisionClass.ENDLESS_STONE, 0.45f)
            if (stonePt == null && visionDetector() != null) {
                for (panTry in 0..2) {
                    if (stonePt != null || !isRunning()) break
                    val frame = detectVisionFrame()
                    val occluded = frame != null && !frame.hasWalkableFloor()
                    val labelNow = if (!occluded) {
                        preHits.firstOrNull { norm(it.text).contains("endlesstower") && it.cyFrac in 0.18f..0.65f }
                    } else null
                    if (labelNow != null) break
                    Log.d(TAG, "Byalan: Endless Stone belum terlihat (occluded=$occluded) -> putar kamera #${panTry + 1}")
                    swipe(0.55f, 0.42f, 0.25f, 0.42f, 450L)
                    delay(550)
                    stonePt = detectBestVisionPoint(EtVisionClass.ENDLESS_STONE, 0.45f)
                }
            }
            if (stonePt != null) {
                Log.d(TAG, "Sudah di Byalan Island -> tap batu Endless Stone via YOLO-seg di (${stonePt.first},${stonePt.second})")
                tap(stonePt.first, stonePt.second)
            } else {
                Log.d(TAG, "Sudah di Byalan Island -> cari label batu Endless Stone via OCR")
                val stoneLabel = runOcrHits().firstOrNull { norm(it.text).contains("endlesstower") && it.cyFrac in 0.18f..0.65f }
                if (stoneLabel != null) {
                    tap(stoneLabel.cxFrac, (stoneLabel.cyFrac + 0.14f).coerceAtMost(0.75f))
                } else {
                    tap(0.545f, 0.480f)
                }
            }
            delay(1500)
        }

        val afterDirectHits = runOcrHits()
        val readyAtStoneOrPicker = afterDirectHits.any {
            norm(it.text).contains("endlessstone") ||
                norm(it.text).contains("checkprogress") ||
                norm(it.text).contains("pleaseselectstartingfloor")
        }

        if (!readyAtStoneOrPicker) {
            for (attempt in 1..2) {
                if (!isRunning()) return false
                hud("🗼 buka Carnival -> Endless Tower ($attempt/2)")
                if (!openCarnivalAndTapEndlessTower()) {
                    closePanels()
                    delay(1500)
                    continue
                }
                // Cek dialog Butterfly Wing jika di luar Byalan Island
                delay(1500)
                val hits = runOcrHits()
                if (isButterflyWingDialogVisible(hits)) {
                    val confirm = hits.firstOrNull { norm(it.text).contains("confirm") && it.cyFrac in 0.55f..0.78f }
                    tap(confirm?.cxFrac ?: BW_CONFIRM_X, confirm?.cyFrac ?: BW_CONFIRM_Y)
                    hud("🗼 teleport ke Byalan Island...")
                    delay(6000)
                    continue
                }
                break
            }
        }

        // Tunggu tiba di dialog NPC Endless Stone atau Floor Picker (maks 25 detik)
        val deadline = System.currentTimeMillis() + 25_000L
        var atStone = false
        var atFloorPicker = false
        var tappedStoneFallback = false
        while (isRunning() && System.currentTimeMillis() < deadline) {
            val hits = runOcrHits()
            if (hits.any { norm(it.text).contains("pleaseselectstartingfloor") }) {
                atFloorPicker = true
                atStone = true
                break
            }
            if (hits.any {
                    norm(it.text).contains("endlessstone") ||
                        norm(it.text).contains("checkprogress") ||
                        (norm(it.text) == "enter" && it.cxFrac >= 0.75f)
                }) {
                atStone = true
                break
            }
            // Jika karakter sudah di Byalan Island tepat di depan batu tapi dialog belum terbuka, tap batu sekali
            if (!tappedStoneFallback && deadline - System.currentTimeMillis() < 17_000L) {
                val onByalan = hits.any { it.cxFrac >= 0.80f && it.cyFrac <= 0.12f && norm(it.text).contains("byalan") }
                if (onByalan) {
                    Log.d(TAG, "Sudah di Byalan Island -> tap batu Endless Stone langsung")
                    tap(0.545f, 0.480f)
                    tappedStoneFallback = true
                }
            }
            delay(1800)
        }
        if (!atStone) {
            Log.w(TAG, "Tidak sampai di NPC Endless Stone")
            return false
        }

        // Tap Enter (kecuali sudah di Floor Picker) -> pilih lantai tertinggi yang terbuka -> tangani Auto-Party modal
        if (!atFloorPicker) {
            tap(NPC_BTN_X, NPC_ENTER_Y)
            delay(1200)
        }
        val pickerBmp = capture()
        val chosenFloorY = pickerBmp?.let { findHighestUnlockedFloorY(it) } ?: FLOOR_1_BTN_Y
        pickerBmp?.recycle()
        Log.d(TAG, "Pilih starting floor di y=$chosenFloorY")
        tap(FLOOR_1_BTN_X, chosenFloorY)
        delay(3500)

        var hits = runOcrHits()
        val hasPartyModal = hits.any {
            it.cxFrac in 0.25f..0.78f && it.cyFrac in 0.28f..0.72f &&
                (norm(it.text).contains("formparty") || norm(it.text).contains("party"))
        }
        if (hasPartyModal) {
            Log.d(TAG, "Modal Form Party terdeteksi -> Confirm & tutup panel Party")
            val confirmBtn = hits.firstOrNull { norm(it.text).contains("confirm") && it.cyFrac in 0.55f..0.75f }
            tap(confirmBtn?.cxFrac ?: PARTY_CONFIRM_X, confirmBtn?.cyFrac ?: PARTY_CONFIRM_Y)
            delay(1400)
            tap(PARTY_CLOSE_X, PARTY_CLOSE_Y)
            delay(1200)
            // Jika menutup panel Party ikut menutup Floor Picker, buka ulang Endless Stone -> Enter
            var afterPartyHits = runOcrHits()
            if (afterPartyHits.none { norm(it.text).contains("pleaseselectstartingfloor") }) {
                Log.d(TAG, "Floor Picker tertutup pasca Auto-Party -> buka ulang Endless Stone")
                val stoneLabel = afterPartyHits.firstOrNull {
                    norm(it.text).contains("endlesstower") && it.cyFrac in 0.18f..0.65f
                }
                if (stoneLabel != null) {
                    tap(stoneLabel.cxFrac, (stoneLabel.cyFrac + 0.14f).coerceAtMost(0.75f))
                } else {
                    openCarnivalAndTapEndlessTower()
                }
                delay(1800)
                tap(NPC_BTN_X, NPC_ENTER_Y)
                delay(1200)
            }
            tap(FLOOR_1_BTN_X, chosenFloorY)
            delay(3500)
            hits = runOcrHits()
        }

        // Cek apakah kekurangan Tower Key (toast singkat ATAU panel Floor Picker masih tetap terbuka setelah tap)
        val missingKey = hits.any {
            norm(it.text).contains("towerkey") ||
                norm(it.text).contains("insufficient") ||
                norm(it.text).contains("pleaseselectstartingfloor")
        }
        if (missingKey) {
            if (!autoBuyKey) {
                hud("⚠ Tower Key habis (auto-buy OFF)")
                closePanels()
                return false
            }
            hud("🗼 beli 1 Tower Key (50k Zeny)...")
            if (!buyTowerKeyFromSundries()) return false
            // Kembali ke batu Endless Stone (cari via OCR label 'Endless Tower' karena kamera berputar pasca Sundries Store)
            val postBuyHits = runOcrHits()
            val stoneLabel = postBuyHits.firstOrNull { norm(it.text).contains("endlesstower") && it.cyFrac in 0.18f..0.65f }
            if (stoneLabel != null) {
                Log.d(TAG, "Tap batu Endless Stone pasca beli key di (${stoneLabel.cxFrac},${stoneLabel.cyFrac + 0.14f})")
                tap(stoneLabel.cxFrac, (stoneLabel.cyFrac + 0.14f).coerceAtMost(0.75f))
                delay(1600)
            } else {
                openCarnivalAndTapEndlessTower()
                delay(3500)
            }
            tap(NPC_BTN_X, NPC_ENTER_Y)
            delay(1200)
            tap(FLOOR_1_BTN_X, chosenFloorY)
            delay(2000)
        }

        // Tunggu loading masuk ke Floor 1
        val loadDeadline = System.currentTimeMillis() + 15_000L
        while (isRunning() && System.currentTimeMillis() < loadDeadline) {
            if (readHudState().inTower) return true
            delay(1500)
        }
        return readHudState().inTower
    }

    private suspend fun buyTowerKeyFromSundries(): Boolean {
        // Tutup panel Floor Picker (X di 1240, 46)
        tap(0.969f, 0.064f)
        delay(900)

        // 1. Lipat toolbar kanan-atas jika sedang terbuka penuh agar separuh kanan layar bersih
        var worldHits = runOcrHits()
        if (isTopRightToolbarExpanded(worldHits)) {
            Log.d(TAG, "Toolbar kanan-atas terbuka -> lipat dulu sebelum cari Sundries Store")
            tap(TOOLBAR_TOGGLE_X, TOOLBAR_TOGGLE_Y)
            delay(700)
            worldHits = runOcrHits()
        }

        // 2. Cari NPC Vienna Lindra (Sundries Store) lewat YOLO-seg (jika tersedia) lalu OCR; putar kamera 3D jika tertutup bukit
        var npcPt = detectBestVisionPoint(EtVisionClass.NPC_SUNDRIES) ?: findSundriesNpcTapPoint(worldHits)
        for (panTry in 0..3) {
            if (npcPt != null || !isRunning()) break
            if (panTry < 3) {
                Log.d(TAG, "Sundries Store belum terlihat -> putar kamera 90° (ke-${panTry + 1}/3)")
                swipe(0.32f, 0.35f, 0.62f, 0.35f, 350L)
                delay(700)
            } else {
                Log.d(TAG, "Sundries Store masih tertutup -> tap tombol mata 3D (648, 547) untuk reset kamera")
                tap(0.506f, 0.760f)
                delay(900)
            }
            worldHits = runOcrHits()
            npcPt = detectBestVisionPoint(EtVisionClass.NPC_SUNDRIES) ?: findSundriesNpcTapPoint(worldHits)
        }

        if (npcPt != null) {
            Log.d(TAG, "Tap NPC Sundries Store via OCR di (${npcPt.first},${npcPt.second})")
            tap(npcPt.first, npcPt.second)
        } else {
            Log.w(TAG, "Label Sundries Store tetap tidak terlihat setelah 360° -> fallback tap (0.352, 0.535)")
            tap(0.352f, 0.535f)
        }
        delay(1800)

        // Verifikasi dialog NPC terbuka lalu tap tombol "Sundries Store" di sisi kanan
        val dialogHits = runOcrHits()
        val sundriesBtn = dialogHits.firstOrNull {
            it.cxFrac >= 0.72f && (norm(it.text).contains("sundries") || norm(it.text).contains("store"))
        }
        if (sundriesBtn != null) {
            tap(sundriesBtn.cxFrac, sundriesBtn.cyFrac)
        } else {
            Log.w(TAG, "Dialog Sundries Store tidak terdeteksi — batal beli key")
            hud("⚠ NPC Sundries Store tidak ketemu")
            return false
        }
        delay(1200)

        // Verifikasi panel Store terbuka dan cek stok mingguan Tower Key
        val storeHits = runOcrHits()
        val hasTowerKey = storeHits.any { norm(it.text).contains("towerkey") }
        if (!hasTowerKey) {
            Log.w(TAG, "Panel Sundries Store tidak menampilkan Tower Key")
            tap(STORE_CLOSE_X, STORE_CLOSE_Y)
            delay(700)
            return false
        }
        if (isTowerKeyOutOfStock(storeHits)) {
            Log.w(TAG, "Stok mingguan Tower Key habis (Remaining: 0)")
            hud("⚠ Stok mingguan Tower Key habis (0/3)")
            tap(STORE_CLOSE_X, STORE_CLOSE_Y)
            delay(700)
            return false
        }

        // Beli 1 Tower Key (50.000 Zeny)
        tap(SUNDRIES_KEY_BUY_X, SUNDRIES_KEY_BUY_Y)
        delay(900)
        tap(MODAL_PURCHASE_X, MODAL_PURCHASE_Y)
        delay(1000)
        tap(STORE_CLOSE_X, STORE_CLOSE_Y)
        delay(900)
        Log.d(TAG, "Berhasil membeli 1 Tower Key dari Sundries Store")
        return true
    }

    private suspend fun openCarnivalAndTapEndlessTower(): Boolean {
        // Pastikan toolbar kanan-atas terbuka lalu tap Carnival
        var hits = runOcrHits()
        if (dismissLeaveGameModalIfPresent(hits)) {
            hits = runOcrHits()
        }
        if (!isCarnivalPanelOpen(hits)) {
            val carnivalIcon = hits.firstOrNull {
                it.cxFrac in 0.55f..0.82f && it.cyFrac <= 0.16f && norm(it.text) == "carnival"
            }
            if (carnivalIcon != null) {
                tap(carnivalIcon.cxFrac, (carnivalIcon.cyFrac - 0.025f).coerceAtLeast(0.03f))
            } else {
                tap(TOOLBAR_TOGGLE_X, TOOLBAR_TOGGLE_Y)
                delay(900)
                tap(CARNIVAL_X, CARNIVAL_Y)
            }
            delay(1500)
            hits = runOcrHits()
        }
        if (!isCarnivalPanelOpen(hits)) {
            Log.w(TAG, "Panel Carnival gagal terbuka")
            return false
        }
        val etHit = hits.firstOrNull { norm(it.text).contains("endlesstower") }
        if (etHit != null) {
            tap(etHit.cxFrac, (etHit.cyFrac - 0.06f).coerceAtLeast(0.15f))
        } else {
            tap(ET_CARNIVAL_X, ET_CARNIVAL_Y)
        }
        delay(1200)
        val popupHits = runOcrHits()
        val goNow = popupHits.firstOrNull { norm(it.text).contains("gonow") }
        tap(goNow?.cxFrac ?: GO_NOW_X, goNow?.cyFrac ?: GO_NOW_Y)
        return true
    }

    // ---- Handler Ruangan Khusus ----

    private suspend fun handleMerchantShopFloor(hudBlueCoins: Int?): Int {
        ensureAutoFightOff()
        // Gunakan Minimap Auto-Walk langsung ke depan meja Louis (ceruk Selatan) — mulus & kebal beda kecepatan/mount!
        Log.d(TAG, "Auto-walk Minimap ke NPC Louis ($FLOOR21_MAP_MERCHANT_X,$FLOOR21_MAP_MERCHANT_Y)")
        autoWalkOnRegionMap(FLOOR21_MAP_MERCHANT_X, FLOOR21_MAP_MERCHANT_Y, walkWaitMs = 3200L)

        var storeOpen = false
        for (openTry in 1..2) {
            if (!isRunning()) return 0
            val visionNpc = detectBestVisionPoint(EtVisionClass.NPC_MERCHANT)
            val npcPt = visionNpc ?: findMerchantNpcTapPoint(runOcrHits())
            if (npcPt != null) {
                Log.d(TAG, "Tap NPC Louis (Merchant) via ${if (visionNpc != null) "YOLO-seg" else "OCR"} di (${npcPt.first},${npcPt.second}) (ke-$openTry/2)")
                tap(npcPt.first, npcPt.second)
            } else {
                Log.d(TAG, "Label Louis tidak terbaca -> fallback tap ($MERCHANT_NPC_TAP_X,$MERCHANT_NPC_TAP_Y)")
                tap(MERCHANT_NPC_TAP_X, MERCHANT_NPC_TAP_Y)
            }
            delay(1800)

            val dialogHits = runOcrHits()
            val merchantBtn = dialogHits.firstOrNull {
                it.cxFrac >= 0.72f &&
                    (norm(it.text).contains("mysterious") || norm(it.text).contains("merchant") || norm(it.text).contains("endless"))
            }
            if (merchantBtn != null) {
                tap(merchantBtn.cxFrac, merchantBtn.cyFrac)
            } else {
                tap(NPC_BTN_X, NPC_MERCHANT_Y)
            }
            delay(1200)

            val checkStore = runOcrHits()
            if (checkStore.any {
                    norm(it.text) == "store" || norm(it.text).contains("endlessatk") ||
                        norm(it.text).contains("endlessmatk") || norm(it.text).contains("angeling")
                }) {
                storeOpen = true
                break
            }
            Log.w(TAG, "Panel Store Mysterious Endless Merchant belum terbuka (ke-$openTry/2) -> coba langkah maju sedikit")
            swipe(JOY_CX, JOY_CY, JOY_CX + 0.06f, JOY_CY - 0.06f, 600L)
            delay(700)
        }

        if (!storeOpen) {
            Log.w(TAG, "Gagal membuka Store Mysterious Endless Merchant")
            hud("⚠ Toko ET gagal dibuka")
            return 0
        }

        val storeHits = runOcrHits()
        val coins = parseBlueCoins(storeHits, inStorePanel = true) ?: hudBlueCoins ?: 0
        val stacks = computeAngelingStacks(coins)
        Log.d(TAG, "Mysterious Endless Merchant: coins=$coins -> beli $stacks stack Angeling's Blessing")
        if (stacks <= 0) {
            tap(STORE_CLOSE_X, STORE_CLOSE_Y)
            delay(700)
            return 0
        }

        // Scroll 2x ke paling bawah agar Angeling's Blessing tampil, lalu cari barisnya via OCR
        swipe(STORE_SCROLL_X, STORE_SCROLL_START_Y, STORE_SCROLL_X, STORE_SCROLL_END_Y, 500L)
        delay(500)
        swipe(STORE_SCROLL_X, STORE_SCROLL_START_Y, STORE_SCROLL_X, STORE_SCROLL_END_Y, 500L)
        delay(600)

        val bottomHits = runOcrHits()
        val angelingY = findAngelingPriceTapY(bottomHits) ?: ANGELING_PRICE_Y
        Log.d(TAG, "Tap tombol harga Angeling's Blessing di ($ANGELING_PRICE_X, $angelingY)")
        tap(ANGELING_PRICE_X, angelingY)
        delay(800)
        repeat((stacks - 1).coerceAtLeast(0)) {
            tap(MODAL_PLUS_X, MODAL_PLUS_Y)
            delay(250)
        }
        tap(MODAL_PURCHASE_X, MODAL_PURCHASE_Y)
        delay(900)
        tap(STORE_CLOSE_X, STORE_CLOSE_Y)
        delay(800)
        hud("🗼 beli ${stacks}x Angeling's Blessing (+${stacks * 5}% HP Regen)")
        return stacks
    }

    /**
     * Gerakkan karakter secara mulus & kontinu menggunakan Minimap Auto-Walk bawaan game
     * (tidak patah-patah seperti langkah joystick per frame).
     */
    private suspend fun autoWalkOnRegionMap(targetXFrac: Float, targetYFrac: Float, walkWaitMs: Long = 2000L) {
        tap(MINIMAP_TAP_X, MINIMAP_TAP_Y)
        delay(900)
        tap(targetXFrac, targetYFrac)
        // Biarkan pathfinding berjalan dulu lalu tutup Region Map via closePanels() (PressBack terbukti 100% langsung menutup peta;
        // tap X di ujung kanan x=1241 lewat RootTouch raw evdev sering meleset di tepi bezel).
        delay(walkWaitMs.coerceAtLeast(1800L))
        closePanels()
        delay(450)
        if (runOcrHits().any { norm(it.text).contains("mapinfo") }) {
            tap(MAP_CLOSE_X, MAP_CLOSE_Y)
            delay(650)
        }
    }

    private fun detectVisionFrame(minConf: Float = 0.35f): EtVisionFrameResult? {
        val det = visionDetector() ?: return null
        val bmp = capture() ?: return null
        return try {
            det.detectFrame(bmp, minConf)
        } finally {
            if (!bmp.isRecycled) bmp.recycle()
        }
    }

    private fun detectBestVisionPoint(cls: EtVisionClass, minConf: Float = 0.40f): Pair<Float, Float>? {
        val frame = detectVisionFrame(minConf) ?: return null
        val hit = frame.best(cls, minConf) ?: return null
        return hit.cxFrac to hit.cyFrac
    }

    /**
     * Luncur mulus menuju objek target YOLO11n-seg (`TOTEM` / `CHEST_CLOSED` / dll.) dengan
     * panduan mask `WALKABLE_FLOOR` agar tetap berada di jalur jalan/jembatan.
     * Mengembalikan koordinat terakhir objek bila terlihat (atau `null` bila tidak terlihat).
     */
    private suspend fun steerTowardVisionTarget(
        cls: EtVisionClass,
        minConf: Float = 0.40f,
        maxSteps: Int = 3,
        stopDist: Float = 0.14f
    ): Pair<Float, Float>? {
        if (visionDetector() == null) return null

        // Jalur utama: tahan analog kontinu sambil arahkan live ke target hingga masuk jarak dekat
        val downFn = touchDown
        val moveFn = touchMove
        val upFn = touchUp
        if (downFn != null && moveFn != null && upFn != null) {
            val firstFrame = detectVisionFrame(0.35f) ?: return null
            val firstHit = firstFrame.best(cls, minConf) ?: return null
            var lastSeen: Pair<Float, Float> = firstHit.cxFrac to firstHit.cyFrac
            val firstWalk: ((Float, Float) -> Boolean)? = if (firstFrame.hasWalkableFloor()) {
                { x, y -> firstFrame.isWalkableAt(x, y) }
            } else null
            val firstStick = computeAnalogStickTarget(firstHit.cxFrac, firstHit.cyFrac, stopDist, firstWalk)
                ?: return lastSeen
            if (downFn(JOY_CX, JOY_CY)) {
                try {
                    delay(35)
                    moveFn(firstStick.first, firstStick.second)
                    Log.d(TAG, "Analog HOLD $cls -> (${firstHit.cxFrac},${firstHit.cyFrac}) floorMask=${firstWalk != null}")
                    val startMs = System.currentTimeMillis()
                    var missed = 0
                    while (isRunning() && System.currentTimeMillis() - startMs < 3500L) {
                        delay(80)
                        val fr = detectVisionFrame(0.35f) ?: break
                        val hit = fr.best(cls, minConf)
                        if (hit == null) {
                            missed++
                            if (missed >= 3) break
                            continue
                        }
                        missed = 0
                        lastSeen = hit.cxFrac to hit.cyFrac
                        val walk: ((Float, Float) -> Boolean)? = if (fr.hasWalkableFloor()) {
                            { x, y -> fr.isWalkableAt(x, y) }
                        } else null
                        val nextStick = computeAnalogStickTarget(hit.cxFrac, hit.cyFrac, stopDist, walk)
                        if (nextStick == null) {
                            Log.d(TAG, "Analog ARRIVED $cls (${hit.cxFrac},${hit.cyFrac}) dalam ${System.currentTimeMillis() - startMs}ms")
                            return lastSeen
                        }
                        moveFn(nextStick.first, nextStick.second)
                    }
                    return lastSeen
                } finally {
                    upFn()
                }
            }
        }

        // Fallback non-root: langkah swipe biasa
        var lastSeen: Pair<Float, Float>? = null
        for (step in 1..maxSteps) {
            if (!isRunning()) return lastSeen
            val frame = detectVisionFrame(0.35f) ?: return lastSeen
            val target = frame.best(cls, minConf) ?: return lastSeen
            lastSeen = target.cxFrac to target.cyFrac
            val isWalkable: ((Float, Float) -> Boolean)? = if (frame.hasWalkableFloor()) {
                { x, y -> frame.isWalkableAt(x, y) }
            } else null
            val move = computeFloorAwareJoystickSwipe(target.cxFrac, target.cyFrac, stopDist, isWalkable)
            if (move == null) {
                Log.d(TAG, "Vision steer $cls tiba di jarak dekat (${target.cxFrac},${target.cyFrac}) langkah #$step")
                return lastSeen
            }
            Log.d(TAG, "Vision steer $cls #$step -> (${target.cxFrac},${target.cyFrac}) dur=${move.durationMs}ms floorMask=${isWalkable != null}")
            swipe(move.startX, move.startY, move.endX, move.endY, move.durationMs)
            delay(320)
        }
        return lastSeen
    }

    /**
     * Langkahkan karakter maju mengikuti bagian tengah koridor/jembatan berdasarkan mask `WALKABLE_FLOOR`.
     */
    private suspend fun stepAlongWalkableFloor(durationMs: Long = 520L): Boolean {
        val frame = detectVisionFrame(0.35f) ?: return false
        if (!frame.hasWalkableFloor()) return false
        val heading = EtVisionDetector.computeForwardWalkableHeading(CHAR_FEET_X, CHAR_FEET_Y) { x, y ->
            frame.isWalkableAt(x, y)
        } ?: return false
        val endX = (JOY_CX + heading.first * 0.085f).coerceIn(0.03f, 0.32f)
        val endY = (JOY_CY + heading.second * 0.145f).coerceIn(0.55f, 0.96f)
        Log.d(TAG, "Walkable-floor lane step -> (${"%.2f".format(heading.first)},${"%.2f".format(heading.second)}) dur=${durationMs}ms")
        swipe(JOY_CX, JOY_CY, endX, endY, durationMs)
        delay(350)
        return true
    }

    private enum class PortalSteerResult { CENTERED, APPROACHING, NOT_VISIBLE }

    /**
     * Cek lokasi portal di layar saat ini; jika belum terlihat di depan kamera, putar kamera 3D cepat
     * (maks 2× ~120° = sapuan 360° penuh dalam ~1.5 detik) lalu langsung tahan analog menuju portalnya.
     */
    private suspend fun scan360AndSteerToPortal(blueOnly: Boolean = false): PortalSteerResult {
        val direct = steerOntoVisiblePortalFast(blueOnly)
        if (direct != PortalSteerResult.NOT_VISIBLE) return direct
        for (pan in 1..2) {
            if (!isRunning()) return PortalSteerResult.NOT_VISIBLE
            Log.d(TAG, "Portal belum terlihat -> putar kamera 3D cek 360° (#$pan/2)")
            swipe(0.68f, 0.34f, 0.24f, 0.34f, 320L)
            delay(380)
            val res = steerOntoVisiblePortalFast(blueOnly)
            if (res != PortalSteerResult.NOT_VISIBLE) return res
        }
        return PortalSteerResult.NOT_VISIBLE
    }

    /**
     * Loop cepat khusus piksel/YOLO-seg (TANPA OCR 2 detik di sela langkah) untuk meluncur mulus
     * ke pusat portal berwarna yang sudah terlihat di layar sambil menghindari dinding/pagar
     * memakai mask `WALKABLE_FLOOR`.
     * Prioritas deteksi: model `YOLO11n-seg` (`EtVisionClass.PORTAL`) bila sudah di-deploy,
     * fallback ke `findColoredPortalCenter()` berbasis warna.
     *
     * @param blueOnly `true` pada Rest Floor (Lantai 21/41/61) agar obor api oranye/merah di sebelah pintu
     *   tidak pernah dikira portal oranye/merah.
     */
    private suspend fun steerOntoVisiblePortalFast(blueOnly: Boolean = false): PortalSteerResult {
        val baseAllowed: Set<String>? = if (blueOnly) setOf("BLUE") else null
        // Jalur utama (Root evdev): tekan & tahan analog kontinu sambil arahkan real-time ke portal
        // sampai kaki karakter benar-benar masuk pusat portal (mulus 1 tarikan tanpa patah-patah!).
        val downFn = touchDown
        val moveFn = touchMove
        val upFn = touchUp
        if (downFn != null && moveFn != null && upFn != null) {
            val firstBmp = capture() ?: return PortalSteerResult.NOT_VISIBLE
            val firstFrame = visionDetector()?.detectFrame(firstBmp, 0.35f)
            val firstVh = firstFrame?.best(EtVisionClass.PORTAL, 0.45f)
            val firstVp = firstVh?.let { PortalPoint(it.cxFrac, it.cyFrac, 100, "YOLO") }
            val firstPortal = selectBestPortal(
                firstVp,
                firstVh?.confidence ?: 0f,
                findColoredPortalCenter(firstBmp, baseAllowed)
            )
            firstBmp.recycle()
            if (firstPortal == null) return PortalSteerResult.NOT_VISIBLE

            // Kunci warna portal yang sedang dituju agar aura api/obor warna lain tidak membajak tracking di tengah jalan!
            val lockedColors: Set<String>? = when {
                blueOnly -> setOf("BLUE")
                firstPortal.colorTag != "YOLO" -> setOf(firstPortal.colorTag)
                else -> null
            }

            val firstWalk: ((Float, Float) -> Boolean)? = if (firstFrame != null && firstFrame.hasWalkableFloor()) {
                { x, y -> firstFrame.isWalkableAt(x, y) }
            } else null
            val firstStick = computeAnalogStickTarget(firstPortal.xFrac, firstPortal.yFrac, PORTAL_CENTER_TOLERANCE, firstWalk)
            if (firstStick == null) {
                Log.d(TAG, "Analog: sudah tepat di pusat portal ${firstPortal.colorTag} (${firstPortal.xFrac},${firstPortal.yFrac})")
                return PortalSteerResult.CENTERED
            }

            if (downFn(JOY_CX, JOY_CY)) {
                try {
                    delay(35)
                    moveFn(firstStick.first, firstStick.second)
                    Log.d(
                        TAG,
                        "Analog HOLD -> ${firstPortal.colorTag} (${"%.3f".format(firstPortal.xFrac)},${"%.3f".format(firstPortal.yFrac)}) " +
                            "stick=(${"%.3f".format(firstStick.first)},${"%.3f".format(firstStick.second)}) floorMask=${firstWalk != null}"
                    )
                    val startMs = System.currentTimeMillis()
                    var missedFrames = 0
                    var tick = 0
                    while (isRunning() && System.currentTimeMillis() - startMs < 5000L) {
                        // Tidur dulu di awal iterasi supaya jalur continue (cur == null) pun tidak busy-spin.
                        delay(ANALOG_PORTAL_POLL_MS)
                        tick++
                        val b = capture() ?: break
                        // Tracking ~10Hz memakai detektor warna super cepat (~6ms) terkunci pada warna portal target
                        // agar karakter tidak kebablasan melewati portal atau terdistraksi obor/aura warna lain.
                        val fastColor = findColoredPortalCenter(b, lockedColors)
                        val cur: PortalPoint?
                        val walkFn: ((Float, Float) -> Boolean)?
                        if (fastColor != null) {
                            cur = fastColor
                            walkFn = null
                        } else {
                            val fr = visionDetector()?.detectFrame(b, 0.35f)
                            val vh = fr?.best(EtVisionClass.PORTAL, 0.45f)
                            val vp = vh?.let { PortalPoint(it.cxFrac, it.cyFrac, 100, "YOLO") }
                            cur = selectBestPortal(vp, vh?.confidence ?: 0f, null)
                            walkFn = if (fr != null && fr.hasWalkableFloor()) {
                                { x, y -> fr.isWalkableAt(x, y) }
                            } else null
                        }
                        b.recycle()
                        if (cur == null) {
                            missedFrames++
                            if (missedFrames >= 3) {
                                Log.d(TAG, "Analog STOP: portal hilang ($missedFrames frame) pada tick #$tick (${System.currentTimeMillis() - startMs}ms)")
                                break
                            }
                            continue
                        }
                        missedFrames = 0
                        val nextStick = computeAnalogStickTarget(cur.xFrac, cur.yFrac, PORTAL_CENTER_TOLERANCE + 0.01f, walkFn)
                        if (nextStick == null) {
                            val elapsed = System.currentTimeMillis() - startMs
                            Log.d(TAG, "Analog CENTERED -> ${cur.colorTag} (${"%.3f".format(cur.xFrac)},${"%.3f".format(cur.yFrac)}) dalam ${elapsed}ms ($tick tick)!")
                            return PortalSteerResult.CENTERED
                        }
                        moveFn(nextStick.first, nextStick.second)
                        if (tick % 4 == 0) {
                            Log.d(TAG, "Analog track #$tick -> ${cur.colorTag} (${"%.3f".format(cur.xFrac)},${"%.3f".format(cur.yFrac)})")
                        }
                    }
                    return PortalSteerResult.APPROACHING
                } finally {
                    upFn()
                }
            }
        }

        // Fallback non-root: langkah swipe bertahap
        var sawPortal = false
        for (step in 1..12) {
            if (!isRunning()) return PortalSteerResult.NOT_VISIBLE
            val bmp = capture() ?: return if (sawPortal) PortalSteerResult.APPROACHING else PortalSteerResult.NOT_VISIBLE
            val frame = visionDetector()?.detectFrame(bmp, 0.35f)
            val visionHit = frame?.best(EtVisionClass.PORTAL, 0.45f)
            val visionPortal = visionHit?.let { PortalPoint(it.cxFrac, it.cyFrac, 100, "YOLO") }
            val colorPortal = findColoredPortalCenter(bmp, baseAllowed)
            val portal = selectBestPortal(visionPortal, visionHit?.confidence ?: 0f, colorPortal)
            bmp.recycle()
            if (portal == null) return if (sawPortal) PortalSteerResult.APPROACHING else PortalSteerResult.NOT_VISIBLE
            sawPortal = true
            val isWalkable: ((Float, Float) -> Boolean)? = if (frame != null && frame.hasWalkableFloor()) {
                { x, y -> frame.isWalkableAt(x, y) }
            } else null
            val move = computeFloorAwareJoystickSwipe(portal.xFrac, portal.yFrac, PORTAL_CENTER_TOLERANCE, isWalkable)
            if (move == null) {
                Log.d(TAG, "Fast-center: tepat di pusat portal ${portal.colorTag} (${portal.xFrac},${portal.yFrac}) pada langkah #$step")
                return PortalSteerResult.CENTERED
            }
            Log.d(TAG, "Fast-center #$step -> ${portal.colorTag} (${portal.xFrac},${portal.yFrac}) dur=${move.durationMs}ms floorMask=${isWalkable != null}")
            swipe(move.startX, move.startY, move.endX, move.endY, move.durationMs)
            delay(280)
        }
        return if (sawPortal) PortalSteerResult.APPROACHING else PortalSteerResult.NOT_VISIBLE
    }

    private suspend fun walkToFloor21ExitPortal() {
        // Rest Floor (Lantai 21/41/61/81) hanya punya portal keluar BIRU di ujung Timur —
        // pakai blueOnly=true agar obor oranye di samping pintu tidak pernah dikira portal oranye!
        autoWalkOnRegionMap(FLOOR21_MAP_EAST_X, FLOOR21_MAP_EAST_Y, walkWaitMs = 2600L)
        when (steerOntoVisiblePortalFast(blueOnly = true)) {
            PortalSteerResult.CENTERED -> Log.d(TAG, "Rest Floor: tepat di portal keluar biru -> tunggu transisi lantai")
            PortalSteerResult.APPROACHING -> Unit
            PortalSteerResult.NOT_VISIBLE -> {
                // Jika sudah tepat di ambang pintu tapi portal biru terhalang tubuh/brazier, dorong lembut ke arah pintu
                stepAlongWalkableFloor(500L)
            }
        }
    }

    private suspend fun handleChoiceTotemAttack() {
        val totemPt = steerTowardVisionTarget(EtVisionClass.TOTEM, minConf = 0.40f, maxSteps = 3, stopDist = 0.15f)
        if (totemPt != null) {
            Log.d(TAG, "Totem terdeteksi YOLO-seg di (${totemPt.first},${totemPt.second}) -> tap & serang")
            tap(totemPt.first, totemPt.second)
            delay(250)
        } else {
            // Fallback bila kamera belum menghadap totem: geser singkat mengikuti lantai aman
            if (!stepAlongWalkableFloor(480L)) {
                swipe(JOY_CX, JOY_CY, JOY_CX - 0.08f, JOY_CY, 500L)
                delay(350)
            }
        }
        tap(TARGET_LOCK_X, TARGET_LOCK_Y)
        repeat(8) {
            if (!isRunning()) return
            tap(ATTACK_BTN_X, ATTACK_BTN_Y)
            delay(320)
        }
    }

    private suspend fun handleChoiceChestAttack(allowJoystickFallback: Boolean) {
        val chestPt = steerTowardVisionTarget(EtVisionClass.CHEST_CLOSED, minConf = 0.45f, maxSteps = 4, stopDist = 0.13f)
        if (chestPt != null) {
            Log.d(TAG, "Peti tertutup terdeteksi YOLO-seg di (${chestPt.first},${chestPt.second}) -> tap & buka")
            tap(chestPt.first, chestPt.second)
            delay(350)
        } else if (allowJoystickFallback) {
            val bmp = capture()
            val move = bmp?.let { computeMinimapRedDotMove(it) }
            bmp?.recycle()
            if (move != null) {
                swipe(move.startX, move.startY, move.endX, move.endY, move.durationMs)
                delay(500)
            } else {
                stepAlongWalkableFloor(520L)
            }
        }
        tap(TARGET_LOCK_X, TARGET_LOCK_Y)
        repeat(5) {
            if (!isRunning()) return
            tap(ATTACK_BTN_X, ATTACK_BTN_Y)
            delay(320)
        }
    }

    private suspend fun leaveTower() {
        tap(LEAVE_BTN_X, LEAVE_BTN_Y)
        delay(1000)
        val hits = runOcrHits()
        val confirm = hits.firstOrNull { norm(it.text).contains("confirm") }
        if (confirm != null) {
            tap(confirm.cxFrac, confirm.cyFrac)
            delay(2500)
        }
    }

    private fun tapConfirmOrReturn(hits: List<OcrTextHit>) {
        val btn = hits.firstOrNull { norm(it.text).contains("return") || norm(it.text).contains("confirm") }
        if (btn != null) tap(btn.cxFrac, btn.cyFrac)
    }

    private fun tapReviveIfPresent(hits: List<OcrTextHit>) {
        val btn = hits.firstOrNull { norm(it.text).contains("revive") || norm(it.text).contains("resurrect") }
        if (btn != null) tap(btn.cxFrac, btn.cyFrac)
    }

    // ---- Pembacaan OCR ----

    private fun toOcrHits(res: OcrResult, w: Int, h: Int): List<OcrTextHit> {
        val hits = ArrayList<OcrTextHit>(res.texts.size)
        for (i in res.texts.indices) {
            val b = res.boxes[i].boundingRect()
            hits.add(
                OcrTextHit(
                    text = res.texts[i],
                    cxFrac = ((b.left + b.right) / 2f) / w.toFloat(),
                    cyFrac = ((b.top + b.bottom) / 2f) / h.toFloat()
                )
            )
        }
        return hits
    }

    private fun readHudState(): EtHudState {
        val ocr = ocrProvider() ?: return EtHudState(false, null, EtRoomType.UNKNOWN, null, emptyList())
        val bmp = capture() ?: return EtHudState(false, null, EtRoomType.UNKNOWN, null, emptyList())
        val w = bmp.width.coerceAtLeast(1)
        val h = bmp.height.coerceAtLeast(1)
        val t0 = System.currentTimeMillis()
        return try {
            // Tahap 1: ROI-Crop + Upscale cepat (~2-5x lebih cepat & teks "Floor 100" 2x lebih tajam)
            val fastRes = ocr.processRegions(bmp, ET_HUD_ROIS, includeAllConfidenceScores = true)
            val fastHits = toOcrHits(fastRes, w, h)
            val fastFloor = parseFloorNumber(fastHits)
            val fastInTower = fastFloor != null || isEndlessTowerBannerVisible(fastHits)
            val fastRoom = classifyRoom(fastHits)
            val hpEmpty = isHpBarDepleted(bmp)

            if (!shouldFallbackToFullFrame(fastInTower, fastRoom, hpEmpty)) {
                val elapsed = System.currentTimeMillis() - t0
                Log.d(TAG, "HUD ROI-OCR ${elapsed}ms: F=$fastFloor room=$fastRoom hits=${fastHits.size}")
                return EtHudState(
                    inTower = fastInTower,
                    floor = fastFloor,
                    roomType = fastRoom,
                    blueCoins = parseBlueCoins(fastHits, inStorePanel = false),
                    rawTexts = fastHits
                )
            }

            // Tahap 2 (hanya saat modal Blessing/Death, HP kosong, UNKNOWN, atau di luar tower):
            // jalankan full-frame pada bitmap yang sama sambil mempertahankan hasil ROI 2x di depan.
            val fullRes = ocr.processImage(bmp, includeAllConfidenceScores = true, contextTag = "et_full_fallback")
            val mergedHits = fastHits + toOcrHits(fullRes, w, h)
            val floor = parseFloorNumber(mergedHits)
            val inTower = floor != null || isEndlessTowerBannerVisible(mergedHits)
            val roomType = classifyRoom(mergedHits)
            val coins = parseBlueCoins(mergedHits, inStorePanel = false)
            val elapsed = System.currentTimeMillis() - t0
            Log.d(TAG, "HUD ROI+Full ${elapsed}ms (hpEmpty=$hpEmpty): F=$floor room=$roomType hits=${mergedHits.size}")
            EtHudState(
                inTower = inTower,
                floor = floor,
                roomType = roomType,
                blueCoins = coins,
                rawTexts = mergedHits
            )
        } catch (t: Throwable) {
            Log.w(TAG, "HUD OCR error: ${t.message}")
            EtHudState(false, null, EtRoomType.UNKNOWN, null, emptyList())
        } finally {
            bmp.recycle()
        }
    }

    private fun runOcrHits(contextTag: String = "et_nav"): List<OcrTextHit> {
        val ocr = ocrProvider() ?: return emptyList()
        val bmp = capture() ?: return emptyList()
        val w = bmp.width.coerceAtLeast(1)
        val h = bmp.height.coerceAtLeast(1)
        return try {
            val res = ocr.processImage(bmp, includeAllConfidenceScores = true, contextTag = contextTag)
            toOcrHits(res, w, h)
        } catch (t: Throwable) {
            Log.w(TAG, "OCR error: ${t.message}")
            emptyList()
        } finally {
            bmp.recycle()
        }
    }
}
