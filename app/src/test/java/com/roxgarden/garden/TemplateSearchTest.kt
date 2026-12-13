package com.roxgarden.garden

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * Penjaga optimasi pencarian template: hasilnya harus IDENTIK dengan algoritma lama, bukan cuma
 * "kira-kira sama". Yang dibandingkan SSD minimum dan posisinya, karena keduanya dipakai:
 * posisi menentukan titik tap, SSD ditulis ke log untuk kalibrasi ambang (juga saat gagal cocok).
 */
class TemplateSearchTest {

    private class Case(
        val name: String,
        val screen: IntArray, val sw: Int,
        val tmpl: IntArray, val tw: Int, val th: Int,
        val rl: Int, val rt: Int, val maxDx: Int, val maxDy: Int
    )

    private val implementations =
        listOf<Pair<String, (Case) -> Triple<Long, Int, Int>>>(
            "CityNavigator" to { c ->
                CityNavigator.searchBestSsd(c.screen, c.sw, c.tmpl, c.tw, c.th, c.rl, c.rt, c.maxDx, c.maxDy)
            },
            "WeatherScanner" to { c ->
                WeatherScanner.searchBestSsd(c.screen, c.sw, c.tmpl, c.tw, c.th, c.rl, c.rt, c.maxDx, c.maxDy)
            }
        )

