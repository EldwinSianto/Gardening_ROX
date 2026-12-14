package com.roxgarden.garden

import android.graphics.Bitmap
import android.util.Log
import kotlinx.coroutines.delay

/**
 * Util bersama untuk capture frame & perbandingan string yang sebelumnya diduplikasi
 * di [CityNavigator] dan [WeatherScanner]. Perilaku, threshold, dan delay identik
 * dengan implementasi aslinya.
 */
internal object GardenFrameHelper {

    // capture() bisa null kalau dipanggil tepat setelah swipe (frame belum siap) → retry.
    internal suspend fun <T : Any> retryUntilNonNull(
        capture: () -> T?,
        tag: String,
        tries: Int = 5,
        retryDelayMs: Long = 250L
    ): T? {
        repeat(tries) {
            val b = capture()
            if (b != null) return b
            delay(retryDelayMs)
        }
        Log.w(tag, "captureRetry gagal")
        return null
    }

    suspend fun captureRetry(
        capture: () -> Bitmap?,
        tag: String,
        tries: Int = 5,
        retryDelayMs: Long = 250L
    ): Bitmap? = retryUntilNonNull(capture, tag, tries, retryDelayMs)

    // Tunggu layar BERHENTI bergerak sebelum capture final → hindari template match di
    // frame yang masih meluncur (tap/skip jadi salah). Ambil 2 frame berturut, lanjut kalau mirip.
    suspend fun captureStable(
        capture: () -> Bitmap?,
        tag: String,
        maxWaitMs: Long = 1800L,
        stepDelayMs: Long = 130L,
        threshold: Double = 6.0
    ): Bitmap? {
        var prev: Bitmap? = null
        val start = System.currentTimeMillis()
        while (System.currentTimeMillis() - start < maxWaitMs) {
            val cur = captureRetry(capture, tag) ?: return prev
            if (prev != null) {
                val stable = framesSimilar(prev, cur, threshold)
                prev.recycle()
                if (stable) return cur
            }
            prev = cur
            delay(stepDelayMs)
        }
        Log.d(tag, "captureStable: timeout ${maxWaitMs}ms, pakai frame terakhir")
        return prev
    }

    // Beda dua frame via sampling kasar (luminance). avg kecil = layar diam (stabil).
    fun framesSimilar(a: Bitmap, b: Bitmap, threshold: Double = 6.0): Boolean {
        if (a.width != b.width || a.height != b.height) return false
        val w = a.width; val h = a.height
        if (w <= 0 || h <= 0) return true
        val step = 24
        var sum = 0L; var n = 0
        val rowA = IntArray(w); val rowB = IntArray(w)
        var y = 0
        while (y < h) {
            a.getPixels(rowA, 0, w, 0, y, w, 1)
            b.getPixels(rowB, 0, w, 0, y, w, 1)
            var x = 0
            while (x < w) {
                val pa = rowA[x]; val pb = rowB[x]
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

    fun similarity(a: String, b: String): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        return 1.0 - levenshtein(a, b).toDouble() / maxOf(a.length, b.length)
    }

    fun levenshtein(a: String, b: String): Int {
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
}