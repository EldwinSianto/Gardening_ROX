package com.roxgarden.core

import android.graphics.Bitmap

/**
 * Analisis piksel/Bitmap untuk deteksi layar (dipisah dari [UiScreenGraph] — Extract Class).
 * Seluruh koordinat, threshold warna, rasio, dan algoritma identik dengan implementasi asal.
 */
object ScreenPixelAnalyzer {

    // ── Deteksi positif HUD_MAIN (tahan update ROX / ikon event baru) ──────
    // Terkalibrasi pada screenshot 720p live: HUD memiliki bar HP hijau ~21-23% di
    // (0.12..0.22, 0.055..0.095), sedangkan panel modal/chat/encyclopedia = 0.0%.
    internal const val HUD_HP_GREEN_THRESHOLD = 0.08
    internal const val DARK_SCREEN_LUM_THRESHOLD = 22.0

    /**
     * Deteksi darurat tombol tutup pink (lingkaran pink besar + tanda silang putih di tengah)
     * di pojok kanan atas layar jika muncul modal/event baru yang belum terdaftar di graf.
     * Sengaja menolak titik notifikasi merah kecil (w/h < 28px) dan mensyaratkan piksel putih di tengah.
     */
    fun findPinkCloseButton(bitmap: Bitmap): Pair<Float, Float>? {
        val w = bitmap.width
        val h = bitmap.height
        val xStart = (w * 0.65f).toInt().coerceIn(0, w - 1)
        val xEnd = (w * 0.98f).toInt().coerceIn(xStart + 1, w)
        val yStart = (h * 0.04f).toInt().coerceIn(0, h - 1)
        val yEnd = (h * 0.38f).toInt().coerceIn(yStart + 1, h)

        val rw = xEnd - xStart
        val rh = yEnd - yStart
        if (rw < 30 || rh < 30) return null

        val pixels = IntArray(rw * rh)
        bitmap.getPixels(pixels, 0, rw, xStart, yStart, rw, rh)

        val step = 2
        val gw = (rw + step - 1) / step
        val gh = (rh + step - 1) / step
        val pinkMask = BooleanArray(gw * gh)

        for (gy in 0 until gh) {
            val py = gy * step
            for (gx in 0 until gw) {
                val px = gx * step
                val c = pixels[py * rw + px]
                val r = (c shr 16) and 0xff
                val g = (c shr 8) and 0xff
                val b = c and 0xff
                // Pink tombol X ROX: merah tinggi, hijau rendah-sedang, biru sedang-tinggi, jelas > hijau
                if (r >= 210 && g in 55..155 && b >= 110 && (r - g) >= 70) {
                    pinkMask[gy * gw + gx] = true
                }
            }
        }

        // Flood-fill komponen terhubung terbesar dari piksel pink
        val visited = BooleanArray(gw * gh)
        var bestCount = 0
        var bestMinX = Int.MAX_VALUE
        var bestMaxX = Int.MIN_VALUE
        var bestMinY = Int.MAX_VALUE
        var bestMaxY = Int.MIN_VALUE
        val q = IntArray(gw * gh)

        for (idx in pinkMask.indices) {
            if (!pinkMask[idx] || visited[idx]) continue
            var head = 0
            var tail = 0
            q[tail++] = idx
            visited[idx] = true
            var count = 0
            var minX = Int.MAX_VALUE
            var maxX = Int.MIN_VALUE
            var minY = Int.MAX_VALUE
            var maxY = Int.MIN_VALUE

            while (head < tail) {
                val cur = q[head++]
                val cx = cur % gw
                val cy = cur / gw
                count++
                if (cx < minX) minX = cx
                if (cx > maxX) maxX = cx
                if (cy < minY) minY = cy
                if (cy > maxY) maxY = cy

                val neighbors = intArrayOf(cur - 1, cur + 1, cur - gw, cur + gw)
                for (nb in neighbors) {
                    if (nb < 0 || nb >= gw * gh || visited[nb] || !pinkMask[nb]) continue
                    val nx = nb % gw
                    if (kotlin.math.abs(nx - cx) > 1) continue
                    visited[nb] = true
                    q[tail++] = nb
                }
            }

            if (count > bestCount) {
                bestCount = count
                bestMinX = minX
                bestMaxX = maxX
                bestMinY = minY
                bestMaxY = maxY
            }
        }

        val boxW = (bestMaxX - bestMinX + 1) * step
        val boxH = (bestMaxY - bestMinY + 1) * step
        if (bestCount < 45 || boxW < 28 || boxH < 28 || boxW > 95 || boxH > 95) {
            return null
        }

        // Pastikan ada piksel putih silang "X" di bagian dalam bounding box
        val cxRel = ((bestMinX + bestMaxX) * step) / 2
        val cyRel = ((bestMinY + bestMaxY) * step) / 2
        var whiteCount = 0
        for (dy in -10..10 step 2) {
            for (dx in -10..10 step 2) {
                val px = (cxRel + dx).coerceIn(0, rw - 1)
                val py = (cyRel + dy).coerceIn(0, rh - 1)
                val c = pixels[py * rw + px]
                val r = (c shr 16) and 0xff
                val g = (c shr 8) and 0xff
                val b = c and 0xff
                if (r >= 225 && g >= 225 && b >= 225) whiteCount++
            }
        }
        if (whiteCount < 4) return null

        return (xStart + cxRel).toFloat() to (yStart + cyRel).toFloat()
    }

