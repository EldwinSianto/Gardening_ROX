package com.roxgarden.daily

import android.graphics.Bitmap
import android.util.Log
import com.roxgarden.ocr.OcrProcessor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import com.roxgarden.core.HudTopLeftReading
import com.roxgarden.core.ScreenId
import com.roxgarden.core.StaminaRules
import com.roxgarden.core.UiScreenGraph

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
    private val setFloatingPassThrough: (Boolean) -> Unit = {}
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

        // Tombol Auto-Fight (sama dengan pengukuran di DailyMissionRunner: ON 93%, OFF 33%).
        private const val AUTO_FIGHT_X = 0.641f
        private const val AUTO_FIGHT_Y = 0.760f
        private val AUTO_FIGHT_RECT = floatArrayOf(0.625f, 0.729f, 0.656f, 0.785f)
        private const val AUTO_FIGHT_CYAN_RATIO = 0.65f
        // Tombol lingkaran kanan baris "All Monsters" di popup "Auto attack nearby monsters".
        private const val AUTO_ALL_MONSTERS_BTN_X = 0.879f
        private const val AUTO_ALL_MONSTERS_BTN_Y = 0.498f

        // Parameter pemantauan pembakaran Odin di spot monster:
        private const val BURN_POLL_MS = 8_000L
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
        // 5 × 2.5s = 12.5 detik tanpa pathfinding, mencegah salah anggap tiba saat transisi loading map.
        private const val ARRIVE_IDLE_STREAK = 5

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

    /**
     * Hitung rasio piksel biru pada bar kedua (SP/Stamina) di HUD kiri-atas.
     * Bar SP berwarna biru (~0.46), sedangkan bar Stamina berwarna cokelat/abu (~0.00).
     */
    private fun secondBarBlueRatio(screen: Bitmap): Float {
        val w = screen.width
        val h = screen.height
        val x0 = (w * 0.125f).toInt().coerceIn(0, w - 1)
        val x1 = (w * 0.220f).toInt().coerceIn(x0, w - 1)
        val y0 = (h * 0.095f).toInt().coerceIn(0, h - 1)
        val y1 = (h * 0.125f).toInt().coerceIn(y0, h - 1)
        var blue = 0
        var total = 0
        var y = y0
        while (y <= y1) {
            var x = x0
            while (x <= x1) {
                val px = screen.getPixel(x, y)
                val r = (px shr 16) and 0xFF
                val b = px and 0xFF
                if (b > r + 40 && b > 130) blue++
                total++
                x += 3
            }
            y += 2
        }
        return if (total > 0) blue.toFloat() / total else 1f
    }

    /** Parse pecahan "cur/max" untuk bar Stamina; bila label tak terbaca, batasi max kelipatan 500. */
    internal fun parseStaminaFraction(text: String, allowAnyMax: Boolean): Pair<Int, Int>? {
        val fixed = LEADING_O_SLASH_REGEX.replace(text, "0")
        val m = STAMINA_FRAC_REGEX.find(fixed) ?: return null
        val cur = m.groupValues[1].toIntOrNull() ?: return null
        val max = m.groupValues[2].toIntOrNull() ?: return null
        if (max !in 1000..10000 || cur !in 0..max) return null
        if (!allowAnyMax && max % 500 != 0) return null
        return cur to max
    }

    /**
     * Baca angka Odin & bar Stamina (jika sedang di area gardening) dari pojok kiri-atas
     * sebuah bitmap layar yang sudah ada.
     *
     * Penting: fungsi ini TIDAK me-recycle [screen] karena pemanggil mungkin masih memakainya
     * (mis. analyzeScreen); hanya crop internal yang di-recycle di finally.
     */
    fun readTopLeftHudFromBitmap(screen: Bitmap): HudTopLeftReading {
        val ocr = ocrProvider() ?: return HudTopLeftReading(null, null)
        val w = screen.width; val h = screen.height
        val stripW = (w * 0.40f).toInt().coerceIn(1, w)
        val stripH = (h * 0.22f).toInt().coerceIn(1, h)

        val crop = try {
            Bitmap.createBitmap(screen, 0, 0, stripW, stripH)
        } catch (t: Throwable) {
            return HudTopLeftReading(null, null)
        }

        val res = try {
            ocr.processImage(crop, includeAllConfidenceScores = true)
        } catch (t: Throwable) {
            Log.w(TAG, "OCR HUD kiri-atas error: ${t.message}"); null
        } finally {
            crop.recycle()
        } ?: return HudTopLeftReading(null, null)

        // 1. Parse angka Odin di bawah ikon Odin kiri-atas.
        val minX = w * 0.205f; val maxX = w * 0.300f
        val minY = h * 0.080f; val maxY = h * 0.175f
        var odin: Int? = null
        for (i in res.texts.indices) {
            val r = res.boxes[i].boundingRect()
            val cx = (r.left + r.right) / 2f
            val cy = (r.top + r.bottom) / 2f
            if (cx !in minX..maxX || cy !in minY..maxY) continue
            val digits = res.texts[i].filter { it.isDigit() }
            val value = digits.toIntOrNull()
            if (value != null && value in 0..ODIN_MAX) {
                Log.d(TAG, "Odin terbaca: $value (box='${res.texts[i]}' at ${cx.toInt()},${cy.toInt()})")
                odin = value
                break
            }
        }

        // 2. Parse bar Stamina (menggantikan SP saat karakter dekat spot gardening).
        // Label "Stamina" di pil kiri sering bergulir (tamina/amina) atau luput di OCR 1×,
        // jadi selain label kita juga memeriksa rasio warna biru bar kedua.
        var hasSpLabel = false
        var hasStaminaLabel = false
        var staminaY: Float? = null
        for (i in res.texts.indices) {
            val r = res.boxes[i].boundingRect()
            val cx = (r.left + r.right) / 2f
            val cy = (r.top + r.bottom) / 2f
            if (cx !in (w * 0.05f)..(w * 0.235f) || cy !in (h * 0.085f)..(h * 0.145f)) continue
            val trimmed = res.texts[i].lowercase().trim()
            if ("amina" in trimmed || "stam" in trimmed || "mina" in trimmed) {
                hasStaminaLabel = true
                staminaY = cy
                break
            }
            if ((trimmed == "sp" || trimmed.startsWith("sp ")) &&
                "stam" !in trimmed && "amina" !in trimmed) {
                hasSpLabel = true
            }
        }

        val blueRatio = secondBarBlueRatio(screen)
        var stamina: Pair<Int, Int>? = null
        if (hasStaminaLabel || (!hasSpLabel && blueRatio < 0.12f)) {
            val targetY = staminaY ?: (h * 0.108f)
            val yMin = if (staminaY != null) staminaY - h * 0.025f else h * 0.088f
            val yMax = if (staminaY != null) staminaY + h * 0.030f else h * 0.140f
            val candidates = res.texts.indices.mapNotNull { i ->
                val r = res.boxes[i].boundingRect()
                val cx = (r.left + r.right) / 2f
                val cy = (r.top + r.bottom) / 2f
                if (cx in (w * 0.06f)..(w * 0.240f) && cy in yMin..yMax) {
                    i to kotlin.math.abs(cy - targetY)
                } else null
            }.sortedBy { it.second }

            for ((idx, _) in candidates) {
                val parsed = parseStaminaFraction(res.texts[idx], allowAnyMax = hasStaminaLabel)
                if (parsed != null) {
                    stamina = parsed
                    break
                }
            }

            // Fallback upscale 3× khusus angka kecil ~11px ("0/4000") bila OCR 1× belum menangkapnya.
            if (stamina == null && !hasSpLabel && blueRatio < 0.12f) {
                val bx0 = (w * 0.120f).toInt().coerceIn(0, w - 1)
                val by0 = (h * 0.085f).toInt().coerceIn(0, h - 1)
                val bw = (w * 0.108f).toInt().coerceAtLeast(1).coerceAtMost(w - bx0)
                val bh = (h * 0.051f).toInt().coerceAtLeast(1).coerceAtMost(h - by0)
                var barCrop: Bitmap? = null
                var scaled: Bitmap? = null
                try {
                    barCrop = Bitmap.createBitmap(screen, bx0, by0, bw, bh)
                    scaled = Bitmap.createScaledBitmap(barCrop, bw * 3, bh * 3, true)
                    val barRes = ocr.processImage(scaled, includeAllConfidenceScores = true)
                    for (t in barRes.texts) {
                        val parsed = parseStaminaFraction(t, allowAnyMax = hasStaminaLabel)
                        if (parsed != null) {
                            stamina = parsed
                            break
                        }
                    }
                    if (stamina == null && barRes.texts.size > 1) {
                        stamina = parseStaminaFraction(
                            barRes.texts.joinToString(""),
                            allowAnyMax = hasStaminaLabel
                        )
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "OCR fallback upscale Stamina error: ${t.message}")
                } finally {
                    if (scaled != null && scaled !== barCrop && !scaled.isRecycled) scaled.recycle()
                    if (barCrop != null && !barCrop.isRecycled) barCrop.recycle()
                }
            }
        }

        if (stamina != null) {
            Log.d(TAG, "Stamina HUD terbaca: ${stamina.first}/${stamina.second} (odin=$odin, blue=${"%.2f".format(blueRatio)})")
        } else {
            Log.d(TAG, "Stamina HUD tidak terbaca (odin=$odin, spLabel=$hasSpLabel, blue=${"%.2f".format(blueRatio)}, strip='${res.texts.joinToString(" | ")}')")
        }
        return HudTopLeftReading(odin, stamina)
    }

    /** Capture layar baru dan baca angka Odin + Stamina di pojok kiri-atas. */
    suspend fun readTopLeftHud(): HudTopLeftReading {
        val screen = captureRetry() ?: return HudTopLeftReading(null, null)
        return try {
            readTopLeftHudFromBitmap(screen)
        } finally {
            if (!screen.isRecycled) screen.recycle()
        }
    }

    /** Baca angka Odin dari pojok kiri-atas layar utama. */
    suspend fun readOdinCount(): Int? = readTopLeftHud().odin

    /**
     * Parse status modal Profil & angka Stamina dari area kartu kanan ("Base Stats").
     * Tidak me-recycle [shot]; hanya crop internal yang di-recycle di finally.
     * @return Pair(profileOpen, staminaPair?)
     */
    private fun parseProfileStamina(shot: Bitmap): Pair<Boolean, Pair<Int, Int>?> {
        val ocr = ocrProvider() ?: return false to null
        val w = shot.width
        val h = shot.height
        val x0 = (w * 0.50f).toInt().coerceIn(0, w - 1)
        val y0 = (h * 0.16f).toInt().coerceIn(0, h - 1)
        val cw = (w * 0.40f).toInt().coerceAtLeast(1).coerceAtMost(w - x0)
        val ch = (h * 0.44f).toInt().coerceAtLeast(1).coerceAtMost(h - y0)
        val crop = try {
            Bitmap.createBitmap(shot, x0, y0, cw, ch)
        } catch (_: Throwable) {
            return false to null
        }

        val res = try {
            ocr.processImage(crop, includeAllConfidenceScores = true)
        } catch (t: Throwable) {
            Log.w(TAG, "Profile stamina OCR error: ${t.message}")
            null
        } finally {
            crop.recycle()
        } ?: return false to null

        val joined = norm(res.texts.joinToString(" "))
        val profileOpen = joined.contains("stamina") ||
            joined.contains("basestats") ||
            joined.contains("baselv") ||
            joined.contains("joblv") ||
            joined.contains("otherinfo")
        if (!profileOpen) return false to null

        var staminaY: Float? = null
        for (i in res.texts.indices) {
            val low = res.texts[i].lowercase()
            if ("stamina" in low || "stam" in low) {
                val r = res.boxes[i].boundingRect()
                staminaY = (r.top + r.bottom) / 2f
                break
            }
        }

        var parsed: Pair<Int, Int>? = null
        if (staminaY != null) {
            val candidates = res.texts.indices.mapNotNull { i ->
                val r = res.boxes[i].boundingRect()
                val cy = (r.top + r.bottom) / 2f
                val dist = kotlin.math.abs(cy - staminaY)
                if (dist <= ch * 0.18f) i to dist else null
            }.sortedBy { it.second }

            for ((idx, _) in candidates) {
                val p = parseStaminaFraction(res.texts[idx], allowAnyMax = true)
                if (p != null) {
                    parsed = p
                    break
                }
            }
        }
        if (parsed == null) {
            for (t in res.texts) {
                val p = parseStaminaFraction(t, allowAnyMax = false)
                if (p != null) {
                    parsed = p
                    break
                }
            }
        }
        Log.d(TAG, "Profile stamina OCR: open=$profileOpen stam=$parsed strip='${res.texts.joinToString(" | ")}'")
        return true to parsed
    }

    /**
     * Buka profil karakter (ketuk avatar kiri-atas), baca Stamina X/4000 di tab Base Stats,
     * lalu tutup modal profil dengan tombol X merah muda.
     */
    suspend fun readStaminaFromProfile(): Pair<Int, Int>? {
        val dimScreen = captureRetry()
        val w = dimScreen?.width?.toFloat() ?: 1280f
        val h = dimScreen?.height?.toFloat() ?: 720f
        dimScreen?.recycle()

        var profileOpen = false
        try {
            // Loloskan sentuhan melalui bubble melayang bila user menaruhnya di kiri-atas.
            setFloatingPassThrough(true)
            try {
                delay(120)
                tap(PROFILE_AVATAR_X * w, PROFILE_AVATAR_Y * h)
                delay(200)
            } finally {
                setFloatingPassThrough(false)
            }
            delay(1300)

            val firstShot = captureRetry() ?: return null
            val firstRes = try {
                parseProfileStamina(firstShot)
            } finally {
                if (!firstShot.isRecycled) firstShot.recycle()
            }
            profileOpen = firstRes.first
            if (!profileOpen) {
                Log.w(TAG, "readStaminaFromProfile: modal profil tidak terbuka")
                return null
            }
            if (firstRes.second != null) return firstRes.second

            // Jika profil terbuka di tab lain (Details / Other Info), ketuk Base Stats dulu.
            Log.d(TAG, "readStaminaFromProfile: pindah ke tab Base Stats")
            tap(PROFILE_BASE_STATS_X * w, PROFILE_BASE_STATS_Y * h)
            delay(1000)

            val secondShot = captureRetry() ?: return null
            return try {
                parseProfileStamina(secondShot).second
            } finally {
                if (!secondShot.isRecycled) secondShot.recycle()
            }
        } finally {
            // Tutup tombol X HANYA jika modal profil memang terbukti terbuka.
            if (profileOpen) {
                tap(PROFILE_CLOSE_X * w, PROFILE_CLOSE_Y * h)
                delay(900)
            }
        }
    }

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
                    if (cx in (w * 0.25f)..(w * 0.90f) && cy in (h * 0.22f)..(h * 0.85f)) {
                        goCandidates.add(cx to cy)
                    }
                }
                panelOpen = !stillOnOdinOrDialog &&
                    (joined.contains("recommendedtrainingpoints") || goCandidates.isNotEmpty())
            }
        }
        screen.recycle()
        // Urutkan kartu dari kiri-atas ke kanan-bawah sehingga slotIndex 0/1/2 konsisten.
        val sorted = goCandidates.sortedWith(compareBy({ (it.second / (h * 0.14f)).toInt() }, { it.first }))
        val goPos = sorted.getOrNull(slotIndex.coerceIn(0, (sorted.size - 1).coerceAtLeast(0)))
        if (!panelOpen) {
            Log.w(TAG, "panel Recommended Training Points tidak terbuka (masih di panel induk/dialog)")
            return false
        }
        val tx = goPos?.first ?: (FIRST_GO_X * w)
        val ty = goPos?.second ?: (FIRST_GO_Y * h)
        Log.d(TAG, "tap Go monster rekomendasi #${slotIndex + 1} (ditemukan ${sorted.size} kartu) -> (${tx.toInt()},${ty.toInt()})")
        hud("⚔ berangkat ke spot monster")
        tap(tx, ty)
        return true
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
     * Cek apakah popup "Auto attack nearby monsters" sedang terbuka dan kembalikan
     * koordinat Y baris "All Monsters" (layar penuh), atau null jika popup tertutup.
     * Penting: TIDAK me-recycle [screen] karena pemanggil yang memegangnya.
     */
    private fun findAutoAttackAllMonstersY(screen: Bitmap): Float? {
        val ocr = ocrProvider() ?: return null
        val w = screen.width; val h = screen.height
        val x0 = (w * 0.65f).toInt().coerceIn(0, w - 1)
        val y0 = (h * 0.36f).toInt().coerceIn(0, h - 1)
        val cw = (w * 0.30f).toInt().coerceAtLeast(1).coerceAtMost(w - x0)
        val ch = (h * 0.36f).toInt().coerceAtLeast(1).coerceAtMost(h - y0)
        val crop = try {
            Bitmap.createBitmap(screen, x0, y0, cw, ch)
        } catch (_: Throwable) {
            return null
        }
        val res = try {
            ocr.processImage(crop, includeAllConfidenceScores = true)
        } catch (_: Throwable) {
            null
        } finally {
            crop.recycle()
        } ?: return null

        for (i in res.texts.indices) {
            val n = norm(res.texts[i])
            if (n.contains("allmonsters") || n.contains("allmonster")) {
                val r = res.boxes[i].boundingRect()
                return y0 + (r.top + r.bottom) / 2f
            }
        }
        val joined = norm(res.texts.joinToString(" "))
        if (joined.contains("autoattack") || joined.contains("nearbymonsters")) {
            return AUTO_ALL_MONSTERS_BTN_Y * h
        }
        return null
    }

    private suspend fun setAutoFight(wantOn: Boolean) {
        repeat(3) { attempt ->
            val screen = captureRetry() ?: return
            val w = screen.width.toFloat(); val h = screen.height.toFloat()
            val ratio = autoFightCyanRatio(screen)
            val isOn = ratio >= AUTO_FIGHT_CYAN_RATIO
            if (!wantOn) {
                screen.recycle()
                if (!isOn) return
                Log.d(TAG, "auto-fight MATIKAN (ke-${attempt + 1}/3)")
                tap(AUTO_FIGHT_X * w, AUTO_FIGHT_Y * h)
                delay(1100)
                return@repeat
            }

            Log.d(TAG, "auto-fight check (ke-${attempt + 1}/3): ratio=${"%.2f".format(ratio)} isOn=$isOn wantOn=true")
            if (isOn) {
                screen.recycle()
                return
            }

            // Saat OFF, mengetuk "auto" hanya membuka popup "Auto attack nearby monsters";
            // kita harus mengetuk tombol bulat "All Monsters" di kanan agar battle benar-benar mulai.
            val popupY = findAutoAttackAllMonstersY(screen)
            screen.recycle()

            if (popupY == null) {
                Log.d(TAG, "auto-fight NYALAKAN: buka popup auto-attack (ke-${attempt + 1}/3)")
                tap(AUTO_FIGHT_X * w, AUTO_FIGHT_Y * h)
                delay(1100)
                val popupScreen = captureRetry()
                val targetY = if (popupScreen != null) {
                    try {
                        findAutoAttackAllMonstersY(popupScreen) ?: (AUTO_ALL_MONSTERS_BTN_Y * h)
                    } finally {
                        popupScreen.recycle()
                    }
                } else {
                    AUTO_ALL_MONSTERS_BTN_Y * h
                }
                Log.d(TAG, "auto-fight NYALAKAN: pilih All Monsters di (${(AUTO_ALL_MONSTERS_BTN_X * w).toInt()}, ${targetY.toInt()})")
                tap(AUTO_ALL_MONSTERS_BTN_X * w, targetY)
                delay(1100)
            } else {
                // Popup sudah terbuka -> jangan ketuk tombol "auto" lagi (malah menutup popup).
                Log.d(TAG, "auto-fight popup sudah terbuka -> langsung pilih All Monsters di (${(AUTO_ALL_MONSTERS_BTN_X * w).toInt()}, ${popupY.toInt()})")
                tap(AUTO_ALL_MONSTERS_BTN_X * w, popupY)
                delay(1100)
            }
        }
    }

    /**
     * Cek apakah teks "pathfinding" sedang muncul di area tengah-atas layar.
     * Crop dibatasi ke area sekitar ikon kompas pathfinding agar OCR cepat dan tidak false-positive.
     */
    private suspend fun isPathfindingVisible(screen: Bitmap): Boolean {
        val ocr = ocrProvider() ?: return false
        val w = screen.width
        val h = screen.height
        val x0 = (w * 0.28f).toInt().coerceIn(0, w - 1)
        val y0 = (h * 0.18f).toInt().coerceIn(0, h - 1)
        val cw = (w * 0.48f).toInt().coerceAtLeast(1).coerceAtMost(w - x0)
        val ch = (h * 0.28f).toInt().coerceAtLeast(1).coerceAtMost(h - y0)
        val crop = Bitmap.createBitmap(screen, x0, y0, cw, ch)
        return try {
            val res = ocr.processImage(crop, includeAllConfidenceScores = false)
            norm(res.texts.joinToString(" ")).contains("pathfinding")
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
        while (System.currentTimeMillis() - startMs < ARRIVE_MAX_WAIT_MS) {
            delay(ARRIVE_POLL_MS)
            val shot = captureRetry() ?: continue
            var done = false
            try {
                // Jika auto-fight sudah nyala otomatis oleh game, berarti sudah tiba & bertarung.
                if (autoFightCyanRatio(shot) >= AUTO_FIGHT_CYAN_RATIO) {
                    Log.d(TAG, "auto-fight sudah aktif otomatis, lanjut burn")
                    done = true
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
                    } else if (isPathfindingVisible(shot)) {
                        sawPathfinding = true
                        idleStreak = 0
                        Log.d(TAG, "masih pathfinding ke spot monster...")
                    } else {
                        idleStreak++
                        Log.d(TAG, "pathfinding tidak terlihat ($idleStreak/$ARRIVE_IDLE_STREAK, saw=$sawPathfinding)")
                        if (idleStreak >= ARRIVE_IDLE_STREAK) {
                            done = true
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
                        onHud = UiScreenGraph.hasHudHpBar(shot) || UiScreenGraph.isLoadingOrDarkScreen(shot)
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
                        deathPos = findDeathResurrect(shot)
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

        try {
            while (System.currentTimeMillis() < endAtMs && !shouldStop()) {
                delay(BURN_POLL_MS)
                if (shouldStop()) break

                if (isCaptchaActive()) {
                    hud("captcha, hunt monster tunggu")
                    continue
                }

                val shot = captureRetry()
                var autoRatio: Float? = null
                var curOdin: Int? = null
                var deathPos: Pair<Float, Float>? = null
                var onHud = true
                if (shot != null) {
                    if (checkCaptcha(shot)) {
                        // checkCaptcha mengambil alih kepemilikan shot saat true; jangan di-recycle.
                        Log.d(TAG, "captcha terdeteksi saat hunt monster")
                        continue
                    }
                    try {
                        onHud = UiScreenGraph.hasHudHpBar(shot) || UiScreenGraph.isLoadingOrDarkScreen(shot)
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
                        deathPos = findDeathResurrect(shot)
                        curOdin = readTopLeftHudFromBitmap(shot).odin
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
