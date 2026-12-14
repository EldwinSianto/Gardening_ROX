package com.roxgarden

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.Intent

import android.os.Build
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import com.roxgarden.core.ServiceWatchdog
import com.roxgarden.ocr.ModelManager
import com.roxgarden.garden.GardenScreenAnalyzer.GameStatus
import com.roxgarden.garden.GardenScreenAnalyzer.GardeningMode
import com.roxgarden.garden.GardenScreenAnalyzer.StatusType
import com.roxgarden.ocr.CropCollectorConfig
import com.roxgarden.ocr.OcrCropCollector
import com.roxgarden.ocr.OcrProcessor
import com.roxgarden.ocr.TextBox
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.Calendar
import com.roxgarden.io.RootTouchInjector
import com.roxgarden.io.ScreenCapturer
import com.roxgarden.io.TouchDispatcher
import com.roxgarden.ui.BotHud
import com.roxgarden.ui.DebugOverlayManager
import com.roxgarden.ui.FloatingControlManager
import com.roxgarden.ui.ServiceNotificationHelper
import com.roxgarden.core.ServiceDiagnostics
import com.roxgarden.captcha.CaptchaSolver
import com.roxgarden.core.BotConfig
import com.roxgarden.core.BotDecision
import com.roxgarden.core.BotOrchestrator
import com.roxgarden.core.BotPhase
import com.roxgarden.core.PerfStats
import com.roxgarden.core.ServiceReceiverRegistry
import com.roxgarden.core.TapTracker
import com.roxgarden.garden.CityNavigator
import com.roxgarden.garden.GardenPlanner
import com.roxgarden.garden.GardenScreenAnalyzer
import com.roxgarden.garden.HarvestRunner
import com.roxgarden.garden.PlantCatalog
import com.roxgarden.garden.PlantConfig
import com.roxgarden.garden.PlantDef
import com.roxgarden.garden.WeatherScanner
import com.roxgarden.core.CarnivalTaskId
import com.roxgarden.core.CocMerchantGroup
import com.roxgarden.daily.CarnivalScanner
import com.roxgarden.daily.CocMissionRunner
import com.roxgarden.daily.DailyMissionRunner
import com.roxgarden.daily.EndlessTowerRunner
import com.roxgarden.daily.EtVisionDetector
import com.roxgarden.daily.GuildOrderRunner
import com.roxgarden.daily.OdinManager
import com.roxgarden.vision.RoxUiDetector

class GardenService : AccessibilityService() {

    companion object {
        // Untuk tombol DIAGNOSA di MainActivity — di device tanpa adb (cloud phone) ini
        // satu-satunya jendela ke dalam service. null = accessibility belum aktif.
        @Volatile var instance: GardenService? = null
        // Persist niat user: true selama user menghendaki bot jalan. Dipakai untuk memutuskan
        // auto-resume saat sistem membunuh proses lalu me-restart service (START_STICKY).
        const val KEY_WAS_RUNNING = "bot_was_running"
    }

    private val TAG = "GardenService"
    private var isRunning = false
    @Volatile private var isHandlingCaptcha = false
    @Volatile private var ocrInProgress = false
    // ── WEATHER SCAN flag: set true saat scan aktif, gardenLoop berhenti re-post ──
    @Volatile private var gardenPaused = false

    // Deteksi screen capture mati (MediaProjection putus) → notifikasi user untuk START ulang
    @Volatile private var captureFailStreak = 0
    @Volatile private var captureDeadNotified = false
    private val CAPTURE_DEAD_THRESHOLD = 8   // ~8× gagal beruntun (≈24s) baru anggap projection mati

    // ── WATCHDOG NAVIGASI ──────────────────────────────────────────────────
    // Karakter bisa berhenti di TENGAH map (disconnect saat pathfinding setelah pindah lokasi).
    // Kotanya benar, jadi navigasi biasa menganggap "sudah sampai" dan tidak berbuat apa-apa —
    // padahal tombol Gardening tak terlihat dan bot mengulang "tidak ada teks dikenali" selamanya.
    // Obatnya: kalau sekian lama TIDAK ADA aktivitas kebun padahal masih di dalam window gardening,
    // paksa navigasi ulang (force) supaya tombol lokasi menuntun karakter kembali ke kebun.
    private val GARDEN_STUCK_MS = 5 * 60_000L
    // State watchdog (lastGardenActivityMs) hidup di ServiceWatchdog — lihat core/ServiceWatchdog.kt
    private val watchdog: ServiceWatchdog by lazy {
        ServiceWatchdog(
            stuckThresholdMs = GARDEN_STUCK_MS,
            tag = TAG,
            setGardenPaused = { gardenPaused = it },
            removeLoopCallbacks = { handler.removeCallbacks(gardenLoop) },
            launchRecovery = { block -> jobCoordinator.gardenAuxJob = scope.launch { block() } },
            getLoopGeneration = { loopGeneration },
            bumpLoopGeneration = { ++loopGeneration },
            cancelAuxJob = { jobCoordinator.gardenAuxJob?.cancel() },
            isRunning = { isRunning },
            repostLoop = { loop, gen -> handler.post { if (isRunning && gen == loopGeneration) handler.postDelayed(loop, 5000) } },
            reloadPlantSelection = { reloadPlantSelection() },
            resolveRecoveryTarget = { stuckRecoveryTarget() },
            navigateToTarget = { target ->
                val choice = target as GardenPlanner.Choice
                cityNavigator.navigateTo(choice.plant, choice.city, force = true)
            },
            onRecoverySuccess = { target ->
                val choice = target as GardenPlanner.Choice
                currentPlantId = choice.plant.id; currentCity = choice.city
                Log.d(TAG, "WATCHDOG: navigasi ulang BERHASIL → '${choice.plant.displayName}' @ '${choice.city}'")
            },
            onRecoveryFailure = {
                Log.w(TAG, "WATCHDOG: navigasi ulang GAGAL — dicoba lagi 5 menit lagi")
            }
        )
    }

    // ── MULTI-DISPLAY (tab MuMu = display terpisah) ────────────────────────
    // Capture & gesture diarahkan ke display tempat game berada — urutan buka tab jadi tak penting.
    private val GAME_PACKAGE = "com.play.rosea"
    @Volatile private var gameDisplayId = 0

    /**
     * Context yang terikat ke DISPLAY GAME, untuk menaruh overlay (HUD, kotak region).
     *
     * Tanpa ini overlay mendarat di display 0 sementara game jalan di display lain (terukur:
     * 14 di MuMu multi-tab). Tidak ada error, tidak ada log gagal - window-nya benar-benar
     * ada, hanya di layar yang tidak dilihat siapa pun. Persis alasan refreshGameDisplay()
     * ada di sisi capture: id display game TIDAK BOLEH diasumsikan 0.
     *
     * Kalau display game belum diketahui atau tidak bisa diambil, jatuh balik ke context
     * service - overlay tetap muncul di suatu tempat, tidak hilang diam-diam.
     */
    private fun overlayContextForGameDisplay(): android.content.Context {
        refreshGameDisplay()
        if (gameDisplayId == 0) return this
        return try {
            val dm = getSystemService(DISPLAY_SERVICE) as android.hardware.display.DisplayManager
            val d = dm.getDisplay(gameDisplayId)
            if (d == null) this else createDisplayContext(d).also {
                Log.d(TAG, "overlay dipasang di display game $gameDisplayId")
            }
        } catch (t: Throwable) {
            Log.w(TAG, "createDisplayContext($gameDisplayId) gagal: ${t.message}")
            this
        }
    }
    private val screenCapturer by lazy {
        ScreenCapturer(
            context = this,
            gamePackage = GAME_PACKAGE,
            perf = perf,
            getGameDisplayId = { gameDisplayId },
            setGameDisplayId = { gameDisplayId = it },
            getScreenWidth = { screenWidth },
            getScreenHeight = { screenHeight },
            onCanonicalSize = { cw, ch, rw, rh ->
                touchDispatcher.updateFromCaptureSize(rw, rh)
                screenWidth = cw
                screenHeight = ch
            },
            isHudShowing = { botHud?.isMaskActive == true },
            floatingMaskRectFrac = { floatingControl?.maskRectFrac() },
            onStatsHud = { line -> botHud?.stats(line) },
            isWatchOverlayActive = { debugOverlay?.isWatching == true },
            suppressWatchOverlay = { debugOverlay?.suppressForCapture() },
            restoreWatchOverlay = { debugOverlay?.restoreAfterCapture() },
            takeScreenshotApi = { id, exec, cb ->
                if (Build.VERSION.SDK_INT >= 30) takeScreenshot(id, exec, cb)
            }
        )
    }

