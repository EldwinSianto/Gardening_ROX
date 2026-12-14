package com.roxgarden.daily

import android.graphics.Bitmap
import android.util.Log
import com.roxgarden.ocr.OcrProcessor
import kotlinx.coroutines.delay
import com.roxgarden.core.ScreenId
import com.roxgarden.core.UiScreenGraph

/**
 * Otomasi tugas harian **Guild Orders** lewat panel Carnival.
 *
 * Dikonstruksi murni dari lambda agar terpisah bersih dari [GardenService].
 * Alur terverifikasi live (1280×720 kanonik):
 *   1. Buka Carnival -> tap `Guild Orders` -> tap `Go Now` -> panel `Guild Order` langsung terbuka.
 *   2. Prioritaskan kartu yang stok tasnya sudah cukup (`Owned >= Need`) lalu tap `Submit`.
 *   3. Jika belum cukup dan `allowBuyZeny == true`, tap `Get` -> `Purchase Now` -> verifikasi
 *      ikon koin Zeny emas & harga <= batas aman -> tap `Purchase` -> tap `Submit`.
 *   4. Selalu tutup panel & lipat toolbar kanan atas di `finally` sebelum kembali ke kebun.
 */
class GuildOrderRunner(
    private val capture: () -> Bitmap?,
    private val tap: (Float, Float) -> Unit,
    private val ocrProvider: () -> OcrProcessor?,
    private val loadAsset: (String) -> Bitmap?,
    private val hud: (String) -> Unit,
    private val closePanels: suspend () -> Unit,
    private val markActivity: () -> Unit,
    private val isRunning: () -> Boolean = { true }
) {
    data class GuildOrderResult(
        val completed: Int,
        val target: Int,
        val hitBlocker: Boolean
    )

    data class OrderCard(
        val slotIndex: Int,
        val name: String,
        val owned: Int,
        val need: Int,
        val centerXFrac: Float,
        val centerYFrac: Float,
        val submitted: Boolean = false,
        val isCustom: Boolean = false
    ) {
        val deficit: Int get() = (need - owned).coerceAtLeast(0)
        val readyToSubmit: Boolean get() = !submitted && !isCustom && need > 0 && owned >= need
    }

    companion object {
        private const val TAG = "GuildOrder"

        // Koordinat kanonik 1280×720 terverifikasi dari go_step_01..go_step_15:
        private val CARNIVAL_RECT = floatArrayOf(0.60f, 0.0f, 0.80f, 0.16f)
        private const val CARNIVAL_TEXT_Y_MAX = 0.20f
        private const val CARNIVAL_TEXT_X_MIN = 0.55f
        private const val CARNIVAL_LABEL_TO_ICON_DY = 22f
        private const val CARNIVAL_TEMPLATE_THRESHOLD = 8500.0
        private const val CARNIVAL_FALLBACK_X = 0.698f
        private const val CARNIVAL_FALLBACK_Y = 0.069f
        private const val TOOLBAR_TOGGLE_X = 0.815f
        private const val TOOLBAR_TOGGLE_Y = 0.064f

        private const val GO_CARD_FALLBACK_X = 0.817f
        private const val GO_CARD_FALLBACK_Y = 0.522f
        private const val GO_CARD_LABEL_TO_ICON_DY = 0.064f
        private const val GO_POPUP_GONOW_X = 0.500f
        private const val GO_POPUP_GONOW_Y = 0.838f

        // Batas 5 kolom × 2 baris kartu yang terlihat pada panel Guild Order.
        private val COL_BOUNDS = floatArrayOf(0.010f, 0.155f, 0.288f, 0.420f, 0.552f, 0.725f)
        private val ROW_BOUNDS = floatArrayOf(0.180f, 0.545f, 0.880f)
        private val COL_CENTERS = floatArrayOf(0.086f, 0.219f, 0.352f, 0.484f, 0.617f)
        private val ROW_CENTERS = floatArrayOf(0.453f, 0.764f)

        // Tombol pada modal Submit Item & dialog Purchase:
        private const val SUBMIT_ITEM_X_BTN_X = 0.962f
        private const val SUBMIT_ITEM_X_BTN_Y = 0.085f
        private const val SUBMIT_ITEM_LEFT_BTN_X = 0.721f
        private const val SUBMIT_ITEM_LEFT_BTN_Y = 0.853f
        private const val SUBMIT_ITEM_PURCHASE_NOW_X = 0.879f
        private const val SUBMIT_ITEM_PURCHASE_NOW_Y = 0.853f
        private const val PURCHASE_CANCEL_X = 0.394f
        private const val PURCHASE_CANCEL_Y = 0.853f

        // Fallback koordinat tombol Get (kanan angka Owned): Normal Order punya tombol Help
        // di bawah sehingga Owned+Get sedikit lebih tinggi dibanding Advanced Order.
        private const val GET_FALLBACK_X = 0.898f
        private const val GET_NORMAL_Y = 0.557f
        private const val GET_ADVANCED_Y = 0.614f

        // Region ikon koin di sebelah kiri harga pada dialog Purchase (1280×720 kanonik).
        private val PURCHASE_COIN_RECT = floatArrayOf(0.408f, 0.718f, 0.431f, 0.758f)
        private const val GOLD_ZENY_PIXEL_RATIO = 0.20f

        private val OWNED_NEED_REGEX = Regex("""(\d{1,6})\s*/\s*(\d{1,4})""")
        private val COMPLETED_REGEX = Regex("""completed\s*:?\s*(\d{1,2})""", RegexOption.IGNORE_CASE)
        private val ATTEMPTS_REGEX = Regex("""attempts\s*:?\s*(\d{1,2})""", RegexOption.IGNORE_CASE)
        private val DIGIT_RUN_REGEX = Regex("""\d{1,9}""")

        private const val D_OPEN = 1600L
        private const val D_SETTLE = 1200L
        private const val MAX_ATTEMPTS = 14

        internal fun parseOwnedNeed(text: String): Pair<Int, Int>? {
            if ('?' in text) return null
            val m = OWNED_NEED_REGEX.find(text) ?: return null
            val owned = m.groupValues[1].toIntOrNull() ?: return null
            val need = m.groupValues[2].toIntOrNull() ?: return null
            if (need !in 1..999) return null
            return owned to need
        }

        internal fun parsePrice(text: String): Int? {
            val compact = text.replace(",", "").replace(".", "").replace(" ", "")
            val m = DIGIT_RUN_REGEX.find(compact) ?: return null
            return m.value.toIntOrNull()
        }

        /**
         * Pastikan ikon mata uang berwarna emas (Zeny), bukan Crystal (pink/ungu) atau Diamond (biru).
         */
        internal fun isGoldZenyColor(avgR: Float, avgG: Float, avgB: Float): Boolean =
            avgR >= 165f && avgG >= 120f && avgB <= 115f && (avgR - avgB) >= 65f

        /**
         * Uji per piksel apakah berwarna emas koin Zeny (kebal terhadap latar abu-abu lavender).
         */
        internal fun isGoldZenyPixel(r: Int, g: Int, b: Int): Boolean =
            r >= 180 && g >= 130 && b <= 105 && (r - b) >= 85

        internal fun cardKey(name: String, need: Int, slotIndex: Int): String {
            val clean = name.lowercase().filter { it.isLetterOrDigit() }
            return if (clean.isNotEmpty()) "$clean#$need" else "slot#$slotIndex#$need"
        }

        internal fun selectNextCandidate(
            cards: List<OrderCard>,
            allowBuyZeny: Boolean,
            skippedKeys: Set<String>
        ): OrderCard? {
            val eligible = cards.filter { card ->
                !card.submitted &&
                    !card.isCustom &&
                    card.need > 0 &&
                    cardKey(card.name, card.need, card.slotIndex) !in skippedKeys
            }
            val ready = eligible
                .filter { it.readyToSubmit }
                .minByOrNull { it.slotIndex }
            if (ready != null) return ready
            if (!allowBuyZeny) return null
            return eligible
                .filter { !it.readyToSubmit }
                .minWithOrNull(compareBy<OrderCard> { it.deficit }.thenBy { it.slotIndex })
        }
    }

    private val tmplCache = mutableMapOf<String, Bitmap?>()

    private fun norm(s: String): String = s.lowercase().filter { it.isLetterOrDigit() }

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

        // Baca piksel HANYA kotak pencarian. Dulu satu layar penuh (IntArray 3.7MB per
        // panggilan) padahal kotaknya kecil, jadi GC ikut bekerja di tiap poll.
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

    private suspend fun identifyCurrentScreen(): ScreenId {
        val ocr = ocrProvider() ?: return ScreenId.UNKNOWN
        val screen = captureRetry() ?: return ScreenId.UNKNOWN
        val w = screen.width.toFloat(); val h = screen.height.toFloat()
        val joined = try {
            val res = ocr.processImage(screen, includeAllConfidenceScores = true)
            res.texts.indices.filter { i ->
                val b = res.boxes[i].boundingRect()
                val cx = (b.left + b.right) / 2f
                val cy = (b.top + b.bottom) / 2f
                UiScreenGraph.shouldIncludeOcrBox(cx / w, cy / h, res.texts[i].lowercase())
            }.joinToString(" ") { res.texts[it] }.lowercase()
        } catch (_: Throwable) {
            ""
        } finally {
            if (!screen.isRecycled) screen.recycle()
        }
        return UiScreenGraph.identify(joined).screen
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
            delay(D_OPEN)
            if (identifyCurrentScreen() == ScreenId.CARNIVAL) return true
        }
        val screen = captureRetry() ?: return false
        val w = screen.width.toFloat(); val h = screen.height.toFloat()
        screen.recycle()
        // Jika toolbar kanan atas terlipat, buka dulu lalu tap posisi standar Carnival.
        tap(w * TOOLBAR_TOGGLE_X, h * TOOLBAR_TOGGLE_Y)
        delay(800)
        if (findAndTapCarnival()) {
            delay(D_OPEN)
            if (identifyCurrentScreen() == ScreenId.CARNIVAL) return true
        }
        tap(w * CARNIVAL_FALLBACK_X, h * CARNIVAL_FALLBACK_Y)
        delay(D_OPEN)
        return identifyCurrentScreen() == ScreenId.CARNIVAL
    }

    /**
     * Buka panel `Guild Order` lewat Carnival -> Guild Orders -> Go Now.
     * Mengembalikan sisa attempts dari popup Carnival jika berhasil terbaca, atau null.
     */
    private suspend fun openGuildOrderBoard(): Int? {
        if (identifyCurrentScreen() == ScreenId.GUILD_ORDER) return null
        closePanels()
        delay(600)
        if (!openCarnival()) {
            Log.w(TAG, "Gagal membuka panel Carnival")
            return -1
        }

        val ocr = ocrProvider() ?: return -1
        val screen = captureRetry() ?: return -1
        val (cardX, cardY) = findGuildOrderCard(ocr, screen)

        Log.d(TAG, "Tap kartu Guild Orders di Carnival (${cardX.toInt()},${cardY.toInt()})")
        tap(cardX, cardY)
        delay(D_OPEN)

        // Baca sisa attempt & tombol Go Now pada popup detail Guild Orders.
        val popShot = captureRetry() ?: return -1
        val popup = readGuildOrderPopup(ocr, popShot)

        if (popup.remainingAttempts == 0) {
            Log.d(TAG, "Guild Orders sudah selesai (0 sisa)")
            return 0
        }

        Log.d(TAG, "Tap Go Now (${popup.goX.toInt()},${popup.goY.toInt()})")
        tap(popup.goX, popup.goY)
        if (waitForGuildOrderPanel()) return popup.remainingAttempts
        Log.w(TAG, "Panel Guild Order gagal terbuka setelah tap Go Now")
        return -1
    }

    /** Cari posisi kartu "Guild Orders" di layar Carnival; fallback ke koordinat default. */
    private fun findGuildOrderCard(ocr: OcrProcessor, screen: Bitmap): Pair<Float, Float> {
        val w = screen.width.toFloat(); val h = screen.height.toFloat()
        var cardX = w * GO_CARD_FALLBACK_X
        var cardY = h * GO_CARD_FALLBACK_Y
        try {
            val res = ocr.processImage(screen, includeAllConfidenceScores = true)
            for (i in res.texts.indices) {
                if (norm(res.texts[i]).contains("guildorder")) {
                    val b = res.boxes[i].boundingRect()
                    val cx = (b.left + b.right) / 2f
                    val cy = (b.top + b.bottom) / 2f
                    if (cy in (h * 0.18f)..(h * 0.85f)) {
                        cardX = cx
                        cardY = (cy - h * GO_CARD_LABEL_TO_ICON_DY).coerceAtLeast(h * 0.15f)
                        break
                    }
                }
            }
        } catch (_: Throwable) {
        } finally {
            if (!screen.isRecycled) screen.recycle()
        }
        return cardX to cardY
    }

    private data class GuildOrderPopupInfo(
        val goX: Float,
        val goY: Float,
        val remainingAttempts: Int?
    )

    /** Baca popup detail Guild Orders: sisa attempt dan posisi tombol Go Now. */
    private fun readGuildOrderPopup(ocr: OcrProcessor, popShot: Bitmap): GuildOrderPopupInfo {
        val pw = popShot.width.toFloat(); val ph = popShot.height.toFloat()
        var goX = pw * GO_POPUP_GONOW_X
        var goY = ph * GO_POPUP_GONOW_Y
        var remainingAttempts: Int? = null
        try {
            val res = ocr.processImage(popShot, includeAllConfidenceScores = true)
            val allText = res.texts.joinToString(" ")
            val comp = COMPLETED_REGEX.find(allText)?.groupValues?.get(1)?.toIntOrNull()
            val att = ATTEMPTS_REGEX.find(allText)?.groupValues?.get(1)?.toIntOrNull()
            if (comp != null && att != null) {
                remainingAttempts = (att - comp).coerceAtLeast(0)
                Log.d(TAG, "Popup Guild Orders: Completed=$comp / Attempts=$att (sisa=$remainingAttempts)")
            }
            for (i in res.texts.indices) {
                if (norm(res.texts[i]) == "gonow") {
                    val b = res.boxes[i].boundingRect()
                    val cy = (b.top + b.bottom) / 2f
                    if (cy in (ph * 0.70f)..(ph * 0.92f)) {
                        goX = (b.left + b.right) / 2f
                        goY = cy
                        break
                    }
                }
            }
        } catch (_: Throwable) {
        } finally {
            if (!popShot.isRecycled) popShot.recycle()
        }
        return GuildOrderPopupInfo(goX, goY, remainingAttempts)
    }

    /** Tunggu panel Guild Order terbuka setelah tap Go Now. */
    private suspend fun waitForGuildOrderPanel(): Boolean {
        repeat(3) {
            delay(if (it == 0) 2200L else 1200L)
            if (identifyCurrentScreen() == ScreenId.GUILD_ORDER) return true
        }
        return false
    }

    private fun scanOrderCards(screen: Bitmap): List<OrderCard> {
        val ocr = ocrProvider() ?: return emptyList()
        val w = screen.width.toFloat(); val h = screen.height.toFloat()
        val res = try {
            ocr.processImage(screen, includeAllConfidenceScores = true)
        } catch (t: Throwable) {
            Log.w(TAG, "OCR grid Guild Order error: ${t.message}")
            return emptyList()
        }

        val slotTexts = Array(10) { mutableListOf<String>() }
        for (i in res.texts.indices) {
            val txt = res.texts[i].trim()
            if (txt.isEmpty()) continue
            val b = res.boxes[i].boundingRect()
            val cxFrac = ((b.left + b.right) / 2f) / w
            val cyFrac = ((b.top + b.bottom) / 2f) / h
            if (cxFrac !in COL_BOUNDS[0]..COL_BOUNDS[5]) continue
            if (cyFrac !in ROW_BOUNDS[0]..ROW_BOUNDS[2]) continue
            val col = (0 until 5).firstOrNull { cxFrac < COL_BOUNDS[it + 1] } ?: 4
            val row = if (cyFrac < ROW_BOUNDS[1]) 0 else 1
            slotTexts[row * 5 + col].add(txt)
        }

        val cards = mutableListOf<OrderCard>()
        for (idx in 0 until 10) {
            val lines = slotTexts[idx]
            if (lines.isEmpty()) continue
            val joinedLower = lines.joinToString(" ").lowercase()
            val isSubmitted = "submitted" in joinedLower
            val isCustom = "custom" in joinedLower || lines.any { '?' in it }
            var owned = 0
            var need = 0
            val nameParts = mutableListOf<String>()
            for (line in lines) {
                val lower = line.lowercase()
                if ("submitted" in lower || "custom" in lower) continue
                val parsed = parseOwnedNeed(line)
                if (parsed != null && need == 0) {
                    owned = parsed.first
                    need = parsed.second
                    continue
                }
                if ("owned" in lower) continue
                if (Regex("""^\d{1,2}:\d{2}:\d{2}$""").matches(line.trim())) continue
                nameParts.add(line)
            }
            val row = idx / 5
            val col = idx % 5
            cards.add(
                OrderCard(
                    slotIndex = idx,
                    name = nameParts.joinToString(" ").ifBlank { "Slot#${idx + 1}" },
                    owned = owned,
                    need = need,
                    centerXFrac = COL_CENTERS[col],
                    centerYFrac = ROW_CENTERS[row],
                    submitted = isSubmitted,
                    isCustom = isCustom
                )
            )
        }
        return cards
    }

    /**
     * Cari tombol berlabel tepat [targetNorm] di area yang dibatasi pada [screen].
     */
    private fun findButtonInRect(
        screen: Bitmap,
        targetNorm: String,
        minX: Float,
        maxX: Float,
        minY: Float,
        maxY: Float
    ): Pair<Float, Float>? {
        val ocr = ocrProvider() ?: return null
        val w = screen.width.toFloat(); val h = screen.height.toFloat()
        val res = try {
            ocr.processImage(screen, includeAllConfidenceScores = true)
        } catch (_: Throwable) {
            return null
        }
        for (i in res.texts.indices) {
            if (norm(res.texts[i]) == targetNorm) {
                val b = res.boxes[i].boundingRect()
                val cx = (b.left + b.right) / 2f
                val cy = (b.top + b.bottom) / 2f
                if (cx in (w * minX)..(w * maxX) && cy in (h * minY)..(h * maxY)) {
                    return cx to cy
                }
            }
        }
        return null
    }

    /**
     * Cari tombol kecil `Get` di panel detail kanan. OCR sering menggabungkannya dengan `Owned:XX`
     * atau melewatkannya; fallback koordinat dibedakan berdasarkan posisi tombol `Submit`
     * (Normal Order di y=0.833 vs Advanced Order tanpa Help di y=0.933).
     */
    private fun findGetButton(screen: Bitmap): Pair<Float, Float> {
        val w = screen.width.toFloat(); val h = screen.height.toFloat()
        val ocr = ocrProvider()
        if (ocr != null) {
            try {
                val res = ocr.processImage(screen, includeAllConfidenceScores = true)
                var submitY: Float? = null
                for (i in res.texts.indices) {
                    val n = norm(res.texts[i])
                    val b = res.boxes[i].boundingRect()
                    val cx = (b.left + b.right) / 2f
                    val cy = (b.top + b.bottom) / 2f
                    if (cx in (w * 0.74f)..(w * 0.99f) && cy in (h * 0.46f)..(h * 0.70f)) {
                        if (n == "get") return cx to cy
                        if (n.endsWith("get")) {
                            return ((b.right - w * 0.018f).coerceAtLeast(cx)) to cy
                        }
                    }
                    if (n == "submit" && cx in (w * 0.74f)..(w * 0.99f) && cy in (h * 0.74f)..(h * 0.98f)) {
                        submitY = cy
                    }
                }
                if (submitY != null && submitY >= h * 0.88f) {
                    return (GET_FALLBACK_X * w) to (GET_ADVANCED_Y * h)
                }
            } catch (_: Throwable) {
            }
        }
        return (GET_FALLBACK_X * w) to (GET_NORMAL_Y * h)
    }

    private fun readPurchaseDialog(screen: Bitmap): PurchaseDialogInfo {
        val ocr = ocrProvider() ?: return PurchaseDialogInfo(null, null, null, false, 0f)
        val ocrFields = readPurchaseDialogFields(ocr, screen)
        val (isGold, goldRatio) = measureGoldCoinRatio(screen)
        return PurchaseDialogInfo(
            ocrFields.purchaseBtn,
            ocrFields.cancelBtn,
            ocrFields.price,
            isGold,
            goldRatio
        )
    }

    private data class PurchaseDialogOcrFields(
        val purchaseBtn: Pair<Float, Float>?,
        val cancelBtn: Pair<Float, Float>?,
        val price: Int?
    )

    /** Baca posisi tombol Purchase/Cancel dan harga pada dialog konfirmasi. */
    private fun readPurchaseDialogFields(ocr: OcrProcessor, screen: Bitmap): PurchaseDialogOcrFields {
        val w = screen.width.toFloat(); val h = screen.height.toFloat()
        var purchaseBtn: Pair<Float, Float>? = null
        var cancelBtn: Pair<Float, Float>? = null
        var price: Int? = null
        try {
            val res = ocr.processImage(screen, includeAllConfidenceScores = true)
            for (i in res.texts.indices) {
                val raw = res.texts[i].trim()
                val n = norm(raw)
                val b = res.boxes[i].boundingRect()
                val cx = (b.left + b.right) / 2f
                val cy = (b.top + b.bottom) / 2f
                if (purchaseBtn == null && n == "purchase" &&
                    cx in (w * 0.44f)..(w * 0.62f) && cy in (h * 0.78f)..(h * 0.92f)) {
                    purchaseBtn = cx to cy
                }
                if (cancelBtn == null && n == "cancel" &&
                    cx in (w * 0.30f)..(w * 0.46f) && cy in (h * 0.78f)..(h * 0.92f)) {
                    cancelBtn = cx to cy
                }
                // Kunci ke baris Price (y: 0.715..0.785) agar tidak tertukar dengan baris Amount (y ≈ 0.686).
                if (price == null && cx in (w * 0.43f)..(w * 0.58f) && cy in (h * 0.715f)..(h * 0.785f)) {
                    val p = parsePrice(raw)
                    if (p != null) price = p
                }
            }
        } catch (_: Throwable) {
        }
        return PurchaseDialogOcrFields(purchaseBtn, cancelBtn, price)
    }

    /** Hitung rasio piksel emas pada area ikon koin (kebal latar abu-abu lavender). */
    private fun measureGoldCoinRatio(screen: Bitmap): Pair<Boolean, Float> {
        if (screen.width <= 0 || screen.height <= 0) return false to 0f
        val x0 = (screen.width * PURCHASE_COIN_RECT[0]).toInt().coerceIn(0, screen.width - 1)
        val y0 = (screen.height * PURCHASE_COIN_RECT[1]).toInt().coerceIn(0, screen.height - 1)
        val x1 = (screen.width * PURCHASE_COIN_RECT[2]).toInt().coerceIn(x0, screen.width - 1)
        val y1 = (screen.height * PURCHASE_COIN_RECT[3]).toInt().coerceIn(y0, screen.height - 1)
        val rw = x1 - x0 + 1; val rh = y1 - y0 + 1
        val pixels = IntArray(rw * rh)
        screen.getPixels(pixels, 0, rw, x0, y0, rw, rh)
        var goldCount = 0
        val totalCount = pixels.size
        for (px in pixels) {
            val r = (px shr 16) and 0xff
            val g = (px shr 8) and 0xff
            val b = px and 0xff
            if (isGoldZenyPixel(r, g, b)) goldCount++
        }
        val goldRatio = if (totalCount > 0) goldCount.toFloat() / totalCount else 0f
        return (goldRatio >= GOLD_ZENY_PIXEL_RATIO) to goldRatio
    }

    private data class PurchaseDialogInfo(
        val purchaseBtn: Pair<Float, Float>?,
        val cancelBtn: Pair<Float, Float>?,
        val price: Int?,
        val isGoldCoin: Boolean,
        val goldRatio: Float
    )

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
            Log.d(TAG, "Toolbar kanan atas masih terbuka pasca Guild Order -> tap toggle untuk melipat")
            tap(w * TOOLBAR_TOGGLE_X, h * TOOLBAR_TOGGLE_Y)
            delay(800)
        }
    }

    suspend fun run(
        maxOrders: Int = 8,
        allowBuyZeny: Boolean = true,
        maxZenyPerOrder: Int = 500_000
    ): GuildOrderResult {
        Log.d(TAG, "=== GUILD ORDER mulai (max=$maxOrders, buyZeny=$allowBuyZeny, maxZeny=$maxZenyPerOrder) ===")
        hud("📜 cek Guild Orders...")
        var completed = 0
        var target = maxOrders.coerceIn(1, 8)
        var hitBlocker = false

        try {
            val openRem = openGuildOrderBoard()
            if (openRem == -1) {
                return GuildOrderResult(0, target, hitBlocker = true)
            }
            if (openRem != null) {
                target = minOf(target, openRem)
                if (target <= 0) {
                    hud("📜 Guild Orders sudah 8/8")
                    return GuildOrderResult(0, 0, hitBlocker = false)
                }
            }

            val skippedKeys = mutableSetOf<String>()
            var zenyExhausted = false
            var attempts = 0

            while (completed < target && attempts < MAX_ATTEMPTS && isRunning()) {
                attempts++
                val shot = captureRetry() ?: break
                val w = shot.width.toFloat(); val h = shot.height.toFloat()
                val cards = try {
                    scanOrderCards(shot)
                } finally {
                    if (!shot.isRecycled) shot.recycle()
                }

                val candidate = selectNextCandidate(cards, allowBuyZeny && !zenyExhausted, skippedKeys)
                if (candidate == null) {
                    Log.d(TAG, "Tidak ada order tersisa yang bisa disetor (completed=$completed/$target)")
                    break
                }

                val key = cardKey(candidate.name, candidate.need, candidate.slotIndex)
                val beforeSubmittedCount = cards.count { it.submitted }
                Log.d(TAG, "Pilih order '${candidate.name}' (${candidate.owned}/${candidate.need}) di slot #${candidate.slotIndex}")
                hud("📜 ${candidate.name} (${candidate.owned}/${candidate.need})")
                tap(candidate.centerXFrac * w, candidate.centerYFrac * h)
                delay(900)

                if (candidate.readyToSubmit) {
                    // Cabang A: Stok tas sudah cukup -> cari tombol hijau Submit di panel detail kanan.
                    val detailShot = captureRetry() ?: break
                    val submitBtn = try {
                        findButtonInRect(detailShot, "submit", 0.74f, 0.99f, 0.74f, 0.98f)
                    } finally {
                        if (!detailShot.isRecycled) detailShot.recycle()
                    }
                    if (submitBtn == null) {
                        Log.w(TAG, "Tombol Submit tidak terbaca untuk '${candidate.name}' -> lewati")
                        skippedKeys.add(key)
                        continue
                    }
                    tap(submitBtn.first, submitBtn.second)
                    delay(1400)

                    val verifyShot = captureRetry()
                    val verified = if (verifyShot != null) {
                        try {
                            val afterCards = scanOrderCards(verifyShot)
                            val afterSubCount = afterCards.count { it.submitted }
                            val sameSlot = afterCards.firstOrNull { it.slotIndex == candidate.slotIndex }
                            afterSubCount > beforeSubmittedCount ||
                                sameSlot == null ||
                                sameSlot.submitted ||
                                norm(sameSlot.name) != norm(candidate.name)
                        } finally {
                            if (!verifyShot.isRecycled) verifyShot.recycle()
                        }
                    } else false

                    if (verified) {
                        completed++
                        markActivity()
                        Log.d(TAG, "Guild Order '${candidate.name}' TERKIRIM ($completed/$target)")
                        hud("📜 setor ${candidate.name} ($completed/$target)")
                    } else {
                        Log.w(TAG, "Submit '${candidate.name}' tidak terverifikasi berubah -> lewati")
                        skippedKeys.add(key)
                    }
                } else {
                    // Cabang B: Stok kurang & boleh beli Zeny -> Get -> Purchase Now -> validasi Zeny -> Purchase -> Submit.
                    val detailShot = captureRetry() ?: break
                    val getBtn = try {
                        findGetButton(detailShot)
                    } finally {
                        if (!detailShot.isRecycled) detailShot.recycle()
                    }
                    tap(getBtn.first, getBtn.second)
                    delay(1300)

                    val subItemShot = captureRetry() ?: break
                    val purchaseNowBtn = try {
                        findButtonInRect(subItemShot, "purchasenow", 0.75f, 0.98f, 0.75f, 0.95f)
                    } finally {
                        if (!subItemShot.isRecycled) subItemShot.recycle()
                    }
                    if (purchaseNowBtn == null) {
                        Log.w(TAG, "Modal Submit Item / tombol Purchase Now tidak muncul untuk '${candidate.name}' -> tutup & lewati")
                        tap(SUBMIT_ITEM_X_BTN_X * w, SUBMIT_ITEM_X_BTN_Y * h)
                        delay(800)
                        skippedKeys.add(key)
                        continue
                    }

                    tap(purchaseNowBtn.first, purchaseNowBtn.second)
                    delay(1400)

                    val purShot = captureRetry() ?: break
                    val info = try {
                        readPurchaseDialog(purShot)
                    } finally {
                        if (!purShot.isRecycled) purShot.recycle()
                    }

                    if (info.purchaseBtn == null || !info.isGoldCoin || info.price == null || info.price > maxZenyPerOrder) {
                        Log.w(TAG, "Beli '${candidate.name}' ditolak pagar keamanan (btn=${info.purchaseBtn != null}, gold=${info.isGoldCoin}, goldRatio=${"%.2f".format(info.goldRatio)}, price=${info.price}, max=$maxZenyPerOrder)")
                        val cx = info.cancelBtn?.first ?: (PURCHASE_CANCEL_X * w)
                        val cy = info.cancelBtn?.second ?: (PURCHASE_CANCEL_Y * h)
                        tap(cx, cy)
                        delay(800)
                        tap(SUBMIT_ITEM_X_BTN_X * w, SUBMIT_ITEM_X_BTN_Y * h)
                        delay(800)
                        skippedKeys.add(key)
                        continue
                    }

                    Log.d(TAG, "Beli kekurangan '${candidate.name}' seharga ${info.price} Zeny")
                    tap(info.purchaseBtn.first, info.purchaseBtn.second)
                    delay(1600)

                    val afterPurShot = captureRetry() ?: break
                    val stillPurchaseOpen = try {
                        findButtonInRect(afterPurShot, "purchase", 0.44f, 0.62f, 0.78f, 0.92f) != null
                    } finally {
                        if (!afterPurShot.isRecycled) afterPurShot.recycle()
                    }
                    if (stillPurchaseOpen) {
                        Log.w(TAG, "Dialog Purchase masih terbuka (Zeny tidak cukup?) -> hentikan pembelian Zeny")
                        zenyExhausted = true
                        tap(PURCHASE_CANCEL_X * w, PURCHASE_CANCEL_Y * h)
                        delay(800)
                        tap(SUBMIT_ITEM_X_BTN_X * w, SUBMIT_ITEM_X_BTN_Y * h)
                        delay(800)
                        skippedKeys.add(key)
                        continue
                    }

                    val finalSubShot = captureRetry() ?: break
                    val finalSubmitBtn = try {
                        findButtonInRect(finalSubShot, "submit", 0.62f, 0.82f, 0.78f, 0.92f)
                    } finally {
                        if (!finalSubShot.isRecycled) finalSubShot.recycle()
                    }
                    tap(
                        finalSubmitBtn?.first ?: (SUBMIT_ITEM_LEFT_BTN_X * w),
                        finalSubmitBtn?.second ?: (SUBMIT_ITEM_LEFT_BTN_Y * h)
                    )
                    delay(1500)

                    val checkClosed = identifyCurrentScreen()
                    if (checkClosed == ScreenId.GUILD_ORDER) {
                        completed++
                        markActivity()
                        Log.d(TAG, "Guild Order '${candidate.name}' TERBELI & TERKIRIM ($completed/$target)")
                        hud("📜 beli+setor ${candidate.name} ($completed/$target)")
                    } else {
                        Log.w(TAG, "Setelah Submit Item layar masih $checkClosed -> tutup & lewati")
                        tap(SUBMIT_ITEM_X_BTN_X * w, SUBMIT_ITEM_X_BTN_Y * h)
                        delay(800)
                        skippedKeys.add(key)
                    }
                }
            }
        } catch (t: kotlinx.coroutines.CancellationException) {
            throw t
        } catch (t: Throwable) {
            Log.e(TAG, "GuildOrderRunner error: ${t.javaClass.simpleName}: ${t.message}")
            hitBlocker = true
        } finally {
            closePanels()
            delay(1000)
            collapseTopToolbarIfOpen()
            Log.d(TAG, "=== GUILD ORDER selesai (completed=$completed/$target, blocker=$hitBlocker) ===")
            hud("📜 Guild Orders: $completed/$target")
        }
        return GuildOrderResult(completed, target, hitBlocker)
    }
}
