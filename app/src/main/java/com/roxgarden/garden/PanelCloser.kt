package com.roxgarden.garden

import android.graphics.Bitmap
import android.util.Log
import com.roxgarden.ocr.OcrProcessor
import com.roxgarden.core.ScreenId
import com.roxgarden.core.UiAction
import com.roxgarden.core.UiScreenGraph
import com.roxgarden.vision.RoxUiDetector
import kotlinx.coroutines.delay

/**
 * Ekstraksi dari [CityNavigator] (Extract Class): seluruh logika penutupan panel yang
 * terlanjur terbuka — deteksi status layar via OCR + [UiScreenGraph], recovery BFS menuju
 * [ScreenId.HUD_MAIN], dismiss dialog "Leave game?", dan tombol X pink untuk modal baru.
 *
 * Perilaku 100% identik dengan versi aslinya: koordinat, delay, dan log TAG "CityNavigator"
 * tidak berubah. Semua dependensi diinjeksikan sebagai lambda.
 */
internal class PanelCloser(
    private val captureRetry: suspend () -> Bitmap?,
    private val tap: (Float, Float) -> Unit,
    private val tapFrac: (Float, Float) -> Unit,
    private val back: () -> Unit,
    private val ocrProvider: () -> OcrProcessor?,
    private val uiDetectorProvider: () -> RoxUiDetector? = { null }
) {
    /**
     * Status layar. UNKNOWN itu penting: layar loading / kota tanpa tombol Gardening bukan berarti
     * ada panel terbuka. Menyamakan "tidak terbaca" dengan "panel terbuka" bikin Back ditekan di
     * layar polos → game memunculkan dialog "Leave game?".
     */
    enum class ScreenState { CLEAR, PANEL_OPEN, LEAVE_DIALOG, UNKNOWN }

    private fun screenStateFromId(id: UiScreenGraph.Identification): ScreenState = when {
        id.screen == ScreenId.LEAVE_DIALOG -> ScreenState.LEAVE_DIALOG
        id.screen == ScreenId.HUD_MAIN -> ScreenState.CLEAR
        id.screen == ScreenId.UNKNOWN -> ScreenState.UNKNOWN
        else -> ScreenState.PANEL_OPEN
    }

    suspend fun readScreenState(): ScreenState {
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
            val texts = readClosePanelOcrTexts(ocr, shot)
            val joined = texts.joinToString(" ").lowercase()
            val id = UiScreenGraph.identify(joined)

            when (id.screen) {
                ScreenId.HUD_MAIN -> {
                    when (handleHudMainOverlay(shot, joined, unknownBackCount)) {
                        PanelCloseStep.DONE, PanelCloseStep.STOP -> return
                        PanelCloseStep.BACK_PRESSED -> unknownBackCount++
                        PanelCloseStep.TAPPED -> {}
                    }
                    prevScreen = ScreenId.UNKNOWN
                }
                ScreenId.LEAVE_DIALOG -> {
                    shot.recycle()
                    dismissLeaveDialog()
                    prevScreen = ScreenId.LEAVE_DIALOG
                }
                ScreenId.UNKNOWN -> {
                    when (handleUnknownScreen(shot, texts, joined, unknownBackCount)) {
                        PanelCloseStep.DONE, PanelCloseStep.STOP -> return
                        PanelCloseStep.BACK_PRESSED -> unknownBackCount++
                        PanelCloseStep.TAPPED -> {}
                    }
                    prevScreen = ScreenId.UNKNOWN
                }
                else -> {
                    if (!recoverFromKnownScreen(shot, id, attempt, prevScreen)) return
                    prevScreen = id.screen
                }
            }
        }
        Log.w(TAG, "panel mungkin masih terbuka setelah 5 langkah graf — garden loop akan retry sendiri")
    }

    /** Hasil satu langkah penutupan panel di [closePanels]. */
    private enum class PanelCloseStep { DONE, STOP, TAPPED, BACK_PRESSED }

    /** Baca teks OCR yang lolos filter graf untuk layar saat ini (screenshot sudah dimiliki pemanggil). */
    private fun readClosePanelOcrTexts(ocr: OcrProcessor, shot: Bitmap): List<String> {
        val w = shot.width.toFloat()
        val h = shot.height.toFloat()
        return try {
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
    }

    /** HUD_MAIN terdeteksi: selesai kalau bersih, kalau tidak tutup modal baru via X pink / Back. */
    private suspend fun handleHudMainOverlay(shot: Bitmap, joined: String, unknownBackCount: Int): PanelCloseStep {
        val unknownOverlay = UiScreenGraph.isUnknownModalCoveringHud(shot, joined)
        if (!unknownOverlay) {
            shot.recycle()
            Log.d(TAG, "layar sudah bersih (HUD_MAIN), selesai")
            return PanelCloseStep.DONE
        }
        val yoloClose = uiDetectorProvider()?.detectFrame(shot)?.bestDismissButton(0.55f)
        val pinkClose = if (yoloClose == null) UiScreenGraph.findPinkCloseButton(shot) else null
        val sw = shot.width.toFloat(); val sh = shot.height.toFloat()
        shot.recycle()
        if (yoloClose != null) {
            val (tx, ty) = yoloClose.centerPx(sw, sh)
            Log.w(TAG, "HUD_MAIN tertutup modal baru (YOLO ${yoloClose.cls} conf=${"%.2f".format(yoloClose.confidence)}) → tap (${tx.toInt()},${ty.toInt()})")
            tap(tx, ty)
            delay(1200)
            return PanelCloseStep.TAPPED
        }
        if (pinkClose != null) {
            Log.w(TAG, "HUD_MAIN tertutup modal baru (tombol X pink) → tap (${pinkClose.first.toInt()},${pinkClose.second.toInt()})")
            tap(pinkClose.first, pinkClose.second)
            delay(1200)
            return PanelCloseStep.TAPPED
        }
        if (unknownBackCount < 2) {
            Log.w(TAG, "HUD_MAIN tertutup modal baru → tekan Back aman (${unknownBackCount + 1}/2)")
            back()
            delay(1200)
            return PanelCloseStep.BACK_PRESSED
        }
        return PanelCloseStep.STOP
    }

    /** Layar UNKNOWN: cari tombol X pink dulu; Back hanya kalau terbukti menutupi HP bar. */
    private suspend fun handleUnknownScreen(shot: Bitmap, texts: List<String>, joined: String, unknownBackCount: Int): PanelCloseStep {
        // Coba deteksi tombol tutup (YOLO close_x/back_arrow, lalu fallback tombol X pink) HANYA jika ada teks UI atau modal menutupi HUD.
        val unknownCovering = UiScreenGraph.isUnknownModalCoveringHud(shot, joined)
        val yoloClose = if (texts.isNotEmpty() || unknownCovering) {
            uiDetectorProvider()?.detectFrame(shot)?.bestDismissButton(0.55f)
        } else {
            null
        }
        val pinkClose = if (yoloClose == null && texts.isNotEmpty()) UiScreenGraph.findPinkCloseButton(shot) else null
        val sw = shot.width.toFloat(); val sh = shot.height.toFloat()
        shot.recycle()
        if (yoloClose != null) {
            val (tx, ty) = yoloClose.centerPx(sw, sh)
            Log.w(TAG, "panel UNKNOWN dengan tombol tutup YOLO ${yoloClose.cls} (conf=${"%.2f".format(yoloClose.confidence)}) (${tx.toInt()},${ty.toInt()}) → tap tutup")
            tap(tx, ty)
            delay(1200)
            return PanelCloseStep.TAPPED
        }
        if (pinkClose != null) {
            Log.w(TAG, "panel UNKNOWN dengan tombol X pink (${pinkClose.first.toInt()},${pinkClose.second.toInt()}) → tap tutup")
            tap(pinkClose.first, pinkClose.second)
            delay(1200)
            return PanelCloseStep.TAPPED
        }
        if (unknownCovering && unknownBackCount < 2) {
            Log.w(TAG, "panel UNKNOWN menutupi HP bar → tekan Back aman (${unknownBackCount + 1}/2)")
            back()
            delay(1200)
            return PanelCloseStep.BACK_PRESSED
        }
        Log.w(TAG, "status layar UNKNOWN (${texts.size} teks) → TIDAK menekan Back (hindari dialog keluar game)")
        return PanelCloseStep.STOP
    }

    /** Layar panel terdaftar: ikuti jalur BFS terpendek menuju HUD_MAIN. Return false jika menyerah. */
    private suspend fun recoverFromKnownScreen(
        shot: Bitmap,
        id: UiScreenGraph.Identification,
        attempt: Int,
        prevScreen: ScreenId?
    ): Boolean {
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
            return false
        }
        Log.d(TAG, "recovery #${attempt + 1}: ${id.screen} → ${primaryEdge?.to ?: ScreenId.HUD_MAIN} via $action (penanda '${id.matchedMarker}')")
        when (action) {
            is UiAction.PressBack -> back()
            is UiAction.TapFrac -> tapFrac(action.fx, action.fy)
            is UiAction.TapWord -> dismissLeaveDialog()
        }
        delay(if (id.screen == ScreenId.CHARACTER_DEAD) 4500L else 1200L)
        return true
    }

    companion object {
        private const val TAG = "CityNavigator"
    }
}