    /** Salinan algoritma sebelum optimasi. JANGAN ikut dioptimasi; inilah acuannya. */
    private fun oracle(c: Case): Triple<Long, Int, Int> {
        var bestSsd = Long.MAX_VALUE
        var bestDx = -1; var bestDy = -1
        val step = 2
        for (dy in c.rt..c.maxDy step step) {
            for (dx in c.rl..c.maxDx step step) {
                var ssd = 0L
                outer@ for (ty in 0 until c.th step step) {
                    for (tx in 0 until c.tw step step) {
                        val sp = c.screen[(dy + ty) * c.sw + (dx + tx)]
                        val tp = c.tmpl[ty * c.tw + tx]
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
        return Triple(bestSsd, bestDx, bestDy)
    }

    private fun check(c: Case) {
        val expected = oracle(c)
        for ((name, search) in implementations) assertEquals("$name: ${c.name}", expected, search(c))
    }

    private fun rgb(r: Int, g: Int, b: Int) =
        (0xff shl 24) or (r.coerceIn(0, 255) shl 16) or (g.coerceIn(0, 255) shl 8) or b.coerceIn(0, 255)

    /** [levels] kecil = banyak piksel kembar, jadi banyak posisi dengan SSD seri. */
    private fun image(rnd: Random, w: Int, h: Int, levels: Int) = IntArray(w * h) {
        val s = if (levels > 1) 255 / (levels - 1) else 0
        rgb(rnd.nextInt(levels) * s, rnd.nextInt(levels) * s, rnd.nextInt(levels) * s)
    }

    /** Gambar mulus (gradasi) — lebih mirip scene game daripada derau acak. */
    private fun smooth(rnd: Random, w: Int, h: Int): IntArray {
        val fx = rnd.nextDouble(0.02, 0.15); val fy = rnd.nextDouble(0.02, 0.15)
        return IntArray(w * h) { i ->
            val x = i % w; val y = i / w
            val v = 128 + 90 * Math.sin(x * fx) * Math.cos(y * fy)
            rgb(v.toInt(), (v * 0.8).toInt() + x % 7, 200 - v.toInt() / 2)
        }
    }

    private fun paste(rnd: Random, dst: IntArray, sw: Int, t: IntArray, tw: Int, th: Int, ox: Int, oy: Int, noise: Int) {
        for (y in 0 until th) for (x in 0 until tw) {
            val p = t[y * tw + x]
            fun j() = if (noise == 0) 0 else rnd.nextInt(-noise, noise + 1)
            dst[(oy + y) * sw + ox + x] =
                rgb((p shr 16 and 0xff) + j(), (p shr 8 and 0xff) + j(), (p and 0xff) + j())
        }
    }

    @Test
    fun sameResultAsOriginalOnRandomCases() {
        val rnd = Random(20261213)
        var pasted = 0
        repeat(400) { i ->
            val sw = rnd.nextInt(40, 160); val sh = rnd.nextInt(40, 120)
            // Ukuran ganjil dan genap: jumlah sampel langkah-2 berbeda di antara keduanya.
            val tw = rnd.nextInt(5, 38); val th = rnd.nextInt(5, 38)
            val screen = if (rnd.nextBoolean()) smooth(rnd, sw, sh) else image(rnd, sw, sh, rnd.nextInt(2, 20))
            val tmpl = if (rnd.nextBoolean()) smooth(rnd, tw, th) else image(rnd, tw, th, rnd.nextInt(2, 20))
            if (rnd.nextInt(3) > 0) {
                paste(rnd, screen, sw, tmpl, tw, th, rnd.nextInt(0, sw - tw + 1), rnd.nextInt(0, sh - th + 1), rnd.nextInt(0, 12))
                pasted++
            }
            val rl = rnd.nextInt(0, sw - tw + 1); val rt = rnd.nextInt(0, sh - th + 1)
            val fullScreen = rnd.nextBoolean()
            check(
                if (fullScreen) Case("acak#$i penuh", screen, sw, tmpl, tw, th, 0, 0, sw - tw, sh - th)
                else Case("acak#$i kotak", screen, sw, tmpl, tw, th, rl, rt,
                    rnd.nextInt(rl, sw - tw + 1), rnd.nextInt(rt, sh - th + 1))
            )
        }
        assertTrue("kasus dengan ikon terlalu sedikit: $pasted", pasted > 200)
    }

    @Test
    fun tiesGoToFirstPositionInScanOrder() {
        val rnd = Random(5)
        val sw = 120; val sh = 90; val tw = 16; val th = 14
        val tmpl = image(rnd, tw, th, 8)

        // Layar polos: SEMUA posisi seri, pemenangnya harus posisi kandidat pertama.
        val flat = IntArray(sw * sh) { rgb(70, 80, 90) }
        val c = Case("polos", flat, sw, tmpl, tw, th, 4, 6, sw - tw, sh - th)
        check(c)
        assertEquals(4 to 6, oracle(c).let { it.second to it.third })

        // Beberapa salinan persis: SSD 0 di semuanya, yang paling atas-kiri menang.
        val many = image(rnd, sw, sh, 30)
        for ((ox, oy) in listOf(80 to 60, 12 to 60, 90 to 20, 40 to 20)) paste(rnd, many, sw, tmpl, tw, th, ox, oy, 0)
        val m = Case("salinan ganda", many, sw, tmpl, tw, th, 0, 0, sw - tw, sh - th)
        check(m)
        assertEquals(Triple(0L, 40, 20), oracle(m))
    }

    @Test
    fun edgeSizesAndSingleCandidate() {
        val rnd = Random(9)
        val sw = 64; val sh = 48
        val screen = image(rnd, sw, sh, 40)
        check(Case("satu kandidat", screen, sw, image(rnd, 20, 20, 40), 20, 20, 44, 28, 44, 28))
        check(Case("template seukuran layar", screen, sw, image(rnd, sw, sh, 40), sw, sh, 0, 0, 0, 0))
        check(Case("template 1x1", screen, sw, image(rnd, 1, 1, 40), 1, 1, 0, 0, sw - 1, sh - 1))
        check(Case("satu kolom", screen, sw, image(rnd, 10, 10, 40), 10, 10, 7, 0, 7, sh - 10))
        check(Case("satu baris", screen, sw, image(rnd, 10, 10, 40), 10, 10, 0, 5, sw - 10, 5))
        // Tanpa kandidat: pemanggil mengandalkan bestDx = -1 sebagai tanda "tidak ada".
        val none = Case("tanpa kandidat", screen, sw, image(rnd, 10, 10, 40), 10, 10, 20, 5, 19, 5)
        check(none)
        assertEquals(-1, oracle(none).second)
    }
}
