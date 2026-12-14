package com.roxgarden.daily

import android.graphics.Bitmap
import android.util.Log
import com.roxgarden.vision.RoxUiClass
import com.roxgarden.vision.RoxUiDetector
import kotlinx.coroutines.delay

/**
 * Kontrol tombol Auto-Fight (deteksi status ON/OFF via rasio piksel cyan pada tombol,
 * buka popup "Auto attack nearby monsters", dan pilih baris "All Monsters").
 * Diekstrak dari [OdinManager] (Extract Class); seluruh perilaku, koordinat,
 * threshold, retry, delay, dan pesan log identik dengan implementasi sebelumnya.
 *
 * Konstruksi murni dari lambda — tidak pernah mereferensikan GardenService balik.
 */
internal class AutoFightController(
    private val captureRetry: suspend () -> Bitmap?,
    private val tap: (Float, Float) -> Unit,
    private val ocrProvider: () -> com.roxgarden.ocr.OcrProcessor?,
    private val norm: (String) -> String,
    private val uiDetectorProvider: () -> RoxUiDetector? = { null }
) {
    internal sealed class PostToggleAction {
        object AlreadyOn : PostToggleAction()
        data class TapAllMonsters(val yPx: Float) : PostToggleAction()
        object SkipNoPopup : PostToggleAction()
    }

    companion object {
        // Identik dengan TAG milik OdinManager agar pesan log tidak berubah.
        private const val TAG = "OdinManager"

        // Tombol Auto-Fight (sama dengan pengukuran di DailyMissionRunner: ON 93%, OFF 33%).
        private const val AUTO_FIGHT_X = 0.641f
        private const val AUTO_FIGHT_Y = 0.760f
        private val AUTO_FIGHT_RECT = floatArrayOf(0.625f, 0.729f, 0.656f, 0.785f)
        private const val AUTO_FIGHT_CYAN_RATIO = 0.65f
        // Tombol lingkaran kanan baris "All Monsters" di popup "Auto attack nearby monsters".
        private const val AUTO_ALL_MONSTERS_BTN_X = 0.879f
        private const val AUTO_ALL_MONSTERS_BTN_Y = 0.498f

        /**
         * Hitung rasio piksel cyan pada area crop tombol Auto-Fight.
         * Piksel cyan: b > 160 && g > 130 (komponen warna ARGB 8-bit).
         * Sampling kelipatan 2 piksel pada sumbu X dan Y.
         */
        internal fun computeCyanRatio(pixels: IntArray): Float {
            var cyan = 0; var total = 0
            for (p in pixels) {
                val g = p shr 8 and 0xff
                val b = p and 0xff
                if (b > 160 && g > 130) cyan++
                total++
            }
            return if (total == 0) 0f else cyan.toFloat() / total
        }

        internal fun resolvePostToggleAction(
            popupFoundY: Float?,
            afterToggleRatio: Float
        ): PostToggleAction = when {
            afterToggleRatio >= AUTO_FIGHT_CYAN_RATIO -> PostToggleAction.AlreadyOn
            popupFoundY != null -> PostToggleAction.TapAllMonsters(popupFoundY)
            else -> PostToggleAction.SkipNoPopup
        }

        internal fun computeRegionCyanRatio(
            x0: Int,
            y0: Int,
            x1: Int,
            y1: Int,
            pixelAt: (Int, Int) -> Int
        ): Float {
            var cyan = 0; var total = 0
            var y = y0
            while (y <= y1) {
                var x = x0
                while (x <= x1) {
                    val p = pixelAt(x, y)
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
    }

    internal fun autoFightCyanRatio(screen: Bitmap): Float {
        val w = screen.width; val h = screen.height
        if (w <= 0 || h <= 0) return 0f
        val x0 = (AUTO_FIGHT_RECT[0] * w).toInt().coerceIn(0, w - 1)
        val y0 = (AUTO_FIGHT_RECT[1] * h).toInt().coerceIn(0, h - 1)
        val x1 = (AUTO_FIGHT_RECT[2] * w).toInt().coerceIn(x0, w - 1)
        val y1 = (AUTO_FIGHT_RECT[3] * h).toInt().coerceIn(y0, h - 1)
        val rw = x1 - x0 + 1
        val rh = y1 - y0 + 1
        val pixels = IntArray(rw * rh)
        screen.getPixels(pixels, 0, rw, x0, y0, rw, rh)
        return computeRegionCyanRatio(x0, y0, x1, y1) { x, y -> pixels[(y - y0) * rw + (x - x0)] }
    }

    /**
     * Cek apakah popup "Auto attack nearby monsters" sedang terbuka dan kembalikan
     * koordinat Y baris "All Monsters" (layar penuh), atau null jika popup tertutup.
     * Penting: TIDAK me-recycle [screen] karena pemanggil yang memegangnya.
     */
    internal fun findAutoAttackAllMonstersY(screen: Bitmap): Float? {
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

    internal suspend fun setAutoFight(wantOn: Boolean) {
        repeat(3) { attempt ->
            val screen = captureRetry() ?: return
            val w = screen.width.toFloat(); val h = screen.height.toFloat()
            val uiFrame = uiDetectorProvider()?.detectFrame(screen)
            val yoloOn = uiFrame?.autoFightOn(0.50f)
            val ratio = if (yoloOn == null) autoFightCyanRatio(screen) else 0f
            val isOn = yoloOn ?: (ratio >= AUTO_FIGHT_CYAN_RATIO)
            val autoBtn = uiFrame?.best(if (isOn) RoxUiClass.AUTO_FIGHT_ON else RoxUiClass.AUTO_FIGHT_OFF, 0.50f)
            val (btnX, btnY) = autoBtn?.centerPx(w, h) ?: (AUTO_FIGHT_X * w to AUTO_FIGHT_Y * h)
            if (!wantOn) {
                screen.recycle()
                if (!isOn) return
                Log.d(TAG, "auto-fight MATIKAN (ke-${attempt + 1}/3)")
                tap(btnX, btnY)
                delay(1100)
                return@repeat
            }

            Log.d(TAG, "auto-fight check (ke-${attempt + 1}/3): ${if (yoloOn != null) "yolo=$yoloOn" else "ratio=${"%.2f".format(ratio)}"} isOn=$isOn wantOn=true")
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
                tap(btnX, btnY)
                delay(1100)
                val popupScreen = captureRetry()
                val action = if (popupScreen != null) {
                    try {
                        val afterYolo = uiDetectorProvider()?.detectFrame(popupScreen)?.autoFightOn(0.50f)
                        val afterRatio = if (afterYolo == true) 1.0f else autoFightCyanRatio(popupScreen)
                        val foundY = if (afterRatio >= AUTO_FIGHT_CYAN_RATIO) null else findAutoAttackAllMonstersY(popupScreen)
                        resolvePostToggleAction(foundY, afterRatio)
                    } finally {
                        popupScreen.recycle()
                    }
                } else {
                    PostToggleAction.SkipNoPopup
                }
                when (action) {
                    PostToggleAction.AlreadyOn -> {
                        Log.d(TAG, "auto-fight ternyata sudah ON pasca tap -> tidak perlu pilih All Monsters")
                        return
                    }
                    is PostToggleAction.TapAllMonsters -> {
                        Log.d(TAG, "auto-fight NYALAKAN: pilih All Monsters di (${(AUTO_ALL_MONSTERS_BTN_X * w).toInt()}, ${action.yPx.toInt()})")
                        tap(AUTO_ALL_MONSTERS_BTN_X * w, action.yPx)
                        delay(1100)
                    }
                    PostToggleAction.SkipNoPopup -> {
                        // Jangan tap fallback buta (1125, 358): titik itu mengenai ikon Skills di menu kanan!
                        Log.w(TAG, "popup auto-attack tidak terlihat setelah tap auto -> batal tap All Monsters (cegah salah tap Skills)")
                    }
                }
            } else {
                // Popup sudah terbuka -> jangan ketuk tombol "auto" lagi (malah menutup popup).
                Log.d(TAG, "auto-fight popup sudah terbuka -> langsung pilih All Monsters di (${(AUTO_ALL_MONSTERS_BTN_X * w).toInt()}, ${popupY.toInt()})")
                tap(AUTO_ALL_MONSTERS_BTN_X * w, popupY)
                delay(1100)
            }
        }
    }
}