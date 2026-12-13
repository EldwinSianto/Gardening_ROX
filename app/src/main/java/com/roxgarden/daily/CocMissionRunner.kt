package com.roxgarden.daily

import android.graphics.Bitmap
import android.util.Log
import com.roxgarden.core.CocMerchantGroup
import com.roxgarden.core.ScreenId
import com.roxgarden.core.UiScreenGraph
import com.roxgarden.ocr.OcrProcessor
import kotlinx.coroutines.delay

/** Hasil eksekusi satu sesi [CocMissionRunner]. */
data class CocResult(
    val ordersCompleted: Int,
    val remainingOrders: Int?,
    val hitBlocker: Boolean,
    val stopReason: String
)

/** State tombol aksi pada pita bawah kartu merchant (terverifikasi live 1280×720). */
internal enum class CardButtonState { ACCEPT, QUICK_COMPLETE, UNKNOWN }

/** Satu hasil OCR dengan posisi sebagai fraksi layar (0..1). */
internal data class OcrTextHit(
    val text: String,
    val cxFrac: Float,
    val cyFrac: Float
)

/** Aksi berikutnya untuk kartu merchant berdasarkan sisa order & state tombol. */
internal enum class CardAction { STOP_DONE, TAP_ACCEPT, TAP_QUICK_COMPLETE, STOP_UNREADABLE }

/**
 * Otomasi tugas harian **CoC Mission** (Chamber of Commerce) lewat panel Carnival.
 *
 * Dikonstruksi murni dari lambda agar terpisah bersih dari [GardenService].
 * Alur terverifikasi live (1280×720 kanonik):
 *   1. Buka Carnival -> tap ikon COC Mission -> tap `Go Now`.
 *   2. Jika dari luar kota muncul dialog Butterfly Wing, konfirmasi & tunggu map,
 *      lalu ulangi buka Carnival -> COC Mission -> Go Now 1 kali.
 *   3. Tunggu dialog NPC Tamdia / tombol `COC Mission` di kanan lalu masuk ke
 *      `Merchant Group List`.
 *   4. Loop: `Accept` -> `Quick Complete` (termasuk modal `Tips` Crystal untuk
 *      [CocMerchantGroup.KINGDOM_ARMAMENT]) sampai semua order habis.
 *   5. Selalu tutup panel & lipat toolbar kanan atas di `finally`.
 */