    internal fun hpBarGreenRatio(pixels: IntArray, w: Int, h: Int): Double {
        if (w <= 0 || h <= 0 || pixels.size < w * h) return 0.0
        var green = 0
        var tot = 0
        var y = 0
        while (y < h) {
            val rowOff = y * w
            var x = 0
            while (x < w) {
                val c = pixels[rowOff + x]
                val r = (c shr 16) and 0xff
                val g = (c shr 8) and 0xff
                val b = c and 0xff
                tot++
                if (g >= 140 && (g - r) >= 35 && (g - b) >= 45) green++
                x += 2
            }
            y += 2
        }
        return if (tot == 0) 0.0 else green.toDouble() / tot.toDouble()
    }

    internal fun isDarkPixels(pixels: IntArray, w: Int, h: Int): Boolean {
        if (w <= 0 || h <= 0 || pixels.size < w * h) return false
        var lumSum = 0.0
        var n = 0
        var y = 0
        while (y < h) {
            val rowOff = y * w
            var x = 0
            while (x < w) {
                val c = pixels[rowOff + x]
                val r = (c shr 16) and 0xff
                val g = (c shr 8) and 0xff
                val b = c and 0xff
                lumSum += 0.299 * r + 0.587 * g + 0.114 * b
                n++
                x += 24
            }
            y += 24
        }
        return n > 0 && (lumSum / n) < DARK_SCREEN_LUM_THRESHOLD
    }

    /** True jika bar HP hijau di kiri atas HUD terlihat (tanda layar berada di HUD utama). */
    fun hasHudHpBar(bitmap: Bitmap): Boolean {
        val w = bitmap.width; val h = bitmap.height
        val x0 = (w * 0.12f).toInt().coerceIn(0, w - 1)
        val y0 = (h * 0.055f).toInt().coerceIn(0, h - 1)
        val x1 = (w * 0.22f).toInt().coerceIn(x0 + 1, w)
        val y1 = (h * 0.095f).toInt().coerceIn(y0 + 1, h)
        val cw = x1 - x0; val ch = y1 - y0
        val buf = IntArray(cw * ch)
        bitmap.getPixels(buf, 0, cw, x0, y0, cw, ch)
        return hpBarGreenRatio(buf, cw, ch) >= HUD_HP_GREEN_THRESHOLD
    }

    /** True jika area tengah layar sangat gelap (transisi/loading antar map). */
    fun isLoadingOrDarkScreen(bitmap: Bitmap): Boolean {
        val w = bitmap.width; val h = bitmap.height
        val x0 = (w * 0.20f).toInt().coerceIn(0, w - 1)
        val y0 = (h * 0.20f).toInt().coerceIn(0, h - 1)
        val x1 = (w * 0.80f).toInt().coerceIn(x0 + 1, w)
        val y1 = (h * 0.80f).toInt().coerceIn(y0 + 1, h)
        val cw = x1 - x0; val ch = y1 - y0
        val buf = IntArray(cw * ch)
        bitmap.getPixels(buf, 0, cw, x0, y0, cw, ch)
        return isDarkPixels(buf, cw, ch)
    }
}