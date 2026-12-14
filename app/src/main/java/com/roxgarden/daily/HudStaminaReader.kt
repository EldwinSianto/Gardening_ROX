package com.roxgarden.daily

import android.graphics.Bitmap
import android.util.Log
import com.roxgarden.core.HudTopLeftReading
import kotlinx.coroutines.delay

/**
 * Pembaca angka Odin & Stamina dari HUD kiri-atas dan modal Profil Karakter.
 * Diekstrak dari [OdinManager] (Extract Class); seluruh perilaku, koordinat,
 * threshold, dan pesan log identik dengan implementasi sebelumnya.
 *
 * Konstruksi murni dari lambda — tidak pernah mereferensikan GardenService balik.
 */
internal class HudStaminaReader(
    private val captureRetry: suspend () -> Bitmap?,
    private val tap: (Float, Float) -> Unit,
    private val ocrProvider: () -> com.roxgarden.ocr.OcrProcessor?,
    private val setFloatingPassThrough: (Boolean) -> Unit,
    private val norm: (String) -> String
) {
    companion object {
        // Identik dengan TAG milik OdinManager agar pesan log tidak berubah.
        private const val TAG = "OdinManager"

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

    /**
     * Hitung rasio piksel biru pada bar kedua (SP/Stamina) di HUD kiri-atas.
     * Bar SP berwarna biru (~0.46), sedangkan bar Stamina berwarna cokelat/abu (~0.00).
     */
    private fun secondBarBlueRatio(screen: Bitmap): Float {
        val w = screen.width
        val h = screen.height
        if (w <= 0 || h <= 0) return 1f
        val x0 = (w * 0.125f).toInt().coerceIn(0, w - 1)
        val x1 = (w * 0.220f).toInt().coerceIn(x0, w - 1)
        val y0 = (h * 0.095f).toInt().coerceIn(0, h - 1)
        val y1 = (h * 0.125f).toInt().coerceIn(y0, h - 1)
        val rw = x1 - x0 + 1
        val rh = y1 - y0 + 1
        val pixels = IntArray(rw * rh)
        screen.getPixels(pixels, 0, rw, x0, y0, rw, rh)
        var blue = 0
        var total = 0
        var dy = 0
        while (dy < rh) {
            val rowOff = dy * rw
            var dx = 0
            while (dx < rw) {
                val px = pixels[rowOff + dx]
                val r = (px shr 16) and 0xFF
                val b = px and 0xFF
                if (b > r + 40 && b > 130) blue++
                total++
                dx += 3
            }
            dy += 2
        }
        return if (total > 0) blue.toFloat() / total else 1f
    }

    /** Parse pecahan "cur/max" untuk bar Stamina; bila label tak terbaca, batasi max kelipatan 500. */
    internal fun parseStaminaFraction(text: String, allowAnyMax: Boolean): Pair<Int, Int>? {
        val fixed = OdinManager.LEADING_O_SLASH_REGEX.replace(text, "0")
        val m = OdinManager.STAMINA_FRAC_REGEX.find(fixed) ?: return null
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
            if (value != null && value in 0..OdinManager.ODIN_MAX) {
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
}