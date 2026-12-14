package com.roxgarden.garden

import android.graphics.Bitmap
import android.util.Log
import com.roxgarden.ocr.OcrProcessor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * FITUR TERPISAH — pencarian ikon tanaman di grid encyclopedia (extracted dari [CityNavigator]).
 *
 * Semua state grid order, deteksi anchor, dan strategi scroll dipindah ke sini agar
 * [CityNavigator] fokus pada navigasi kota. Perilaku (threshold, delay, arah scroll,
 * persistensi SharedPreferences, log TAG "CityNavigator") harus identik 100%.
 */
internal class PlantGridFinder(
    private val capture: () -> Bitmap?,
    private val tap: (Float, Float) -> Unit,
    private val ocrProvider: () -> OcrProcessor?,
    private val loadAsset: (String) -> Bitmap?,
    private val swipe: (Float, Float, Float, Float, Long) -> Unit = { _, _, _, _, _ -> },
    private val regionPx: (String, Bitmap) -> IntArray? = { _, _ -> null },
    private val saveGridOrders: (String) -> Unit = {},
    private val loadGridOrders: () -> String? = { null }
) {
    companion object {
        private const val TAG = "CityNavigator"
        private const val MAX_SCROLL = 20
        private const val SCROLL_TO_TOP = 10
        private const val D_SCROLL = 600L
        private const val SWIPE_MS = 500L

        /**
         * Helper murni untuk unit test: peta [CityNavigator.ScrollDirection] ke integer
         * tanpa mengubah arah scroll aslinya.
         *
         * @return `-1` = naik (UP), `+1` = turun (DOWN), `0` = tidak diketahui / reset lalu turun.
         */
        internal fun chooseScrollDirection(targetOrder: Int?, anchorOrder: Int?): Int {
            val dir = CityNavigator.chooseScrollDirection(targetOrder, anchorOrder, null)
            return when (dir.name) {
                "DOWN" -> 1
                "UP" -> -1
                "RESET_THEN_DOWN" -> 0
                else -> 0
            }
        }
    }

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
        gridOrders.putAll(CityNavigator.parseGridOrders(loadGridOrders()))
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
            saveGridOrders(CityNavigator.serializeGridOrders(gridOrders))
        }
    }

    private fun getTemplate(path: String): Bitmap? = templateCache.getOrPut(path) {
        loadAsset(path).also {
            if (it != null) Log.d(TAG, "template '$path' loaded: ${it.width}×${it.height}")
            else Log.w(TAG, "template '$path' tidak ditemukan di assets/")
        }
    }

    private suspend fun captureRetry(): Bitmap? =
        GardenFrameHelper.captureRetry({ capture() }, TAG)

    private suspend fun captureStable(maxWaitMs: Long = 1800L): Bitmap? =
        GardenFrameHelper.captureStable({ capture() }, TAG, maxWaitMs)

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

        var (score, bestDx, bestDy) = CityNavigator.searchBestPlantZncc(screenPx, roiW, roiH, tmplPx, tw, th, 0, 0, roiW, roiH)
        if (bestDx >= 0) { bestDx += rl; bestDy += rt }
        Log.d(TAG, "plant ZNCC=${"%.3f".format(score)} pos=($bestDx,$bestDy)")
        return if (bestDx >= 0 && score >= CityNavigator.PLANT_ZNCC_THRESHOLD) {
            Log.d(TAG, "plant match OK ZNCC=${"%.3f".format(score)} → center=(${bestDx + tw / 2},${bestDy + th / 2})")
            (bestDx + tw / 2f) to (bestDy + th / 2f)
        } else {
            Log.w(TAG, "plant match GAGAL ZNCC=${"%.3f".format(score)} best pos=($bestDx,$bestDy) threshold=${CityNavigator.PLANT_ZNCC_THRESHOLD}")
            null
        }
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
            if (CityNavigator.plantNameMatches(texts, expectedName)) {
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
        val rw = rr - rl
        if (rw <= 0) return true
        val step = 12
        val rowA = IntArray(rw); val rowB = IntArray(rw)
        var sum = 0L; var n = 0
        var y = rt
        while (y < rb) {
            a.getPixels(rowA, 0, rw, rl, y, rw, 1)
            b.getPixels(rowB, 0, rw, rl, y, rw, 1)
            var dx = 0
            while (dx < rw) {
                val pa = rowA[dx]; val pb = rowB[dx]
                val la = (pa shr 16 and 0xff) + (pa shr 8 and 0xff) + (pa and 0xff)
                val lb = (pb shr 16 and 0xff) + (pb shr 8 and 0xff) + (pb and 0xff)
                sum += kotlin.math.abs(la - lb); n++
                dx += step
            }
            y += step
        }
        return n == 0 || (sum.toDouble() / n / 3.0) <= threshold
    }

    /** Deteksi tanaman lain di layar saat ini sebagai anchor visual urutan grid. */
    private fun detectVisibleAnchor(screen: Bitmap, excludePlantId: String, grid: IntArray?): Pair<PlantDef, Int>? {
        val candidates = CityNavigator.selectAnchorCandidates(PlantCatalog.ALL, excludePlantId, lastKnownGridOrder)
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
            val (score, _, _) = CityNavigator.searchBestPlantZncc(screenPx, sw, sh, tmplPx, tw, th, rl, rt, rr, rb)
            if (score >= CityNavigator.PLANT_ZNCC_THRESHOLD) {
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
            CityNavigator.parseGatheringLevel(texts)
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
    suspend fun scrollFindPlant(plant: PlantDef): Boolean {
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
        val dirName = CityNavigator.chooseScrollDirection(
            targetOrder = targetOrder,
            visibleAnchorOrder = anchor?.second,
            lastKnownOrder = lastKnownGridOrder,
            targetLevel = plant.gatherLevel,
            detailSelectedLevel = detailLevel
        ).name
        val baseOrder = anchor?.second ?: lastKnownGridOrder
        Log.d(TAG, "arah scroll '${plant.displayName}': $dirName (targetOrder=$targetOrder, anchor=${anchor?.first?.displayName}:${anchor?.second}, last=$lastKnownGridOrder, detailLv=$detailLevel)")

        when (dirName) {
            "DOWN" -> {
                if (scrollSweepDirection(plant, tmpl, goDown = true, maxSteps = MAX_SCROLL, baseOrder = baseOrder)) return true
                Log.d(TAG, "'${plant.displayName}' belum ketemu di bawah -> balik arah ke ATAS")
                if (scrollSweepDirection(plant, tmpl, goDown = false, maxSteps = MAX_SCROLL, baseOrder = baseOrder)) return true
            }
            "UP" -> {
                if (scrollSweepDirection(plant, tmpl, goDown = false, maxSteps = MAX_SCROLL, baseOrder = baseOrder)) return true
                Log.d(TAG, "'${plant.displayName}' belum ketemu di atas -> balik arah ke BAWAH")
                if (scrollSweepDirection(plant, tmpl, goDown = true, maxSteps = MAX_SCROLL, baseOrder = baseOrder)) return true
            }
            "RESET_THEN_DOWN" -> {
                scrollEncyclopediaToTop()
                if (scrollSweepDirection(plant, tmpl, goDown = true, maxSteps = MAX_SCROLL, baseOrder = 0)) return true
            }
        }
        Log.w(TAG, "scrollFindPlant '${plant.displayName}': tidak ketemu setelah sweep $dirName")
        return false
    }
}