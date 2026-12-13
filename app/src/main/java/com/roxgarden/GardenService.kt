package com.roxgarden

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.Intent
import android.content.BroadcastReceiver
import android.content.IntentFilter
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
import com.roxgarden.ocr.ModelManager
import com.roxgarden.garden.GardenScreenAnalyzer.GameStatus
import com.roxgarden.garden.GardenScreenAnalyzer.GardeningMode
import com.roxgarden.garden.GardenScreenAnalyzer.StatusType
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
import com.roxgarden.captcha.CaptchaSolver
import com.roxgarden.core.BotConfig
import com.roxgarden.core.BotDecision
import com.roxgarden.core.BotOrchestrator
import com.roxgarden.core.BotPhase
import com.roxgarden.core.PerfStats
import com.roxgarden.core.TapTracker
import com.roxgarden.garden.CityNavigator
import com.roxgarden.garden.GardenPlanner
import com.roxgarden.garden.GardenScreenAnalyzer
import com.roxgarden.garden.HarvestRunner
import com.roxgarden.garden.PlantCatalog
import com.roxgarden.garden.PlantConfig
import com.roxgarden.garden.PlantDef
import com.roxgarden.garden.WeatherScanner
import com.roxgarden.daily.CarnivalScanner
import com.roxgarden.daily.CarnivalTaskId
import com.roxgarden.daily.DailyMissionRunner
import com.roxgarden.daily.GuildOrderRunner
import com.roxgarden.daily.OdinManager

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
    @Volatile private var lastGardenActivityMs = 0L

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
            isHudShowing = { botHud?.isShowing == true },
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

    // ── WEATHER SCAN (fitur terpisah, bisa dihapus tanpa efek ke lainnya) ──
    private val weatherScanner by lazy {
        WeatherScanner(
            ocrProvider = { ocrProcessor },
            capture = { captureScreen() },
            tap = { x, y -> performTap(x, y, "Weather") },
            swipe = { x1, y1, x2, y2, dur -> performSwipe(x1, y1, x2, y2, dur) },
            regionPx = { id, bmp -> regionPx(id, bmp) },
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
            regionPx = { id, bmp -> regionPx(id, bmp) },
            back = { performGlobalAction(GLOBAL_ACTION_BACK) },
            saveGridOrders = { raw ->
                getSharedPreferences("plant_grid_order", MODE_PRIVATE).edit()
                    .putString("orders", raw).apply()
            },
            loadGridOrders = {
                getSharedPreferences("plant_grid_order", MODE_PRIVATE).getString("orders", null)
            }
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
            markRegion = { r -> debugOverlay?.markActiveRect(r) }
        )
    }

    /**
     * Pemicu Daily Mission. KONTRAK WAJIB: gardenLoop.run() TIDAK menjadwalkan ulang dirinya
     * saat gardenPaused true — ia return begitu saja. Jadi siapa pun yang mem-pause WAJIB
     * mem-post ulang loop di finally. Kalau terlewat, gardening MATI DIAM-DIAM sampai app
     * di-restart: tanpa error, tanpa gejala di HUD.
     *
     * markGardenActivity() juga wajib: run bisa 10-30 menit sedangkan GARDEN_STUCK_MS cuma
     * 5 menit, jadi tanpa reset watchdog langsung memicu navigasi ulang yang tak perlu.
     */
    @Volatile private var dailyMissionJob: Job? = null
    @Volatile private var dailyMissionCooldownUntilMs: Long = 0L

    fun startDailyMission(maxMissions: Int, skipNav: Boolean = false) {
        if (gardenPaused || isHandlingCaptcha) {
            Log.w(TAG, "Daily mission ditolak: bot sedang sibuk (paused=$gardenPaused captcha=$isHandlingCaptcha)")
            hud("⚠ daily mission ditolak, bot sibuk")
            return
        }
        cancelAllActiveWork(cancelOrchestrator = false, cancelDaily = true, cancelOdin = true)
        gardenPaused = true
        handler.removeCallbacks(gardenLoop)
        dailyMissionJob = scope.launch {
            var res = DailyMissionRunner.DailyMissionResult(0, maxMissions, hitBlocker = false)
            try {
                res = dailyMissionRunner.run(maxMissions, skipNav)
            } catch (_: kotlinx.coroutines.CancellationException) {
                Log.d(TAG, "Daily mission dihentikan oleh user (STOP)")
            } catch (t: Throwable) {
                Log.e(TAG, "Daily mission crash: ${t.javaClass.simpleName}: ${t.message}")
                hud("💥 daily mission error")
                res = DailyMissionRunner.DailyMissionResult(0, maxMissions, hitBlocker = true)
            } finally {
                dailyMissionJob = null
                // Jangan navigasi balik ke kebun atau re-post gardenLoop kalau user baru saja
                // menekan STOP di tengah Daily Mission.
                if (isRunning) {
                    // Misi harian meninggalkan karakter di map mana pun (Comodo Cave, Sograt
                    // Desert, ...). Gardening akan BUTA di sana sampai watchdog 5 menit menyala,
                    // jadi navigasi balik dilakukan sekarang selagi gardenPaused masih true.
                    //
                    // currentCity/currentPlantId WAJIB direset dulu: keduanya mencatat lokasi
                    // terakhir untuk GARDENING, dan sesudah misi keduanya basi. Tanpa reset,
                    // planAndNavigate() membandingkan tujuan dengan catatan basi itu,
                    // menyimpulkan "sudah di lokasi", lalu tidak pindah ke mana-mana.
                    try {
                        carnivalScanner.invalidateCache()
                    } catch (_: Throwable) {}
                    if (!res.hitBlocker && res.target > 0 && res.completed >= res.target) {
                        BotConfig.markDailyMissionDoneToday(this@GardenService)
                        Log.d(TAG, "Daily Mission ditandai selesai hari ini (${res.completed}/${res.target})")
                    } else if (res.hitBlocker || (res.target > 0 && res.completed < res.target)) {
                        dailyMissionCooldownUntilMs = System.currentTimeMillis() + 30 * 60_000L
                    }
                    markGardenActivity()
                    gardenPaused = false
                    handler.post {
                        if (isRunning) launchOrchestratorDecide(isAlreadyAtGarden = false)
                    }
                    Log.d(TAG, "=== DAILY MISSION selesai (${res.completed}/${res.target}), evaluasi ulang via BotOrchestrator ===")
                } else {
                    gardenPaused = false
                    Log.d(TAG, "=== DAILY MISSION dihentikan (bot OFF) ===")
                }
                floatingControl?.refreshState()
            }
        }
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

    // Trigger test via ADB: adb shell am broadcast -a com.roxgarden.DAILY_MISSION --ei max 0
    // Tambah --ez skipnav true untuk langsung ke loop misi (lewati navigasi papan) saat menyetel.
    private val dailyMissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            syncDisplayForTestBroadcast()
            val max = intent?.getIntExtra("max", 10) ?: 10
            val skipNav = intent?.getBooleanExtra("skipnav", false) ?: false
            Log.d(TAG, "DAILY MISSION dipicu manual via broadcast (max=$max skipnav=$skipNav)")
            startDailyMission(max, skipNav)
        }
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
    @Volatile private var guildOrderJob: Job? = null
    @Volatile private var guildOrderCooldownUntilMs: Long = 0L

    fun startGuildOrders(maxOrders: Int = 8) {
        if (gardenPaused || isHandlingCaptcha) {
            Log.w(TAG, "Guild Orders ditolak: bot sedang sibuk (paused=$gardenPaused captcha=$isHandlingCaptcha)")
            hud("⚠ guild orders ditolak, bot sibuk")
            return
        }
        cancelAllActiveWork(cancelOrchestrator = false, cancelDaily = true, cancelOdin = true, cancelGuildOrder = true)
        orchestrator.setPhase(BotPhase.GUILD_ORDERS)
        gardenPaused = true
        handler.removeCallbacks(gardenLoop)
        guildOrderJob = scope.launch {
            var res = GuildOrderRunner.GuildOrderResult(0, maxOrders, hitBlocker = false)
            try {
                val cfg = BotConfig.load(this@GardenService)
                res = guildOrderRunner.run(
                    maxOrders = maxOrders,
                    allowBuyZeny = cfg.guildOrderBuyZeny,
                    maxZenyPerOrder = cfg.guildOrderMaxZeny
                )
            } catch (_: kotlinx.coroutines.CancellationException) {
                Log.d(TAG, "Guild Orders dihentikan oleh user (STOP)")
            } catch (t: Throwable) {
                Log.e(TAG, "Guild Orders crash: ${t.javaClass.simpleName}: ${t.message}")
                hud("💥 guild orders error")
                res = GuildOrderRunner.GuildOrderResult(0, maxOrders, hitBlocker = true)
            } finally {
                guildOrderJob = null
                if (!isRunning) {
                    gardenPaused = false
                    orchestrator.setPhase(BotPhase.IDLE)
                    Log.d(TAG, "=== GUILD ORDERS dihentikan (bot OFF) ===")
                } else {
                    try { carnivalScanner.invalidateCache() } catch (_: Throwable) {}
                    // Jika sudah tuntas (8/8 maupun 0/0 karena sudah dikerjakan manual), tandai
                    // selesai hari ini sampai reset 05:05 supaya Carnival tidak dibuka berulang kali.
                    if (!res.hitBlocker && res.completed >= res.target) {
                        BotConfig.markGuildOrdersDoneToday(this@GardenService)
                        Log.d(TAG, "Guild Orders ditandai selesai hari ini (${res.completed}/${res.target})")
                    } else if (res.hitBlocker || res.completed < res.target) {
                        // Jika tidak tuntas semua atau ada blocker (Zeny habis / item drop),
                        // beri cooldown 60 menit supaya orchestrator lanjut ke Daily/Garden.
                        guildOrderCooldownUntilMs = System.currentTimeMillis() + 60 * 60_000L
                    }
                    markGardenActivity()
                    gardenPaused = false
                    handler.post {
                        if (isRunning) launchOrchestratorDecide(isAlreadyAtGarden = false)
                    }
                    Log.d(TAG, "=== GUILD ORDERS selesai (${res.completed}/${res.target}), evaluasi ulang ===")
                }
                floatingControl?.refreshState()
            }
        }
    }

    // Trigger test via ADB: adb shell am broadcast -a com.roxgarden.RUN_GUILD_ORDER --ei max 1
    private val guildOrderReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            syncDisplayForTestBroadcast()
            val max = intent?.getIntExtra("max", 8) ?: 8
            Log.d(TAG, "GUILD ORDER dipicu manual via broadcast (max=$max)")
            startGuildOrders(max)
        }
    }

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
            setFloatingPassThrough = { pass -> floatingControl?.setTouchPassThrough(pass) }
        )
    }
    @Volatile private var odinBurnJob: Job? = null
    @Volatile private var huntMonsterJob: Job? = null
    // True saat Odin >= 8400 terdeteksi di START: gardening dijalankan dulu untuk menghabiskan
    // stamina, lalu begitu INSUFFICIENT_STAMINA muncul langsung bakar Odin ke monster.
    @Volatile private var odinDrainPending = false
    @Volatile private var lastOdinStaminaCheckMs = 0L
    @Volatile private var odinBurnCooldownUntilMs = 0L
    @Volatile private var huntCooldownUntilMs = 0L
    @Volatile private var atMonsterSpot = false
    @Volatile private var lastStaminaHudCheckMs = 0L
    @Volatile private var lastReadStamina: Int? = null
    @Volatile private var lastReadStaminaMax: Int? = null
    @Volatile private var lastHudOdin: Int? = null
    @Volatile private var lastHudOdinMs = 0L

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
            closePanels = { cityNavigator.closePanels() }
        )
    }

    private val orchestrator by lazy {
        BotOrchestrator(
            loadSettings = { BotConfig.load(this) },
            readTopLeftHud = {
                val res = odinManager.readTopLeftHud()
                res.odin?.let {
                    lastHudOdin = it
                    lastHudOdinMs = System.currentTimeMillis()
                }
                res.stamina?.let {
                    lastReadStamina = it.first
                    lastReadStaminaMax = it.second
                }
                res
            },
            readStaminaFromProfile = {
                val s = odinManager.readStaminaFromProfile()
                if (s != null) {
                    lastReadStamina = s.first
                    lastReadStaminaMax = s.second
                }
                s
            },
            scanCarnival = { force -> carnivalScanner.scan(force) },
            isOdinBurnInCooldown = { System.currentTimeMillis() < odinBurnCooldownUntilMs },
            isInGardenWindow = { shouldGardenNow() },
            millisUntilNextGardenWindow = { millisUntilNextWindow() },
            isHuntInCooldown = { System.currentTimeMillis() < huntCooldownUntilMs },
            isGuildOrdersInCooldown = { System.currentTimeMillis() < guildOrderCooldownUntilMs },
            isDailyMissionInCooldown = { System.currentTimeMillis() < dailyMissionCooldownUntilMs },
            isGuildOrdersDoneToday = { dayKey -> BotConfig.isGuildOrdersDoneToday(this, dayKey) },
            isDailyMissionDoneToday = { dayKey -> BotConfig.isDailyMissionDoneToday(this, dayKey) },
            onTaskConfirmedDoneToday = { taskId, dayKey ->
                when (taskId) {
                    CarnivalTaskId.GUILD_ORDERS -> BotConfig.markGuildOrdersDoneToday(this, dayKey)
                    CarnivalTaskId.MISSION_BOARD -> BotConfig.markDailyMissionDoneToday(this, dayKey)
                    else -> Unit
                }
            },
            hud = { text -> hud(text) },
            onPhaseChanged = { floatingControl?.refreshState() }
        )
    }
    @Volatile private var orchestratorJob: Job? = null
    @Volatile private var gardenAuxJob: Job? = null
    @Volatile private var botStartJob: Job? = null
    private val captchaSolver by lazy {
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
            regionPx = { id, bmp -> regionPx(id, bmp) },
            ocrRegion = { proc, bmp, id -> ocrRegion(proc, bmp, id) },
            ocrGardeningArea = { proc, bmp -> ocrGardeningArea(proc, bmp) },
            findTemplateNear = { s, t, c, r, th, lbl -> findTemplateNear(s, t, c, r, th, lbl) },
            onInterceptTriggered = {
                loopGeneration++
                gardenAuxJob?.cancel()
                gardenAuxJob = null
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
    private var idleWakeupRunnable: Runnable? = null

    /**
     * Satu koordinator pembatalan untuk seluruh job & timer aktif — menjamin tidak pernah ada
     * dua fitur atau dua rantai gardenLoop yang berjalan bersamaan dan saling berebut tap layar.
     */
    private fun cancelAllActiveWork(
        cancelOrchestrator: Boolean = true,
        cancelDaily: Boolean = true,
        cancelOdin: Boolean = true,
        cancelHunt: Boolean = true,
        cancelGuildOrder: Boolean = true
    ) {
        loopGeneration++
        handler.removeCallbacks(gardenLoop)
        idleWakeupRunnable?.let { handler.removeCallbacks(it) }
        idleWakeupRunnable = null
        gardenAuxJob?.cancel()
        gardenAuxJob = null
        botStartJob?.cancel()
        botStartJob = null
        captchaSolver.cancel()
        if (cancelDaily) {
            dailyMissionJob?.cancel()
            dailyMissionJob = null
        }
        if (cancelOdin) {
            odinBurnJob?.cancel()
            odinBurnJob = null
        }
        if (cancelHunt) {
            huntMonsterJob?.cancel()
            huntMonsterJob = null
        }
        if (cancelGuildOrder) {
            guildOrderJob?.cancel()
            guildOrderJob = null
        }
        if (cancelOrchestrator) {
            orchestratorJob?.cancel()
            orchestratorJob = null
        }
        ocrInProgress = false
    }

    fun startOdinBurn(
        staminaDeficit: Int? = null,
        monsterSlotIndex: Int = BotConfig.load(this).monsterSlotIndex
    ) {
        if (gardenPaused || isHandlingCaptcha) {
            Log.w(TAG, "Odin burn ditolak: bot sedang sibuk (paused=$gardenPaused captcha=$isHandlingCaptcha)")
            return
        }
        cancelAllActiveWork(cancelOrchestrator = false, cancelDaily = true, cancelOdin = true)
        orchestrator.setPhase(BotPhase.BURN_ODIN)
        gardenPaused = true
        handler.removeCallbacks(gardenLoop)
        odinBurnJob = scope.launch {
            var lastOdin: Int? = null
            var burned = 0
            try {
                val res = odinManager.burnOdin(
                    staminaDeficit = staminaDeficit ?: lastReadStaminaMax,
                    monsterSlotIndex = monsterSlotIndex
                )
                lastOdin = res.lastOdin
                burned = res.burned
            } catch (_: kotlinx.coroutines.CancellationException) {
                Log.d(TAG, "Odin burn dihentikan oleh user (STOP)")
            } catch (t: Throwable) {
                Log.e(TAG, "Odin burn crash: ${t.javaClass.simpleName}: ${t.message}")
                hud("💥 odin burn error")
            } finally {
                odinBurnJob = null
                if (!isRunning) {
                    gardenPaused = false
                    orchestrator.setPhase(BotPhase.IDLE)
                    Log.d(TAG, "=== ODIN BURN dihentikan (bot OFF) ===")
                } else {
                    val stillHigh = lastOdin != null && lastOdin >= BotConfig.load(this@GardenService).odinHighThreshold
                    odinDrainPending = stillHigh
                    // Pertahankan lastReadStaminaMax agar kapasitas stamina akun (mis. 4000) tetap diingat.
                    lastReadStamina = null
                    // Cegah loop ketat hanya jika burnOdin keluar tanpa berhasil membakar Odin (< 50).
                    if (burned < 50) {
                        odinBurnCooldownUntilMs = System.currentTimeMillis() + 120_000L
                    }
                    markGardenActivity()
                    gardenPaused = false
                    handler.post {
                        if (isRunning) launchOrchestratorDecide(isAlreadyAtGarden = false)
                    }
                    Log.d(TAG, "=== ODIN BURN selesai (lastOdin=$lastOdin, burned=$burned), evaluasi ulang ===")
                }
                floatingControl?.refreshState()
            }
        }
    }

    /**
     * Evaluasi kondisi nyata (Odin, Stamina, Carnival) lalu jalankan fase berikutnya secara otomatis.
     * Menjadi jantung loop 24/7 setelah START maupun setiap kali satu tugas selesai.
     */
    private fun launchOrchestratorDecide(isAlreadyAtGarden: Boolean = false) {
        if (!isRunning || gardenPaused || isHandlingCaptcha) return
        cancelAllActiveWork(cancelOrchestrator = true)
        gardenPaused = true
        orchestratorJob = scope.launch {
            try {
                val decision = orchestrator.decide(isAlreadyAtGarden, lastReadStamina, lastReadStaminaMax)
                if (!isRunning) return@launch
                when (decision) {
                    is BotDecision.BurnOdin -> {
                        atMonsterSpot = false
                        odinDrainPending = decision.odin >= BotConfig.load(this@GardenService).odinHighThreshold
                        hud("🔥 isi stamina (${decision.stamCur}/${decision.stamMax}) via Odin")
                        gardenPaused = false
                        handler.post {
                            if (isRunning) {
                                startOdinBurn(
                                    staminaDeficit = decision.deficit,
                                    monsterSlotIndex = decision.monsterSlotIndex
                                )
                            }
                        }
                    }
                    is BotDecision.RunDailyMission -> {
                        atMonsterSpot = false
                        try { odinManager.ensureAutoFightOff() } catch (_: Throwable) {}
                        orchestrator.setPhase(BotPhase.DAILY_MISSION)
                        gardenPaused = false
                        handler.post {
                            if (isRunning) startDailyMission(decision.remaining)
                        }
                    }
                    is BotDecision.RunGuildOrders -> {
                        atMonsterSpot = false
                        try { odinManager.ensureAutoFightOff() } catch (_: Throwable) {}
                        orchestrator.setPhase(BotPhase.GUILD_ORDERS)
                        gardenPaused = false
                        handler.post {
                            if (isRunning) startGuildOrders(decision.remaining)
                        }
                    }
                    is BotDecision.HuntMonster -> {
                        gardenPaused = false
                        handler.post {
                            if (isRunning) {
                                startHuntMonster(
                                    reason = decision.reason,
                                    durationMs = decision.durationMs,
                                    monsterSlotIndex = decision.monsterSlotIndex,
                                    waitForGardenWindow = decision.waitForGardenWindow
                                )
                            }
                        }
                    }
                    is BotDecision.StartGardening -> {
                        atMonsterSpot = false
                        odinDrainPending = decision.highOdin
                        orchestrator.setPhase(BotPhase.GARDENING)
                        var navOk = true
                        if (decision.needsNavigate && isRunning) {
                            navOk = false
                            try {
                                odinManager.ensureAutoFightOff()
                                currentCity = null
                                currentPlantId = null
                                reloadPlantSelection()
                                if (weatherScanner.shouldScan() && isRunning) {
                                    hud("🌦 scan cuaca dulu...")
                                    weatherScanner.scan()
                                }
                                for (navTry in 1..2) {
                                    if (!isRunning) break
                                    navOk = planAndNavigate(allowFallback = true)
                                    if (navOk) break
                                    if (navTry < 2 && isRunning) {
                                        Log.w(TAG, "navigasi ke kebun gagal (percobaan $navTry/2) -> tutup panel & coba lagi")
                                        try { cityNavigator.closePanels() } catch (_: Throwable) {}
                                        kotlinx.coroutines.delay(3000)
                                    }
                                }
                            } catch (t: Throwable) {
                                Log.w(TAG, "navigasi ke kebun gagal: ${t.message}")
                                navOk = false
                            }
                        }
                        if (decision.needsNavigate && !navOk && isRunning) {
                            // Jangan pernah jalankan gardenLoop di map monster kalau navigasi gagal.
                            orchestrator.setPhase(BotPhase.IDLE_WAIT)
                            hud("⚠ gagal ke kebun, ulang 30d")
                            gardenPaused = false
                            val wake = Runnable {
                                if (isRunning) launchOrchestratorDecide(isAlreadyAtGarden = false)
                            }
                            idleWakeupRunnable = wake
                            handler.postDelayed(wake, 30_000L)
                            return@launch
                        }
                        if (isRunning) {
                            markGardenActivity()
                            gardenPaused = false
                            handler.post {
                                if (isRunning) handler.postDelayed(gardenLoop, 2000)
                            }
                        } else {
                            gardenPaused = false
                        }
                    }
                    is BotDecision.IdleWait -> {
                        orchestrator.setPhase(BotPhase.IDLE_WAIT)
                        hud("⏳ ${decision.reason} (${decision.waitMs / 1000}s)")
                        gardenPaused = false
                        val wake = Runnable {
                            if (isRunning) launchOrchestratorDecide(isAlreadyAtGarden)
                        }
                        idleWakeupRunnable = wake
                        handler.postDelayed(wake, decision.waitMs)
                    }
                }
            } catch (_: kotlinx.coroutines.CancellationException) {
                gardenPaused = false
            } catch (t: Throwable) {
                Log.e(TAG, "BotOrchestrator error: ${t.javaClass.simpleName}: ${t.message}")
                gardenPaused = false
                if (isRunning) {
                    handler.post { if (isRunning) handler.postDelayed(gardenLoop, 5000) }
                }
            } finally {
                orchestratorJob = null
                floatingControl?.refreshState()
            }
        }
    }

    private fun startHuntMonster(
        reason: String,
        durationMs: Long,
        monsterSlotIndex: Int,
        waitForGardenWindow: Boolean
    ) {
        if (gardenPaused || isHandlingCaptcha) {
            Log.w(TAG, "Hunt monster ditolak: bot sedang sibuk (paused=$gardenPaused captcha=$isHandlingCaptcha)")
            return
        }
        cancelAllActiveWork(cancelOrchestrator = false, cancelDaily = true, cancelOdin = true, cancelHunt = true)
        orchestrator.setPhase(BotPhase.HUNT_MONSTER)
        gardenPaused = true
        huntMonsterJob = scope.launch {
            var ok = false
            try {
                ok = odinManager.huntMonsters(
                    durationMs = durationMs,
                    monsterSlotIndex = monsterSlotIndex,
                    alreadyAtSpot = atMonsterSpot,
                    reason = reason,
                    shouldStop = {
                        !isRunning || orchestrator.hasDayRolledOver() ||
                            (waitForGardenWindow &&
                                (shouldGardenNow() || millisUntilNextWindow() <= BotOrchestrator.HUNT_RETURN_LEAD_MS))
                    }
                )
            } catch (_: kotlinx.coroutines.CancellationException) {
                Log.d(TAG, "Hunt monster dihentikan oleh user (STOP)")
            } catch (t: Throwable) {
                Log.e(TAG, "Hunt monster crash: ${t.javaClass.simpleName}: ${t.message}")
                hud("💥 hunt monster error")
            } finally {
                huntMonsterJob = null
                if (!isRunning) {
                    atMonsterSpot = false
                    gardenPaused = false
                    orchestrator.setPhase(BotPhase.IDLE)
                    Log.d(TAG, "=== HUNT MONSTER dihentikan (bot OFF) ===")
                } else {
                    if (ok) {
                        atMonsterSpot = !waitForGardenWindow
                    } else {
                        atMonsterSpot = false
                        huntCooldownUntilMs = System.currentTimeMillis() + 120_000L
                    }
                    lastReadStamina = null
                    markGardenActivity()
                    gardenPaused = false
                    handler.post {
                        if (isRunning) launchOrchestratorDecide(isAlreadyAtGarden = false)
                    }
                    Log.d(TAG, "=== HUNT MONSTER selesai (ok=$ok, atMonsterSpot=$atMonsterSpot), evaluasi ulang ===")
                }
                floatingControl?.refreshState()
            }
        }
    }

    // Trigger test via ADB: adb shell am broadcast -a com.roxgarden.BURN_ODIN
    private val odinTestReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            syncDisplayForTestBroadcast()
            Log.d(TAG, "ODIN BURN dipicu manual via broadcast")
            startOdinBurn()
        }
    }
    // Trigger test via ADB: adb shell am broadcast -a com.roxgarden.SCAN_WEATHER
    private val weatherTestReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            syncDisplayForTestBroadcast()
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
        }
    }
    // Test navigasi: adb shell am broadcast -a com.roxgarden.NAV_BOOST [--es plant cactus] [--es city Morroc]
    private val navTestReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            syncDisplayForTestBroadcast()
            reloadPlantSelection()
            val plantId = intent?.getStringExtra("plant")
            val cityArg = intent?.getStringExtra("city")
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
        }
    }
    // Test watchdog nyangkut TANPA menunggu 5 menit:
    //   adb shell am broadcast -a com.roxgarden.STUCK_TEST
    private val stuckTestReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            syncDisplayForTestBroadcast()
            Log.d(TAG, "STUCK_TEST: paksa pemulihan navigasi sekarang")
            lastGardenActivityMs = System.currentTimeMillis() - GARDEN_STUCK_MS - 1000
            recoverStuckNavigation(gardenLoop)
        }
    }
    // Test panel kanan (skill ↔ menu) TANPA pindah map:
    //   adb shell am broadcast -a com.roxgarden.PANEL_TEST
    private val panelTestReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            syncDisplayForTestBroadcast()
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
        }
    }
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
        // ── WEATHER SCAN test trigger (removable) ──
        val wf = IntentFilter("com.roxgarden.SCAN_WEATHER")
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(weatherTestReceiver, wf, Context.RECEIVER_EXPORTED)
        else registerReceiver(weatherTestReceiver, wf)
        // ── CITY NAV test trigger (removable) ──
        val nf = IntentFilter("com.roxgarden.NAV_BOOST")
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(navTestReceiver, nf, Context.RECEIVER_EXPORTED)
        else registerReceiver(navTestReceiver, nf)
        val pf = IntentFilter("com.roxgarden.PANEL_TEST")
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(panelTestReceiver, pf, Context.RECEIVER_EXPORTED)
        else registerReceiver(panelTestReceiver, pf)
        val sf = IntentFilter("com.roxgarden.STUCK_TEST")
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(stuckTestReceiver, sf, Context.RECEIVER_EXPORTED)
        else registerReceiver(stuckTestReceiver, sf)
        // ── DAILY MISSION test trigger (removable) ──
        val df = IntentFilter("com.roxgarden.DAILY_MISSION")
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(dailyMissionReceiver, df, Context.RECEIVER_EXPORTED)
        else registerReceiver(dailyMissionReceiver, df)
        // ── ODIN BURN test trigger (removable) ──
        val of = IntentFilter("com.roxgarden.BURN_ODIN")
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(odinTestReceiver, of, Context.RECEIVER_EXPORTED)
        else registerReceiver(odinTestReceiver, of)
        // ── GUILD ORDER test trigger (removable) ──
        val gf = IntentFilter("com.roxgarden.RUN_GUILD_ORDER")
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(guildOrderReceiver, gf, Context.RECEIVER_EXPORTED)
        else registerReceiver(guildOrderReceiver, gf)
        // ───────────────────────────────────────
    }

    private fun initOcr() {
        scope.launch {
            try {
                Log.d(TAG, "Initializing RapidOCR...")
                val mm = ModelManager(applicationContext)
                val modelFiles = mm.ensureModels()
                val baseOcr = OcrProcessor(applicationContext, modelFiles)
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
                Log.d(TAG, "RapidOCR ready")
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
        odinDrainPending = false
        odinBurnCooldownUntilMs = 0L
        huntCooldownUntilMs = 0L
        atMonsterSpot = false
        lastStaminaHudCheckMs = 0L
        lastReadStamina = null
        lastReadStaminaMax = null
        lastHudOdin = null
        lastHudOdinMs = 0L
        silentNavFailStreak = 0
        rootTouch.close()
        handler.removeCallbacks(gardenLoop)
        debugOverlay?.hide()
        botHud?.hide()
        screenCapturer.releaseMediaProjection()
        // Tutup captchaOcrProcessor duluan (peminjam sesi det+cls) baru ocrProcessor utama (pemilik).
        captchaOcrProcessor?.close()
        ocrProcessor?.close()
        ocrProcessor = null; captchaOcrProcessor = null; ocrReady = false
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
        odinBurnCooldownUntilMs = 0L
        huntCooldownUntilMs = 0L
        atMonsterSpot = false
        lastStaminaHudCheckMs = 0L
        lastReadStamina = null
        lastReadStaminaMax = null
        lastHudOdin = null
        lastHudOdinMs = 0L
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
        botStartJob = scope.launch {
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

    private fun markGardenActivity() { lastGardenActivityMs = System.currentTimeMillis() }

    private fun gardenStuckTooLong(): Boolean {
        val last = lastGardenActivityMs
        if (last == 0L) return false   // belum pernah aktif (baru START) → jangan langsung memaksa
        return System.currentTimeMillis() - last > GARDEN_STUCK_MS
    }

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
        val idleMin = (System.currentTimeMillis() - lastGardenActivityMs) / 60_000
        Log.w(TAG, "WATCHDOG: ${idleMin} menit tanpa aktivitas kebun padahal di dalam window → paksa navigasi ulang")
        gardenPaused = true
        handler.removeCallbacks(loop)
        markGardenActivity()   // reset SEKARANG: kalau pemulihan gagal, tunggu 5 menit lagi (jangan spam)
        val gen = ++loopGeneration
        gardenAuxJob?.cancel()
        gardenAuxJob = scope.launch {
            try {
                reloadPlantSelection()
                val target = stuckRecoveryTarget()
                if (target == null) {
                    Log.w(TAG, "WATCHDOG: tidak ada tanaman terpilih — tidak bisa memulihkan")
                    return@launch
                }
                // force = true: kotanya mungkin SUDAH benar; yang salah posisi karakter. Tanpa force,
                // navigateTo cuma bilang "sudah di kota ini" lalu diam.
                val ok = cityNavigator.navigateTo(target.plant, target.city, force = true)
                if (ok) {
                    currentPlantId = target.plant.id; currentCity = target.city
                    Log.d(TAG, "WATCHDOG: navigasi ulang BERHASIL → '${target.plant.displayName}' @ '${target.city}'")
                } else {
                    Log.w(TAG, "WATCHDOG: navigasi ulang GAGAL — dicoba lagi 5 menit lagi")
                }
            } finally {
                markGardenActivity()
                gardenPaused = false
                if (isRunning && gen == loopGeneration) {
                    handler.post { if (isRunning && gen == loopGeneration) handler.postDelayed(loop, 5000) }
                }
            }
        }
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
        try { unregisterReceiver(weatherTestReceiver) } catch (_: Throwable) {}  // WEATHER (removable)
        try { unregisterReceiver(navTestReceiver) } catch (_: Throwable) {}      // CITY NAV (removable)
        try { unregisterReceiver(panelTestReceiver) } catch (_: Throwable) {}    // CITY NAV (removable)
        try { unregisterReceiver(stuckTestReceiver) } catch (_: Throwable) {}    // CITY NAV (removable)
        try { unregisterReceiver(dailyMissionReceiver) } catch (_: Throwable) {}  // DAILY MISSION (removable)
        try { unregisterReceiver(odinTestReceiver) } catch (_: Throwable) {}      // ODIN BURN (removable)
        try { unregisterReceiver(guildOrderReceiver) } catch (_: Throwable) {}    // GUILD ORDER (removable)
        // Shell root persisten hidup selama service — tanpa ini prosesnya menggantung setelah
        // service mati (dan `su` yatim tetap memegang fd).
        screenCapturer.destroy()
        rootTouch.close()
        super.onDestroy()
    }

    private fun setupMediaProjection(data: Intent) = screenCapturer.setupMediaProjection(data)

    private fun buildNotification(): Notification {
        val channelId = "roxgarden_channel"
        val channel = NotificationChannel(channelId, "RoxGarden Service", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        return Notification.Builder(this, channelId)
            .setContentTitle("RoxGarden")
            .setContentText("Gardening berjalan...")
            .setSmallIcon(android.R.drawable.ic_menu_crop)
            .build()
    }

    // Notifikasi alert (importance HIGH) yang membuka app saat di-tap.
    private fun postAlert(title: String, text: String, bigText: String) {
        val channelId = "roxgarden_alert"
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(channelId, "RoxGarden Alert", NotificationManager.IMPORTANCE_HIGH)
        )
        val tapIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = android.app.PendingIntent.getActivity(
            this, 0, tapIntent,
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
        )
        val notif = Notification.Builder(this, channelId)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(bigText))
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        nm.notify(2, notif)
    }

    // Screen capture mati (projection putus) padahal loop masih jalan.
    private fun notifyCaptureDead() {
        Log.w(TAG, "Screen capture mati $captureFailStreak× beruntun → notifikasi user")
        postAlert(
            "⚠️ Screen capture mati",
            "MediaProjection putus — buka app & tekan START GARDENING lagi.",
            "Bot tidak bisa membaca layar (capture gagal $captureFailStreak× beruntun). " +
            "Buka RoxGarden, tekan STOP lalu START GARDENING, dan izinkan screen capture."
        )
    }

    // Proses bot sempat dibunuh sistem → sudah bangkit sendiri (capture root/screenshot API
    // tak butuh izin ulang). Notifikasi ini informasional — kalau sering muncul, sistemnya
    // memang agresif membunuh (RAM sempit / battery optimization).
    private fun notifyAutoResumed() {
        postAlert(
            "✅ Bot bangkit sendiri",
            "Proses sempat dibunuh sistem — bot sudah jalan lagi otomatis.",
            "Tidak perlu tindakan. Kalau notifikasi ini sering muncul, kecualikan RoxGarden dari " +
            "battery optimization dan pastikan RAM device cukup."
        )
    }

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
            if (bmp == null) {
                sb.appendLine("Capture: GAGAL ← INI MASALAHNYA")
                if (Build.VERSION.SDK_INT < 30 && !root)
                    sb.appendLine("  Android <11 tanpa root: nyalakan ROOT di panel cloud phone, atau STOP→START dan izinkan screen capture")
                if (Build.VERSION.SDK_INT < 30 && root)
                    sb.appendLine("  Root ada tapi screencap gagal — cek apakah su benar-benar di-grant untuk RoxGarden")
            } else {
                val varc = frameVariance(bmp)
                sb.appendLine("Capture: OK via ${screenCapturer.lastCaptureSource}")
                sb.appendLine("  kanonik ${bmp.width}×${bmp.height}, variance=${"%.0f".format(varc)}" +
                    if (varc < 1.0) " ← LAYAR BLANK (capture jalan tapi isinya kosong)" else "")
                val ocr = ocrProcessor
                if (ocr == null) {
                    sb.appendLine("OCR: BELUM SIAP (model masih loading / gagal load)")
                } else {
                    val txt = try {
                        ocr.processImage(bmp, includeAllConfidenceScores = true)
                            .texts.take(12).joinToString(" | ")
                    } catch (t: Throwable) { "ERROR: ${t.message}" }
                    sb.appendLine("OCR baca: ${txt.ifBlank { "(kosong — game tidak terlihat?)" }}")
                }
                bmp.recycle()
            }
            sb.appendLine("Mode: ${currentMode()}, dalam window gardening: ${if (shouldGardenNow()) "YA" else "TIDAK"}")
            sb.appendLine("Fase aktif: ${orchestrator.phase.badge}")
            sb.appendLine("Config: ${BotConfig.summary(BotConfig.load(this@GardenService))}")
            sb.appendLine("Carnival: ${carnivalScanner.lastSummary()}")
            // Timing per langkah — di device tanpa adb ini pengganti logcat untuk menilai
            // di mana waktu siklus sebenarnya habis.
            sb.appendLine("Shell root persisten: ${if (screenCapturer.isRootShellOpen) "AKTIF" else "tidak (pakai fork per-capture)"}")
            sb.appendLine("Jalur tap: ${rootTouch.statusSummary(root, gameDisplayId)}")
            sb.appendLine("Timing per langkah:")
            sb.appendLine(perf.report())
            sb.appendLine(harvestRunner.pickupReportLine())
            val audit = perf.countersReport()
            if (audit.isNotEmpty()) {
                sb.appendLine("Audit template vs OCR (fast-path):")
                sb.appendLine(audit)
            }
            sb.appendLine("Riwayat 15 tap terakhir:")
            sb.appendLine(tapTracker.recentReport(15))
            cb(sb.toString())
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
            setAuxJob = { gardenAuxJob = it },
            cancelAuxJob = { gardenAuxJob?.cancel(); gardenAuxJob = null },
            getCaptureFailStreak = { captureFailStreak },
            setCaptureFailStreak = { captureFailStreak = it },
            isCaptureDeadNotified = { captureDeadNotified },
            setCaptureDeadNotified = { captureDeadNotified = it },
            onNotifyCaptureDead = { notifyCaptureDead() },
            getLastReadStamina = { lastReadStamina },
            getHuntCooldownUntilMs = { huntCooldownUntilMs },
            isOdinDrainPending = { odinDrainPending },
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
            looksLikeCaptcha = { t -> looksLikeCaptcha(t) },
            onCaptchaStatusHint = { h -> captchaStatusHint = h },
            onInvalidateRootDisplay = { screenCapturer.invalidateRootDisplay() },
            getNoopTapStreak = { harvestRunner.noopTapStreak },
            isOdinDrainPending = { odinDrainPending },
            getLastReadStamina = { lastReadStamina },
            getLastStaminaHudCheckMs = { lastStaminaHudCheckMs },
            setLastStaminaHudCheckMs = { lastStaminaHudCheckMs = it },
            onHudOdinRead = { odin, nowMs -> lastHudOdin = odin; lastHudOdinMs = nowMs },
            onHudStaminaRead = { cur, max -> lastReadStamina = cur; lastReadStaminaMax = max },
            onHud = { text -> hud(text) }
        )
    }

    private fun regionPx(id: String, bitmap: Bitmap): IntArray? = screenAnalyzer.regionPx(id, bitmap)
    private fun currentMode(): GardeningMode = screenAnalyzer.currentMode()
    private fun shouldGardenNow(): Boolean = screenAnalyzer.shouldGardenNow()
    private fun millisUntilNextWindow(): Long = screenAnalyzer.millisUntilNextWindow()
    private fun ocrRegion(processor: OcrProcessor, bitmap: Bitmap, regionId: String): String = screenAnalyzer.ocrRegion(processor, bitmap, regionId)
    private fun ocrGardeningArea(processor: OcrProcessor, bitmap: Bitmap): String = screenAnalyzer.ocrGardeningArea(processor, bitmap)
    private fun findTemplateNear(screen: Bitmap, tmpl: Bitmap, center: Pair<Float, Float>, margin: Int, threshold: Double, tag: String): Pair<Float, Float>? =
        screenAnalyzer.findTemplateNear(screen, tmpl, center, margin, threshold, tag)
    private fun looksLikeCaptcha(text: String): Boolean = captchaSolver.looksLikeCaptchaText(text)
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