class CocMissionRunner(
    private val capture: () -> Bitmap?,
    private val tap: (Float, Float) -> Unit,
    private val swipe: (Float, Float, Float, Float, Long) -> Unit,
    private val ocrProvider: () -> OcrProcessor?,
    private val loadAsset: (String) -> Bitmap?,
    private val hud: (String) -> Unit,
    private val closePanels: suspend () -> Unit,
    private val markActivity: () -> Unit,
    private val isRunning: () -> Boolean = { true },
    private val setHudSuppressed: (Boolean) -> Unit = {}
) {
    companion object {
        private const val TAG = "CocMission"

        // Koordinat kanonik 1280×720 terverifikasi live:
        private val CARNIVAL_RECT = floatArrayOf(0.60f, 0.0f, 0.80f, 0.16f)
        private const val CARNIVAL_TEXT_Y_MAX = 0.20f
        private const val CARNIVAL_TEXT_X_MIN = 0.55f
        private const val CARNIVAL_LABEL_TO_ICON_DY = 22f
        private const val CARNIVAL_TEMPLATE_THRESHOLD = 8500.0
        private const val CARNIVAL_FALLBACK_X = 0.698f
        private const val CARNIVAL_FALLBACK_Y = 0.069f
        private const val TOOLBAR_TOGGLE_X = 0.815f
        private const val TOOLBAR_TOGGLE_Y = 0.064f

        // Ikon COC Mission di dalam panel Carnival (fallback 180, 282):
        private const val COC_ICON_FALLBACK_X = 0.141f
        private const val COC_ICON_FALLBACK_Y = 0.392f
        private const val COC_LABEL_TO_ICON_DY = 0.088f
        private const val GO_POPUP_GONOW_X = 0.500f
        private const val GO_POPUP_GONOW_Y = 0.838f

        // Dialog Butterfly Wing (luar kota) & tombol Confirm (fallback 744, 465):
        private const val BW_CONFIRM_FALLBACK_X = 0.581f
        private const val BW_CONFIRM_FALLBACK_Y = 0.646f

        // Tombol COC Mission pada dialog NPC Tamdia (fallback 1105, 505):
        private const val TAMDIA_COC_BTN_X = 0.863f
        private const val TAMDIA_COC_BTN_Y = 0.701f

        // Pita bawah kartu merchant tempat tombol Accept / Quick Complete:
        private const val CARD_BTN_Y_MIN = 0.74f
        private const val CARD_BTN_Y_MAX = 0.90f
        private const val ACCEPT_FALLBACK_Y = 0.825f
        private const val QUICK_COMPLETE_FALLBACK_Y = 0.826f

        // Swipe horizontal area bawah kartu (BUKAN kotak deskripsi): 1100,500 -> 200,500:
        private const val SWIPE_RIGHT_START_X = 0.859f
        private const val SWIPE_RIGHT_END_X = 0.156f
        private const val SWIPE_ROW_Y = 0.694f
        private const val SWIPE_DURATION_MS = 600L

        // Tombol X pink pada panel Merchant Group List (1242, 46):
        private const val PANEL_CLOSE_X = 0.970f
        private const val PANEL_CLOSE_Y = 0.064f

        private val REMAINING_REGEX = Regex("""remaining\s*orders?\s*:?\s*(\d{1,3})""", RegexOption.IGNORE_CASE)
        private const val MAX_PLAUSIBLE_REMAINING = 20

        // ---- Helper murni (internal agar mudah diuji unit test JVM) ----

        internal fun norm(s: String): String = s.lowercase().filter { it.isLetterOrDigit() }

        /** Normalisasi teks untuk pencocokan substring (mis. "not enough zeny" -> "notenoughzeny"). */
        private fun matchKey(s: String): String = norm(s)

        /** Baca `"Remaining orders: 7 (increases by 1/day)"` -> 7; angka absurd -> null. */
        internal fun parseRemainingOrders(text: String): Int? {
            val m = REMAINING_REGEX.find(text) ?: return null
            val v = m.groupValues[1].toIntOrNull() ?: return null
            if (v > MAX_PLAUSIBLE_REMAINING) return null
            return v
        }

        internal fun isMerchantListOpen(joinedNorm: String): Boolean {
            val k = matchKey(joinedNorm)
            return k.contains("merchantgrouplist") ||
                k.contains("remainingorders") ||
                k.contains("remainingnumberoforders") ||
                (k.contains("merchant") && k.contains("group"))
        }

        internal fun isTamdiaCocDialog(joinedNorm: String): Boolean {
            val k = matchKey(joinedNorm)
            return k.contains("tamdia") || k.contains("chamberofcommerceisatyourservice")
        }

        internal fun isButterflyWingPrompt(joinedNorm: String): Boolean {
            val k = matchKey(joinedNorm)
            return k.contains("butterflywing") ||
                (k.contains("butterfly") && k.contains("wing"))
        }

        /** Modal `Tips`: "Spend N Crystals to quick complete the current round of COC Missions". */
        internal fun isCrystalConfirmPopup(joinedNorm: String): Boolean {
            val k = matchKey(joinedNorm)
            return k.contains("crystal") &&
                k.contains("confirm") &&
                (k.contains("quickcomplete") ||
                    k.contains("cocmission") ||
                    k.contains("tips"))
        }

        internal fun isInsufficientCurrencyText(joinedNorm: String): Boolean {
            val k = matchKey(joinedNorm)
            return k.contains("notenough") ||
                k.contains("insufficient") ||
                k.contains("zenykurang") ||
                k.contains("crystalkurang")
        }

        internal fun isTopUpOrShopRedirect(joinedNorm: String): Boolean {
            val k = matchKey(joinedNorm)
            return k.contains("topup") ||
                k.contains("recharge") ||
                k.contains("buycrystal") ||
                k.contains("buyzeny")
        }

        internal fun isNoRemainingOrdersText(joinedNorm: String): Boolean {
            val k = matchKey(joinedNorm)
            return k.contains("noremainingorders") ||
                k.contains("noordersremaining") ||
                k.contains("noremainings")
        }

        /** True jika judul grup [group] terlihat tepat di slot horizontal yang diharapkan. */
        internal fun isGroupVisibleInSlot(hits: List<OcrTextHit>, group: CocMerchantGroup): Boolean =
            hits.any { hit ->
                hit.cxFrac in group.cardLeftFrac..group.cardRightFrac &&
                    hit.cyFrac in 0.15f..0.75f &&
                    group.ocrKeywords.any { kw -> norm(hit.text).contains(kw) }
            }

        private fun hitInCardBand(hit: OcrTextHit, group: CocMerchantGroup): Boolean =
            hit.cxFrac in (group.cardLeftFrac..group.cardRightFrac) &&
                hit.cyFrac in (CARD_BTN_Y_MIN..CARD_BTN_Y_MAX)

        private fun matchesState(hit: OcrTextHit, target: CardButtonState): Boolean {
            val t = norm(hit.text)
            return when (target) {
                CardButtonState.ACCEPT -> t.contains("accept")
                CardButtonState.QUICK_COMPLETE ->
                    t == "quickcomplete" || t == "quick" || t == "complete" || t.contains("quickcomplete")
                CardButtonState.UNKNOWN -> false
            }
        }

        /** Deteksi state tombol pada pita bawah kartu [group] saja (tidak tertukar kartu tetangga). */
        internal fun detectCardButtonState(hits: List<OcrTextHit>, group: CocMerchantGroup): CardButtonState {
            val band = hits.filter { hitInCardBand(it, group) }
            if (band.any { matchesState(it, CardButtonState.QUICK_COMPLETE) }) return CardButtonState.QUICK_COMPLETE
            if (band.any { matchesState(it, CardButtonState.ACCEPT) }) return CardButtonState.ACCEPT
            return CardButtonState.UNKNOWN
        }

        /** Cari posisi (fraksi cx, cy) tombol [target] pada pita bawah kartu [group]. */
        internal fun findCardButtonHit(
            hits: List<OcrTextHit>,
            group: CocMerchantGroup,
            target: CardButtonState
        ): Pair<Float, Float>? =
            hits.firstOrNull { hitInCardBand(it, group) && matchesState(it, target) }
                ?.let { it.cxFrac to it.cyFrac }

        internal fun shouldStopBecauseNoOrders(remainingOrders: Int?, btnState: CardButtonState): Boolean =
            remainingOrders == 0 && btnState != CardButtonState.QUICK_COMPLETE

        internal fun computeNextActionForCard(
            remainingOrders: Int?,
            btnState: CardButtonState
        ): CardAction {
            if (btnState == CardButtonState.UNKNOWN) return CardAction.STOP_UNREADABLE
            if (shouldStopBecauseNoOrders(remainingOrders, btnState)) return CardAction.STOP_DONE
            return if (btnState == CardButtonState.QUICK_COMPLETE) {
                CardAction.TAP_QUICK_COMPLETE
            } else {
                CardAction.TAP_ACCEPT
            }
        }
    }

    private val tmplCache = mutableMapOf<String, Bitmap?>()

    private data class ScreenOcr(
        val screen: Bitmap,
        val hits: List<OcrTextHit>,
        val joinedNorm: String,
        val joinedRaw: String,
        val joinedNonChatLower: String
    ) {
        fun recycleQuietly() {
            if (!screen.isRecycled) screen.recycle()
        }
    }

    private fun getTemplate(path: String): Bitmap? =
        tmplCache.getOrPut(path) { loadAsset(path) }

    private suspend fun captureRetry(): Bitmap? {
        repeat(4) {
            val b = capture()
            if (b != null) return b
            delay(250)
        }
        return null
    }

    private fun findTemplate(
        screen: Bitmap,
        tmpl: Bitmap,
        rectFrac: FloatArray,
        threshold: Double
    ): Pair<Float, Float>? {
        val sw = screen.width; val sh = screen.height
        val tw = tmpl.width; val th = tmpl.height
        val rl = (rectFrac[0] * sw).toInt().coerceIn(0, sw - 1)
        val rt = (rectFrac[1] * sh).toInt().coerceIn(0, sh - 1)
        val rr = (rectFrac[2] * sw).toInt().coerceIn(rl, sw)
        val rb = (rectFrac[3] * sh).toInt().coerceIn(rt, sh)
        if (rr - rl < tw || rb - rt < th) return null

        // Baca piksel HANYA kotak pencarian (persis GuildOrderRunner.findTemplate).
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
                        val dr = ((sp shr 16) and 0xff) - ((tp shr 16) and 0xff)
                        val dg = ((sp shr 8) and 0xff) - ((tp shr 8) and 0xff)
                        val db = (sp and 0xff) - (tp and 0xff)
                        ssd += (dr * dr + dg * dg + db * db).toLong()
                        if (ssd > bestSsd) break@outer
                    }
                }
                if (ssd < bestSsd) {
                    bestSsd = ssd; bestDx = dx; bestDy = dy
                }
            }
        }
        val n = ((th + step - 1) / step) * ((tw + step - 1) / step)
        val avg = if (n > 0) bestSsd.toDouble() / n else Double.MAX_VALUE
        return if (avg <= threshold && bestDx >= 0) {
            (bestDx + tw / 2f) to (bestDy + th / 2f)
        } else null
    }

    private suspend fun captureOcr(): ScreenOcr? {
        val ocr = ocrProvider() ?: return null
        val screen = captureRetry() ?: return null
        val w = screen.width.toFloat(); val h = screen.height.toFloat()
        val hits = mutableListOf<OcrTextHit>()
        val raw = StringBuilder()
        val nonChat = StringBuilder()
        try {
            val res = ocr.processImage(screen, includeAllConfidenceScores = true)
            for (i in res.texts.indices) {
                val b = res.boxes[i].boundingRect()
                val cxFrac = ((b.left + b.right) / 2f) / w
                val cyFrac = ((b.top + b.bottom) / 2f) / h
                val text = res.texts[i]
                hits.add(OcrTextHit(text, cxFrac, cyFrac))
                raw.append(text).append(' ')
                val lower = text.lowercase()
                if (UiScreenGraph.shouldIncludeOcrBox(cxFrac, cyFrac, lower)) {
                    nonChat.append(lower).append(' ')
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "OCR error: ${t.message}")
        }
        return ScreenOcr(screen, hits, norm(raw.toString()), raw.toString(), nonChat.toString())
    }

    private suspend fun identifyCurrentScreen(): ScreenId {
        val shot = captureOcr() ?: return ScreenId.UNKNOWN
        val screenId = try {
            UiScreenGraph.identify(shot.joinedNonChatLower).screen
        } finally {
            shot.recycleQuietly()
        }
        return screenId
    }

    private suspend fun findAndTapCarnival(): Boolean {
        val ocr = ocrProvider() ?: return false
        val tmpl = getTemplate("map_icons/carnival.png")
        val screen = captureRetry() ?: return false
        val w = screen.width.toFloat(); val h = screen.height.toFloat()
        val tmplPos = if (tmpl != null) {
            findTemplate(screen, tmpl, CARNIVAL_RECT, CARNIVAL_TEMPLATE_THRESHOLD)
        } else null
        if (tmplPos != null) {
            screen.recycle()
            tap(tmplPos.first, tmplPos.second)
            return true
        }
        val res = try {
            ocr.processImage(screen, includeAllConfidenceScores = true)
        } catch (_: Throwable) {
            null
        } finally {
            if (!screen.isRecycled) screen.recycle()
        } ?: return false
        for (i in res.texts.indices) {
            if (norm(res.texts[i]) == "carnival") {
                val r = res.boxes[i].boundingRect()
                val cx = (r.left + r.right) / 2f
                val cy = (r.top + r.bottom) / 2f
                if (cy <= h * CARNIVAL_TEXT_Y_MAX && cx >= w * CARNIVAL_TEXT_X_MIN) {
                    tap(cx, (cy - CARNIVAL_LABEL_TO_ICON_DY).coerceAtLeast(h * 0.04f))
                    return true
                }
            }
        }
        return false
    }

    private suspend fun openCarnival(): Boolean {
        if (identifyCurrentScreen() == ScreenId.CARNIVAL) return true
        if (findAndTapCarnival()) {
            delay(1600)
            if (identifyCurrentScreen() == ScreenId.CARNIVAL) return true
        }
        val screen = captureRetry() ?: return false
        val w = screen.width.toFloat(); val h = screen.height.toFloat()
        screen.recycle()
        // Toolbar kanan atas mungkin terlipat: buka dulu lalu coba lagi.
        tap(w * TOOLBAR_TOGGLE_X, h * TOOLBAR_TOGGLE_Y)
        delay(1200)
        if (findAndTapCarnival()) {
            delay(1600)
            if (identifyCurrentScreen() == ScreenId.CARNIVAL) return true
        }
        tap(w * CARNIVAL_FALLBACK_X, h * CARNIVAL_FALLBACK_Y)
        delay(1600)
        return identifyCurrentScreen() == ScreenId.CARNIVAL
    }

    /** Tap ikon COC Mission di panel Carnival lalu tombol Go Now di popup detail. */
    private suspend fun tapCocMissionAndGoNow(): Boolean {
        val ocr = ocrProvider() ?: return false
        val screen = captureRetry() ?: return false
        val w = screen.width.toFloat(); val h = screen.height.toFloat()
        var iconX = w * COC_ICON_FALLBACK_X
        var iconY = h * COC_ICON_FALLBACK_Y
        try {
            val res = ocr.processImage(screen, includeAllConfidenceScores = true)
            for (i in res.texts.indices) {
                val t = norm(res.texts[i])
                if (t.contains("cocmission") || t.contains("chamberofcommerce")) {
                    val b = res.boxes[i].boundingRect()
                    val cx = (b.left + b.right) / 2f
                    val cy = (b.top + b.bottom) / 2f
                    if (cy in (h * 0.25f)..(h * 0.75f)) {
                        iconX = cx
                        iconY = (cy - h * COC_LABEL_TO_ICON_DY).coerceAtLeast(h * 0.15f)
                        break
                    }
                }
            }
        } catch (_: Throwable) {
        } finally {
            if (!screen.isRecycled) screen.recycle()
        }
        Log.d(TAG, "Tap ikon COC Mission di (${iconX.toInt()},${iconY.toInt()})")
        tap(iconX, iconY)
        delay(1500)

        // Popup detail COC Mission terbuka -> cari tombol Go Now.
        val pop = captureRetry() ?: return false
        val pw = pop.width.toFloat(); val ph = pop.height.toFloat()
        var goX = pw * GO_POPUP_GONOW_X
        var goY = ph * GO_POPUP_GONOW_Y
        try {
            val res = ocr.processImage(pop, includeAllConfidenceScores = true)
            for (i in res.texts.indices) {
                val t = norm(res.texts[i])
                if (t == "gonow" || t.contains("gonow")) {
                    val b = res.boxes[i].boundingRect()
                    val cy = (b.top + b.bottom) / 2f
                    if (cy in (ph * 0.45f)..(ph * 0.95f)) {
                        goX = (b.left + b.right) / 2f
                        goY = cy
                        break
                    }
                }
            }
        } catch (_: Throwable) {
        } finally {
            if (!pop.isRecycled) pop.recycle()
        }
        Log.d(TAG, "Tap Go Now di (${goX.toInt()},${goY.toInt()})")
        tap(goX, goY)
        delay(1800)
        return true
    }

    /** Tunggu map selesai loading setelah teleport Butterfly Wing. */
    private suspend fun waitForMapLoaded() {
        var elapsed = 0L
        var hudStreak = 0
        var sawLoading = false
        while (elapsed < 28_000L) {
            delay(1000)
            elapsed += 1000
            val shot = captureRetry()
            if (shot == null) continue
            val hudVisible = try {
                UiScreenGraph.hasHudHpBar(shot)
            } catch (_: Throwable) {
                false
            }
            val loading = try {
                UiScreenGraph.isLoadingOrDarkScreen(shot)
            } catch (_: Throwable) {
                false
            } finally {
                if (!shot.isRecycled) shot.recycle()
            }
            if (loading) sawLoading = true
            hudStreak = if (hudVisible) hudStreak + 1 else 0
            if (hudStreak >= 2 && (sawLoading || elapsed >= 10_000L)) return
        }
    }

    /**
     * Buka Carnival -> COC Mission -> Go Now, tangani dialog Butterfly Wing
     * (luar kota) & tunggu NPC Tamdia sampai `Merchant Group List` terbuka.
     */
    private suspend fun openMerchantList(): Boolean {
        captureOcr()?.let { initial ->
            val alreadyOpen = isMerchantListOpen(initial.joinedNorm)
            initial.recycleQuietly()
            if (alreadyOpen) return true
        }
        if (!openCarnival()) {
            Log.w(TAG, "Gagal membuka panel Carnival")
            return false
        }
        if (!tapCocMissionAndGoNow()) return false

        // Cek dialog Butterfly Wing (kita di luar kota).
        val shot = captureOcr()
        if (shot != null) {
            val isBw = isButterflyWingPrompt(shot.joinedNorm)
            val w = shot.screen.width.toFloat(); val h = shot.screen.height.toFloat()
            var confirmX = w * BW_CONFIRM_FALLBACK_X
            var confirmY = h * BW_CONFIRM_FALLBACK_Y
            if (isBw) {
                val hit = shot.hits.firstOrNull {
                    norm(it.text).contains("confirm") && it.cyFrac in 0.50f..0.85f
                }
                if (hit != null) {
                    confirmX = hit.cxFrac * w
                    confirmY = hit.cyFrac * h
                }
            }
            shot.recycleQuietly()
            if (isBw) {
                Log.d(TAG, "Dialog Butterfly Wing terdeteksi -> konfirmasi & tunggu map")
                tap(confirmX, confirmY)
                delay(4000)
                waitForMapLoaded()
                // Dari luar kota Go Now kadang hanya memindahkan ke kota: ulangi 1 kali.
                if (!openCarnival()) return false
                if (!tapCocMissionAndGoNow()) return false
            }
        }

        // Poll sampai Merchant Group List terbuka (dialog NPC Tamdia mungkin muncul).
        var elapsed = 0L
        while (elapsed < 30_000L && isRunning()) {
            markActivity()
            delay(1200)
            elapsed += 1200
            val s = captureOcr() ?: continue
            try {
                if (isMerchantListOpen(s.joinedNorm)) return true
                val w = s.screen.width.toFloat(); val h = s.screen.height.toFloat()
                val rightCocBtn = s.hits.firstOrNull {
                    norm(it.text) == "cocmission" &&
                        it.cxFrac >= 0.72f && it.cyFrac in 0.40f..0.85f
                }
                if (isTamdiaCocDialog(s.joinedNorm) || rightCocBtn != null) {
                    // WAJIB tap tepat tombol "COC Mission" (bukan "Deliver ...").
                    val tx = if (rightCocBtn != null) rightCocBtn.cxFrac * w else w * TAMDIA_COC_BTN_X
                    val ty = if (rightCocBtn != null) rightCocBtn.cyFrac * h else h * TAMDIA_COC_BTN_Y
                    Log.d(TAG, "Dialog Tamdia -> tap tombol COC Mission di (${tx.toInt()},${ty.toInt()})")
                    tap(tx, ty)
                    delay(1500)
                    captureOcr()?.let { afterTap ->
                        val opened = isMerchantListOpen(afterTap.joinedNorm)
                        afterTap.recycleQuietly()
                        if (opened) return true
                    }
                }
            } finally {
                s.recycleQuietly()
            }
        }
        return false
    }

    /** Pastikan kartu [group] terlihat tepat di slot horizontalnya; swipe bila perlu. */
    private suspend fun ensureGroupVisible(group: CocMerchantGroup): Boolean {
        if (group.requiresRightScroll) {
            repeat(2) {
                val s = captureOcr() ?: return false
                val visible = isGroupVisibleInSlot(s.hits, group)
                val w = s.screen.width.toFloat(); val h = s.screen.height.toFloat()
                s.recycleQuietly()
                if (visible) return true
                swipe(w * SWIPE_RIGHT_START_X, h * SWIPE_ROW_Y, w * SWIPE_RIGHT_END_X, h * SWIPE_ROW_Y, SWIPE_DURATION_MS)
                delay(1000)
            }
            val s = captureOcr() ?: return false
            val visible = isGroupVisibleInSlot(s.hits, group)
            s.recycleQuietly()
            return visible
        }
        // Grup kiri: cek tepat di slot kirinya, bila tergeser ke kanan swipe kiri sekali.
        val s = captureOcr() ?: return false
        val visible = isGroupVisibleInSlot(s.hits, group)
        val w = s.screen.width.toFloat(); val h = s.screen.height.toFloat()
        s.recycleQuietly()
        if (visible) return true
        swipe(w * SWIPE_RIGHT_END_X, h * SWIPE_ROW_Y, w * SWIPE_RIGHT_START_X, h * SWIPE_ROW_Y, SWIPE_DURATION_MS)
        delay(1000)
        val s2 = captureOcr() ?: return false
        val visible2 = isGroupVisibleInSlot(s2.hits, group)
        s2.recycleQuietly()
        return visible2
    }

    /** Tap Accept lalu tunggu state berubah ke Quick Complete. */
    private suspend fun tapAcceptAndWait(merchantGroup: CocMerchantGroup, hits: List<OcrTextHit>): Boolean {
        val screen = captureRetry()
        val w = screen?.width?.toFloat() ?: 1280f
        val h = screen?.height?.toFloat() ?: 720f
        screen?.recycle()
        val hit = findCardButtonHit(hits, merchantGroup, CardButtonState.ACCEPT)
        if (hit != null) {
            tap(hit.first * w, hit.second * h)
        } else {
            tap(merchantGroup.acceptXFrac * w, ACCEPT_FALLBACK_Y * h)
        }
        var elapsed = 0L
        while (elapsed < 4500L) {
            delay(900)
            elapsed += 900
            val s = captureOcr() ?: continue
            try {
                if (isNoRemainingOrdersText(s.joinedNorm) || isInsufficientCurrencyText(s.joinedNorm)) return false
                if (detectCardButtonState(s.hits, merchantGroup) == CardButtonState.QUICK_COMPLETE) return true
            } finally {
                s.recycleQuietly()
            }
        }
        return false
    }

    /** Tap Quick Complete; tangani modal Tips Crystal & pesan mata uang tidak cukup. */
    private suspend fun tapQuickComplete(merchantGroup: CocMerchantGroup, hits: List<OcrTextHit>): Boolean {
        val screen = captureRetry()
        val w = screen?.width?.toFloat() ?: 1280f
        val h = screen?.height?.toFloat() ?: 720f
        screen?.recycle()
        val hit = findCardButtonHit(hits, merchantGroup, CardButtonState.QUICK_COMPLETE)
        if (hit != null) {
            tap(hit.first * w, hit.second * h)
        } else {
            tap(merchantGroup.quickCompleteXFrac * w, QUICK_COMPLETE_FALLBACK_Y * h)
        }
        delay(1500)
        val s = captureOcr() ?: return true
        try {
            if (isInsufficientCurrencyText(s.joinedNorm) || isTopUpOrShopRedirect(s.joinedNorm)) return false
            if (isCrystalConfirmPopup(s.joinedNorm)) {
                // Modal Tips Crystal: tap Confirm (fallback 744, 465).
                val cw = s.screen.width.toFloat(); val ch = s.screen.height.toFloat()
                val confirm = s.hits.firstOrNull {
                    norm(it.text).contains("confirm") &&
                        it.cxFrac in 0.45f..0.75f && it.cyFrac in 0.55f..0.78f
                }
                if (confirm != null) {
                    tap(confirm.cxFrac * cw, confirm.cyFrac * ch)
                } else {
                    tap(BW_CONFIRM_FALLBACK_X * cw, BW_CONFIRM_FALLBACK_Y * ch)
                }
                delay(1500)
                val s2 = captureOcr() ?: return true
                try {
                    return !(isInsufficientCurrencyText(s2.joinedNorm) || isTopUpOrShopRedirect(s2.joinedNorm))
                } finally {
                    s2.recycleQuietly()
                }
            }
        } finally {
            s.recycleQuietly()
        }
        return true
    }

    /**
     * Poll sampai order selesai (tombol kembali ke Accept) atau blocker terdeteksi.
     * Mengembalikan true bila order ini sukses.
     */
    private suspend fun waitForOrderCompletion(merchantGroup: CocMerchantGroup): Boolean {
        var elapsed = 0L
        while (elapsed < 12_000L && isRunning()) {
            delay(1200)
            elapsed += 1200
            val s = captureOcr() ?: continue
            try {
                if (isInsufficientCurrencyText(s.joinedNorm) || isTopUpOrShopRedirect(s.joinedNorm)) return false
                if (isCrystalConfirmPopup(s.joinedNorm)) {
                    // Tap Confirm tadi luput -> tap Confirm lagi 1x.
                    val cw = s.screen.width.toFloat(); val ch = s.screen.height.toFloat()
                    tap(BW_CONFIRM_FALLBACK_X * cw, BW_CONFIRM_FALLBACK_Y * ch)
                    continue
                }
                if (isMerchantListOpen(s.joinedNorm) &&
                    detectCardButtonState(s.hits, merchantGroup) == CardButtonState.ACCEPT
                ) {
                    delay(2500) // biarkan seluruh toast reward 10/10 selesai
                    return true
                }
            } finally {
                s.recycleQuietly()
            }
        }
        return false
    }

    private suspend fun collapseTopToolbarIfOpen() {
        val ocr = ocrProvider() ?: return
        val screen = captureRetry() ?: return
        val w = screen.width.toFloat(); val h = screen.height.toFloat()
        val joined = try {
            val res = ocr.processImage(screen, includeAllConfidenceScores = true)
            res.texts.indices.filter { i ->
                val b = res.boxes[i].boundingRect()
                (b.top + b.bottom) / 2f <= h * UiScreenGraph.CHAT_TOP_FRAC
            }.joinToString(" ") { res.texts[it] }.lowercase()
        } catch (_: Throwable) {
            ""
        } finally {
            if (!screen.isRecycled) screen.recycle()
        }
        if (UiScreenGraph.isTopToolbarExpandedOnHud(joined)) {
            Log.d(TAG, "Toolbar kanan atas masih terbuka pasca CoC -> tap toggle untuk melipat")
            tap(w * TOOLBAR_TOGGLE_X, h * TOOLBAR_TOGGLE_Y)
            delay(800)
        }
    }

    /** Habiskan semua order CoC Mission pada [merchantGroup]. */
    suspend fun run(merchantGroup: CocMerchantGroup, maxOrders: Int = 10): CocResult {
        Log.d(TAG, "=== CoC Mission mulai (group=${merchantGroup.id}, max=$maxOrders) ===")
        var ordersCompleted = 0
        var remaining: Int? = null
        var hitBlocker = false
        var stopReason = "maks order tercapai"

        try {
            if (!openMerchantList()) {
                return CocResult(0, null, true, "Merchant Group List tidak terbuka")
            }
            // Sembunyikan BotHud sementara: panel HUD kiri-bawah (0..34%, 86..100%)
            // menutupi teks "Remaining orders: N" di pojok kiri-bawah Merchant Group List.
            setHudSuppressed(true)
            delay(250)
            if (!ensureGroupVisible(merchantGroup)) {
                return CocResult(0, null, true, "kartu ${merchantGroup.id} tidak terlihat")
            }

            while (isRunning() && ordersCompleted < maxOrders) {
                markActivity()
                val s = captureOcr() ?: break
                val remainingNow: Int?
                val btnState: CardButtonState
                val hits: List<OcrTextHit>
                try {
                    remainingNow = parseRemainingOrders(s.joinedRaw)
                    hits = s.hits
                    btnState = detectCardButtonState(hits, merchantGroup)
                } finally {
                    s.recycleQuietly()
                }
                if (remainingNow != null) remaining = remainingNow
                Log.d(TAG, "Merchant List (${merchantGroup.id}): remaining=$remaining, btn=$btnState")

                when (computeNextActionForCard(remaining, btnState)) {
                    CardAction.STOP_DONE -> {
                        stopReason = "semua order habis"
                        return CocResult(ordersCompleted, 0, false, stopReason)
                    }
                    CardAction.STOP_UNREADABLE -> {
                        hitBlocker = true
                        stopReason = "panel tidak terbaca"
                        return CocResult(ordersCompleted, remaining, hitBlocker, stopReason)
                    }
                    CardAction.TAP_ACCEPT -> {
                        if (!tapAcceptAndWait(merchantGroup, hits)) {
                            return CocResult(ordersCompleted, remaining, true, "gagal accept order")
                        }
                    }
                    CardAction.TAP_QUICK_COMPLETE -> {
                        hud("⚡ CoC Quick Complete #${ordersCompleted + 1} (${merchantGroup.id})")
                        if (!tapQuickComplete(merchantGroup, hits)) {
                            hud("⛔ Zeny/Crystal CoC tidak cukup → berhenti")
                            return CocResult(ordersCompleted, remaining, true, "mata uang tidak cukup")
                        }
                        if (!waitForOrderCompletion(merchantGroup)) {
                            // Tombol masih Quick Complete -> gagal (mis. Zeny/Crystal kurang).
                            hud("⛔ Quick Complete CoC gagal → berhenti")
                            return CocResult(
                                ordersCompleted, remaining, true,
                                "Quick Complete gagal (Zeny/Crystal habis?)"
                            )
                        }
                        ordersCompleted++
                        // Baca ulang sisa order setelah sukses.
                        val after = captureOcr()
                        if (after != null) {
                            try {
                                parseRemainingOrders(after.joinedRaw)?.let { remaining = it }
                            } finally {
                                after.recycleQuietly()
                            }
                        }
                    }
                }
            }
        } finally {
            setHudSuppressed(false)
            // Cleanup: tutup panel Merchant Group List & lipat toolbar.
            val s = captureOcr()
            if (s != null) {
                val stillOpen = isMerchantListOpen(s.joinedNorm)
                val w = s.screen.width.toFloat(); val h = s.screen.height.toFloat()
                s.recycleQuietly()
                if (stillOpen) {
                    tap(w * PANEL_CLOSE_X, h * PANEL_CLOSE_Y)
                    delay(900)
                }
            }
            closePanels()
            delay(1000)
            collapseTopToolbarIfOpen()
        }
        return CocResult(ordersCompleted, remaining, hitBlocker, stopReason)
    }
}