    private fun hasRoot(): Boolean = screenCapturer.hasRoot()
    private fun frameVariance(b: Bitmap): Double = screenCapturer.frameVariance(b)

    /** Cari display yang menampilkan game. Perlu flagRetrieveInteractiveWindows. */
    private fun refreshGameDisplay() {
        if (Build.VERSION.SDK_INT < 30) return
        try {
            val all = windowsOnAllDisplays
            for (i in 0 until all.size()) {
                val id = all.keyAt(i)
                val hasGame = all.valueAt(i).any { w ->
                    try { w.root?.packageName?.toString() == GAME_PACKAGE } catch (_: Throwable) { false }
                }
                if (hasGame) {
                    val changed = gameDisplayId != id
                    if (changed) Log.d(TAG, "Game ditemukan di display $id (sebelumnya $gameDisplayId)")
                    gameDisplayId = id
                    if (changed) floatingControl?.reattachIfDisplayChanged(id)
                    return
                }
            }
            Log.w(TAG, "Game '$GAME_PACKAGE' tidak ditemukan di display mana pun (game belum jalan?)")
        } catch (t: Throwable) {
            Log.w(TAG, "refreshGameDisplay error: ${t.message}")
        }
    }

    // ── MULTI-PLANT (CITY NAV) — pilihan tanaman terurut prioritas + lokasi sekarang ──
    @Volatile private var selectedPlants: List<PlantDef> = emptyList()
    @Volatile private var currentPlantId: String? = null
    @Volatile private var currentCity: String? = null
    private val handler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(Dispatchers.IO + kotlinx.coroutines.CoroutineExceptionHandler { _, t ->
        Log.e(TAG, "Uncaught coroutine exception: ${t.javaClass.simpleName}: ${t.message}", t)
    })

    // Safety stop counter
    private var consecutiveFails = 0
    private val MAX_CONSECUTIVE_FAILS = 5

    // RapidOCR
    private var ocrProcessor: OcrProcessor? = null
    private var ocrReady = false

    // OCR khusus captcha (rec model di-train sendiri untuk digit + - *)
    private var captchaOcrProcessor: OcrProcessor? = null

    // Detektor visual universal 18 elemen UI ROX (YOLO11n ONNX, ~15-25 ms CPU).
    @Volatile private var roxUiDetector: RoxUiDetector? = null

    // ── WEATHER SCAN (fitur terpisah, bisa dihapus tanpa efek ke lainnya) ──
    private val weatherScanner by lazy {
        WeatherScanner(
            ocrProvider = { ocrProcessor },
            capture = { captureScreen() },
            tap = { x, y -> performTap(x, y, "Weather") },
            swipe = { x1, y1, x2, y2, dur -> performSwipe(x1, y1, x2, y2, dur) },
            regionPx = { id, bmp -> screenAnalyzer.regionPx(id, bmp) },
            loadAsset = { path ->
                try { android.graphics.BitmapFactory.decodeStream(assets.open(path)) }
                catch (_: Throwable) { null }
            },
            savePrefs = { json ->
                getSharedPreferences("weather_data", MODE_PRIVATE).edit()
                    .putString("forecasts", json).apply()
            },
            loadPrefs = {
                getSharedPreferences("weather_data", MODE_PRIVATE).getString("forecasts", null)
            }
        )
    }
    // ── CITY NAV (fitur terpisah, bisa dihapus tanpa efek ke lainnya) ──
    private val cityNavigator by lazy {
        CityNavigator(
            capture = { captureScreen() },
            tap = { x, y -> performTap(x, y, "CityNav") },
            ocrProvider = { ocrProcessor },
            loadAsset = { path ->
                try { android.graphics.BitmapFactory.decodeStream(assets.open(path)) }
                catch (_: Throwable) { null }
            },
            tapFrac = { fx, fy -> performTap(fx * screenWidth, fy * screenHeight, "CityNav:frac") },
            swipe = { x1, y1, x2, y2, dur -> performSwipe(x1, y1, x2, y2, dur) },
            regionPx = { id, bmp -> screenAnalyzer.regionPx(id, bmp) },
            back = { performGlobalAction(GLOBAL_ACTION_BACK) },
            saveGridOrders = { raw ->
                getSharedPreferences("plant_grid_order", MODE_PRIVATE).edit()
                    .putString("orders", raw).apply()
            },
            loadGridOrders = {
                getSharedPreferences("plant_grid_order", MODE_PRIVATE).getString("orders", null)
            },
            uiDetectorProvider = { roxUiDetector }
        )
    }

    // ── DAILY MISSION (fitur terpisah, bisa dibuang) ──────────────────────
    private val dailyMissionRunner by lazy {
        DailyMissionRunner(
            capture = { captureScreen() },
            tap = { x, y -> performTap(x, y, "Daily") },
            swipe = { x1, y1, x2, y2, dur -> performSwipe(x1, y1, x2, y2, dur) },
            ocrProvider = { ocrProcessor },
            loadAsset = { path ->
                try { android.graphics.BitmapFactory.decodeStream(assets.open(path)) }
                catch (_: Throwable) { null }
            },
            hud = { text -> hud(text) },
            checkCaptcha = { shot -> captchaSolver.interceptCaptcha(shot) },
            isCaptchaActive = { isHandlingCaptcha },
            closePanels = { cityNavigator.closePanels() },
            markActivity = { markGardenActivity() },
            markRegion = { r -> debugOverlay?.markActiveRect(r) },
            uiDetectorProvider = { roxUiDetector }
        )
    }

    fun startDailyMission(maxMissions: Int, skipNav: Boolean = false) {
        jobCoordinator.startDailyMission(maxMissions, skipNav)
    }

    /**
     * Wajib dipanggil di awal tiap receiver tes adb, sebelum ada tap.
     *
     * [gameDisplayRotation] bernilai ROTATION_0 sejak service tersambung dan hanya diperbarui oleh
     * startBot(), tombol popup, dan DIAGNOSA. Broadcast tes melewati semuanya. Terjadi live
     * 2026-12-13: sesudah pasang ulang APK dengan bot OFF, tap Life (921,475) mendarat di (844,202),
     * tepat di ikon Frostbound, dan membuka halaman yang punya tombol beli diamond.
     *
     * Sengaja per broadcast, bukan di onServiceConnected: service bisa tersambung saat launcher
     * masih portrait, sehingga rotasi yang tersimpan justru salah.
     */
    private fun syncDisplayForTestBroadcast() {
        refreshGameDisplay()
        updateRealDisplaySize()
    }

