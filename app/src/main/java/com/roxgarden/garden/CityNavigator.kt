package com.roxgarden.garden

import android.graphics.Bitmap
import android.util.Log
import com.roxgarden.ocr.OcrProcessor
import com.roxgarden.ocr.OcrResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import com.roxgarden.core.ScreenId
import com.roxgarden.core.UiAction
import com.roxgarden.core.UiScreenGraph
import com.roxgarden.vision.RoxUiClass
import com.roxgarden.vision.RoxUiDetector

/**
 * FITUR TERPISAH — navigasi ke kota dengan weather boost lewat menu Life > Gardening.
 *
 * Cara membuang:
 *   1. Hapus file ini (CityNavigator.kt)
 *   2. Hapus field cityNavigator + blok navigasi di GardenService (bertanda "CITY NAV")
 *
 * Template yang dibutuhkan di assets/map_icons/:
 *   life_btn.png       — tombol Life di bottom bar
 *   gardening_btn.png  — tile Gardening di menu Ro Life
 *   [plant].png        — ikon tanaman target (set lewat targetPlantAsset)
 */
class CityNavigator(
    private val capture: () -> Bitmap?,
    private val tap: (Float, Float) -> Unit,
    private val ocrProvider: () -> OcrProcessor?,
    private val loadAsset: (String) -> Bitmap?,
    private val tapFrac: (Float, Float) -> Unit = { _, _ -> },  // tap pakai fraksi layar (tombol posisi tetap)
    private val swipe: (Float, Float, Float, Float, Long) -> Unit = { _, _, _, _, _ -> },
    private val regionPx: (String, Bitmap) -> IntArray? = { _, _ -> null },  // ambil bounds region kalibrasi
    private val back: () -> Unit = {},   // tombol Back — tutup panel yang terlanjur terbuka saat gagal
    private val saveGridOrders: (String) -> Unit = {},
    private val loadGridOrders: () -> String? = { null },
    private val uiDetectorProvider: () -> RoxUiDetector? = { null }
) {
    companion object {
        private const val TAG = "CityNavigator"
        // Match benar ~1800 (Gardening 1841), match salah ~10000+. 6000 = tolak match lemah,
        // paksa scroll-search lanjut sampai ikon tanaman yg benar muncul (Life pakai tapFrac, bukan template).
        private const val TEMPLATE_THRESHOLD = 6000.0
        // Ambang ZNCC gabungan RGB untuk ikon tanaman (terukur di device: unlocked/locked >= 0.91,
        // tanaman lain maksimal ~0.63). Kebal terhadap overlay gelap saat tanaman belum terbuka (locked).
        internal const val PLANT_ZNCC_THRESHOLD = 0.75
        private const val PLANT_ZNCC_MARGIN = 6
        private const val PLANT_ZNCC_MIN_STD = 10.0
        private const val D_NAV = 2000L   // delay antar langkah navigasi

        // Tombol UI posisi tetap (fraksi layar) — Life di panel kanan
        private const val LIFE_FX = 0.72f
        private const val LIFE_FY = 0.66f
        // Panah pink bersayap kanan-atas di sub-panel Life (Mining/Fishing/Gardening) untuk balik ke Ro Life
        private const val LIFE_SUBPANEL_BACK_FX = 0.934f
        private const val LIFE_SUBPANEL_BACK_FY = 0.128f
        // Koordinat kalibrasi kartu Gardening di halaman Ro Life (UiScreenGraph.LIFE_SKILLS openEdge)
        private const val LIFE_GARDENING_TILE_FX = 0.379f
        private const val LIFE_GARDENING_TILE_FY = 0.722f

        internal enum class LifeOpenState {
            ALREADY_GARDENING_ENCYCLOPEDIA,
            LIFE_OVERVIEW,
            OTHER_LIFE_SUBPANEL,
            UNKNOWN
        }

        private val OTHER_LIFE_SUBPANEL_MARKERS = listOf(
            "mining encyclopedia", "mining level",
            "fishing encyclopedia", "fishing level",
            "smelting encyclopedia", "smelting level",
            "cooking encyclopedia", "cooking level",
            "crafting encyclopedia", "crafting level"
        )
        private val LIFE_OVERVIEW_PEERS = listOf("mining", "fishing", "smelting", "cooking")

        /**
         * Klasifikasikan layar yang muncul tepat setelah mengetuk ikon `Life`.
         * Di ROX, bila sebelumnya `Gardening Encyclopedia` ditutup lewat `PressBack`, mengetuk `Life`
         * sering langsung membuka kembali `Gardening Encyclopedia` (melewati halaman kartu `Ro Life`).
         */
        internal fun classifyAfterLifeTap(texts: List<String>): LifeOpenState {
            val joined = texts.joinToString(" ").lowercase()
            if (joined.isBlank()) return LifeOpenState.UNKNOWN
            val screen = UiScreenGraph.identify(joined).screen
            if (screen == ScreenId.GARDENING_ENCYCLOPEDIA) {
                return LifeOpenState.ALREADY_GARDENING_ENCYCLOPEDIA
            }
            if (OTHER_LIFE_SUBPANEL_MARKERS.any { it in joined }) {
                return LifeOpenState.OTHER_LIFE_SUBPANEL
            }
            if (screen == ScreenId.LIFE_SKILLS ||
                ("gardening" in joined && LIFE_OVERVIEW_PEERS.any { it in joined })
            ) {
                return LifeOpenState.LIFE_OVERVIEW
            }
            return LifeOpenState.UNKNOWN
        }

        /**
         * Cari fraksi pusat kartu `"Gardening"` dari hasil OCR pada halaman `Ro Life`
         * sebagai fallback saat template `gardening_btn.png` gagal cocok (mis. level naik dari Lv.9 ke Lv.11).
         */
        internal fun findGardeningCardPoint(items: List<Triple<String, Float, Float>>): Pair<Float, Float>? {
            for ((text, cxFrac, cyFrac) in items) {
                if (cxFrac !in 0.08f..0.92f || cyFrac !in 0.15f..0.88f) continue
                val norm = text.lowercase().filter { it.isLetter() }
                if (norm == "gardening" ||
                    (norm.startsWith("gardening") &&
                        "encyclopedia" !in norm &&
                        "level" !in norm &&
                        "exp" !in norm)
                ) {
                    return cxFrac to cyFrac
                }
            }
            return null
        }

        // Panel kanan punya DUA mode: menu (Guild/Life/Pet/...) dan roda skill. Game sering balik
        // sendiri ke mode skill setelah AFK → tombol Life HILANG total, tap fixed jadi nyasar ke skill.
        // Panah bulat di samping Backpack menukar kedua mode itu.
        private const val PANEL_TOGGLE_FX = 0.963f
        private const val PANEL_TOGGLE_FY = 0.367f
        private const val PANEL_TOGGLE_TRIES = 3
        private const val D_PANEL = 1500L
        // Teks yang HANYA ada saat panel menu terbuka (mode skill cuma nampilkan "Lv5"/"Lv10"/"auto").
        // "life" sendiri sering tak terbaca OCR (ikonnya menimpa label) → sengaja pakai banyak penanda.
        private val MENU_MARKERS = listOf(
            "life", "wardrobe", "companion", "awakening", "divinity", "guild", "mount"
        )

        // Chat ada di dasar layar (UiScreenGraph.CHAT_TOP_FRAC = 0.78f).
        // Daftar penanda panel & layar bersih sekarang terpusat di UiScreenGraph.kt.

        // Scroll-search encyclopedia. Swipe PELAN (durasi besar) supaya tidak fling/inersia —
        // fling melompati baris target di antara frame stabil → tanaman terlewat.
        private const val MAX_SCROLL = 20     // cukup untuk menjangkau 105 tanaman (27 baris)
        private const val SCROLL_TO_TOP = 10  // swipe pelan 10× ke atas dari posisi paling bawah
        private const val D_SCROLL = 600L     // delay setelah tiap swipe
        private const val SWIPE_MS = 500L     // durasi swipe (pelan = drag, bukan fling)

        internal fun plantNameMatches(detailTexts: List<String>, expectedDisplayName: String): Boolean {
            val expected = expectedDisplayName.lowercase().filter { it.isLetterOrDigit() }
            if (expected.isEmpty()) return true
            for (t in detailTexts) {
                val cand = t.lowercase().filter { it.isLetterOrDigit() }
                if (cand.length < 3) continue
                if (cand.contains(expected)) return true
                if (cand.length >= 4 && similarity(cand, expected) >= 0.72) return true
            }
            return false
        }

        internal fun similarity(a: String, b: String): Double = GardenFrameHelper.similarity(a, b)

        /**
         * Inti pencarian SSD, dipisah dari Bitmap supaya bisa diuji di JVM (Bitmap di unit test
         * cuma stub). Kandidat: dx = [rl]..[maxDx], dy = [rt]..[maxDy], langkah 2 piksel.
         *
         * Mengembalikan Triple(bestSsd, bestDx, bestDy). Kalau ada beberapa posisi dengan SSD sama,
         * yang menang adalah yang PERTAMA menurut urutan scan (baris dulu, lalu kolom). bestSsd
         * harus SSD minimum yang sebenarnya walau tidak ada yang cocok: angka itu ditulis ke log
         * dan dipakai untuk kalibrasi ambang.
         *
         * Ada seed pass (grid kasar lalu refine) supaya cepat dapat batas atas yang bagus. Posisi
         * bagus yang ditemukan lebih dulu membuat kandidat lain berhenti menghitung lebih awal;
         * hasil tetap identik karena scan utama tetap memeriksa semua kandidat dengan batas awal
         * bound + 1.
         */
        internal fun searchBestSsd(
            screenPx: IntArray, sw: Int,
            tmplPx: IntArray, tw: Int, th: Int,
            rl: Int, rt: Int, maxDx: Int, maxDy: Int
        ): Triple<Long, Int, Int> {
            if (maxDx < rl || maxDy < rt) return Triple(Long.MAX_VALUE, -1, -1)

            // Parity sub-grid: hanya sampel (tx, ty) dengan step 2 yang dipakai.
            val tw2 = (tw + 1) / 2
            val th2 = (th + 1) / 2
            val maxGx = (maxDx - rl) / 2
            val maxGy = (maxDy - rt) / 2
            val gw = maxGx + tw2
            val gh = maxGy + th2

            // Ekstraksi sub-grid layar dan template (kanal terpisah).
            val gR = IntArray(gw * gh)
            val gG = IntArray(gw * gh)
            val gB = IntArray(gw * gh)
            for (gy in 0 until gh) {
                val sy = rt + gy * 2
                for (gx in 0 until gw) {
                    val gIdx = gy * gw + gx
                    val sp = screenPx[sy * sw + (rl + gx * 2)]
                    gR[gIdx] = sp shr 16 and 0xff
                    gG[gIdx] = sp shr 8 and 0xff
                    gB[gIdx] = sp and 0xff
                }
            }
            val tR = IntArray(tw2 * th2)
            val tG = IntArray(tw2 * th2)
            val tB = IntArray(tw2 * th2)
            for (ty in 0 until th2) {
                for (tx in 0 until tw2) {
                    val tIdx = ty * tw2 + tx
                    val tp = tmplPx[(ty * 2) * tw + (tx * 2)]
                    tR[tIdx] = tp shr 16 and 0xff
                    tG[tIdx] = tp shr 8 and 0xff
                    tB[tIdx] = tp and 0xff
                }
            }

            // Integral image per kanal.
            val iw = gw + 1
            val ih = gh + 1
            val intR = IntArray(iw * ih)
            val intG = IntArray(iw * ih)
            val intB = IntArray(iw * ih)
            for (y in 0 until gh) {
                for (x in 0 until gw) {
                    intR[(y + 1) * iw + (x + 1)] = gR[y * gw + x] + intR[y * iw + (x + 1)] + intR[(y + 1) * iw + x] - intR[y * iw + x]
                    intG[(y + 1) * iw + (x + 1)] = gG[y * gw + x] + intG[y * iw + (x + 1)] + intG[(y + 1) * iw + x] - intG[y * iw + x]
                    intB[(y + 1) * iw + (x + 1)] = gB[y * gw + x] + intB[y * iw + (x + 1)] + intB[(y + 1) * iw + x] - intB[y * iw + x]
                }
            }
            fun boxSum(intArr: IntArray, x0: Int, y0: Int, x1: Int, y1: Int): Long =
                (intArr[y1 * iw + x1] - intArr[y0 * iw + x1] - intArr[y1 * iw + x0] + intArr[y0 * iw + x0]).toLong()

            // Jumlah template keseluruhan dan (opsional) 4 kuadran disjoint.
            val totN = (tw2 * th2).toLong()
            var totTR = 0L
            var totTG = 0L
            var totTB = 0L
            for (i in 0 until tw2 * th2) {
                totTR += tR[i]
                totTG += tG[i]
                totTB += tB[i]
            }
            val split = tw2 >= 2 && th2 >= 2
            val hx = tw2 / 2
            val hy = th2 / 2
            var q0R = 0L; var q0G = 0L; var q0B = 0L; var q0N = 0L
            var q1R = 0L; var q1G = 0L; var q1B = 0L; var q1N = 0L
            var q2R = 0L; var q2G = 0L; var q2B = 0L; var q2N = 0L
            var q3R = 0L; var q3G = 0L; var q3B = 0L; var q3N = 0L
            if (split) {
                for (ty in 0 until th2) {
                    for (tx in 0 until tw2) {
                        val tIdx = ty * tw2 + tx
                        val r = tR[tIdx].toLong()
                        val g = tG[tIdx].toLong()
                        val b = tB[tIdx].toLong()
                        if (ty < hy) {
                            if (tx < hx) { q0R += r; q0G += g; q0B += b; q0N++ }
                            else { q1R += r; q1G += g; q1B += b; q1N++ }
                        } else {
                            if (tx < hx) { q2R += r; q2G += g; q2B += b; q2N++ }
                            else { q3R += r; q3G += g; q3B += b; q3N++ }
                        }
                    }
                }
            }

            // Lower bound via Cauchy-Schwarz: (sum diff)^2 / n per kanal, plus kuadran.
            fun lowerBound(gx: Int, gy: Int, limit: Long): Long {
                val dR = boxSum(intR, gx, gy, gx + tw2, gy + th2) - totTR
                val dG = boxSum(intG, gx, gy, gx + tw2, gy + th2) - totTG
                val dB = boxSum(intB, gx, gy, gx + tw2, gy + th2) - totTB
                val lb0 = (dR * dR) / totN + (dG * dG) / totN + (dB * dB) / totN
                if (lb0 >= limit) return lb0
                if (split) {
                    var lbQ = 0L
                    val a0R = boxSum(intR, gx, gy, gx + hx, gy + hy) - q0R
                    val a0G = boxSum(intG, gx, gy, gx + hx, gy + hy) - q0G
                    val a0B = boxSum(intB, gx, gy, gx + hx, gy + hy) - q0B
                    lbQ += (a0R * a0R) / q0N + (a0G * a0G) / q0N + (a0B * a0B) / q0N
                    if (lbQ >= limit) return lbQ
                    val a1R = boxSum(intR, gx + hx, gy, gx + tw2, gy + hy) - q1R
                    val a1G = boxSum(intG, gx + hx, gy, gx + tw2, gy + hy) - q1G
                    val a1B = boxSum(intB, gx + hx, gy, gx + tw2, gy + hy) - q1B
                    lbQ += (a1R * a1R) / q1N + (a1G * a1G) / q1N + (a1B * a1B) / q1N
                    if (lbQ >= limit) return lbQ
                    val a2R = boxSum(intR, gx, gy + hy, gx + hx, gy + th2) - q2R
                    val a2G = boxSum(intG, gx, gy + hy, gx + hx, gy + th2) - q2G
                    val a2B = boxSum(intB, gx, gy + hy, gx + hx, gy + th2) - q2B
                    lbQ += (a2R * a2R) / q2N + (a2G * a2G) / q2N + (a2B * a2B) / q2N
                    if (lbQ >= limit) return lbQ
                    val a3R = boxSum(intR, gx + hx, gy + hy, gx + tw2, gy + th2) - q3R
                    val a3G = boxSum(intG, gx + hx, gy + hy, gx + tw2, gy + th2) - q3G
                    val a3B = boxSum(intB, gx + hx, gy + hy, gx + tw2, gy + th2) - q3B
                    lbQ += (a3R * a3R) / q3N + (a3G * a3G) / q3N + (a3B * a3B) / q3N
                    return lbQ
                }
                return lb0
            }

            // SSD eksak pada satu posisi grid dengan pemotongan awal limit.
            fun ssdAtGrid(gx: Int, gy: Int, limit: Long): Long {
                var ssd = 0L
                for (ty in 0 until th2) {
                    val sRow = (gy + ty) * gw + gx
                    val tRow = ty * tw2
                    for (tx in 0 until tw2) {
                        val dr = gR[sRow + tx] - tR[tRow + tx]
                        val dg = gG[sRow + tx] - tG[tRow + tx]
                        val db = gB[sRow + tx] - tB[tRow + tx]
                        ssd += (dr * dr + dg * dg + db * db).toLong()
                        if (ssd >= limit) return ssd
                    }
                }
                return ssd
            }

            // Seed pass: grid kasar untuk mendapat batas atas yang bagus.
            var bound = Long.MAX_VALUE
            var cgx = 0
            var cgy = 0
            for (gy in 0..maxGy step 4) {
                for (gx in 0..maxGx step 4) {
                    if (lowerBound(gx, gy, bound) < bound) {
                        val v = ssdAtGrid(gx, gy, bound)
                        if (v < bound) { bound = v; cgx = gx; cgy = gy }
                    }
                }
            }

            // Refine pass: grid rapat di sekitar seed terbaik.
            val gyStart = maxOf(0, cgy - 3)
            val gyEnd = minOf(maxGy, cgy + 3)
            val gxStart = maxOf(0, cgx - 3)
            val gxEnd = minOf(maxGx, cgx + 3)
            for (gy in gyStart..gyEnd) {
                for (gx in gxStart..gxEnd) {
                    if (lowerBound(gx, gy, bound) < bound) {
                        val v = ssdAtGrid(gx, gy, bound)
                        if (v < bound) bound = v
                    }
                }
            }

            // Scan utama penuh row-major; bestSsd = bound + 1 agar kandidat seri
            // tetap bisa menang sesuai urutan scan.
            var bestSsd = bound + 1
            var bestGx = -1
            var bestGy = -1
            for (gy in 0..maxGy) {
                for (gx in 0..maxGx) {
                    if (lowerBound(gx, gy, bestSsd) < bestSsd) {
                        val v = ssdAtGrid(gx, gy, bestSsd)
                        if (v < bestSsd) { bestSsd = v; bestGx = gx; bestGy = gy }
                    }
                }
            }

            return Triple(bestSsd, rl + bestGx * 2, rt + bestGy * 2)
        }

        /**
         * Pencocokan ikon tanaman menggunakan Joint RGB ZNCC (Zero-Mean Normalized Cross-Correlation)
         * pada area dalam (membuang [margin] piksel tepi agar bingkai seleksi biru / sudut tile tidak
         * mengganggu). Secara matematis kebal terhadap transformasi linear `I' = α·I + β`, sehingga
         * satu template cerah (unlocked) otomatis cocok persis terhadap tile gelap (locked ~0.42×).
         *
         * Mengembalikan Triple(bestScore, bestDx, bestDy).
         */
        internal fun searchBestPlantZncc(
            screenPx: IntArray,
            sw: Int,
            sh: Int,
            tmplPx: IntArray,
            tw: Int,
            th: Int,
            rl: Int,
            rt: Int,
            rr: Int,
            rb: Int,
            margin: Int = PLANT_ZNCC_MARGIN
        ): Triple<Double, Int, Int> {
            if (rl > sw - tw || rt > sh - th) return Triple(0.0, -1, -1)
            val maxDx = (rr - tw).coerceIn(rl, sw - tw)
            val maxDy = (rb - th).coerceIn(rt, sh - th)
            val m = margin.coerceIn(0, (minOf(tw, th) - 4) / 2)
            val step = 2
            val nx = ((tw - 2 * m) + step - 1) / step
            val ny = ((th - 2 * m) + step - 1) / step
            val n = nx * ny * 3
            if (n <= 0) return Triple(0.0, -1, -1)

            val tvec = DoubleArray(n)
            var sumT = 0.0
            var k = 0
            for (ty in m until (th - m) step step) {
                for (tx in m until (tw - m) step step) {
                    val tp = tmplPx[ty * tw + tx]
                    val r = ((tp shr 16) and 0xff).toDouble()
                    val g = ((tp shr 8) and 0xff).toDouble()
                    val b = (tp and 0xff).toDouble()
                    tvec[k++] = r; tvec[k++] = g; tvec[k++] = b
                    sumT += r + g + b
                }
            }
            val meanT = sumT / n
            var denT = 0.0
            for (i in 0 until n) {
                tvec[i] -= meanT
                denT += tvec[i] * tvec[i]
            }
            if (denT < 1e-6) return Triple(0.0, -1, -1)
            val sqrtDenT = kotlin.math.sqrt(denT)
            val minVarS = n * PLANT_ZNCC_MIN_STD * PLANT_ZNCC_MIN_STD

            fun scoreAt(dx: Int, dy: Int): Double {
                var sumS = 0.0
                var sumS2 = 0.0
                var dot = 0.0
                var idx = 0
                for (ty in m until (th - m) step step) {
                    val row = (dy + ty) * sw + dx
                    for (tx in m until (tw - m) step step) {
                        val sp = screenPx[row + tx]
                        val r = ((sp shr 16) and 0xff).toDouble()
                        val g = ((sp shr 8) and 0xff).toDouble()
                        val b = (sp and 0xff).toDouble()
                        sumS += r + g + b
                        sumS2 += r * r + g * g + b * b
                        dot += r * tvec[idx] + g * tvec[idx + 1] + b * tvec[idx + 2]
                        idx += 3
                    }
                }
                val varS = sumS2 - (sumS * sumS) / n
                if (varS < minVarS) return -1.0
                return dot / (kotlin.math.sqrt(varS) * sqrtDenT)
            }

            var bestScore = -1.0
            var bestDx = -1
            var bestDy = -1
            for (dy in rt..maxDy step 3) {
                for (dx in rl..maxDx step 3) {
                    val s = scoreAt(dx, dy)
                    if (s > bestScore) {
                        bestScore = s; bestDx = dx; bestDy = dy
                    }
                }
            }
            if (bestDx >= 0) {
                val rMinY = (bestDy - 3).coerceAtLeast(rt)
                val rMaxY = (bestDy + 3).coerceAtMost(maxDy)
                val rMinX = (bestDx - 3).coerceAtLeast(rl)
                val rMaxX = (bestDx + 3).coerceAtMost(maxDx)
                for (dy in rMinY..rMaxY) {
                    for (dx in rMinX..rMaxX) {
                        val s = scoreAt(dx, dy)
                        if (s > bestScore) {
                            bestScore = s; bestDx = dx; bestDy = dy
                        }
                    }
                }
            }
            return Triple(bestScore, bestDx, bestDy)
        }

        private fun levenshtein(a: String, b: String): Int = GardenFrameHelper.levenshtein(a, b)

        // Verifikasi kedatangan. Diukur live: dari tap tombol lokasi sampai nama kota baru muncul
        // butuh ~60 DETIK (loading map + pathfinding karakter ke kebun). Toleransi 25s dulu bikin
        // navigasi yang SUKSES dilaporkan gagal → planner reset & mengulang percuma.
        private const val ARRIVE_POLLS = 40   // 40 × 2.5s ≈ 100 detik; keluar lebih awal kalau sudah tiba
        private const val D_ARRIVE = 2500L
        private val STAM_FRAC_REGEX = Regex("""(\d+)\s*/\s*(\d+)""")
        private val LEADING_O_SLASH_REGEX = Regex("""(?i)\bo(?=\s*/)""")

        internal enum class ScrollDirection { DOWN, UP, RESET_THEN_DOWN }

        private val GATHER_LV_REGEX = Regex("""lv\.?\s*(\d{1,2})""", RegexOption.IGNORE_CASE)

        internal fun parseGatheringLevel(detailTexts: List<String>): Int? {
            for (t in detailTexts) {
                val lv = GATHER_LV_REGEX.find(t)?.groupValues?.get(1)?.toIntOrNull()
                if (lv != null && lv in 1..30) return lv
            }
            return null
        }

        /**
         * Tentukan arah scroll grid encyclopedia tanpa spam reset ke atas:
         *   1. Jika ikon tanaman lain terlihat di layar (anchor visual) -> scroll relatif ke posisinya.
         *   2. Jika ada posisi terakhir di sesi ini -> scroll relatif ke posisi terakhir.
         *   3. Jika level gathering tanaman yang sedang terpilih terbaca -> bandingkan level.
         *   4. Jika semua belum diketahui -> reset ke atas lalu scroll ke bawah.
         */
        internal fun chooseScrollDirection(
            targetOrder: Int?,
            visibleAnchorOrder: Int?,
            lastKnownOrder: Int?,
            targetLevel: Int? = null,
            detailSelectedLevel: Int? = null
        ): ScrollDirection {
            if (targetOrder != null && visibleAnchorOrder != null && targetOrder != visibleAnchorOrder) {
                return if (targetOrder > visibleAnchorOrder) ScrollDirection.DOWN else ScrollDirection.UP
            }
            if (targetOrder != null && lastKnownOrder != null && targetOrder != lastKnownOrder) {
                return if (targetOrder > lastKnownOrder) ScrollDirection.DOWN else ScrollDirection.UP
            }
            if (targetLevel != null && targetLevel > 0 &&
                detailSelectedLevel != null && detailSelectedLevel > 0 &&
                targetLevel != detailSelectedLevel) {
                return if (targetLevel > detailSelectedLevel) ScrollDirection.DOWN else ScrollDirection.UP
            }
            return ScrollDirection.RESET_THEN_DOWN
        }

        internal fun parseGridOrders(raw: String?): Map<String, Int> {
            if (raw.isNullOrBlank()) return emptyMap()
            val out = mutableMapOf<String, Int>()
            for (entry in raw.split(',')) {
                val parts = entry.split(':')
                if (parts.size != 2) continue
                val id = parts[0].trim()
                val order = parts[1].trim().toIntOrNull()
                if (id.isNotEmpty() && order != null && order >= 0) out[id] = order
            }
            return out
        }

        internal fun serializeGridOrders(orders: Map<String, Int>): String =
            orders.entries.sortedBy { it.value }.joinToString(",") { "${it.key}:${it.value}" }

        /**
         * Pilih subset kandidat anchor dari 105 tanaman agar deteksi posisi grid cepat:
         * memprioritaskan tanaman sekitar [nearOrder] lalu sampel berkala tiap [stride] indeks
         * sehingga selalu mengenai minimal 1 tile di viewport 4×4 (16 tile).
         */
        internal fun selectAnchorCandidates(
            all: List<PlantDef>,
            excludePlantId: String,
            nearOrder: Int?,
            stride: Int = 8
        ): List<PlantDef> {
            val ordered = all.filter { it.id != excludePlantId && it.gridIndex >= 0 }
                .sortedBy { it.gridIndex }
            if (ordered.isEmpty()) return emptyList()
            val chosen = LinkedHashMap<String, PlantDef>()
            if (nearOrder != null) {
                for (p in ordered) {
                    if (kotlin.math.abs(p.gridIndex - nearOrder) <= 4) {
                        chosen[p.id] = p
                    }
                }
            }
            for (i in ordered.indices) {
                if (i % stride == 0 || i == ordered.lastIndex) {
                    val p = ordered[i]
                    chosen.putIfAbsent(p.id, p)
                }
            }
            return chosen.values.toList()
        }
    }

    // Ganti ini sesuai tanaman yang sedang digarap
    var targetPlantAsset: String = "plants/cactus.png"

    private val templateCache = mutableMapOf<String, Bitmap?>()

    private val plantGridFinder: PlantGridFinder by lazy {
        PlantGridFinder(
            capture = capture,
            tap = tap,
            ocrProvider = ocrProvider,
            loadAsset = loadAsset,
            swipe = swipe,
            regionPx = regionPx,
            saveGridOrders = saveGridOrders,
            loadGridOrders = loadGridOrders
        )
    }

    private fun getTemplate(path: String): Bitmap? = templateCache.getOrPut(path) {
        loadAsset(path).also {
            if (it != null) Log.d(TAG, "template '$path' loaded: ${it.width}×${it.height}")
            else Log.w(TAG, "template '$path' tidak ditemukan di assets/")
        }
    }

    private suspend fun captureRetry(): Bitmap? =
        GardenFrameHelper.captureRetry({ capture() }, TAG)

    // Tunggu layar BERHENTI bergerak (grid selesai scroll) sebelum capture final →
    // hindari template match di frame yang masih meluncur (tap/skip jadi salah).
    private suspend fun captureStable(maxWaitMs: Long = 1800L): Bitmap? =
        GardenFrameHelper.captureStable({ capture() }, TAG, maxWaitMs)

    private fun framesSimilar(a: Bitmap, b: Bitmap, threshold: Double = 6.0): Boolean =
        GardenFrameHelper.framesSimilar(a, b, threshold)

    // SSD matching. searchRect (left,top,right,bottom px) membatasi area cari; null = seluruh layar.
    // Return center match + avg SSD (utk caller yang mau cek kualitas), atau null kalau > threshold.
    private fun findTemplate(screen: Bitmap, tmpl: Bitmap, searchRect: IntArray? = null): Pair<Float, Float>? {
        val sw = screen.width; val sh = screen.height
        val tw = tmpl.width;  val th = tmpl.height
        if (sw - tw < 0 || sh - th < 0) return null

        val rl = searchRect?.get(0)?.coerceIn(0, sw - tw) ?: 0
        val rt = searchRect?.get(1)?.coerceIn(0, sh - th) ?: 0
        val rr = (searchRect?.get(2) ?: sw).coerceIn(rl + 1, sw)
        val rb = (searchRect?.get(3) ?: sh).coerceIn(rt + 1, sh)
        val maxDx = (rr - tw).coerceAtLeast(rl)
        val maxDy = (rb - th).coerceAtLeast(rt)

        val roiW = maxDx + tw - rl
        val roiH = maxDy + th - rt
        val screenPx = IntArray(roiW * roiH)
        screen.getPixels(screenPx, 0, roiW, rl, rt, roiW, roiH)
        val tmplPx = IntArray(tw * th)
        tmpl.getPixels(tmplPx, 0, tw, 0, 0, tw, th)

        val step = 2   // sama dengan langkah di searchBestSsd
        var (bestSsd, bestDx, bestDy) = searchBestSsd(screenPx, roiW, tmplPx, tw, th, 0, 0, maxDx - rl, maxDy - rt)
        if (bestDx < 0) return null
        bestDx += rl; bestDy += rt
        val sampled = ((tw + step - 1) / step) * ((th + step - 1) / step)
        val avg = bestSsd.toDouble() / sampled
        Log.d(TAG, "SSD=${"%.0f".format(avg)} pos=($bestDx,$bestDy)")
        return if (avg <= TEMPLATE_THRESHOLD) {
            Log.d(TAG, "match OK avg=${"%.0f".format(avg)} → center=(${bestDx + tw/2},${bestDy + th/2})")
            (bestDx + tw / 2f) to (bestDy + th / 2f)
        } else {
            Log.w(TAG, "match GAGAL avg=${"%.0f".format(avg)} best pos=($bestDx,$bestDy) threshold=$TEMPLATE_THRESHOLD")
            null
        }
    }

    private suspend fun tapTemplate(assetPath: String, label: String): Boolean {
        val tmpl = getTemplate(assetPath) ?: run {
            Log.w(TAG, "tapTemplate '$label': template tidak ada"); return false
        }
        val screen = captureRetry() ?: return false
        val pos = withContext(Dispatchers.Default) { findTemplate(screen, tmpl) }
        screen.recycle()
        if (pos == null) { Log.w(TAG, "tapTemplate '$label': tidak ketemu di layar"); return false }
        Log.d(TAG, "tap '$label' → (${pos.first.toInt()},${pos.second.toInt()})")
        tap(pos.first, pos.second)
        return true
    }

    private suspend fun scrollFindPlant(plant: PlantDef): Boolean = plantGridFinder.scrollFindPlant(plant)

    // OCR layar, cari tombol lokasi di bawah header "Common Area", tap.
    private suspend fun tapLocationButton(targetCity: String): Boolean {
        val ocr = ocrProvider() ?: run { Log.w(TAG, "OCR tidak ready"); return false }
        val screen = captureRetry() ?: return false
        val screenH = screen.height

        val res = try {
            ocr.processImage(screen, includeAllConfidenceScores = true)
        } catch (t: Throwable) {
            Log.e(TAG, "OCR error: ${t.message}"); screen.recycle(); return false
        }
        screen.recycle()

        Log.d(TAG, "location OCR: ${res.texts.joinToString(" | ")}")

        // Tentukan batas atas: bawah teks "Common Area"
        var minY = screenH * 0.25f   // fallback: abaikan 25% atas
        for (i in res.texts.indices) {
            val t = res.texts[i].lowercase().filter { it.isLetterOrDigit() }
            if (t.contains("commonarea") || t == "common" || t == "commonarea") {
                val r = res.boxes[i].boundingRect()
                minY = r.bottom.toFloat()
                Log.d(TAG, "Common Area ditemukan y=${r.top}..${r.bottom}, minY=${minY.toInt()}")
                break
            }
        }

        val target = targetCity.lowercase().filter { it.isLetterOrDigit() }
        var bestScore = 0.0
        var bestPos: Pair<Float, Float>? = null

        for (i in res.texts.indices) {
            val r = res.boxes[i].boundingRect()
            val cy = (r.top + r.bottom) / 2f
            if (cy < minY) continue   // skip di atas Common Area

            val cand = res.texts[i].lowercase().filter { it.isLetterOrDigit() }
            if (cand.length < 3) continue
            // buang suffix "[Channel N]" → "sogratdesertchannel1" jadi "sogratdesert"
            val core = cand.substringBefore("channel")
            val contains = core.contains(target) || target.contains(core) || cand.contains(target)
            // similarity dihitung pada core (tanpa suffix channel) agar tidak terdilusi
            val sim = maxOf(similarity(core, target), similarity(cand, target))
            val score = if (contains) maxOf(sim, 0.85) else sim
            if (score < 0.6) continue
            if (score > bestScore) {
                bestScore = score
                bestPos = (r.left + r.right) / 2f to cy
                Log.d(TAG, "location match '${res.texts[i]}' core='$core' y=${r.top} sim=${"%.2f".format(score)}")
            }
        }

        if (bestPos == null) {
            Log.w(TAG, "Tombol lokasi '$targetCity' tidak ditemukan (minY=${minY.toInt()})")
            return false
        }
        Log.d(TAG, "tap lokasi '$targetCity' → (${bestPos.first.toInt()},${bestPos.second.toInt()})")
        tap(bestPos.first, bestPos.second)
        return true
    }

    /**
     * Nama kota sekarang ditampilkan di strip kanan-atas (mis. "Sograt Desert  CH 1").
     * Dipakai untuk memverifikasi teleport benar-benar terjadi.
     */
    private suspend fun readCityStrip(): List<String> {
        val ocr = ocrProvider() ?: return emptyList()
        val shot = captureRetry() ?: return emptyList()
        val w = shot.width; val h = shot.height
        val x0 = (w * 0.60f).toInt()
        val cw = (w * 0.40f).toInt(); val ch = (h * 0.09f).toInt()
        val crop = try { Bitmap.createBitmap(shot, x0, 0, cw, ch) } catch (_: Throwable) { null }
        shot.recycle()
        if (crop == null) return emptyList()
        val texts = try {
            ocr.processImage(crop, includeAllConfidenceScores = true).texts
        } catch (_: Throwable) { emptyList() }
        crop.recycle()
        return texts
    }

    private fun cityTextMatches(texts: List<String>, city: String): Boolean {
        val target = city.lowercase().filter { it.isLetterOrDigit() }
        for (t in texts) {
            val cand = t.lowercase().filter { it.isLetterOrDigit() }
            if (cand.length < 3) continue
            val core = cand.substringBefore("ch")   // "sogratdesertch1" → "sogratdesert"
            if (core.contains(target) || cand.contains(target) ||
                similarity(core, target) >= 0.75 || similarity(cand, target) >= 0.75) return true
        }
        return false
    }

    private suspend fun currentCityMatches(city: String): Boolean {
        val texts = readCityStrip()
        val ok = cityTextMatches(texts, city)
        Log.d(TAG, "verifikasi: ${if (ok) "sudah" else "belum"} di '$city' (baca: ${texts.joinToString(" | ")})")
        return ok
    }

    /** Kota mana (dari kandidat) yang sedang ditempati? null kalau tak terbaca. Satu OCR untuk semua. */
    suspend fun detectCurrentCity(candidates: List<String>): String? {
        val texts = readCityStrip()
        val hit = candidates.firstOrNull { cityTextMatches(texts, it) }
        Log.d(TAG, "kota sekarang: ${hit ?: "TIDAK DIKENALI"} (baca: ${texts.joinToString(" | ")})")
        return hit
    }

    /** Tombol Gardening (atau status kebun) terlihat = karakter benar-benar SAMPAI di kebun. */
    private suspend fun gardenReachable(): Boolean {
        val ocr = ocrProvider() ?: return false
        val shot = captureRetry() ?: return false
        val texts = try {
            ocr.processImage(shot, includeAllConfidenceScores = true).texts
        } catch (_: Throwable) { emptyList() }
        shot.recycle()
        val joined = texts.joinToString(" ").lowercase()
        return "gardening" in joined || "until maturity" in joined || "gathering" in joined
    }

    /**
     * Mode force: kota sudah benar, yang salah posisi karakter (nyangkut di tengah map karena
     * disconnect saat pathfinding). Verifikasi kedatangan tak bisa pakai nama kota — nama kotanya
     * memang sudah cocok sejak awal. Jadi tunggu sampai tombol Gardening kelihatan.
     */
    private suspend fun waitUntilGardenReachable(): Boolean {
        repeat(ARRIVE_POLLS) { i ->
            delay(D_ARRIVE)
            if (gardenReachable()) {
                Log.d(TAG, "SAMPAI di kebun (poll ${i + 1})")
                return true
            }
        }
        Log.w(TAG, "GAGAL sampai di kebun setelah $ARRIVE_POLLS poll")
        return false
    }

    /** Tunggu sampai benar-benar sampai di kota target (loading map bisa 5-20 detik). */
    private suspend fun waitUntilArrived(city: String): Boolean {
        repeat(ARRIVE_POLLS) { i ->
            delay(D_ARRIVE)
            if (currentCityMatches(city)) {
                Log.d(TAG, "TIBA di '$city' (poll ${i + 1})")
                return true
            }
        }
        Log.w(TAG, "GAGAL tiba di '$city' setelah ${ARRIVE_POLLS} poll — masih di map lama")
        return false
    }

    /** Penutup panel — logika dipindah verbatim ke [PanelCloser] (Extract Class). */
    private val panelCloser: PanelCloser by lazy {
        PanelCloser(
            captureRetry = { captureRetry() },
            tap = tap,
            tapFrac = tapFrac,
            back = back,
            ocrProvider = ocrProvider,
            uiDetectorProvider = uiDetectorProvider
        )
    }

    /** Status layar — didelegasikan ke [PanelCloser] (dipakai [ensureLifeMenuOpen]). */
    private suspend fun readScreenState(): PanelCloser.ScreenState = panelCloser.readScreenState()

    /** Tutup panel yang terlanjur terbuka — delegate ke [PanelCloser.closePanels]. */
    suspend fun closePanels() = panelCloser.closePanels()

    /** Panel kanan sedang mode menu (ada Life) atau mode roda skill? */
    private suspend fun isLifeMenuVisible(): Boolean {
        val shot = captureRetry() ?: return false
        val uiDet = uiDetectorProvider()
        if (uiDet != null) {
            val frame = uiDet.detectFrame(shot)
            val lifeHit = frame.best(RoxUiClass.LIFE_ICON, 0.50f)
            if (lifeHit != null) {
                Log.d(TAG, "panel kanan: MENU (YOLO life_icon conf=${"%.2f".format(lifeHit.confidence)} ${frame.inferenceMs}ms)")
                shot.recycle()
                return true
            }
        }
        val ocr = ocrProvider() ?: run { shot.recycle(); return false }
        val w = shot.width; val h = shot.height
        val x0 = (w * 0.66f).toInt(); val y0 = (h * 0.44f).toInt()
        val cw = w - x0; val chh = (h * 0.88f).toInt() - y0
        val crop = try { Bitmap.createBitmap(shot, x0, y0, cw, chh) } catch (_: Throwable) { null }
        shot.recycle()
        if (crop == null) return false
        val texts = try {
            ocr.processImage(crop, includeAllConfidenceScores = true).texts
        } catch (_: Throwable) { emptyList() }
        crop.recycle()

        val joined = texts.joinToString(" ").lowercase()
        val visible = MENU_MARKERS.any { it in joined }
        Log.d(TAG, "panel kanan: ${if (visible) "MENU (Life ada)" else "SKILL (Life tidak ada)"} — baca: ${texts.joinToString(" | ")}")
        return visible
    }

    /** Tap tombol Life — pakai pusat deteksi YOLO jika terlihat, fallback ke koordinat tetap. */
    private suspend fun tapLifeButton() {
        val uiDet = uiDetectorProvider()
        if (uiDet != null) {
            val shot = captureRetry()
            if (shot != null) {
                val frame = try { uiDet.detectFrame(shot) } finally { shot.recycle() }
                val lifeHit = frame.best(RoxUiClass.LIFE_ICON, 0.50f)
                if (lifeHit != null) {
                    Log.d(TAG, "tap Life (YOLO conf=${"%.2f".format(lifeHit.confidence)}) → frac(${"%.3f".format(lifeHit.cxFrac)},${"%.3f".format(lifeHit.cyFrac)})")
                    tapFrac(lifeHit.cxFrac, lifeHit.cyFrac)
                    return
                }
            }
        }
        Log.d(TAG, "tap Life (fixed) → frac($LIFE_FX,$LIFE_FY)")
        tapFrac(LIFE_FX, LIFE_FY)
    }

    /**
     * Pastikan panel kanan menampilkan menu, bukan roda skill — kalau masih skill, tap panah tukar.
     * Tanpa ini, tap Life di koordinat tetap akan mendarat di skill (navigasi gagal diam-diam).
     */
    suspend fun ensureLifeMenuOpen(): Boolean {
        repeat(PANEL_TOGGLE_TRIES) { attempt ->
            if (isLifeMenuVisible()) return true
            // Panah tukar cuma boleh ditekan di layar bersih. Kalau ada panel (mis. world map)
            // menutupi, koordinat panah itu jatuh DI ATAS isi panel — bisa ketap tujuan teleport.
            val st = readScreenState()
            if (st != PanelCloser.ScreenState.CLEAR) {
                Log.w(TAG, "layar tidak bersih ($st) → panah tukar TIDAK ditekan")
                return false
            }
            Log.d(TAG, "panel kanan mode skill → tap panah tukar (percobaan ${attempt + 1})")
            tapFrac(PANEL_TOGGLE_FX, PANEL_TOGGLE_FY)
            delay(D_PANEL)
        }
        val ok = isLifeMenuVisible()
        if (!ok) Log.w(TAG, "gagal menukar panel kanan ke mode menu — Life tetap tidak terlihat")
        return ok
    }

    /**
     * Baca angka Stamina (mis. "0/4000") dari panel Life dari map mana saja,
     * lalu tutup panel kembali dengan bersih.
     */
    suspend fun readStaminaFromLifePanel(): Pair<Int, Int>? {
        val ocr = ocrProvider() ?: return null
        if (!ensureLifeMenuOpen()) return null

        tapLifeButton()
        delay(D_NAV)

        try {
            val res = ocrTopStrip(ocr) ?: return null
            Log.d(TAG, "readStaminaFromLifePanel: strip='${res.texts.joinToString(" | ")}'")
            return parseStaminaFromOcr(res)
        } finally {
            closePanels()
        }
    }

    /** Capture layar lalu jalankan OCR hanya pada strip atas (38% teratas). */
    private suspend fun ocrTopStrip(ocr: OcrProcessor): OcrResult? {
        val shot = captureRetry() ?: return null
        val w = shot.width
        val h = shot.height
        val stripH = (h * 0.38f).toInt().coerceIn(1, h)
        val crop = try {
            Bitmap.createBitmap(shot, 0, 0, w, stripH)
        } catch (_: Throwable) {
            null
        } finally {
            if (!shot.isRecycled) shot.recycle()
        } ?: return null

        return try {
            ocr.processImage(crop, includeAllConfidenceScores = true)
        } catch (t: Throwable) {
            Log.w(TAG, "readStaminaFromLifePanel OCR error: ${t.message}")
            null
        } finally {
            crop.recycle()
        }
    }

    /** Cari pasangan "cur/max" stamina di hasil OCR strip atas panel Life. */
    private fun parseStaminaFromOcr(res: OcrResult): Pair<Int, Int>? {
        var labelY: Float? = null
        for (i in res.texts.indices) {
            val lower = res.texts[i].lowercase()
            if ("stamina" in lower || "stam" in lower || "amina" in lower) {
                val r = res.boxes[i].boundingRect()
                labelY = (r.top + r.bottom) / 2f
                val fixed = LEADING_O_SLASH_REGEX.replace(res.texts[i], "0")
                val m = STAM_FRAC_REGEX.find(fixed)
                if (m != null) {
                    val cur = m.groupValues[1].toIntOrNull()
                    val max = m.groupValues[2].toIntOrNull()
                    if (cur != null && max != null && max in 1000..6000 && max % 500 == 0 && cur in 0..max) {
                        Log.d(TAG, "Stamina dari Life panel (satu kotak): $cur/$max")
                        return cur to max
                    }
                }
            }
        }

        val best = nearestStaminaCandidate(res, labelY)
        if (best != null) {
            Log.d(TAG, "Stamina dari Life panel: ${best.cur}/${best.max}")
            return best.cur to best.max
        }
        return null
    }

    /** Kandidat pecahan "cur/max" valid terdekat dengan label Stamina (atau terdekat dari atas). */
    private fun nearestStaminaCandidate(res: OcrResult, labelY: Float?): StaminaCandidate? {
        val cands = mutableListOf<StaminaCandidate>()
        for (i in res.texts.indices) {
            val lower = res.texts[i].lowercase()
            if ("exp" in lower || "odin" in lower) continue
            val fixed = LEADING_O_SLASH_REGEX.replace(res.texts[i], "0")
            val m = STAM_FRAC_REGEX.find(fixed) ?: continue
            val cur = m.groupValues[1].toIntOrNull() ?: continue
            val max = m.groupValues[2].toIntOrNull() ?: continue
            if (max !in 1000..6000 || max % 500 != 0 || cur !in 0..max) continue
            val r = res.boxes[i].boundingRect()
            val cy = (r.top + r.bottom) / 2f
            val dist = if (labelY != null) kotlin.math.abs(cy - labelY) else cy
            cands.add(StaminaCandidate(cur, max, dist))
        }
        return cands.minByOrNull { it.distY }
    }

    private data class StaminaCandidate(val cur: Int, val max: Int, val distY: Float)

    /**
     * Navigasi ke kota target lewat Life → Gardening → Plant (scroll-search) → Location button,
     * lalu VERIFIKASI benar-benar tiba. Return true HANYA kalau sudah tiba di kota target.
     * Gagal di langkah mana pun → tutup panel dulu (jangan tinggalkan menu terbuka).
     */
    suspend fun navigateTo(plant: PlantDef, city: String, force: Boolean = false): Boolean {
        targetPlantAsset = plant.iconAsset
        Log.d(TAG, "navigateTo '${plant.displayName}' @ '$city'${if (force) " [FORCE]" else ""} (icon=${plant.iconAsset})")

        // Sudah di kota target? (mis. state 'current' hilang setelah restart) → tak perlu pindah.
        // KECUALI force: kotanya memang sudah benar, tapi karakternya nyangkut di tengah map —
        // justru harus tetap jalan supaya tombol lokasi menuntunnya kembali ke kebun.
        if (!force && currentCityMatches(city)) {
            Log.d(TAG, "sudah berada di '$city', navigasi dilewati")
            return true
        }

        // Panel kanan bisa lagi mode roda skill (sering terjadi setelah AFK) → Life tidak ada.
        if (!ensureLifeMenuOpen()) {
            Log.w(TAG, "navigasi dibatalkan: panel Life tidak bisa dibuka")
            return false
        }

        // Life button: YOLO dulu jika tersedia, fallback koordinat tetap di panel kanan
        tapLifeButton()
        delay(D_NAV)

        if (!openGardeningFromLifeScreen()) { closePanels(); return false }

        if (!scrollFindPlant(plant)) { closePanels(); return false }
        delay(D_NAV)

        if (!tapLocationButton(city)) { closePanels(); return false }

        // Tap saja tidak cukup — pastikan benar-benar sampai.
        val arrived = if (force) waitUntilGardenReachable() else waitUntilArrived(city)
        if (!arrived) { closePanels(); return false }
        return true
    }

    /**
     * Pastikan layar masuk ke `Gardening Encyclopedia` setelah tombol `Life` diketuk:
     * 1. Jika ROX langsung memulihkan `Gardening Encyclopedia` -> langsung sukses tanpa mencari kartu `Gardening`.
     * 2. Jika ROX memulihkan sub-panel Life lain (Mining/Fishing/Cooking/Smelting) -> ketuk panah kembali ke `Ro Life`.
     * 3. Jika di `Ro Life` -> coba template `gardening_btn.png`, lalu fallback OCR `"Gardening"`, lalu koordinat kalibrasi.
     */
    private suspend fun openGardeningFromLifeScreen(): Boolean {
        for (attempt in 0..1) {
            val screen = captureRetry() ?: return false
            val sw = screen.width.coerceAtLeast(1).toFloat()
            val sh = screen.height.coerceAtLeast(1).toFloat()
            val uiFrame = uiDetectorProvider()?.detectFrame(screen)
            val yoloGardenCard = uiFrame?.best(RoxUiClass.GARDENING_CARD, 0.55f)
            if (yoloGardenCard != null) {
                val (tx, ty) = yoloGardenCard.centerPx(sw, sh)
                screen.recycle()
                Log.d(TAG, "tap 'Gardening' (YOLO conf=${"%.2f".format(yoloGardenCard.confidence)} ${uiFrame.inferenceMs}ms) → (${tx.toInt()},${ty.toInt()})")
                tap(tx, ty)
                delay(D_NAV)
                return true
            }
            val yoloBackArrow = uiFrame?.best(RoxUiClass.BACK_ARROW_BTN, 0.55f)
            val ocr = ocrProvider()

            val ocrRes = if (ocr != null) {
                try {
                    ocr.processImage(screen, includeAllConfidenceScores = true, contextTag = "life_open")
                } catch (t: Throwable) {
                    Log.w(TAG, "openGardeningFromLifeScreen OCR error: ${t.message}")
                    null
                }
            } else {
                null
            }

            val aboveChatTexts = ArrayList<String>()
            val ocrItems = ArrayList<Triple<String, Float, Float>>()
            if (ocrRes != null) {
                for (i in ocrRes.texts.indices) {
                    val r = ocrRes.boxes[i].boundingRect()
                    val cxFrac = ((r.left + r.right) / 2f) / sw
                    val cyFrac = ((r.top + r.bottom) / 2f) / sh
                    val txt = ocrRes.texts[i]
                    if (UiScreenGraph.shouldIncludeOcrBox(cxFrac, cyFrac, txt.lowercase())) {
                        aboveChatTexts.add(txt)
                    }
                    ocrItems.add(Triple(txt, cxFrac, cyFrac))
                }
            }

            val state = classifyAfterLifeTap(aboveChatTexts)
            when (state) {
                LifeOpenState.ALREADY_GARDENING_ENCYCLOPEDIA -> {
                    screen.recycle()
                    Log.d(TAG, "tap Life langsung masuk Gardening Encyclopedia -> lewati tap kartu Gardening")
                    return true
                }
                LifeOpenState.OTHER_LIFE_SUBPANEL -> {
                    screen.recycle()
                    if (attempt == 0) {
                        val bx = yoloBackArrow?.cxFrac ?: LIFE_SUBPANEL_BACK_FX
                        val by = yoloBackArrow?.cyFrac ?: LIFE_SUBPANEL_BACK_FY
                        Log.d(TAG, "tap Life membuka sub-panel Life lain -> tap panah kembali ke Ro Life (${"%.3f".format(bx)},${"%.3f".format(by)})")
                        tapFrac(bx, by)
                        delay(D_NAV)
                        continue
                    }
                    Log.w(TAG, "tetap di sub-panel Life lain setelah tap kembali")
                    return false
                }
                LifeOpenState.LIFE_OVERVIEW, LifeOpenState.UNKNOWN -> {
                    val tmpl = getTemplate("map_icons/gardening_btn.png")
                    val pos = if (tmpl != null) {
                        withContext(Dispatchers.Default) { findTemplate(screen, tmpl) }
                    } else {
                        null
                    }
                    screen.recycle()

                    if (pos != null) {
                        Log.d(TAG, "tap 'Gardening' (template) → (${pos.first.toInt()},${pos.second.toInt()})")
                        tap(pos.first, pos.second)
                        delay(D_NAV)
                        return true
                    }
                    val cardFrac = findGardeningCardPoint(ocrItems)
                    if (cardFrac != null) {
                        Log.d(TAG, "tap 'Gardening' (OCR fallback) → frac(${"%.3f".format(cardFrac.first)},${"%.3f".format(cardFrac.second)})")
                        tapFrac(cardFrac.first, cardFrac.second)
                        delay(D_NAV)
                        return true
                    }
                    if (state == LifeOpenState.LIFE_OVERVIEW) {
                        Log.d(TAG, "tap 'Gardening' (LIFE_SKILLS coord fallback) → frac($LIFE_GARDENING_TILE_FX,$LIFE_GARDENING_TILE_FY)")
                        tapFrac(LIFE_GARDENING_TILE_FX, LIFE_GARDENING_TILE_FY)
                        delay(D_NAV)
                        return true
                    }
                    Log.w(TAG, "openGardeningFromLifeScreen: layar bukan Ro Life / Gardening Encyclopedia (teks=${aboveChatTexts.take(8).joinToString(" | ")})")
                    return false
                }
            }
        }
        return false
    }

    // ── util ──
}
