package com.roxgarden.garden

import android.graphics.Bitmap
import android.util.Log
import com.roxgarden.ocr.OcrProcessor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import com.roxgarden.core.ScreenId
import com.roxgarden.core.UiAction
import com.roxgarden.core.UiScreenGraph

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
    private val loadGridOrders: () -> String? = { null }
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

        internal fun similarity(a: String, b: String): Double {
            if (a.isEmpty() || b.isEmpty()) return 0.0
            return 1.0 - levenshtein(a, b).toDouble() / maxOf(a.length, b.length)
        }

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

        private fun levenshtein(a: String, b: String): Int {
            val dp = IntArray(b.length + 1) { it }
            for (i in 1..a.length) {
                var prev = dp[0]; dp[0] = i
                for (j in 1..b.length) {
                    val tmp = dp[j]
                    dp[j] = minOf(dp[j] + 1, dp[j - 1] + 1, prev + if (a[i - 1] == b[j - 1]) 0 else 1)
                    prev = tmp
                }
            }
            return dp[b.length]
        }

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
    private var gridOrdersLoaded = false
    private val gridOrders = mutableMapOf<String, Int>()
    @Volatile private var lastKnownGridOrder: Int? = null

    private fun ensureGridOrdersLoaded() {
        if (gridOrdersLoaded) return
        gridOrdersLoaded = true
        for (p in PlantCatalog.ALL) {
            if (p.gridIndex >= 0) gridOrders[p.id] = p.gridIndex
        }
        gridOrders.putAll(parseGridOrders(loadGridOrders()))
    }

    private fun effectiveGridOrder(plant: PlantDef): Int? {
        ensureGridOrdersLoaded()
        return gridOrders[plant.id] ?: plant.gridIndex.takeIf { it >= 0 }
    }

    private fun recordPlantOrder(plantId: String, order: Int) {
        ensureGridOrdersLoaded()
        lastKnownGridOrder = order
        if (gridOrders[plantId] != order) {
            gridOrders[plantId] = order
            saveGridOrders(serializeGridOrders(gridOrders))
        }
    }

    private fun getTemplate(path: String): Bitmap? = templateCache.getOrPut(path) {
        loadAsset(path).also {
            if (it != null) Log.d(TAG, "template '$path' loaded: ${it.width}×${it.height}")
            else Log.w(TAG, "template '$path' tidak ditemukan di assets/")
        }
    }

    private suspend fun captureRetry(): Bitmap? {
        repeat(5) {
            val b = capture()
            if (b != null) return b
            delay(250)
        }
        Log.w(TAG, "captureRetry gagal")
        return null
    }

    // Tunggu layar BERHENTI bergerak (grid selesai scroll) sebelum capture final →
    // hindari template match di frame yang masih meluncur (tap/skip jadi salah).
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
        Log.d(TAG, "captureStable: timeout ${maxWaitMs}ms, pakai frame terakhir")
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
                sum += kotlin.math.abs(la - lb); n++
                x += step
            }
            y += step
        }
        if (n == 0) return true
        return (sum.toDouble() / n / 3.0) <= threshold
    }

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

    /**
     * Pencocokan ikon tanaman memakai Joint RGB ZNCC agar tanaman yang terkunci (locked gelap)
     * maupun terbuka (unlocked putih) dan terpilih (bingkai biru) tetap terdeteksi dari 1 aset.
     */
    private fun findPlantTemplate(screen: Bitmap, tmpl: Bitmap, searchRect: IntArray? = null): Pair<Float, Float>? {
        val sw = screen.width; val sh = screen.height
        val tw = tmpl.width; val th = tmpl.height
        if (sw - tw < 0 || sh - th < 0) return null

        val rl = searchRect?.get(0)?.coerceIn(0, sw - tw) ?: 0
        val rt = searchRect?.get(1)?.coerceIn(0, sh - th) ?: 0
        val rr = (searchRect?.get(2) ?: sw).coerceIn(rl + 1, sw)
        val rb = (searchRect?.get(3) ?: sh).coerceIn(rt + 1, sh)

        if (rr - rl < tw || rb - rt < th) return null
        val roiW = rr - rl
        val roiH = rb - rt
        val screenPx = IntArray(roiW * roiH)
        screen.getPixels(screenPx, 0, roiW, rl, rt, roiW, roiH)
        val tmplPx = IntArray(tw * th)
        tmpl.getPixels(tmplPx, 0, tw, 0, 0, tw, th)

        var (score, bestDx, bestDy) = searchBestPlantZncc(screenPx, roiW, roiH, tmplPx, tw, th, 0, 0, roiW, roiH)
        if (bestDx >= 0) { bestDx += rl; bestDy += rt }
        Log.d(TAG, "plant ZNCC=${"%.3f".format(score)} pos=($bestDx,$bestDy)")
        return if (bestDx >= 0 && score >= PLANT_ZNCC_THRESHOLD) {
            Log.d(TAG, "plant match OK ZNCC=${"%.3f".format(score)} → center=(${bestDx + tw / 2},${bestDy + th / 2})")
            (bestDx + tw / 2f) to (bestDy + th / 2f)
        } else {
            Log.w(TAG, "plant match GAGAL ZNCC=${"%.3f".format(score)} best pos=($bestDx,$bestDy) threshold=$PLANT_ZNCC_THRESHOLD")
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

    // Hitung titik swipe vertikal di dalam grid. Return (gx, yTop, yBot).
    private suspend fun gridSwipeBounds(): Triple<Float, Float, Float>? {
        val screen = captureRetry() ?: return null
        val grid = regionPx("garden_grid", screen)
        val sw = screen.width; val sh = screen.height
        screen.recycle()
        // Jarak swipe KECIL (~26% tinggi grid) → scroll terkontrol ~2 baris, tidak melompat banyak.
        return if (grid != null) {
            val gx = (grid[0] + grid[2]) / 2f
            val yTop = grid[1] + (grid[3] - grid[1]) * 0.40f
            val yBot = grid[1] + (grid[3] - grid[1]) * 0.66f
            Triple(gx, yTop, yBot)
        } else {
            Triple(sw * 0.27f, sh * 0.46f, sh * 0.72f)
        }
    }

    // Reset grid ke paling atas — encyclopedia ingat posisi scroll terakhir, jadi tanaman di atas
    // posisi terakhir tak akan ketemu kalau cuma scroll ke bawah.
    private suspend fun scrollEncyclopediaToTop() {
        val b = gridSwipeBounds() ?: return
        val (gx, yTop, yBot) = b
        Log.d(TAG, "reset encyclopedia ke atas ($SCROLL_TO_TOP×)")
        repeat(SCROLL_TO_TOP) {
            swipe(gx, yTop, gx, yBot, SWIPE_MS)   // konten turun → ke arah awal (atas), pelan biar tak fling
            delay(250L)
        }
    }

    /**
     * Verifikasi judul tanaman di panel detail kanan setelah tap ikon di grid.
     * Mencegah salah pilih tanaman lain (mis. Chili/Wheat) yang tidak punya tombol kota target.
     */
    private suspend fun verifyAndRetryPlantSelection(expectedName: String, tapPos: Pair<Float, Float>): Boolean {
        val ocr = ocrProvider() ?: return true
        for (attempt in 0..2) {
            delay(1100L)
            val screen = captureRetry() ?: return true
            val w = screen.width; val h = screen.height
            val x0 = (w * 0.48f).toInt().coerceIn(0, w - 1)
            val y0 = (h * 0.12f).toInt().coerceIn(0, h - 1)
            val cw = (w * 0.44f).toInt().coerceAtLeast(1).coerceAtMost(w - x0)
            val ch = (h * 0.22f).toInt().coerceAtLeast(1).coerceAtMost(h - y0)
            var crop: Bitmap? = null
            val texts = try {
                crop = Bitmap.createBitmap(screen, x0, y0, cw, ch)
                ocr.processImage(crop, includeAllConfidenceScores = true).texts
            } catch (_: Throwable) {
                emptyList()
            } finally {
                if (crop != null && !crop.isRecycled) crop.recycle()
                if (!screen.isRecycled) screen.recycle()
            }
            Log.d(TAG, "detail tanaman OCR: '${texts.joinToString(" | ")}' (target='$expectedName')")
            if (texts.isEmpty()) return true
            if (plantNameMatches(texts, expectedName)) {
                Log.d(TAG, "verifikasi tanaman OK: '$expectedName'")
                return true
            }
            if (attempt < 2) {
                Log.w(TAG, "tanaman terpilih salah (bukan '$expectedName') → tap ulang (${tapPos.first.toInt()},${tapPos.second.toInt()})")
                tap(tapPos.first, tapPos.second)
            }
        }
        Log.w(TAG, "gagal verifikasi pilihan tanaman '$expectedName' setelah 3 cek")
        return false
    }

    /** Cek kemiripan piksel khusus di dalam region grid agar animasi luar panel tidak mengganggu deteksi mentok. */
    private fun framesSimilarInRect(a: Bitmap, b: Bitmap, rect: IntArray?, threshold: Double = 3.5): Boolean {
        if (a.width != b.width || a.height != b.height) return false
        val rl = rect?.get(0)?.coerceIn(0, a.width - 1) ?: (a.width * 0.08).toInt()
        val rt = rect?.get(1)?.coerceIn(0, a.height - 1) ?: (a.height * 0.25).toInt()
        val rr = rect?.get(2)?.coerceIn(rl + 1, a.width) ?: (a.width * 0.45).toInt()
        val rb = rect?.get(3)?.coerceIn(rt + 1, a.height) ?: (a.height * 0.85).toInt()
        val step = 12
        var sum = 0L; var n = 0
        var y = rt
        while (y < rb) {
            var x = rl
            while (x < rr) {
                val pa = a.getPixel(x, y); val pb = b.getPixel(x, y)
                val la = (pa shr 16 and 0xff) + (pa shr 8 and 0xff) + (pa and 0xff)
                val lb = (pb shr 16 and 0xff) + (pb shr 8 and 0xff) + (pb and 0xff)
                sum += kotlin.math.abs(la - lb); n++
                x += step
            }
            y += step
        }
        return n == 0 || (sum.toDouble() / n / 3.0) <= threshold
    }

    /** Deteksi tanaman lain di layar saat ini sebagai anchor visual urutan grid. */
    private fun detectVisibleAnchor(screen: Bitmap, excludePlantId: String, grid: IntArray?): Pair<PlantDef, Int>? {
        val candidates = selectAnchorCandidates(PlantCatalog.ALL, excludePlantId, lastKnownGridOrder)
        if (candidates.isEmpty()) return null
        val sw = screen.width; val sh = screen.height
        val screenPx = IntArray(sw * sh)
        screen.getPixels(screenPx, 0, sw, 0, 0, sw, sh)
        for (other in candidates) {
            val order = effectiveGridOrder(other) ?: continue
            val tmpl = getTemplate(other.iconAsset) ?: continue
            val tw = tmpl.width; val th = tmpl.height
            if (sw - tw < 0 || sh - th < 0) continue
            val rl = grid?.get(0)?.coerceIn(0, sw - tw) ?: 0
            val rt = grid?.get(1)?.coerceIn(0, sh - th) ?: 0
            val rr = (grid?.get(2) ?: sw).coerceIn(rl + 1, sw)
            val rb = (grid?.get(3) ?: sh).coerceIn(rt + 1, sh)
            val tmplPx = IntArray(tw * th)
            tmpl.getPixels(tmplPx, 0, tw, 0, 0, tw, th)
            val (score, _, _) = searchBestPlantZncc(screenPx, sw, sh, tmplPx, tw, th, rl, rt, rr, rb)
            if (score >= PLANT_ZNCC_THRESHOLD) {
                Log.d(TAG, "anchor visual terdeteksi: '${other.displayName}' (order=$order, ZNCC=${"%.3f".format(score)})")
                return other to order
            }
        }
        return null
    }

    /** Baca level gathering tanaman yang sedang terpilih di panel detail kanan. */
    private fun readDetailGatheringLevel(screen: Bitmap): Int? {
        val ocr = ocrProvider() ?: return null
        val w = screen.width; val h = screen.height
        val x0 = (w * 0.48f).toInt().coerceIn(0, w - 1)
        val y0 = (h * 0.12f).toInt().coerceIn(0, h - 1)
        val cw = (w * 0.44f).toInt().coerceAtLeast(1).coerceAtMost(w - x0)
        val ch = (h * 0.22f).toInt().coerceAtLeast(1).coerceAtMost(h - y0)
        var crop: Bitmap? = null
        return try {
            crop = Bitmap.createBitmap(screen, x0, y0, cw, ch)
            val texts = ocr.processImage(crop, includeAllConfidenceScores = true).texts
            parseGatheringLevel(texts)
        } catch (_: Throwable) {
            null
        } finally {
            if (crop != null && !crop.isRecycled) crop.recycle()
        }
    }

    private suspend fun scrollSweepDirection(
        plant: PlantDef,
        tmpl: Bitmap,
        goDown: Boolean,
        maxSteps: Int,
        baseOrder: Int?
    ): Boolean {
        var prev: Bitmap? = null
        var sameStreak = 0
        try {
            for (step in 1..maxSteps) {
                val b = gridSwipeBounds() ?: break
                val (gx, yTop, yBot) = b
                Log.d(TAG, "'${plant.displayName}' scroll ${if (goDown) "BAWAH" else "ATAS"} ($step/$maxSteps)")
                if (goDown) swipe(gx, yBot, gx, yTop, SWIPE_MS)
                else swipe(gx, yTop, gx, yBot, SWIPE_MS)
                delay(D_SCROLL)

                val cur = captureStable() ?: break
                val grid = regionPx("garden_grid", cur)
                val pos = withContext(Dispatchers.Default) { findPlantTemplate(cur, tmpl, grid) }
                if (pos != null) {
                    prev?.recycle(); prev = null
                    cur.recycle()
                    Log.d(TAG, "tap '${plant.displayName}' (scroll ${if (goDown) "bawah" else "atas"} #$step) → (${pos.first.toInt()},${pos.second.toInt()})")
                    tap(pos.first, pos.second)
                    if (!verifyAndRetryPlantSelection(plant.displayName, pos)) return false
                    val learned = effectiveGridOrder(plant)
                        ?: baseOrder?.let { (if (goDown) it + step * 8 else it - step * 8).coerceAtLeast(0) }
                    if (learned != null) recordPlantOrder(plant.id, learned)
                    return true
                }
                if (prev != null && framesSimilarInRect(prev, cur, grid)) {
                    sameStreak++
                    if (sameStreak >= 2) {
                        Log.d(TAG, "grid mentok ${if (goDown) "bawah" else "atas"} di langkah $step")
                        prev.recycle(); prev = null
                        cur.recycle()
                        break
                    }
                } else {
                    sameStreak = 0
                }
                prev?.recycle()
                prev = cur
            }
        } finally {
            if (prev != null && !prev.isRecycled) prev.recycle()
        }
        return false
    }

    // Cari ikon tanaman di grid encyclopedia (region "garden_grid").
    // Gunakan anchor visual / posisi terakhir / level detail agar langsung scroll ke arah yang benar
    // tanpa spam reset ke atas setiap kali mencari tanaman.
    private suspend fun scrollFindPlant(plant: PlantDef): Boolean {
        val tmpl = getTemplate(plant.iconAsset) ?: run {
            Log.w(TAG, "scrollFindPlant '${plant.displayName}': template tidak ada"); return false
        }
        val initial = captureStable() ?: return false
        val initGrid = regionPx("garden_grid", initial)
        val initPos = withContext(Dispatchers.Default) { findPlantTemplate(initial, tmpl, initGrid) }
        if (initPos != null) {
            initial.recycle()
            Log.d(TAG, "tap '${plant.displayName}' (langsung terlihat, 0 scroll) → (${initPos.first.toInt()},${initPos.second.toInt()})")
            tap(initPos.first, initPos.second)
            if (!verifyAndRetryPlantSelection(plant.displayName, initPos)) return false
            effectiveGridOrder(plant)?.let { recordPlantOrder(plant.id, it) }
            return true
        }

        val anchor = withContext(Dispatchers.Default) { detectVisibleAnchor(initial, plant.id, initGrid) }
        val detailLevel = if (anchor == null) readDetailGatheringLevel(initial) else null
        initial.recycle()

        val targetOrder = effectiveGridOrder(plant)
        val dir = chooseScrollDirection(
            targetOrder = targetOrder,
            visibleAnchorOrder = anchor?.second,
            lastKnownOrder = lastKnownGridOrder,
            targetLevel = plant.gatherLevel,
            detailSelectedLevel = detailLevel
        )
        val baseOrder = anchor?.second ?: lastKnownGridOrder
        Log.d(TAG, "arah scroll '${plant.displayName}': $dir (targetOrder=$targetOrder, anchor=${anchor?.first?.displayName}:${anchor?.second}, last=$lastKnownGridOrder, detailLv=$detailLevel)")

        when (dir) {
            ScrollDirection.DOWN -> {
                if (scrollSweepDirection(plant, tmpl, goDown = true, maxSteps = MAX_SCROLL, baseOrder = baseOrder)) return true
                Log.d(TAG, "'${plant.displayName}' belum ketemu di bawah -> balik arah ke ATAS")
                if (scrollSweepDirection(plant, tmpl, goDown = false, maxSteps = MAX_SCROLL, baseOrder = baseOrder)) return true
            }
            ScrollDirection.UP -> {
                if (scrollSweepDirection(plant, tmpl, goDown = false, maxSteps = MAX_SCROLL, baseOrder = baseOrder)) return true
                Log.d(TAG, "'${plant.displayName}' belum ketemu di atas -> balik arah ke BAWAH")
                if (scrollSweepDirection(plant, tmpl, goDown = true, maxSteps = MAX_SCROLL, baseOrder = baseOrder)) return true
            }
            ScrollDirection.RESET_THEN_DOWN -> {
                scrollEncyclopediaToTop()
                if (scrollSweepDirection(plant, tmpl, goDown = true, maxSteps = MAX_SCROLL, baseOrder = 0)) return true
            }
        }
        Log.w(TAG, "scrollFindPlant '${plant.displayName}': tidak ketemu setelah sweep $dir")
        return false
    }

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

    /**
     * Status layar. UNKNOWN itu penting: layar loading / kota tanpa tombol Gardening bukan berarti
     * ada panel terbuka. Menyamakan "tidak terbaca" dengan "panel terbuka" bikin Back ditekan di
     * layar polos → game memunculkan dialog "Leave game?".
     */
    private enum class ScreenState { CLEAR, PANEL_OPEN, LEAVE_DIALOG, UNKNOWN }

    private fun screenStateFromId(id: UiScreenGraph.Identification): ScreenState = when {
        id.screen == ScreenId.LEAVE_DIALOG -> ScreenState.LEAVE_DIALOG
        id.screen == ScreenId.HUD_MAIN -> ScreenState.CLEAR
        id.screen == ScreenId.UNKNOWN -> ScreenState.UNKNOWN
        else -> ScreenState.PANEL_OPEN
    }

    private suspend fun readScreenState(): ScreenState {
        val ocr = ocrProvider() ?: return ScreenState.UNKNOWN
        val shot = captureRetry() ?: return ScreenState.UNKNOWN
        val h = shot.height.toFloat()
        val texts = try {
            val r = ocr.processImage(shot, includeAllConfidenceScores = true)
            // Buang teks di pita chat SEBELUM digabung. Ini yang membuat penanda panel
            // hanya menilai UI game, bukan obrolan pemain lain.
            r.texts.indices.filter { i ->
                val b = r.boxes[i].boundingRect()
                (b.top + b.bottom) / 2f <= h * UiScreenGraph.CHAT_TOP_FRAC
            }.map { r.texts[it] }
        } catch (t: Throwable) {
            Log.e(TAG, "OCR readScreenState GAGAL: ${t.message}")
            emptyList()
        }
        shot.recycle()
        val joined = texts.joinToString(" ").lowercase()
        val id = UiScreenGraph.identify(joined)
        return when (val st = screenStateFromId(id)) {
            ScreenState.LEAVE_DIALOG -> {
                Log.d(TAG, "layar = DIALOG KELUAR (penanda '${id.matchedMarker}')")
                st
            }
            ScreenState.PANEL_OPEN -> {
                Log.d(TAG, "layar = ${id.screen} (penanda '${id.matchedMarker}')")
                st
            }
            ScreenState.CLEAR -> {
                Log.d(TAG, "layar = BERSIH (penanda '${id.matchedMarker}')")
                st
            }
            ScreenState.UNKNOWN -> {
                if (texts.isEmpty())
                    Log.w(TAG, "status layar TIDAK JELAS dan OCR TIDAK MENGEMBALIKAN TEKS SAMA SEKALI " +
                        "- layar benar-benar polos, atau OCR gagal (lihat baris error di atas)")
                else
                    Log.d(TAG, "status layar TIDAK JELAS (loading?) — baca: ${texts.joinToString(" | ")}")
                st
            }
        }
    }

    /** Dialog "Are you sure you want to leave the game?" → tap Cancel. JANGAN PERNAH Confirm. */
    private suspend fun dismissLeaveDialog(): Boolean {
        val ocr = ocrProvider() ?: return false
        val shot = captureRetry() ?: return false
        val res = try {
            ocr.processImage(shot, includeAllConfidenceScores = true)
        } catch (t: Throwable) {
            Log.e(TAG, "OCR dialog leave GAGAL: ${t.message}")
            shot.recycle(); return false
        }
        shot.recycle()
        for (i in res.texts.indices) {
            if (res.texts[i].lowercase().filter { it.isLetter() } != "cancel") continue
            val r = res.boxes[i].boundingRect()
            Log.w(TAG, "dialog LEAVE GAME muncul → tap Cancel (${(r.left + r.right) / 2},${(r.top + r.bottom) / 2})")
            tap((r.left + r.right) / 2f, (r.top + r.bottom) / 2f)
            delay(1200)
            return true
        }
        // Fallback koordinat Cancel terkalibrasi (0.425, 0.639) jika OCR gagal baca kata "Cancel"
        Log.w(TAG, "dialog leave game: kata Cancel tak terbaca OCR → tap fallback (0.425, 0.639)")
        tapFrac(0.425f, 0.639f)
        delay(1200)
        return true
    }

    /**
     * Tutup panel yang terlanjur terbuka menggunakan graf layar ([UiScreenGraph]) & BFS
     * menuju [ScreenId.HUD_MAIN].
     *
     * ATURAN KERAS: Back HANYA ditekan kalau panel benar-benar TERBUKTI terbuka di graf.
     * Jika layar UNKNOWN tapi ada teks terbaca (modal baru belum terdaftar), coba cari tombol
     * tutup pink di pojok kanan atas — jangan pernah tekan Back buta di layar polos.
     */
    suspend fun closePanels() {
        var prevScreen: ScreenId? = null
        var unknownBackCount = 0
        repeat(5) { attempt ->
            val ocr = ocrProvider() ?: return
            val shot = captureRetry() ?: return
            val w = shot.width.toFloat()
            val h = shot.height.toFloat()
            val texts = try {
                val r = ocr.processImage(shot, includeAllConfidenceScores = true)
                r.texts.indices.filter { i ->
                    val b = r.boxes[i].boundingRect()
                    val cx = (b.left + b.right) / 2f
                    val cy = (b.top + b.bottom) / 2f
                    UiScreenGraph.shouldIncludeOcrBox(cx / w, cy / h, r.texts[i].lowercase())
                }.map { r.texts[it] }
            } catch (t: Throwable) {
                Log.e(TAG, "OCR closePanels GAGAL: ${t.message}")
                emptyList()
            }
            val joined = texts.joinToString(" ").lowercase()
            val id = UiScreenGraph.identify(joined)

            when (id.screen) {
                ScreenId.HUD_MAIN -> {
                    val unknownOverlay = UiScreenGraph.isUnknownModalCoveringHud(shot, joined)
                    if (!unknownOverlay) {
                        shot.recycle()
                        Log.d(TAG, "layar sudah bersih (HUD_MAIN), selesai")
                        return
                    }
                    val pinkClose = UiScreenGraph.findPinkCloseButton(shot)
                    shot.recycle()
                    if (pinkClose != null) {
                        Log.w(TAG, "HUD_MAIN tertutup modal baru (tombol X pink) → tap (${pinkClose.first.toInt()},${pinkClose.second.toInt()})")
                        tap(pinkClose.first, pinkClose.second)
                        delay(1200)
                        prevScreen = ScreenId.UNKNOWN
                    } else if (unknownBackCount < 2) {
                        unknownBackCount++
                        Log.w(TAG, "HUD_MAIN tertutup modal baru → tekan Back aman ($unknownBackCount/2)")
                        back()
                        delay(1200)
                        prevScreen = ScreenId.UNKNOWN
                    } else {
                        return
                    }
                }
                ScreenId.LEAVE_DIALOG -> {
                    shot.recycle()
                    dismissLeaveDialog()
                    prevScreen = ScreenId.LEAVE_DIALOG
                }
                ScreenId.UNKNOWN -> {
                    // Coba deteksi tombol tutup pink besar di pojok kanan atas HANYA jika ada teks UI.
                    val pinkClose = if (texts.isNotEmpty()) UiScreenGraph.findPinkCloseButton(shot) else null
                    val unknownCovering = UiScreenGraph.isUnknownModalCoveringHud(shot, joined)
                    shot.recycle()
                    if (pinkClose != null) {
                        Log.w(TAG, "panel UNKNOWN dengan tombol X pink (${pinkClose.first.toInt()},${pinkClose.second.toInt()}) → tap tutup")
                        tap(pinkClose.first, pinkClose.second)
                        delay(1200)
                        prevScreen = ScreenId.UNKNOWN
                    } else if (unknownCovering && unknownBackCount < 2) {
                        unknownBackCount++
                        Log.w(TAG, "panel UNKNOWN menutupi HP bar → tekan Back aman ($unknownBackCount/2)")
                        back()
                        delay(1200)
                        prevScreen = ScreenId.UNKNOWN
                    } else {
                        Log.w(TAG, "status layar UNKNOWN (${texts.size} teks) → TIDAK menekan Back (hindari dialog keluar game)")
                        return
                    }
                }
                else -> {
                    shot.recycle()
                    val path = UiScreenGraph.shortestExitPath(id.screen, ScreenId.HUD_MAIN)
                    val primaryEdge = path.firstOrNull()
                    val action = if (id.screen == prevScreen) {
                        UiScreenGraph.fallbackCloseAction(id.screen) ?: primaryEdge?.action
                    } else {
                        primaryEdge?.action
                    }
                    if (action == null) {
                        Log.w(TAG, "graf tidak punya edge keluar dari ${id.screen}")
                        return
                    }
                    Log.d(TAG, "recovery #${attempt + 1}: ${id.screen} → ${primaryEdge?.to ?: ScreenId.HUD_MAIN} via $action (penanda '${id.matchedMarker}')")
                    when (action) {
                        is UiAction.PressBack -> back()
                        is UiAction.TapFrac -> tapFrac(action.fx, action.fy)
                        is UiAction.TapWord -> dismissLeaveDialog()
                    }
                    prevScreen = id.screen
                    delay(if (id.screen == ScreenId.CHARACTER_DEAD) 4500L else 1200L)
                }
            }
        }
        Log.w(TAG, "panel mungkin masih terbuka setelah 5 langkah graf — garden loop akan retry sendiri")
    }

    /** Panel kanan sedang mode menu (ada Life) atau mode roda skill? */
    private suspend fun isLifeMenuVisible(): Boolean {
        val ocr = ocrProvider() ?: return false
        val shot = captureRetry() ?: return false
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
            if (st != ScreenState.CLEAR) {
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

        Log.d(TAG, "readStaminaFromLifePanel: tap Life -> frac($LIFE_FX,$LIFE_FY)")
        tapFrac(LIFE_FX, LIFE_FY)
        delay(D_NAV)

        try {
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

            val res = try {
                ocr.processImage(crop, includeAllConfidenceScores = true)
            } catch (t: Throwable) {
                Log.w(TAG, "readStaminaFromLifePanel OCR error: ${t.message}")
                null
            } finally {
                crop.recycle()
            } ?: return null

            Log.d(TAG, "readStaminaFromLifePanel: strip='${res.texts.joinToString(" | ")}'")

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

            data class Cand(val cur: Int, val max: Int, val distY: Float)
            val cands = mutableListOf<Cand>()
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
                cands.add(Cand(cur, max, dist))
            }
            val best = cands.minByOrNull { it.distY }
            if (best != null) {
                Log.d(TAG, "Stamina dari Life panel: ${best.cur}/${best.max}")
                return best.cur to best.max
            }
            return null
        } finally {
            closePanels()
        }
    }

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

        // Life button: posisi tetap di panel kanan (template terlalu kecil → false positive)
        Log.d(TAG, "tap Life (fixed) → frac($LIFE_FX,$LIFE_FY)")
        tapFrac(LIFE_FX, LIFE_FY)
        delay(D_NAV)

        if (!tapTemplate("map_icons/gardening_btn.png", "Gardening")) { closePanels(); return false }
        delay(D_NAV)

        if (!scrollFindPlant(plant)) { closePanels(); return false }
        delay(D_NAV)

        if (!tapLocationButton(city)) { closePanels(); return false }

        // Tap saja tidak cukup — pastikan benar-benar sampai.
        val arrived = if (force) waitUntilGardenReachable() else waitUntilArrived(city)
        if (!arrived) { closePanels(); return false }
        return true
    }

    // ── util ──
}