    // Receiver broadcast test/ADB trigger diekstrak ke ServiceReceiverRegistry (Extract Class)
    // — action, RECEIVER_EXPORTED, dan perilaku identik 100%.
    private val receiverRegistry: ServiceReceiverRegistry by lazy {
        ServiceReceiverRegistry(
            context = this,
            onDailyMission = { max, skipNav ->
                Log.d(TAG, "DAILY MISSION dipicu manual via broadcast (max=$max skipnav=$skipNav)")
                startDailyMission(max, skipNav)
            },
            onGuildOrder = { max ->
                Log.d(TAG, "GUILD ORDER dipicu manual via broadcast (max=$max)")
                startGuildOrders(max)
            },
            onCocMission = { groupId, max ->
                val group = if (groupId != null) CocMerchantGroup.fromId(groupId) else BotConfig.load(this).cocMerchantGroup
                Log.d(TAG, "COC MISSION dipicu manual via broadcast (group=${group.id} max=$max)")
                ensureStartedForManualTask()
                startCocMission(group, max)
            },
            onEndlessTower = { target, maxDeaths, autoBuy ->
                val cfg = BotConfig.load(this)
                val t = target ?: cfg.etTargetFloor
                val md = maxDeaths ?: cfg.etMaxDeaths
                val ab = autoBuy ?: cfg.etAutoBuyKey
                Log.d(TAG, "ENDLESS TOWER dipicu manual via broadcast (target=$t maxDeaths=$md autoBuy=$ab)")
                ensureStartedForManualTask()
                startEndlessTower(t, md, ab)
            },
            onOdinTest = {
                Log.d(TAG, "ODIN BURN dipicu manual via broadcast")
                startOdinBurn()
            },
            onWeatherTest = {
                Log.d(TAG, "WEATHER scan dipicu manual via broadcast")
                gardenPaused = true
                handler.removeCallbacks(gardenLoop)
                scope.launch {
                    try {
                        reloadPlantSelection()
                        weatherScanner.scan()
                        planAndNavigate()
                    } finally {
                        gardenPaused = false
                        handler.post { handler.postDelayed(gardenLoop, 6000) }
                    }
                }
            },
            onNavTest = { plantId, cityArg ->
                reloadPlantSelection()
                gardenPaused = true
                handler.removeCallbacks(gardenLoop)
                scope.launch {
                    try {
                        if (plantId != null) {
                            val plant = PlantCatalog.byId(plantId) ?: run {
                                Log.w(TAG, "NAV_BOOST: plant '$plantId' tidak ada di katalog"); return@launch
                            }
                            val city = cityArg ?: plant.cities.firstOrNull() ?: run {
                                Log.w(TAG, "NAV_BOOST: '$plantId' tak punya kota"); return@launch
                            }
                            Log.d(TAG, "NAV_BOOST manual → '${plant.displayName}' @ '$city'")
                            if (cityNavigator.navigateTo(plant, city)) { currentPlantId = plant.id; currentCity = city }
                        } else {
                            planAndNavigate()
                        }
                    } finally {
                        gardenPaused = false
                        handler.post { handler.postDelayed(gardenLoop, 6000) }
                    }
                }
            },
            onStuckTest = {
                Log.d(TAG, "STUCK_TEST: paksa pemulihan navigasi sekarang")
                watchdog.forceStuck()
                recoverStuckNavigation(gardenLoop)
            },
            onPanelTest = {
                gardenPaused = true
                handler.removeCallbacks(gardenLoop)
                scope.launch {
                    try {
                        val ok = cityNavigator.ensureLifeMenuOpen()
                        Log.d(TAG, "PANEL_TEST hasil: ${if (ok) "panel menu SIAP (Life terlihat)" else "GAGAL buka panel menu"}")
                    } finally {
                        gardenPaused = false
                        handler.post { handler.postDelayed(gardenLoop, 6000) }
                    }
                }
            },
            syncDisplayForTestBroadcast = { syncDisplayForTestBroadcast() }
        )
    }

    // ── GUILD ORDERS (fitur terpisah, bisa dibuang) ────────────────────────
    private val guildOrderRunner by lazy {
        GuildOrderRunner(
            capture = { captureScreen() },
            tap = { x, y -> performTap(x, y, "GuildOrder") },
            ocrProvider = { ocrProcessor },
            loadAsset = { path ->
                try { android.graphics.BitmapFactory.decodeStream(assets.open(path)) }
                catch (_: Throwable) { null }
            },
            hud = { text -> hud(text) },
            closePanels = { cityNavigator.closePanels() },
            markActivity = { markGardenActivity() },
            isRunning = { isRunning }
        )
    }
    fun startGuildOrders(maxOrders: Int = 8) = jobCoordinator.startGuildOrders(maxOrders)

    // ── COC MISSION (Chamber of Commerce — fitur terpisah, bisa dibuang) ──
    private val cocMissionRunner by lazy {
        CocMissionRunner(
            capture = { captureScreen() },
            tap = { x, y -> performTap(x, y, "CoC") },
            swipe = { x1, y1, x2, y2, dur -> performSwipe(x1, y1, x2, y2, dur) },
            ocrProvider = { ocrProcessor },
            loadAsset = { path ->
                try { android.graphics.BitmapFactory.decodeStream(assets.open(path)) }
                catch (_: Throwable) { null }
            },
            hud = { text -> hud(text) },
            closePanels = { cityNavigator.closePanels() },
            markActivity = { markGardenActivity() },
            isRunning = { isRunning },
            setHudSuppressed = { hide -> botHud?.setSuppressed(hide) }
        )
    }
    fun startCocMission(
        merchantGroup: CocMerchantGroup = BotConfig.load(this).cocMerchantGroup,
        maxOrders: Int = 10
    ) = jobCoordinator.startCocMission(merchantGroup, maxOrders)

    // ── ENDLESS TOWER (fitur terpisah, bisa dibuang) ───────────────────────
    private val etVisionLock = Any()
    @Volatile private var etVisionDetector: EtVisionDetector? = null
    @Volatile private var etVisionInitAttempted = false

    private fun getOrCreateEtVisionDetector(): EtVisionDetector? {
        etVisionDetector?.let { return it }
        if (etVisionInitAttempted) return null
        return synchronized(etVisionLock) {
            etVisionDetector?.let { return@synchronized it }
            if (etVisionInitAttempted) return@synchronized null
            etVisionInitAttempted = true
            EtVisionDetector.tryCreate(this).also { etVisionDetector = it }
        }
    }

    private fun takeEtVisionDetectorForClose(): EtVisionDetector? = synchronized(etVisionLock) {
        val det = etVisionDetector
        etVisionDetector = null
        etVisionInitAttempted = false
        det
    }
    private val endlessTowerRunner by lazy {
        EndlessTowerRunner(
            capture = { captureScreen() },
            tap = { xFrac, yFrac -> performTap(xFrac * screenWidth, yFrac * screenHeight, "ET") },
            swipe = { x1, y1, x2, y2, dur ->
                performSwipe(x1 * screenWidth, y1 * screenHeight, x2 * screenWidth, y2 * screenHeight, dur)
            },
            touchDown = { xFrac, yFrac ->
                touchDispatcher.performTouchDown(xFrac * screenWidth, yFrac * screenHeight)
            },
            touchMove = { xFrac, yFrac ->
                touchDispatcher.performTouchMove(xFrac * screenWidth, yFrac * screenHeight)
            },
            touchUp = { touchDispatcher.performTouchUp() },
            ocrProvider = { ocrProcessor },
            hud = { text -> hud(text) },
            closePanels = { cityNavigator.closePanels() },
            markActivity = { markGardenActivity() },
            ensureAutoFightOn = { odinManager.ensureAutoFightOn() },
            ensureAutoFightOff = { odinManager.ensureAutoFightOff() },
            visionDetector = { getOrCreateEtVisionDetector() },
            isRunning = { isRunning }
        )
    }
    fun startEndlessTower(
        targetFloor: Int = BotConfig.load(this).etTargetFloor,
        maxDeaths: Int = BotConfig.load(this).etMaxDeaths,
        autoBuyKey: Boolean = BotConfig.load(this).etAutoBuyKey
    ) = jobCoordinator.startEndlessTower(targetFloor, maxDeaths, autoBuyKey)

