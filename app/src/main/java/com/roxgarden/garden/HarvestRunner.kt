package com.roxgarden.garden

import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.util.Log
import com.roxgarden.garden.GardenScreenAnalyzer.GameStatus
import com.roxgarden.garden.GardenScreenAnalyzer.StatusType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.roxgarden.captcha.CaptchaSolver
import com.roxgarden.core.BotConfig
import com.roxgarden.core.BotOrchestrator
import com.roxgarden.core.PerfStats
import com.roxgarden.core.UiScreenGraph
import com.roxgarden.daily.CarnivalScanner

/**
 * Ekstraksi dari GardenService: siklus utama panen (`gardenLoop`), fast-path orb + audit async,
 * verifikasi tap & pelacakan cast adaptif (`runAfterTap`), belajar jeda pickup adaptif,
 * tidur maturity dengan sentinel captcha, serta recovery popup/toolbar/dead/panel-stuck.
 */
class HarvestRunner(
    private val context: Context,
    private val scope: CoroutineScope,
    private val handler: Handler,
    private val perf: PerfStats,
    private val orchestrator: BotOrchestrator,
    private val carnivalScanner: CarnivalScanner,
    private val weatherScanner: WeatherScanner,
    private val cityNavigator: CityNavigator,
    private val screenAnalyzer: GardenScreenAnalyzer,
    private val captchaSolver: CaptchaSolver,
    private val isRunning: () -> Boolean,
    private val isHandlingCaptcha: () -> Boolean,
    private val setHandlingCaptcha: (Boolean) -> Unit,
    private val isGardenPaused: () -> Boolean,
    private val setGardenPaused: (Boolean) -> Unit,
    private val isOcrReady: () -> Boolean,
    private val isOcrInProgress: () -> Boolean,
    private val setOcrInProgress: (Boolean) -> Unit,
    private val isDebugOverlayShowing: () -> Boolean,
    private val getLoopGeneration: () -> Long,
    private val setAuxJob: (Job?) -> Unit,
    private val cancelAuxJob: () -> Unit,
    private val getCaptureFailStreak: () -> Int,
    private val setCaptureFailStreak: (Int) -> Unit,
    private val isCaptureDeadNotified: () -> Boolean,
    private val setCaptureDeadNotified: (Boolean) -> Unit,
    private val onNotifyCaptureDead: () -> Unit,
    private val getLastReadStamina: () -> Int?,
    private val getHuntCooldownUntilMs: () -> Long,
    private val isOdinDrainPending: () -> Boolean,
    private val onResetConsecutiveFails: () -> Unit,
    private val onMarkGardenActivity: () -> Unit,
    private val isGardenStuckTooLong: () -> Boolean,
    private val onRecoverStuckNavigation: (Runnable) -> Unit,
    private val onLaunchOrchestratorDecide: (Boolean) -> Unit,
    private val onReloadPlantSelection: () -> Unit,
    private val onPlanAndNavigate: suspend () -> Boolean,
    private val captureScreen: () -> Bitmap?,
    private val performTap: (Float, Float, String) -> Unit,
    private val onHud: (String) -> Unit
) {

    @Volatile var pickupLearned: Long = DELAY_AFTER_GATHER; private set
    @Volatile private var pickupProbeUntil = 0L
    @Volatile private var lastGardenTapMs = 0L
    @Volatile private var expectReadyNext = false
    @Volatile var noopTapStreak: Int = 0; private set
    @Volatile private var tapHoldUntil = 0L
    @Volatile private var fastPathStreak = 0
    @Volatile private var lastToolbarCollapseMs = 0L

    companion object {
        private const val TAG = "GardenService"
        internal const val DELAY_LOOP = 3000L
        internal const val DELAY_AFTER_GATHER = 1200L
        private const val DELAY_GATHERING_WAIT = 5000L
        private const val DELAY_PLANT_NOT_READY = 300_000L
        private const val CAPTURE_DEAD_THRESHOLD = 3

        internal const val PICKUP_FLOOR_MS = 150L
        internal const val PICKUP_SHAVE_MS = 100L
        internal const val PICKUP_BACKOFF_MS = 300L

        private const val NOOP_TAP_THRESHOLD = 2
        private const val TAP_HOLD_MS = 15_000L
        private const val FAST_PATH_MAX_STREAK = 8

        internal const val POLL_COARSE_MS = 800L
        internal const val POLL_NEAR_MS = 300L
        internal const val POLL_BLIND_MAX_MS = 2000L
        private const val OBTAINED_MIN_ELAPSED_MS = 1500L

        /** Jeda pickup efektif = pickupLearned dikurangi EMA durasi capture (lantai PICKUP_FLOOR_MS). */
        internal fun computePickupDelay(learned: Long, capEmaMs: Long): Long =
            if (capEmaMs <= 0L) learned else (learned - capEmaMs).coerceAtLeast(PICKUP_FLOOR_MS)

        internal fun shavePickup(learned: Long): Long =
            (learned - PICKUP_SHAVE_MS).coerceAtLeast(PICKUP_FLOOR_MS)

        internal fun backoffPickup(learned: Long): Long =
            (learned + PICKUP_BACKOFF_MS).coerceAtMost(DELAY_AFTER_GATHER)

        internal const val OBTAINED_OCR_EVERY = 3

        /**
         * Batasi OCR banner "Obtained" di loop tunggu cast (poll 300ms):
         * cek langsung pada poll pertama setelah melewati obtainedAfterMs, lalu tiap [everyN] poll (~900ms).
         */
        internal fun shouldCheckObtainedToastOcr(
            obtainedPollCount: Int,
            everyN: Int = OBTAINED_OCR_EVERY
        ): Boolean = obtainedPollCount <= 1 || (everyN > 0 && (obtainedPollCount - 1) % everyN == 0)

        /** Kadens poll adaptif saat menunggu tombol orb muncul kembali (cast selesai). */
        internal fun nextPollWaitMs(castFloorMs: Long, elapsedSinceTapMs: Long): Long {
            if (castFloorMs <= 0L) return POLL_COARSE_MS
            val untilBoundary = castFloorMs - 500L - elapsedSinceTapMs
            return if (untilBoundary > POLL_NEAR_MS) minOf(untilBoundary, POLL_BLIND_MAX_MS)
            else POLL_NEAR_MS
        }
    }

    fun pickupDelay(): Long = computePickupDelay(pickupLearned, perf.ema(PerfStats.CAP))

    fun pickupReportLine(): String =
        "  jeda pickup efektif=${pickupDelay()}ms (belajar ${pickupLearned}ms, plafon ${DELAY_AFTER_GATHER}ms)"

    private fun markGardenTap() {
        val now = System.currentTimeMillis()
        val prev = lastGardenTapMs
        if (prev > 0) {
            val d = now - prev
            if (d in 1_000L..90_000L) perf.record(PerfStats.CYCLE, d)
        }
        lastGardenTapMs = now
    }

    private fun tapGardening(screenW: Int, screenH: Int) {
        val (cx, cy) = screenAnalyzer.gardeningCenter(screenW, screenH)
        val x = cx + (-8..8).random()
        val y = cy + (-8..8).random()
        markGardenTap()
        performTap(x, y, "Garden:btn")
        Log.d(TAG, "Tap Gardening ($x, $y)")
    }

    private suspend fun tapGardeningByTemplate(screen: Bitmap) {
        val tmpl = screenAnalyzer.gardeningOrbTmpl
        if (tmpl == null) { tapGardening(screen.width, screen.height); return }
        val center = screenAnalyzer.gardeningCenter(screen.width, screen.height)
        val pos = withContext(Dispatchers.Default) { screenAnalyzer.findGardeningOrb(screen, tmpl, center) }
        if (pos != null) {
            val x = pos.first + (-8..8).random()
            val y = pos.second + (-8..8).random()
            Log.d(TAG, "Gardening orb match → tap ($x, $y)")
            markGardenTap()
            performTap(x, y, "Garden:loc_btn")
        } else {
            Log.d(TAG, "Gardening orb tidak match → fallback koordinat kalibrasi")
            tapGardening(screen.width, screen.height)
        }
    }

    private fun sleepUntilRipeWithSentinel(loop: Runnable, ripeAtMs: Long) {
        val gen = getLoopGeneration()
        cancelAuxJob()
        setAuxJob(scope.launch {
            var tick = 0
            while (true) {
                val remain = ripeAtMs - System.currentTimeMillis() - 1200L
                if (remain <= 300L) break
                delay(minOf(remain, 3000L).coerceAtLeast(300L))
                if (gen != getLoopGeneration() || !isRunning() || isHandlingCaptcha() || isGardenPaused()) return@launch
                if (ripeAtMs - System.currentTimeMillis() - 1200L > 300L) {
                    tick++
                    val s = captureScreen() ?: continue
                    val ocrEvery = if (captchaSolver.confirmTemplate() != null) 4 else 2
                    if (captchaSolver.interceptCaptcha(s, forceOcr = tick % ocrEvery == 0)) return@launch
                    s.recycle()
                }
            }
            if (gen == getLoopGeneration() && isRunning() && !isHandlingCaptcha() && !isGardenPaused()) {
                handler.post {
                    if (gen != getLoopGeneration() || !isRunning() || isHandlingCaptcha() || isGardenPaused()) return@post
                    handler.removeCallbacks(loop)
                    handler.postDelayed(loop, 300L)
                }
            }
        })
    }

    private fun scheduleAfterTap(loop: Runnable) {
        val gen = getLoopGeneration()
        cancelAuxJob()
        setAuxJob(scope.launch { runAfterTap(loop, gen) })
    }

    private suspend fun runAfterTap(loop: Runnable, gen: Long) {
        val tapAt = System.currentTimeMillis()
        delay(700)
        if (gen != getLoopGeneration() || isHandlingCaptcha() || isGardenPaused() || !isRunning()) return
        val shot = captureScreen()
        var gone = false
        if (shot != null) {
            gone = screenAnalyzer.findOrb(shot) == null
            if (gone && captchaSolver.interceptCaptcha(shot, forceOcr = captchaSolver.confirmTemplate() == null)) return
            if (gone) {
                val band = screenAnalyzer.readCenterBand(shot)
                if (GardenScreenAnalyzer.isNoGardenToast(band)) {
                    Log.d(TAG, "toast no-op: '$band' → BUKAN gathering")
                    noopTapStreak++
                    if (noopTapStreak >= NOOP_TAP_THRESHOLD) {
                        tapHoldUntil = System.currentTimeMillis() + TAP_HOLD_MS
                        onHud("🔒 toast 'belum siap' ${noopTapStreak}× → tahan tap ${TAP_HOLD_MS / 1000}s")
                    } else {
                        onHud("🚫 toast: tanaman belum siap (bukan gathering)")
                    }
                    shot.recycle()
                    if (gen == getLoopGeneration() && isRunning()) {
                        handler.post { if (gen == getLoopGeneration() && isRunning()) handler.postDelayed(loop, 200) }
                    }
                    return
                }
            }
            shot.recycle()
        }
        if (!gone) {
            val probing = System.currentTimeMillis() < pickupProbeUntil
            pickupProbeUntil = 0L
            if (shot != null && probing) {
                pickupLearned = backoffPickup(pickupLearned)
                Log.d(TAG, "pickup kecepatan -> naikkan jeda ke ${pickupLearned}ms")
                onHud("\u23F1 pickup naik \u2192 ${pickupLearned}ms")
            } else if (shot != null) {
                noopTapStreak++
                if (noopTapStreak >= NOOP_TAP_THRESHOLD) {
                    tapHoldUntil = System.currentTimeMillis() + TAP_HOLD_MS
                    Log.w(TAG, "tap tak bereaksi ${noopTapStreak}× → anggap maturity, tahan tap ${TAP_HOLD_MS}ms")
                    onHud("🔒 tombol tak bereaksi ${noopTapStreak}× → anggap maturity, tahan tap ${TAP_HOLD_MS / 1000}s")
                }
            }
            if (gen == getLoopGeneration() && isRunning()) {
                handler.post { if (gen == getLoopGeneration() && isRunning()) handler.postDelayed(loop, 200) }
            }
            return
        }
        noopTapStreak = 0
        tapHoldUntil = 0L
        if (System.currentTimeMillis() < pickupProbeUntil && pickupLearned > PICKUP_FLOOR_MS) {
            val prevLearned = pickupLearned
            pickupLearned = shavePickup(pickupLearned)
            Log.d(TAG, "pickup ${prevLearned}ms berhasil -> coba ${pickupLearned}ms")
        }
        pickupProbeUntil = 0L
        onHud("🌾 gathering (tombol hilang)")
        Log.d(TAG, "verifikasi tap: tombol hilang → lacak sampai muncul lagi")
        onMarkGardenActivity()
        val start = System.currentTimeMillis()
        var reappeared = false
        var poll = 0
        val castFloor = if (perf.samples(PerfStats.CAST) >= 3) perf.min(PerfStats.CAST) else 0L
        val obtainedAfterMs =
            if (castFloor > 0) maxOf(castFloor - 500, 1000L) else OBTAINED_MIN_ELAPSED_MS
        var occludedByBanner = false
        var obtainedPollCount = 0
        while (System.currentTimeMillis() - start < 15_000) {
            val wait = nextPollWaitMs(castFloor, System.currentTimeMillis() - tapAt)
            delay(wait)
            if (gen != getLoopGeneration() || isHandlingCaptcha() || isGardenPaused() || !isRunning()) return
            val s = captureScreen() ?: continue
            poll++
            val found = screenAnalyzer.findOrb(s) != null
            if (found) { s.recycle(); reappeared = true; break }
            if (System.currentTimeMillis() - tapAt >= obtainedAfterMs) {
                obtainedPollCount++
                if (shouldCheckObtainedToastOcr(obtainedPollCount) &&
                    GardenScreenAnalyzer.isObtainedToast(screenAnalyzer.readCenterBand(s))) {
                    Log.d(TAG, "banner 'Obtained' terbaca → panen selesai walau orb tertutup")
                    s.recycle(); reappeared = true; occludedByBanner = true; break
                }
            }
            val ocrEvery = if (captchaSolver.confirmTemplate() != null) 6 else 2
            if (captchaSolver.interceptCaptcha(s, forceOcr = poll % ocrEvery == 0)) return
            s.recycle()
        }
        if (gen != getLoopGeneration() || !isRunning() || isHandlingCaptcha() || isGardenPaused()) return
        if (reappeared) {
            val castMs = System.currentTimeMillis() - tapAt
            if (castMs in 500L..15_000L) perf.record(PerfStats.CAST, castMs)
            val pickup = pickupDelay()
            Log.d(TAG, "cast ${castMs}ms (${if (occludedByBanner) "via banner" else "via orb"})" +
                " → pickup ${pickup}ms (belajar ${pickupLearned}ms, plafon ${DELAY_AFTER_GATHER}ms)")
            onHud(if (occludedByBanner) "📦 banner panen ${castMs / 1000.0}s → pickup ${pickup / 1000.0}s"
                else "✅ cast ${castMs / 1000.0}s → pickup ${pickup / 1000.0}s")
            onMarkGardenActivity()
            expectReadyNext = true
            pickupProbeUntil = System.currentTimeMillis() + pickup + 3000
            handler.post { if (gen == getLoopGeneration() && isRunning()) handler.postDelayed(loop, pickup) }
        } else {
            Log.w(TAG, "tombol tak muncul lagi setelah 15s — mungkin popup/captcha → jalur OCR")
            handler.post { if (gen == getLoopGeneration() && isRunning()) handler.postDelayed(loop, 200) }
        }
    }

    val loop: Runnable = object : Runnable {
        override fun run() {
            val self: Runnable = this
            val gen = getLoopGeneration()
            if (!isRunning() || isHandlingCaptcha() || isGardenPaused()) return

            if (orchestrator.hasDayRolledOver()) {
                Log.d(TAG, "Lewat reset harian 05:05 -> evaluasi ulang via BotOrchestrator")
                carnivalScanner.invalidateCache()
                onLaunchOrchestratorDecide(true)
                return
            }

            if (isDebugOverlayShowing()) {
                handler.postDelayed(this, DELAY_LOOP)
                return
            }

            if (!isOcrReady()) {
                Log.d(TAG, "OCR belum ready")
                handler.postDelayed(this, DELAY_LOOP)
                return
            }

            if (isOcrInProgress()) {
                Log.d(TAG, "OCR sebelumnya masih jalan, skip iterasi ini")
                handler.postDelayed(this, DELAY_LOOP)
                return
            }
            setOcrInProgress(true)

            scope.launch {
                val img = captureScreen()
                val capturedAt = System.currentTimeMillis()
                if (img == null) {
                    setOcrInProgress(false)
                    val streak = getCaptureFailStreak() + 1
                    setCaptureFailStreak(streak)
                    Log.e(TAG, "captureScreen gagal, retry... (streak=$streak)")
                    if (streak >= CAPTURE_DEAD_THRESHOLD && !isCaptureDeadNotified()) {
                        setCaptureDeadNotified(true)
                        onNotifyCaptureDead()
                    }
                    handler.post { handler.postDelayed(self, DELAY_LOOP) }
                    return@launch
                }
                if (getCaptureFailStreak() > 0) {
                    setCaptureFailStreak(0)
                    setCaptureDeadNotified(false)
                }
                if (!isHandlingCaptcha() && !isGardenPaused() && captchaSolver.interceptCaptcha(img)) {
                    setOcrInProgress(false)
                    return@launch
                }
                if (expectReadyNext) {
                    expectReadyNext = false
                    val tmpl = screenAnalyzer.gardeningOrbTmpl
                    val stam = getLastReadStamina()
                    if (tmpl != null && screenAnalyzer.shouldGardenNow() && !isHandlingCaptcha() && !isGardenPaused() &&
                        (stam == null || stam > 50) &&
                        System.currentTimeMillis() >= tapHoldUntil &&
                        fastPathStreak < FAST_PATH_MAX_STREAK) {
                        val center = screenAnalyzer.gardeningCenter(img.width, img.height)
                        val pos = screenAnalyzer.findGardeningOrb(img, tmpl, center)
                        if (pos != null) {
                            setOcrInProgress(false)
                            fastPathStreak++
                            Log.d(TAG, "FAST-PATH: orb siap → tap tanpa OCR (streak=$fastPathStreak)")
                            onHud("⚡ tap Gardening (cepat)")
                            onMarkGardenActivity()
                            markGardenTap()
                            performTap(pos.first + (-8..8).random(), pos.second + (-8..8).random(), "Garden:fast_orb")
                            scheduleAfterTap(self)
                            screenAnalyzer.auditFastPath(img)
                            return@launch
                        }
                    }
                }
                val state = try {
                    perf.time(PerfStats.OCR) { screenAnalyzer.analyzeScreen(img) }
                } catch (t: Throwable) {
                    Log.e(TAG, "analyzeScreen error: ${t.javaClass.simpleName}: ${t.message}")
                    GameStatus(StatusType.NORMAL)
                } finally {
                    setOcrInProgress(false)
                }
                fastPathStreak = 0
                handler.post {
                    val imgW = img.width; val imgH = img.height
                    if (gen != getLoopGeneration() || !isRunning() || isHandlingCaptcha() || isGardenPaused()) {
                        Log.d(TAG, "Hasil analyze diabaikan (generasi/captcha/pause berubah)")
                        if (!img.isRecycled) img.recycle()
                        return@post
                    }
                    if (state.type != StatusType.CAPTCHA_PRESENT &&
                        state.type != StatusType.GARDENING_READY && !img.isRecycled) img.recycle()
                    when (state.type) {
                        StatusType.NORMAL, StatusType.GAME_POPUP, StatusType.PANEL_STUCK,
                        StatusType.TOP_TOOLBAR_OPEN, StatusType.CHARACTER_DEAD -> {}
                        StatusType.CAPTCHA_PRESENT -> onMarkGardenActivity()
                        StatusType.GARDENING_READY -> { onMarkGardenActivity(); onResetConsecutiveFails() }
                        else -> {
                            onMarkGardenActivity(); onResetConsecutiveFails()
                            noopTapStreak = 0; tapHoldUntil = 0L
                        }
                    }
                    when (state.type) {
                        StatusType.CAPTCHA_PRESENT -> {
                            Log.d(TAG, "CAPTCHA terdeteksi via OCR")
                            onHud("🔢 CAPTCHA terdeteksi")
                            setHandlingCaptcha(true)
                            handler.removeCallbacks(self)
                            captchaSolver.handleCaptcha(img)
                        }
                        StatusType.INSUFFICIENT_STAMINA -> {
                            Log.d(TAG, "INSUFFICIENT_STAMINA -> evaluasi ulang via BotOrchestrator")
                            onLaunchOrchestratorDecide(true)
                        }
                        StatusType.PLANT_NOT_READY -> {
                            if (!screenAnalyzer.shouldGardenNow() &&
                                BotConfig.load(context).enableIdleHunt &&
                                System.currentTimeMillis() >= getHuntCooldownUntilMs() &&
                                screenAnalyzer.millisUntilNextWindow() >= BotOrchestrator.MIN_IDLE_HUNT_WINDOW_MS) {
                                Log.d(TAG, "Luar window ${screenAnalyzer.currentMode()} (${screenAnalyzer.millisUntilNextWindow() / 1000}s) -> Hunt Monster sela")
                                onLaunchOrchestratorDecide(true)
                                return@post
                            }
                            Log.d(TAG, "Plant not ready, tunggu ${DELAY_PLANT_NOT_READY}ms")
                            onHud("🌱 tanaman belum siap")
                            handler.postDelayed(self, DELAY_PLANT_NOT_READY)
                        }
                        StatusType.UNTIL_MATURITY -> {
                            val ripeAtMs = capturedAt + state.seconds * 1000L
                            Log.d(TAG, "Until Maturity: ${state.seconds}s (presisi, tanpa jitter)")
                            onHud("⏳ maturity ${state.seconds}s")
                            val needWeatherScan = weatherScanner.shouldScan()
                            setGardenPaused(true)
                            cancelAuxJob()
                            setAuxJob(scope.launch {
                                try {
                                    onReloadPlantSelection()
                                    if (needWeatherScan) {
                                        onHud("🌦 scan cuaca...")
                                        weatherScanner.scan()
                                    }
                                    val moved = onPlanAndNavigate()
                                    handler.post {
                                        if (gen == getLoopGeneration() && isRunning() && !isHandlingCaptcha()) {
                                            if (moved) handler.postDelayed(self, 6000)
                                            else {
                                                expectReadyNext = true
                                                sleepUntilRipeWithSentinel(self, ripeAtMs)
                                            }
                                        }
                                    }
                                } finally {
                                    setGardenPaused(false)
                                }
                            })
                        }
                        StatusType.GAME_POPUP -> {
                            val xX = imgW * 0.738f; val xY = imgH * 0.396f
                            Log.d(TAG, "Popup game → tap X (${xX.toInt()},${xY.toInt()})")
                            onHud("✖ tutup popup game")
                            performTap(xX, xY, "Garden:popup_x")
                            handler.postDelayed(self, 2500)
                        }
                        StatusType.TOP_TOOLBAR_OPEN -> {
                            val now = System.currentTimeMillis()
                            if (now - lastToolbarCollapseMs >= 5_000L) {
                                lastToolbarCollapseMs = now
                                val tx = imgW * UiScreenGraph.TOP_TOOLBAR_TOGGLE_FX
                                val ty = imgH * UiScreenGraph.TOP_TOOLBAR_TOGGLE_FY
                                Log.w(TAG, "Toolbar kanan atas terbuka → tap toggle (${tx.toInt()},${ty.toInt()})")
                                onHud("🧹 tutup toolbar atas")
                                performTap(tx, ty, "Garden:collapse_top_toolbar")
                                handler.postDelayed(self, 1800)
                            } else {
                                handler.postDelayed(self, DELAY_LOOP)
                            }
                        }
                        StatusType.CHARACTER_DEAD -> {
                            Log.w(TAG, "Karakter mati → Resurrect lalu evaluasi ulang via BotOrchestrator")
                            onHud("💀 mati → Resurrect")
                            setGardenPaused(true)
                            handler.removeCallbacks(self)
                            cancelAuxJob()
                            setAuxJob(scope.launch {
                                try {
                                    cityNavigator.closePanels()
                                } finally {
                                    setGardenPaused(false)
                                }
                                if (gen == getLoopGeneration() && isRunning()) {
                                    onLaunchOrchestratorDecide(false)
                                }
                            })
                        }
                        StatusType.PANEL_STUCK -> {
                            Log.w(TAG, "Panel nyangkut → coba tutup (recovery)")
                            onHud("🧹 tutup panel nyangkut")
                            setGardenPaused(true)
                            handler.removeCallbacks(self)
                            cancelAuxJob()
                            setAuxJob(scope.launch {
                                try {
                                    cityNavigator.closePanels()
                                } finally {
                                    setGardenPaused(false)
                                    if (gen == getLoopGeneration() && isRunning()) {
                                        handler.post { if (gen == getLoopGeneration() && isRunning()) handler.postDelayed(self, 3000) }
                                    }
                                }
                            })
                        }
                        StatusType.GATHERING -> {
                            Log.d(TAG, "Gathering, tunggu ${DELAY_GATHERING_WAIT}ms")
                            onHud("🌾 gathering → tunggu ${DELAY_GATHERING_WAIT / 1000.0}s")
                            expectReadyNext = true
                            handler.postDelayed(self, DELAY_GATHERING_WAIT)
                        }
                        StatusType.GARDENING_READY -> {
                            if (!screenAnalyzer.shouldGardenNow()) {
                                if (!img.isRecycled) img.recycle()
                                val waitFull = screenAnalyzer.millisUntilNextWindow()
                                if (BotConfig.load(context).enableIdleHunt &&
                                    System.currentTimeMillis() >= getHuntCooldownUntilMs() &&
                                    waitFull >= BotOrchestrator.MIN_IDLE_HUNT_WINDOW_MS) {
                                    Log.d(TAG, "Luar window ${screenAnalyzer.currentMode()} (${waitFull / 1000}s) -> Hunt Monster sela")
                                    onLaunchOrchestratorDecide(true)
                                    return@post
                                }
                                val wait = waitFull.coerceAtMost(120_000L)
                                Log.d(TAG, "Mode=${screenAnalyzer.currentMode()}, di luar window — tunggu ${wait / 1000}s")
                                onHud("⏸ luar window ${screenAnalyzer.currentMode()} — ${wait / 1000}s")
                                handler.postDelayed(self, wait)
                                return@post
                            }
                            if (System.currentTimeMillis() < tapHoldUntil) {
                                if (!img.isRecycled) img.recycle()
                                Log.d(TAG, "Tahan tap (no-op streak=$noopTapStreak) — anggap maturity, OCR terus mencoba")
                                onHud("🔒 maturity (via tombol) — tunggu")
                                handler.postDelayed(self, 3000)
                                return@post
                            }
                            Log.d(TAG, "Tombol Gardening terlihat, tap (template)")
                            onHud("✋ tap Gardening")
                            cancelAuxJob()
                            setAuxJob(scope.launch {
                                try { tapGardeningByTemplate(img) }
                                finally { if (!img.isRecycled) img.recycle() }
                                runAfterTap(self, gen)
                            })
                        }
                        StatusType.NORMAL -> {
                            if ((screenAnalyzer.shouldGardenNow() || isOdinDrainPending()) && isGardenStuckTooLong()) {
                                onHud("🚨 nyangkut → navigasi ulang")
                                onRecoverStuckNavigation(self)
                                return@post
                            }
                            val sinceTap = System.currentTimeMillis() - lastGardenTapMs
                            if (sinceTap < 8000) {
                                Log.d(TAG, "Tidak ada teks (${sinceTap}ms setelah tap) → retry cepat")
                                onHud("👁 transisi, cek cepat...")
                                handler.postDelayed(self, 1200)
                            } else {
                                Log.d(TAG, "Tidak ada teks dikenali → coba template orb (penyelamat)")
                                onHud("\ud83d\udc41 teks buntu \u2192 cek orb")
                                if (!screenAnalyzer.shouldGardenNow() || System.currentTimeMillis() < tapHoldUntil) {
                                    handler.postDelayed(self, DELAY_LOOP)
                                } else {
                                    cancelAuxJob()
                                    setAuxJob(scope.launch {
                                        val s2 = captureScreen()
                                        val pos = if (s2 == null) null else
                                            withContext(Dispatchers.Default) { screenAnalyzer.findOrb(s2) }
                                        if (pos != null && gen == getLoopGeneration() && isRunning() && !isGardenPaused() && !isHandlingCaptcha()) {
                                            Log.d(TAG, "penyelamat: orb terlihat walau OCR buntu → tap (${pos.first.toInt()},${pos.second.toInt()})")
                                            onHud("\u270b orb terlihat (OCR buntu) → tap")
                                            s2?.recycle()
                                            markGardenTap()
                                            performTap(pos.first, pos.second, "Garden:ready_orb")
                                            runAfterTap(self, gen)
                                        } else {
                                            s2?.recycle()
                                            if (gen == getLoopGeneration() && isRunning()) {
                                                handler.post { if (gen == getLoopGeneration() && isRunning()) handler.postDelayed(self, DELAY_LOOP) }
                                            }
                                        }
                                    })
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