    // ── ODIN CHECK & BURN (fitur terpisah, bisa dibuang) ──────────────────
    private val odinManager by lazy {
        OdinManager(
            capture = { captureScreen() },
            tap = { x, y -> performTap(x, y, "Odin") },
            ocrProvider = { ocrProcessor },
            loadAsset = { path ->
                try { android.graphics.BitmapFactory.decodeStream(assets.open(path)) }
                catch (_: Throwable) { null }
            },
            hud = { text -> hud(text) },
            checkCaptcha = { shot -> captchaSolver.interceptCaptcha(shot) },
            isCaptchaActive = { isHandlingCaptcha },
            closePanels = { cityNavigator.closePanels() },
            markActivity = { markGardenActivity() },
            setFloatingPassThrough = { pass -> floatingControl?.setTouchPassThrough(pass) },
            uiDetectorProvider = { roxUiDetector }
        )
    }

    /**
     * Jalankan pembakaran Odin ke monster (Recommended Training Points).
     * Mengikuti kontrak pause/resume yang sama dengan startDailyMission().
     */
    private val carnivalScanner by lazy {
        CarnivalScanner(
            capture = { captureScreen() },
            tap = { x, y -> performTap(x, y, "Carnival") },
            ocrProvider = { ocrProcessor },
            loadAsset = { path ->
                try { android.graphics.BitmapFactory.decodeStream(assets.open(path)) }
                catch (_: Throwable) { null }
            },
            hud = { text -> hud(text) },
            closePanels = { cityNavigator.closePanels() },
            uiDetectorProvider = { roxUiDetector }
        )
    }

    private val orchestrator: BotOrchestrator by lazy {
        BotOrchestrator(
            loadSettings = { BotConfig.load(this) },
            readTopLeftHud = {
                val res = odinManager.readTopLeftHud()
                res.odin?.let {
                    jobCoordinator.lastHudOdin = it
                    jobCoordinator.lastHudOdinMs = System.currentTimeMillis()
                }
                res.stamina?.let {
                    jobCoordinator.lastReadStamina = it.first
                    jobCoordinator.lastReadStaminaMax = it.second
                }
                res
            },
            readStaminaFromProfile = {
                val s = odinManager.readStaminaFromProfile()
                if (s != null) {
                    jobCoordinator.lastReadStamina = s.first
                    jobCoordinator.lastReadStaminaMax = s.second
                }
                s
            },
            scanCarnival = { force -> carnivalScanner.scan(force) },
            isOdinBurnInCooldown = { System.currentTimeMillis() < jobCoordinator.odinBurnCooldownUntilMs },
            isInGardenWindow = { screenAnalyzer.shouldGardenNow() },
            millisUntilNextGardenWindow = { screenAnalyzer.millisUntilNextWindow() },
            isHuntInCooldown = { System.currentTimeMillis() < jobCoordinator.huntCooldownUntilMs },
            isGuildOrdersInCooldown = { System.currentTimeMillis() < jobCoordinator.guildOrderCooldownUntilMs },
            isDailyMissionInCooldown = { System.currentTimeMillis() < jobCoordinator.dailyMissionCooldownUntilMs },
            isCocInCooldown = { System.currentTimeMillis() < jobCoordinator.cocCooldownUntilMs },
            isGuildOrdersDoneToday = { dayKey -> BotConfig.isGuildOrdersDoneToday(this, dayKey) },
            isDailyMissionDoneToday = { dayKey -> BotConfig.isDailyMissionDoneToday(this, dayKey) },
            isCocDoneToday = { dayKey -> BotConfig.isCocDoneToday(this, dayKey) },
            onTaskConfirmedDoneToday = { taskId, dayKey ->
                when (taskId) {
                    CarnivalTaskId.GUILD_ORDERS -> BotConfig.markGuildOrdersDoneToday(this, dayKey)
                    CarnivalTaskId.MISSION_BOARD -> BotConfig.markDailyMissionDoneToday(this, dayKey)
                    CarnivalTaskId.CHAMBER_OF_COMMERCE -> BotConfig.markCocDoneToday(this, dayKey)
                }
            },
            hud = { text -> hud(text) },
            onPhaseChanged = { floatingControl?.refreshState() }
        )
    }
    private val captchaSolver: CaptchaSolver by lazy {
        CaptchaSolver(
            context = this,
            scope = scope,
            handler = handler,
            isRunning = { isRunning },
            isOcrReady = { ocrReady },
            ocrProcessorProvider = { ocrProcessor },
            captchaOcrProvider = { captchaOcrProcessor },
            getLoopGeneration = { loopGeneration },
            getScreenWidth = { screenWidth },
            getScreenHeight = { screenHeight },
            getCaptchaStatusHint = { captchaStatusHint },
            captureScreen = { captureScreen() },
            performTap = { x, y, src -> performTap(x, y, src) },
            regionPx = { id, bmp -> screenAnalyzer.regionPx(id, bmp) },
            ocrRegion = { proc, bmp, id -> screenAnalyzer.ocrRegion(proc, bmp, id) },
            ocrGardeningArea = { proc, bmp -> screenAnalyzer.ocrGardeningArea(proc, bmp) },
            findTemplateNear = { s, t, c, r, th, lbl -> screenAnalyzer.findTemplateNear(s, t, c, r, th, lbl) },
            onInterceptTriggered = {
                loopGeneration++
                jobCoordinator.gardenAuxJob?.cancel()
                jobCoordinator.gardenAuxJob = null
                isHandlingCaptcha = true
                handler.removeCallbacks(gardenLoop)
            },
            onHud = { text -> hud(text) },
            onIncrementFail = { consecutiveFails++ },
            onResetFail = { consecutiveFails = 0 },
            onResumeAfterDelay = { ms -> resumeAfterDelay(ms) },
            onResumeAfterDelayOrStop = { ms -> resumeAfterDelayOrStop(ms) }
        )
    }
    @Volatile private var loopGeneration: Long = 0L
    private val jobCoordinator: ActivityJobCoordinator by lazy {
        ActivityJobCoordinator(
            service = this,
            scope = scope,
            handler = handler,
            dailyMissionRunner = dailyMissionRunner,
            guildOrderRunner = guildOrderRunner,
            cocMissionRunner = cocMissionRunner,
            endlessTowerRunner = endlessTowerRunner,
            odinManager = odinManager,
            carnivalScanner = carnivalScanner,
            orchestrator = orchestrator,
            captchaSolver = captchaSolver,
            screenAnalyzer = screenAnalyzer,
            weatherScanner = weatherScanner,
            floatingControl = { floatingControl },
            isRunning = { isRunning },
            isHandlingCaptcha = { isHandlingCaptcha },
            setHandlingCaptcha = { isHandlingCaptcha = it },
            isGardenPaused = { gardenPaused },
            setGardenPaused = { gardenPaused = it },
            isOcrInProgress = { ocrInProgress },
            setOcrInProgress = { ocrInProgress = it },
            getLoopGeneration = { loopGeneration },
            bumpLoopGeneration = { ++loopGeneration },
            gardenLoop = { gardenLoop },
            markGardenActivity = { markGardenActivity() },
            hud = { text -> hud(text) },
            reloadPlantSelection = { reloadPlantSelection() },
            planAndNavigate = { allowFallback -> planAndNavigate(allowFallback) },
            cityNavigator = { cityNavigator },
            getCurrentCity = { currentCity },
            setCurrentCity = { currentCity = it },
            getCurrentPlantId = { currentPlantId },
            setCurrentPlantId = { currentPlantId = it }
        )
    }

    private fun cancelAllActiveWork(
        cancelOrchestrator: Boolean = true,
        cancelDaily: Boolean = true,
        cancelOdin: Boolean = true,
        cancelHunt: Boolean = true,
        cancelGuildOrder: Boolean = true,
        cancelCoc: Boolean = true,
        cancelEndlessTower: Boolean = true
    ) = jobCoordinator.cancelAllActiveWork(cancelOrchestrator, cancelDaily, cancelOdin, cancelHunt, cancelGuildOrder, cancelCoc, cancelEndlessTower)

    fun startOdinBurn(
        staminaDeficit: Int? = null,
        monsterSlotIndex: Int = BotConfig.load(this).monsterSlotIndex
    ) = jobCoordinator.startOdinBurn(staminaDeficit, monsterSlotIndex)

    private fun launchOrchestratorDecide(isAlreadyAtGarden: Boolean = false) =
        jobCoordinator.launchOrchestratorDecide(isAlreadyAtGarden)

    // ──────────────────────────────────────────────────────────────────────

    // Hint angka dari teks popup captcha (dibaca dari area status yang lebih luas)
    private var captchaStatusHint: String = ""

    // Debug overlay
    private var debugOverlay: DebugOverlayManager? = null

    // Ukuran layar kanonik (default 1280×720, diperbarui oleh ScreenCapturer)
    private var screenWidth = 1280
    private var screenHeight = 720

    private fun updateRealDisplaySize() = touchDispatcher.updateRealDisplaySize()

    // ── HUD STATUS LIVE & FLOATING POPUP (gaya Macrorify) ──────────────────
    @Volatile private var botHud: BotHud? = null
    @Volatile private var floatingControl: FloatingControlManager? = null
    @Volatile private var lastGameEventDisplayCheckMs = 0L
    @Volatile private var lastHudText = ""
    private val tapTracker by lazy { TapTracker(this) }
    private val rootTouch = RootTouchInjector()
    private val touchDispatcher by lazy {
        TouchDispatcher(
            context = this,
            scope = scope,
            handler = handler,
            rootTouch = rootTouch,
            tapTracker = tapTracker,
            hasRoot = { hasRoot() },
            gameDisplayId = { gameDisplayId },
            screenWidth = { screenWidth },
            screenHeight = { screenHeight },
            lastHudText = { lastHudText },
            onFlashTap = { fx, fy -> botHud?.flashTap(fx, fy) },
            onHud = { text -> hud(text) },
            dispatchGesture = { desc, cb, h -> dispatchGesture(desc, cb, h) }
        )
    }
    @Volatile private var silentNavFailStreak = 0

    /** Update baris status HUD + log. Aman dipanggil dari thread mana pun. */
    private fun hud(text: String) {
        lastHudText = text
        botHud?.status(text)
    }

    // â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€
    // LIFECYCLE
    // â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.d(TAG, "GardenService connected")
        debugOverlay = DebugOverlayManager(this) { overlayContextForGameDisplay() }
        // ── DAILY MISSION (removable): daftarkan region fitur ini ke overlay debug ──
        debugOverlay?.registerRegions(
            dailyMissionRunner.debugRegions().mapIndexed { i, (id, label, r) ->
                // Warna dipisah per region supaya kotak yang bertumpang tindih (Fly Wing dan
                // tombol interaksi hanya beda ~20px) masih bisa dibedakan sekilas.
                val palette = intArrayOf(
                    Color.argb(220, 255, 90, 90), Color.argb(220, 90, 200, 255),
                    Color.argb(220, 120, 255, 120), Color.argb(220, 255, 220, 80),
                    Color.argb(220, 255, 130, 255), Color.argb(220, 130, 255, 230),
                    Color.argb(220, 255, 170, 60)
                )
                DebugOverlayManager.Region(id, label, palette[i % palette.size],
                    r[0], r[1], r[2], r[3])
            }
        )
        botHud = BotHud(this) { overlayContextForGameDisplay() }
        floatingControl = FloatingControlManager(
            context = this,
            overlayContext = { overlayContextForGameDisplay() },
            isRunning = { isRunning },
            isHudShowing = { botHud?.isShowing == true },
            isWatchShowing = { debugOverlay?.isWatching == true },
            isDebugShowing = { debugOverlay?.isShowing == true },
            onStart = {
                startBot(MainActivity.mediaProjectionIntent)
                getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE)
                    .edit().putBoolean(KEY_WAS_RUNNING, true).apply()
            },
            onStop = { stopBot() },
            onRunDaily = { triggerDailyFromFloating() },
            onRunGuildOrder = { triggerGuildOrderFromFloating() },
            onRunCoc = { triggerCocFromFloating() },
            onRunEndlessTower = { triggerEndlessTowerFromFloating() },
            onToggleHud = { botHud?.toggle(); floatingControl?.refreshState() },
            onToggleWatch = { debugOverlay?.toggleWatch(); floatingControl?.refreshState() },
            onToggleDebug = { debugOverlay?.toggle(); floatingControl?.refreshState() },
            onOpenApp = {
                try {
                    startActivity(Intent(this, MainActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                    })
                } catch (t: Throwable) {
                    Log.w(TAG, "gagal buka MainActivity dari popup: ${t.message}")
                }
            },
            currentPhase = { orchestrator.phase.badge }
        )
        // Tampilkan bubble melayang begitu service tersambung agar user langsung bisa
        // mengontrol bot dari atas layar game (gaya Macrorify) tanpa bolak-balik app.
        handler.postDelayed({ floatingControl?.show() }, 1200)
        initOcr()
        // Service connect tapi bot tidak running = habis boot emulator / reinstall / proses mati.
        // Loop & MediaProjection tak bisa auto-resume → beri tahu user (delay 15s: kalau user
        // memang lagi menekan START, isRunning sudah true dan notifikasi batal).
        handler.postDelayed({
            if (!isRunning) {
                Log.w(TAG, "Service connected tapi bot tidak running → notifikasi user")
                postAlert(
                    "⚠️ Bot tidak jalan",
                    "Service hidup tapi bot belum di-START (habis restart emulator?).",
                    "Emulator/app baru saja restart — bot tidak bisa lanjut otomatis karena izin " +
                    "screen capture hilang. Buka RoxGarden lalu tekan START GARDENING."
                )
            }
        }, 15000)
        // Semua receiver test/ADB trigger diregistrasi lewat ServiceReceiverRegistry
        // (Extract Class) — urutan, action, dan RECEIVER_EXPORTED identik.
        receiverRegistry.registerAll()
    }

    private fun initOcr() {
        scope.launch {
            try {
                Log.d(TAG, "Initializing RapidOCR...")
                val mm = ModelManager(applicationContext)
                val modelFiles = mm.ensureModels()
                // Set enabled = true hanya saat mengumpulkan crop OCR baru untuk training.
                val cropCollector = OcrCropCollector.forAndroid(applicationContext, CropCollectorConfig(enabled = false))
                val baseOcr = OcrProcessor(
                    context = applicationContext,
                    modelFiles = modelFiles,
                    useAngleClassification = false,
                    cropCollector = cropCollector,
                    buildCharacters = false
                )
                ocrProcessor = baseOcr
                // OCR khusus captcha — berbagi sesi det+cls dari OCR utama (hemat RAM ~20-40 MB),
                // hanya memuat rec.onnx + dict.txt khusus captcha.
                try {
                    val capFiles = mm.ensureCaptchaModels(modelFiles)
                    if (capFiles != null) {
                        captchaOcrProcessor = baseOcr.createWithSharedDetCls(capFiles)
                        Log.d(TAG, "Captcha OCR ready (rec=${capFiles.version}, shared det+cls)")
                    } else {
                        Log.w(TAG, "Captcha OCR model tidak ada, pakai OCR umum")
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Captcha OCR init gagal: ${e.message}")
                }
                ocrReady = true
                if (roxUiDetector == null) {
                    roxUiDetector = RoxUiDetector.tryCreate(applicationContext)
                }
                val (savedCrops, maxCrops) = cropCollector.stats()
                Log.d(TAG, "RapidOCR ready (ver=${modelFiles.version}, lowConfCrops=$savedCrops/$maxCrops, uiDetector=${roxUiDetector != null})")
            } catch (e: Exception) {
                Log.e(TAG, "OCR init gagal: ${e.message}")
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // intent null = service di-restart sistem (START_STICKY) setelah proses dibunuh.
        // DULU buntu (MediaProjection mati bersama proses → wajib START manual). SEKARANG capture
        // pakai root screencap / screenshot API yang tak butuh izin ulang → bot bangkit sendiri.
        if (intent == null) {
            Log.w(TAG, "Service di-restart sistem (proses sempat mati)")
            startForeground(1, buildNotification())
            val wasRunning = getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_WAS_RUNNING, false)
            if (wasRunning) {
                // Delay: beri waktu accessibility rebind + OCR init sebelum loop pertama.
                Log.w(TAG, "Bot sedang running sebelum dibunuh → auto-resume dalam 8 detik")
                handler.postDelayed({
                    if (!isRunning) {
                        startBot(null)
                        notifyAutoResumed()
                    }
                }, 8000)
            } else {
                Log.d(TAG, "Bot tidak sedang running sebelum mati — tidak auto-resume")
            }
            return START_STICKY
        }
        when (intent.action) {
            "START" -> {
                startBot(intent.getParcelableExtra("projection_data"))
                getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE)
                    .edit().putBoolean(KEY_WAS_RUNNING, true).apply()
            }
            "STOP" -> stopBot()
            "DEBUG" -> {
                debugOverlay?.toggle()
                floatingControl?.refreshState()
                Log.d(TAG, "Debug overlay: ${if (debugOverlay?.isShowing == true) "ON" else "OFF"}")
            }
            "WATCH" -> {
                debugOverlay?.toggleWatch()
                floatingControl?.refreshState()
                Log.d(TAG, "Watch overlay: ${if (debugOverlay?.isWatching == true) "ON" else "OFF"}")
            }
            "HUD" -> {
                botHud?.toggle()
                floatingControl?.refreshState()
            }
            "FLOATING" -> floatingControl?.toggle()
            "FLOATING_SHOW" -> floatingControl?.show()
            "DEBUG_LOG" -> debugOverlay?.logAll()
        }
        return START_STICKY
    }

    /** Hentikan bot sepenuhnya. Bubble melayang SENGAJA dibiarkan tampil agar bisa START lagi dari game. */
    private fun stopBot() {
        getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_WAS_RUNNING, false).apply()
        isRunning = false
        isHandlingCaptcha = false
        gardenPaused = false
        consecutiveFails = 0
        cancelAllActiveWork()
        orchestrator.setPhase(BotPhase.IDLE)
        carnivalScanner.invalidateCache()
        jobCoordinator.resetSessionState(resetOdinDrain = true)
        silentNavFailStreak = 0
        rootTouch.close()
        handler.removeCallbacks(gardenLoop)
        debugOverlay?.hide()
        botHud?.hide()
        screenCapturer.releaseMediaProjection()
        val capOcr = captchaOcrProcessor
        val baseOcr = ocrProcessor
        val uiDet = roxUiDetector
        val etDet = takeEtVisionDetectorForClose()
        ocrProcessor = null; captchaOcrProcessor = null; roxUiDetector = null; ocrReady = false
        if (capOcr != null || baseOcr != null || uiDet != null || etDet != null) {
            CoroutineScope(Dispatchers.IO).launch {
                // Tutup peminjam sesi (captcha) dulu, baru pemilik (base) dan UI detector.
                // close() menunggu OrtSession.run() yang masih berjalan via writeLock tanpa memblokir main thread.
                runCatching { capOcr?.close() }
                runCatching { baseOcr?.close() }
                runCatching { uiDet?.close() }
                runCatching { etDet?.close() }
            }
        }
        stopForeground(true)
        floatingControl?.refreshState()
        Log.d(TAG, "Stopped")
    }

    /** Jalankan Daily Mission langsung dari tombol popup melayang (tanpa perlu START gardening dulu). */
    private fun ensureStartedForManualTask() {
        if (!isRunning) {
            startForeground(1, buildNotification())
            botHud?.show()
            refreshGameDisplay()
            updateRealDisplaySize()
            isRunning = true
            isHandlingCaptcha = false
            consecutiveFails = 0
            captureFailStreak = 0
            markGardenActivity()
            if (!ocrReady) initOcr()
            reloadPlantSelection()
            floatingControl?.refreshState()
        }
    }

    private fun triggerDailyFromFloating() {
        ensureStartedForManualTask()
        startDailyMission(10)
    }

    private fun triggerGuildOrderFromFloating() {
        ensureStartedForManualTask()
        startGuildOrders(8)
    }

    private fun triggerCocFromFloating() {
        ensureStartedForManualTask()
        startCocMission()
    }

    private fun triggerEndlessTowerFromFloating() {
        ensureStartedForManualTask()
        startEndlessTower()
    }

    /** Nyalakan bot — dipakai START manual dan auto-resume setelah proses dibunuh sistem. */
    private fun startBot(projectionData: Intent?) {
        startForeground(1, buildNotification())
        botHud?.show()
        floatingControl?.show()
        floatingControl?.refreshState()
        hud("▶ bot mulai")
        if (projectionData != null) setupMediaProjection(projectionData)
        else Log.d(TAG, "projection_data null — pakai root/screenshot API")
        refreshGameDisplay()   // cari display tempat game (multi-tab MuMu)
        updateRealDisplaySize()   // ukuran asli display → pemetaan tap kanonik→real

        cancelAllActiveWork()
        isRunning = true
        isHandlingCaptcha = false
        consecutiveFails = 0
        captureFailStreak = 0
        jobCoordinator.resetSessionState(resetOdinDrain = false)
        silentNavFailStreak = 0
        markGardenActivity()   // mulai hitungan watchdog dari sekarang
        captureDeadNotified = false
        getSystemService(NotificationManager::class.java).cancel(2)   // bersihkan alert lama
        if (!ocrReady) initOcr()

        // MULTI-PLANT: muat pilihan tanaman & turunkan kota yang perlu di-scan
        reloadPlantSelection()

        // ── DAILY MISSION: cek otomatis saat START (permintaan user) ──────────
        // Bot memeriksa sendiri centang di ikon Mission Board, jadi tidak ada tombol manual
        // yang harus diingat — penting karena target sebenarnya cloud phone tanpa adb.
        //
        // Dijalankan SEBELUM garden loop, dan startDailyMission() sendiri yang memegang
        // kontrak pause/resume: begitu misi selesai ia mengembalikan gardenPaused=false,
        // menavigasikan karakter balik ke kebun, lalu menjadwalkan gardenLoop. Jadi cabang
        // "belum selesai" TIDAK memposting loop di sini — kalau keduanya memposting, akan
        // ada dua rantai loop berjalan bersamaan.
        jobCoordinator.botStartJob = scope.launch {
            // Tunggu sebentar sampai OCR siap sebelum membaca angka Odin / cek Daily.
            val ocrWaitStart = System.currentTimeMillis()
            while (!ocrReady && System.currentTimeMillis() - ocrWaitStart < 6000L) {
                kotlinx.coroutines.delay(200)
            }
            if (!isRunning) return@launch

            // Beri jeda singkat supaya panel popup melayang selesai menutup & frame bersih.
            kotlinx.coroutines.delay(600)
            if (!isRunning) return@launch

            handler.post {
                if (isRunning) launchOrchestratorDecide(isAlreadyAtGarden = false)
            }
        }
    }

    // ── MULTI-PLANT helpers ────────────────────────────────────────────────
    private fun reloadPlantSelection() {
        var sel = PlantConfig.getSelected(this)
        if (sel.isEmpty() && PlantCatalog.ALL.isNotEmpty()) {
            sel = listOf(PlantCatalog.ALL.first())   // fallback: tanaman pertama katalog (cactus)
            Log.d(TAG, "MULTI-PLANT: belum ada pilihan, fallback ke '${sel.first().displayName}'")
        }
        selectedPlants = sel
        val cities = PlantConfig.citiesFor(sel)
        if (cities.isNotEmpty()) weatherScanner.targetCities = cities
        Log.d(TAG, "MULTI-PLANT: ${sel.size} tanaman [${sel.joinToString(", ") { it.displayName }}], scan kota: ${cities.joinToString(", ")}")
    }

    // ── WATCHDOG NAVIGASI ──────────────────────────────────────────────────

    private fun markGardenActivity() { watchdog.markActivity() }

    private fun gardenStuckTooLong(): Boolean = watchdog.isStuckTooLong()

    /** Ke mana harus kembali saat nyangkut: rencana boost → kota tempat berdiri → lokasi terakhir → prioritas tertinggi. */
    private suspend fun stuckRecoveryTarget(): GardenPlanner.Choice? {
        GardenPlanner.choose(selectedPlants, weatherScanner.currentSlots())?.let { return it }
        // Tanpa boost, JANGAN pindah kota tanpa alasan. Kalau kota tempat karakter berdiri sekarang
        // memang menumbuhkan salah satu tanaman terpilih, cukup kembali ke kebun di kota itu —
        // teleport lintas kota cuma membuang waktu (pernah: nyangkut di Sograt, malah dikirim ke Morroc).
        val here = cityNavigator.detectCurrentCity(PlantConfig.citiesFor(selectedPlants))
        if (here != null) {
            selectedPlants.firstOrNull { here in it.cities }?.let { return GardenPlanner.Choice(it, here) }
        }
        val pid = currentPlantId; val city = currentCity
        if (pid != null && city != null) {
            PlantCatalog.byId(pid)?.let { return GardenPlanner.Choice(it, city) }
        }
        val plant = selectedPlants.firstOrNull() ?: return null
        val fallbackCity = plant.cities.firstOrNull() ?: return null
        return GardenPlanner.Choice(plant, fallbackCity)
    }

    private fun recoverStuckNavigation(loop: Runnable) {
        watchdog.recoverStuckNavigation(loop)
    }

    /** Pilih (plant,city) by prioritas; navigasi kalau beda dari lokasi sekarang. Return true kalau benar-benar pindah. */
    private suspend fun planAndNavigate(allowFallback: Boolean = false): Boolean {
        val choice = if (allowFallback) {
            GardenPlanner.chooseOrFallback(
                selectedPlants,
                weatherScanner.currentSlots(),
                weatherScanner.nextBoostTimes()
            )
        } else {
            GardenPlanner.choose(selectedPlants, weatherScanner.currentSlots())
        } ?: run {
            Log.d(TAG, "planAndNavigate: tidak ada boost — tetap di tempat"); return false
        }
        if (choice.plant.id == currentPlantId && choice.city == currentCity) {
            Log.d(TAG, "planAndNavigate: '${choice.plant.displayName}' @ '${choice.city}' = lokasi sekarang, tidak pindah")
            return false
        }
        Log.d(TAG, "planAndNavigate: pindah ke '${choice.plant.displayName}' @ '${choice.city}'")
        hud("🗺 navigasi: ${choice.plant.displayName} @ ${choice.city}")
        // navigateTo hanya true kalau teleport TERVERIFIKASI (nama kota terbaca di layar).
        // Kalau gagal, current TIDAK di-update → siklus berikutnya coba lagi (bukan stuck).
        val ok = cityNavigator.navigateTo(choice.plant, choice.city)
        if (ok) {
            currentPlantId = choice.plant.id; currentCity = choice.city
            silentNavFailStreak = 0
        } else {
            Log.w(TAG, "planAndNavigate: navigasi GAGAL — current tidak diubah, akan dicoba lagi nanti")
            currentPlantId = null; currentCity = null
            // Di mode non-root, navigasi gagal berulang padahal game berjalan sering menandakan
            // stuck pointer MuMu (DeviceId -1) yang menolak tap diam-diam tanpa callback cancel.
            if (!(hasRoot() && gameDisplayId == 0 && rootTouch.isReady())) {
                silentNavFailStreak++
                if (silentNavFailStreak >= 2) {
                    Log.e(TAG, "Navigasi gagal ${silentNavFailStreak}× berturut-turut di mode non-root — kemungkinan stuck pointer MuMu (DeviceId -1)")
                    hud("⚠ tap tak merespons (stuck MuMu? restart emulator)")
                    tapTracker.recordWarning("nav gagal ${silentNavFailStreak}x — diduga stuck pointer MuMu (DeviceId -1)")
                }
            }
        }
        return ok
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Kalau user berpindah ke tab game di MuMu multi-display, pindahkan bubble melayang
        // otomatis ke display game (dibatasi tiap 3 detik supaya ringan).
        if (floatingControl?.isShowing == true && event?.packageName?.toString() == GAME_PACKAGE) {
            val now = System.currentTimeMillis()
            if (now - lastGameEventDisplayCheckMs > 3000L) {
                lastGameEventDisplayCheckMs = now
                refreshGameDisplay()
            }
        }
    }
    override fun onInterrupt() {
        Log.w(TAG, "onInterrupt — accessibility service interrupted by system")
        isRunning = false
        floatingControl?.refreshState()
    }

    override fun onDestroy() {
        instance = null
        Log.w(TAG, "onDestroy — service destroyed")
        floatingControl?.hide()
        debugOverlay?.hide()
        botHud?.hide()
        receiverRegistry.unregisterAll()
        // Shell root persisten hidup selama service — tanpa ini prosesnya menggantung setelah
        // service mati (dan `su` yatim tetap memegang fd).
        screenCapturer.destroy()
        rootTouch.close()
        val capOcr = captchaOcrProcessor
        val baseOcr = ocrProcessor
        val uiDet = roxUiDetector
        val etDet = takeEtVisionDetectorForClose()
        ocrProcessor = null; captchaOcrProcessor = null; roxUiDetector = null; ocrReady = false
        if (capOcr != null || baseOcr != null || uiDet != null || etDet != null) {
            CoroutineScope(Dispatchers.IO).launch {
                runCatching { capOcr?.close() }
                runCatching { baseOcr?.close() }
                runCatching { uiDet?.close() }
                runCatching { etDet?.close() }
            }
        }
        super.onDestroy()
    }

    private fun setupMediaProjection(data: Intent) = screenCapturer.setupMediaProjection(data)

    // Notifikasi (foreground, alert, capture mati, auto-resume) dipindah ke
    // ServiceNotificationHelper (Extract Class) — teks & ID tidak berubah.
    private val notificationHelper by lazy { ServiceNotificationHelper(this) }

    private fun buildNotification(): Notification = notificationHelper.buildNotification()

    private fun postAlert(title: String, text: String, bigText: String) =
        notificationHelper.postAlert(title, text, bigText)

    // Screen capture mati (projection putus) padahal loop masih jalan.
    private fun notifyCaptureDead() = notificationHelper.notifyCaptureDead(captureFailStreak)

    private fun notifyAutoResumed() = notificationHelper.notifyAutoResumed()

    // Instrumentasi timing — sebelum ini tidak ada satu pun pengukuran di kode, jadi semua
    // konstanta delay adalah tebakan. Dibaca lewat HUD (baris bawah) & dialog DIAGNOSA.
    val perf = PerfStats()

    /**
     * DIAGNOSA untuk device tanpa adb (cloud phone) — jalankan semua pengecekan yang biasanya
     * kubaca dari logcat, kembalikan sebagai teks untuk ditampilkan di layar.
     */
    fun runDiagnostics(cb: (String) -> Unit) {
        scope.launch {
            val sb = StringBuilder()
            sb.appendLine("Android API: ${Build.VERSION.SDK_INT} (${Build.VERSION.RELEASE})")
            sb.appendLine("Accessibility: AKTIF (service jalan)")
            sb.appendLine("Bot running: ${if (isRunning) "YA" else "TIDAK — tekan START"}")
            val root = hasRoot()
            sb.appendLine("Root: ${if (root) "ADA" else "TIDAK ADA"}")

            refreshGameDisplay()
            updateRealDisplaySize()
            sb.appendLine("Display game: id=$gameDisplayId, asli ${touchDispatcher.realScreenWidth.toInt()}×${touchDispatcher.realScreenHeight.toInt()}")

            val bmp = captureScreen()
            var captureSource = ""
            var captureWidth = 0
            var captureHeight = 0
            var captureVariance = 0.0
            var ocrReadyForReport = false
            var ocrText = ""
            if (bmp != null) {
                captureVariance = frameVariance(bmp)
                captureSource = screenCapturer.lastCaptureSource
                captureWidth = bmp.width
                captureHeight = bmp.height
                val ocr = ocrProcessor
                if (ocr == null) {
                    ocrReadyForReport = false
                } else {
                    ocrReadyForReport = true
                    ocrText = try {
                        ocr.processImage(bmp, includeAllConfidenceScores = true)
                            .texts.take(12).joinToString(" | ")
                    } catch (t: Throwable) { "ERROR: ${t.message}" }
                }
                bmp.recycle()
            }
            val report = ServiceDiagnostics.formatReport(
                ServiceDiagnostics.DiagnosticsSnapshot(
                    sdkInt = Build.VERSION.SDK_INT,
                    release = Build.VERSION.RELEASE,
                    botRunning = isRunning,
                    root = root,
                    gameDisplayId = gameDisplayId,
                    realScreenWidth = touchDispatcher.realScreenWidth.toInt(),
                    realScreenHeight = touchDispatcher.realScreenHeight.toInt(),
                    captureOk = bmp != null,
                    captureSource = captureSource,
                    captureWidth = captureWidth,
                    captureHeight = captureHeight,
                    captureVariance = captureVariance,
                    ocrReady = ocrReadyForReport,
                    ocrText = ocrText,
                    mode = screenAnalyzer.currentMode().toString(),
                    inGardeningWindow = screenAnalyzer.shouldGardenNow(),
                    phaseBadge = orchestrator.phase.badge,
                    configSummary = BotConfig.summary(BotConfig.load(this@GardenService)),
                    carnivalSummary = carnivalScanner.lastSummary(),
                    rootShellOpen = screenCapturer.isRootShellOpen,
                    tapPathSummary = rootTouch.statusSummary(root, gameDisplayId),
                    timingReport = perf.report(),
                    pickupReportLine = harvestRunner.pickupReportLine(),
                    auditReport = perf.countersReport()
                )
            )
            cb(report + tapTracker.recentReport(15))
        }
    }

    private fun captureScreen(): Bitmap? = screenCapturer.captureScreen()

    private fun captureScreenRaw(): Bitmap? = screenCapturer.captureScreenRaw()

    // â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€
    // MAIN LOOP â€" flow mirip Python
    // â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€

    private val harvestRunner: HarvestRunner by lazy {
        HarvestRunner(
            context = this,
            scope = scope,
            handler = handler,
            perf = perf,
            orchestrator = orchestrator,
            carnivalScanner = carnivalScanner,
            weatherScanner = weatherScanner,
            cityNavigator = cityNavigator,
            screenAnalyzer = screenAnalyzer,
            captchaSolver = captchaSolver,
            isRunning = { isRunning },
            isHandlingCaptcha = { isHandlingCaptcha },
            setHandlingCaptcha = { isHandlingCaptcha = it },
            isGardenPaused = { gardenPaused },
            setGardenPaused = { gardenPaused = it },
            isOcrReady = { ocrReady && ocrProcessor != null },
            isOcrInProgress = { ocrInProgress },
            setOcrInProgress = { ocrInProgress = it },
            isDebugOverlayShowing = { debugOverlay?.isShowing == true },
            getLoopGeneration = { loopGeneration },
            setAuxJob = { jobCoordinator.gardenAuxJob = it },
            cancelAuxJob = { jobCoordinator.gardenAuxJob?.cancel(); jobCoordinator.gardenAuxJob = null },
            getCaptureFailStreak = { captureFailStreak },
            setCaptureFailStreak = { captureFailStreak = it },
            isCaptureDeadNotified = { captureDeadNotified },
            setCaptureDeadNotified = { captureDeadNotified = it },
            onNotifyCaptureDead = { notifyCaptureDead() },
            getLastReadStamina = { jobCoordinator.lastReadStamina },
            getHuntCooldownUntilMs = { jobCoordinator.huntCooldownUntilMs },
            isOdinDrainPending = { jobCoordinator.odinDrainPending },
            onResetConsecutiveFails = { consecutiveFails = 0 },
            onMarkGardenActivity = { markGardenActivity() },
            isGardenStuckTooLong = { gardenStuckTooLong() },
            onRecoverStuckNavigation = { loop -> recoverStuckNavigation(loop) },
            onLaunchOrchestratorDecide = { atGarden -> launchOrchestratorDecide(isAlreadyAtGarden = atGarden) },
            onReloadPlantSelection = { reloadPlantSelection() },
            onPlanAndNavigate = { planAndNavigate() },
            captureScreen = { captureScreen() },
            performTap = { x, y, src -> performTap(x, y, src) },
            onHud = { text -> hud(text) }
        )
    }

    private val gardenLoop: Runnable get() = harvestRunner.loop

    // â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€
    // REGION HELPERS â€" koordinat dari DebugOverlayManager (live, auto-saved)
    // â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€â"€

    private val screenAnalyzer: GardenScreenAnalyzer by lazy {
        GardenScreenAnalyzer(
            context = this,
            scope = scope,
            perf = perf,
            ocrProcessorProvider = { ocrProcessor },
            debugOverlayProvider = { debugOverlay },
            odinManagerProvider = { odinManager },
            looksLikeCaptcha = { t -> captchaSolver.looksLikeCaptchaText(t) },
            onCaptchaStatusHint = { h -> captchaStatusHint = h },
            onInvalidateRootDisplay = { screenCapturer.invalidateRootDisplay() },
            getNoopTapStreak = { harvestRunner.noopTapStreak },
            isOdinDrainPending = { jobCoordinator.odinDrainPending },
            getLastReadStamina = { jobCoordinator.lastReadStamina },
            getLastStaminaHudCheckMs = { jobCoordinator.lastStaminaHudCheckMs },
            setLastStaminaHudCheckMs = { jobCoordinator.lastStaminaHudCheckMs = it },
            onHudOdinRead = { odin, nowMs -> jobCoordinator.lastHudOdin = odin; jobCoordinator.lastHudOdinMs = nowMs },
            onHudStaminaRead = { cur, max -> jobCoordinator.lastReadStamina = cur; jobCoordinator.lastReadStaminaMax = max },
            onHud = { text -> hud(text) }
        )
    }

    private fun performTap(x: Float, y: Float, source: String = "unknown") =
        touchDispatcher.performTap(x, y, source)

    private fun performSwipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long) =
        touchDispatcher.performSwipe(x1, y1, x2, y2, durationMs)

    private fun resumeAfterDelay(delayMs: Long) {
        isHandlingCaptcha = false
        handler.removeCallbacks(gardenLoop)
        handler.postDelayed(gardenLoop, delayMs)
        Log.d(TAG, "Resume loop setelah ${delayMs}ms")
    }

    private fun resumeAfterDelayOrStop(delayMs: Long) {
        if (consecutiveFails >= MAX_CONSECUTIVE_FAILS) {
            Log.e(TAG, "STOP: CAPTCHA gagal ${consecutiveFails}x berturut-turut")
            // Stop DISENGAJA — matikan juga auto-resume, jangan bangkit ke kegagalan yang sama.
            getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_WAS_RUNNING, false).apply()
            isRunning = false
            isHandlingCaptcha = false
            handler.removeCallbacks(gardenLoop)
            stopForeground(true)
            return
        }
        resumeAfterDelay(delayMs)
    }
}




