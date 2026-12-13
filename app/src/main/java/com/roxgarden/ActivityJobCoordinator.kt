package com.roxgarden

import android.os.Handler
import android.util.Log
import com.roxgarden.core.BotConfig
import com.roxgarden.core.BotDecision
import com.roxgarden.core.BotOrchestrator
import com.roxgarden.core.BotPhase
import com.roxgarden.core.CocMerchantGroup
import com.roxgarden.daily.CarnivalScanner
import com.roxgarden.daily.CocMissionRunner
import com.roxgarden.daily.CocResult
import com.roxgarden.daily.DailyMissionRunner
import com.roxgarden.daily.EndlessTowerResult
import com.roxgarden.daily.EndlessTowerRunner
import com.roxgarden.daily.GuildOrderRunner
import com.roxgarden.daily.OdinManager
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Hasil Extract Class dari GardenService (skill refactor-moving-features):
 * semua job aktivitas (Daily Mission, Guild Orders, Odin Burn, Hunt Monster,
 * orchestrator decide) + cooldown & state stamina/Odin yang mereka pakai.
 *
 * Sengaja diletakkan di package root `com.roxgarden` (sebelah GardenService)
 * supaya bebas mengoordinasikan daily/, garden/, core/, dan ui/ tanpa siklus
 * package di core/. Perilaku 100% identik dengan implementasi sebelumnya —
 * hanya lokasi kode yang pindah.
 */
internal class ActivityJobCoordinator(
    private val service: GardenService,
    private val scope: kotlinx.coroutines.CoroutineScope,
    private val handler: Handler,
    private val dailyMissionRunner: DailyMissionRunner,
    private val guildOrderRunner: GuildOrderRunner,
    private val cocMissionRunner: CocMissionRunner,
    private val endlessTowerRunner: EndlessTowerRunner,
    private val odinManager: OdinManager,
    private val carnivalScanner: CarnivalScanner,
    private val orchestrator: BotOrchestrator,
    private val captchaSolver: com.roxgarden.captcha.CaptchaSolver,
    private val screenAnalyzer: com.roxgarden.garden.GardenScreenAnalyzer,
    private val weatherScanner: com.roxgarden.garden.WeatherScanner,
    private val floatingControl: () -> com.roxgarden.ui.FloatingControlManager?,
    private val isRunning: () -> Boolean,
    private val isHandlingCaptcha: () -> Boolean,
    private val setHandlingCaptcha: (Boolean) -> Unit,
    private val isGardenPaused: () -> Boolean,
    private val setGardenPaused: (Boolean) -> Unit,
    private val isOcrInProgress: () -> Boolean,
    private val setOcrInProgress: (Boolean) -> Unit,
    private val getLoopGeneration: () -> Long,
    private val bumpLoopGeneration: () -> Long,
    private val gardenLoop: () -> Runnable,
    private val markGardenActivity: () -> Unit,
    private val hud: (String) -> Unit,
    private val reloadPlantSelection: () -> Unit,
    private val planAndNavigate: suspend (Boolean) -> Boolean,
    private val cityNavigator: () -> com.roxgarden.garden.CityNavigator,
    private val getCurrentCity: () -> String?,
    private val setCurrentCity: (String?) -> Unit,
    private val getCurrentPlantId: () -> String?,
    private val setCurrentPlantId: (String?) -> Unit
) {

    @Volatile var dailyMissionJob: Job? = null
    @Volatile var dailyMissionCooldownUntilMs: Long = 0L
    @Volatile var guildOrderJob: Job? = null
    @Volatile var guildOrderCooldownUntilMs: Long = 0L
    @Volatile var cocMissionJob: Job? = null
    @Volatile var cocCooldownUntilMs: Long = 0L
    @Volatile var endlessTowerJob: Job? = null
    @Volatile var odinBurnJob: Job? = null
    @Volatile var huntMonsterJob: Job? = null
    // True saat Odin >= 8400 terdeteksi di START: gardening dijalankan dulu untuk menghabiskan
    // stamina, lalu begitu INSUFFICIENT_STAMINA muncul langsung bakar Odin ke monster.
    @Volatile var odinDrainPending = false
    @Volatile var lastOdinStaminaCheckMs = 0L
    @Volatile var odinBurnCooldownUntilMs = 0L
    @Volatile var huntCooldownUntilMs = 0L
    @Volatile var atMonsterSpot = false
    @Volatile var lastStaminaHudCheckMs = 0L
    @Volatile var lastReadStamina: Int? = null
    @Volatile var lastReadStaminaMax: Int? = null
    @Volatile var lastHudOdin: Int? = null
    @Volatile var lastHudOdinMs = 0L
    @Volatile var orchestratorJob: Job? = null
    @Volatile var gardenAuxJob: Job? = null
    @Volatile var botStartJob: Job? = null
    var idleWakeupRunnable: Runnable? = null

    private val TAG = "GardenService"

    fun resetSessionState(resetOdinDrain: Boolean) {
        if (resetOdinDrain) odinDrainPending = false
        odinBurnCooldownUntilMs = 0L
        huntCooldownUntilMs = 0L
        atMonsterSpot = false
        lastStaminaHudCheckMs = 0L
        lastReadStamina = null
        lastReadStaminaMax = null
        lastHudOdin = null
        lastHudOdinMs = 0L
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
    fun startDailyMission(maxMissions: Int, skipNav: Boolean = false) {
        if (isGardenPaused() || isHandlingCaptcha()) {
            Log.w(TAG, "Daily mission ditolak: bot sedang sibuk (paused=${isGardenPaused()} captcha=${isHandlingCaptcha()})")
            hud("⚠ daily mission ditolak, bot sibuk")
            return
        }
        cancelAllActiveWork(cancelOrchestrator = false, cancelDaily = true, cancelOdin = true)
        setGardenPaused(true)
        handler.removeCallbacks(gardenLoop())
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
                if (isRunning()) {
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
                        BotConfig.markDailyMissionDoneToday(service)
                        Log.d(TAG, "Daily Mission ditandai selesai hari ini (${res.completed}/${res.target})")
                    } else if (res.hitBlocker || (res.target > 0 && res.completed < res.target)) {
                        dailyMissionCooldownUntilMs = System.currentTimeMillis() + 30 * 60_000L
                    }
                    markGardenActivity()
                    setGardenPaused(false)
                    handler.post {
                        if (isRunning()) launchOrchestratorDecide(isAlreadyAtGarden = false)
                    }
                    Log.d(TAG, "=== DAILY MISSION selesai (${res.completed}/${res.target}), evaluasi ulang via BotOrchestrator ===")
                } else {
                    setGardenPaused(false)
                    Log.d(TAG, "=== DAILY MISSION dihentikan (bot OFF) ===")
                }
                floatingControl()?.refreshState()
            }
        }
    }

    fun startGuildOrders(maxOrders: Int = 8) {
        if (isGardenPaused() || isHandlingCaptcha()) {
            Log.w(TAG, "Guild Orders ditolak: bot sedang sibuk (paused=${isGardenPaused()} captcha=${isHandlingCaptcha()})")
            hud("⚠ guild orders ditolak, bot sibuk")
            return
        }
        cancelAllActiveWork(cancelOrchestrator = false, cancelDaily = true, cancelOdin = true, cancelGuildOrder = true)
        orchestrator.setPhase(BotPhase.GUILD_ORDERS)
        setGardenPaused(true)
        handler.removeCallbacks(gardenLoop())
        guildOrderJob = scope.launch {
            var res = GuildOrderRunner.GuildOrderResult(0, maxOrders, hitBlocker = false)
            try {
                val cfg = BotConfig.load(service)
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
                if (!isRunning()) {
                    setGardenPaused(false)
                    orchestrator.setPhase(BotPhase.IDLE)
                    Log.d(TAG, "=== GUILD ORDERS dihentikan (bot OFF) ===")
                } else {
                    try { carnivalScanner.invalidateCache() } catch (_: Throwable) {}
                    // Jika sudah tuntas (8/8 maupun 0/0 karena sudah dikerjakan manual), tandai
                    // selesai hari ini sampai reset 05:05 supaya Carnival tidak dibuka berulang kali.
                    if (!res.hitBlocker && res.completed >= res.target) {
                        BotConfig.markGuildOrdersDoneToday(service)
                        Log.d(TAG, "Guild Orders ditandai selesai hari ini (${res.completed}/${res.target})")
                    } else if (res.hitBlocker || res.completed < res.target) {
                        // Jika tidak tuntas semua atau ada blocker (Zeny habis / item drop),
                        // beri cooldown 60 menit supaya orchestrator lanjut ke Daily/Garden.
                        guildOrderCooldownUntilMs = System.currentTimeMillis() + 60 * 60_000L
                    }
                    markGardenActivity()
                    setGardenPaused(false)
                    handler.post {
                        if (isRunning()) launchOrchestratorDecide(isAlreadyAtGarden = false)
                    }
                    Log.d(TAG, "=== GUILD ORDERS selesai (${res.completed}/${res.target}), evaluasi ulang ===")
                }
                floatingControl()?.refreshState()
            }
        }
    }

    fun startCocMission(
        merchantGroup: CocMerchantGroup = BotConfig.load(service).cocMerchantGroup,
        maxOrders: Int = 10
    ) {
        if (isGardenPaused() || isHandlingCaptcha()) {
            Log.w(TAG, "CoC Mission ditolak: bot sedang sibuk (paused=${isGardenPaused()} captcha=${isHandlingCaptcha()})")
            hud("⚠ CoC ditolak, bot sibuk")
            return
        }
        cancelAllActiveWork(
            cancelOrchestrator = false,
            cancelDaily = true,
            cancelOdin = true,
            cancelGuildOrder = true,
            cancelCoc = true
        )
        orchestrator.setPhase(BotPhase.COC_MISSION)
        setGardenPaused(true)
        handler.removeCallbacks(gardenLoop())
        cocMissionJob = scope.launch {
            var res = CocResult(0, null, hitBlocker = false, stopReason = "init")
            try {
                res = cocMissionRunner.run(merchantGroup = merchantGroup, maxOrders = maxOrders)
            } catch (_: kotlinx.coroutines.CancellationException) {
                Log.d(TAG, "CoC Mission dihentikan oleh user (STOP)")
            } catch (t: Throwable) {
                Log.e(TAG, "CoC Mission crash: ${t.javaClass.simpleName}: ${t.message}")
                hud("💥 CoC error")
                res = CocResult(0, null, hitBlocker = true, stopReason = t.message ?: "crash")
            } finally {
                cocMissionJob = null
                if (!isRunning()) {
                    setGardenPaused(false)
                    orchestrator.setPhase(BotPhase.IDLE)
                    Log.d(TAG, "=== COC MISSION dihentikan (bot OFF) ===")
                } else {
                    try { carnivalScanner.invalidateCache() } catch (_: Throwable) {}
                    val remAfter = res.remainingOrders
                    if (!res.hitBlocker && remAfter == 0) {
                        BotConfig.markCocDoneToday(service)
                        Log.d(TAG, "CoC Mission ditandai selesai hari ini (orders=${res.ordersCompleted}, sisa=0)")
                    } else if (res.hitBlocker || (remAfter != null && remAfter > 0)) {
                        // Jika mata uang habis / blocker / belum tuntas -> cooldown 60 menit supaya
                        // orchestrator langsung lanjut ke Daily/Garden tanpa loop ketat.
                        cocCooldownUntilMs = System.currentTimeMillis() + 60 * 60_000L
                    }
                    markGardenActivity()
                    setGardenPaused(false)
                    handler.post {
                        if (isRunning()) launchOrchestratorDecide(isAlreadyAtGarden = false)
                    }
                    Log.d(TAG, "=== COC MISSION selesai (orders=${res.ordersCompleted}, sisa=${res.remainingOrders}, blocker=${res.hitBlocker}, reason=${res.stopReason}), evaluasi ulang ===")
                }
                floatingControl()?.refreshState()
            }
        }
    }

    fun startEndlessTower(
        targetFloor: Int = BotConfig.load(service).etTargetFloor,
        maxDeaths: Int = BotConfig.load(service).etMaxDeaths,
        autoBuyKey: Boolean = BotConfig.load(service).etAutoBuyKey
    ) {
        if (isGardenPaused() || isHandlingCaptcha()) {
            Log.w(TAG, "Endless Tower ditolak: bot sedang sibuk (paused=${isGardenPaused()} captcha=${isHandlingCaptcha()})")
            hud("⚠ ET ditolak, bot sibuk")
            return
        }
        cancelAllActiveWork(
            cancelOrchestrator = false,
            cancelDaily = true,
            cancelOdin = true,
            cancelGuildOrder = true,
            cancelCoc = true,
            cancelEndlessTower = true
        )
        orchestrator.setPhase(BotPhase.ENDLESS_TOWER)
        setGardenPaused(true)
        handler.removeCallbacks(gardenLoop())
        endlessTowerJob = scope.launch {
            var res = EndlessTowerResult(0, 0, 0, 0, hitBlocker = false, stopReason = "init")
            try {
                res = endlessTowerRunner.run(
                    targetFloor = targetFloor,
                    maxDeaths = maxDeaths,
                    autoBuyKey = autoBuyKey
                )
            } catch (_: kotlinx.coroutines.CancellationException) {
                Log.d(TAG, "Endless Tower dihentikan oleh user (STOP)")
            } catch (t: Throwable) {
                Log.e(TAG, "Endless Tower crash: ${t.javaClass.simpleName}: ${t.message}")
                hud("💥 ET error")
                res = EndlessTowerResult(0, 0, 0, 0, hitBlocker = true, stopReason = t.message ?: "crash")
            } finally {
                endlessTowerJob = null
                if (!isRunning()) {
                    setGardenPaused(false)
                    orchestrator.setPhase(BotPhase.IDLE)
                    Log.d(TAG, "=== ENDLESS TOWER dihentikan (bot OFF) ===")
                } else {
                    markGardenActivity()
                    setGardenPaused(false)
                    orchestrator.setPhase(BotPhase.IDLE)
                    hud("🗼 ET selesai: F${res.highestFloor} (Angeling +${res.angelingBought})")
                    Log.d(TAG, "=== ENDLESS TOWER selesai (highest=F${res.highestFloor}, cleared=${res.floorsCleared}, angeling=${res.angelingBought}, deaths=${res.deaths}, reason=${res.stopReason}) ===")
                }
                floatingControl()?.refreshState()
            }
        }
    }

    /**
     * Jalankan pembakaran Odin ke monster (Recommended Training Points).
     * Mengikuti kontrak pause/resume yang sama dengan startDailyMission().
     */
    fun startOdinBurn(
        staminaDeficit: Int? = null,
        monsterSlotIndex: Int = BotConfig.load(service).monsterSlotIndex
    ) {
        if (isGardenPaused() || isHandlingCaptcha()) {
            Log.w(TAG, "Odin burn ditolak: bot sedang sibuk (paused=${isGardenPaused()} captcha=${isHandlingCaptcha()})")
            return
        }
        cancelAllActiveWork(cancelOrchestrator = false, cancelDaily = true, cancelOdin = true)
        orchestrator.setPhase(BotPhase.BURN_ODIN)
        setGardenPaused(true)
        handler.removeCallbacks(gardenLoop())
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
                if (!isRunning()) {
                    setGardenPaused(false)
                    orchestrator.setPhase(BotPhase.IDLE)
                    Log.d(TAG, "=== ODIN BURN dihentikan (bot OFF) ===")
                } else {
                    val stillHigh = lastOdin != null && lastOdin >= BotConfig.load(service).odinHighThreshold
                    odinDrainPending = stillHigh
                    // Pertahankan lastReadStaminaMax agar kapasitas stamina akun (mis. 4000) tetap diingat.
                    lastReadStamina = null
                    // Cegah loop ketat hanya jika burnOdin keluar tanpa berhasil membakar Odin (< 50).
                    if (burned < 50) {
                        odinBurnCooldownUntilMs = System.currentTimeMillis() + 120_000L
                    }
                    markGardenActivity()
                    setGardenPaused(false)
                    handler.post {
                        if (isRunning()) launchOrchestratorDecide(isAlreadyAtGarden = false)
                    }
                    Log.d(TAG, "=== ODIN BURN selesai (lastOdin=$lastOdin, burned=$burned), evaluasi ulang ===")
                }
                floatingControl()?.refreshState()
            }
        }
    }

    /**
     * Satu koordinator pembatalan untuk seluruh job & timer aktif — menjamin tidak pernah ada
     * dua fitur atau dua rantai gardenLoop yang berjalan bersamaan dan saling berebut tap layar.
     */
    fun cancelAllActiveWork(
        cancelOrchestrator: Boolean = true,
        cancelDaily: Boolean = true,
        cancelOdin: Boolean = true,
        cancelHunt: Boolean = true,
        cancelGuildOrder: Boolean = true,
        cancelCoc: Boolean = true,
        cancelEndlessTower: Boolean = true
    ) {
        bumpLoopGeneration()
        handler.removeCallbacks(gardenLoop())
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
        if (cancelCoc) {
            cocMissionJob?.cancel()
            cocMissionJob = null
        }
        if (cancelEndlessTower) {
            endlessTowerJob?.cancel()
            endlessTowerJob = null
        }
        if (cancelOrchestrator) {
            orchestratorJob?.cancel()
            orchestratorJob = null
        }
        setOcrInProgress(false)
    }

    /**
     * Evaluasi kondisi nyata (Odin, Stamina, Carnival) lalu jalankan fase berikutnya secara otomatis.
     * Menjadi jantung loop 24/7 setelah START maupun setiap kali satu tugas selesai.
     */
    fun launchOrchestratorDecide(isAlreadyAtGarden: Boolean = false) {
        if (!isRunning() || isGardenPaused() || isHandlingCaptcha()) return
        cancelAllActiveWork(cancelOrchestrator = true)
        setGardenPaused(true)
        orchestratorJob = scope.launch {
            try {
                val decision = orchestrator.decide(isAlreadyAtGarden, lastReadStamina, lastReadStaminaMax)
                if (!isRunning()) return@launch
                when (decision) {
                    is BotDecision.BurnOdin -> executeBurnOdinDecision(decision)
                    is BotDecision.RunDailyMission -> executeDailyMissionDecision(decision)
                    is BotDecision.RunGuildOrders -> executeGuildOrdersDecision(decision)
                    is BotDecision.RunCocMission -> executeCocMissionDecision(decision)
                    is BotDecision.HuntMonster -> executeHuntDecision(decision)
                    is BotDecision.StartGardening ->
                        if (executeGardeningDecision(decision)) return@launch
                    is BotDecision.IdleWait -> executeIdleWaitDecision(decision, isAlreadyAtGarden)
                }
            } catch (_: kotlinx.coroutines.CancellationException) {
                setGardenPaused(false)
            } catch (t: Throwable) {
                Log.e(TAG, "BotOrchestrator error: ${t.javaClass.simpleName}: ${t.message}")
                setGardenPaused(false)
                if (isRunning()) {
                    handler.post { if (isRunning()) handler.postDelayed(gardenLoop(), 5000) }
                }
            } finally {
                orchestratorJob = null
                floatingControl()?.refreshState()
            }
        }
    }

    private suspend fun executeBurnOdinDecision(decision: BotDecision.BurnOdin) {
        atMonsterSpot = false
        odinDrainPending = decision.odin >= BotConfig.load(service).odinHighThreshold
        hud("🔥 isi stamina (${decision.stamCur}/${decision.stamMax}) via Odin")
        setGardenPaused(false)
        handler.post {
            if (isRunning()) {
                startOdinBurn(
                    staminaDeficit = decision.deficit,
                    monsterSlotIndex = decision.monsterSlotIndex
                )
            }
        }
    }

    private suspend fun executeDailyMissionDecision(decision: BotDecision.RunDailyMission) {
        atMonsterSpot = false
        try { odinManager.ensureAutoFightOff() } catch (_: Throwable) {}
        orchestrator.setPhase(BotPhase.DAILY_MISSION)
        setGardenPaused(false)
        handler.post {
            if (isRunning()) startDailyMission(decision.remaining)
        }
    }

    private suspend fun executeGuildOrdersDecision(decision: BotDecision.RunGuildOrders) {
        atMonsterSpot = false
        try { odinManager.ensureAutoFightOff() } catch (_: Throwable) {}
        orchestrator.setPhase(BotPhase.GUILD_ORDERS)
        setGardenPaused(false)
        handler.post {
            if (isRunning()) startGuildOrders(decision.remaining)
        }
    }

    private suspend fun executeCocMissionDecision(decision: BotDecision.RunCocMission) {
        atMonsterSpot = false
        try { odinManager.ensureAutoFightOff() } catch (_: Throwable) {}
        orchestrator.setPhase(BotPhase.COC_MISSION)
        setGardenPaused(false)
        handler.post {
            if (isRunning()) startCocMission(decision.merchantGroup)
        }
    }

    private suspend fun executeHuntDecision(decision: BotDecision.HuntMonster) {
        setGardenPaused(false)
        handler.post {
            if (isRunning()) {
                startHuntMonster(
                    reason = decision.reason,
                    durationMs = decision.durationMs,
                    monsterSlotIndex = decision.monsterSlotIndex,
                    waitForGardenWindow = decision.waitForGardenWindow
                )
            }
        }
    }

    /** Return true bila alur berhenti di sini (navigasi gagal -> idle wait), false bila lanjut ke gardenLoop. */
    private suspend fun executeGardeningDecision(decision: BotDecision.StartGardening): Boolean {
        atMonsterSpot = false
        odinDrainPending = decision.highOdin
        orchestrator.setPhase(BotPhase.GARDENING)
        val navOk = navigateToGardenIfNeeded(decision)
        if (decision.needsNavigate && !navOk && isRunning()) {
            // Jangan pernah jalankan gardenLoop di map monster kalau navigasi gagal.
            orchestrator.setPhase(BotPhase.IDLE_WAIT)
            hud("⚠ gagal ke kebun, ulang 30d")
            setGardenPaused(false)
            val wake = Runnable {
                if (isRunning()) launchOrchestratorDecide(isAlreadyAtGarden = false)
            }
            idleWakeupRunnable = wake
            handler.postDelayed(wake, 30_000L)
            return true
        }
        if (isRunning()) {
            markGardenActivity()
            setGardenPaused(false)
            handler.post {
                if (isRunning()) handler.postDelayed(gardenLoop(), 2000)
            }
        } else {
            setGardenPaused(false)
        }
        return false
    }

    private suspend fun navigateToGardenIfNeeded(decision: BotDecision.StartGardening): Boolean {
        var navOk = true
        if (decision.needsNavigate && isRunning()) {
            navOk = false
            try {
                odinManager.ensureAutoFightOff()
                setCurrentCity(null)
                setCurrentPlantId(null)
                reloadPlantSelection()
                if (weatherScanner.shouldScan() && isRunning()) {
                    hud("🌦 scan cuaca dulu...")
                    weatherScanner.scan()
                }
                for (navTry in 1..2) {
                    if (!isRunning()) break
                    navOk = planAndNavigate(true)
                    if (navOk) break
                    if (navTry < 2 && isRunning()) {
                        Log.w(TAG, "navigasi ke kebun gagal (percobaan $navTry/2) -> tutup panel & coba lagi")
                        try { cityNavigator().closePanels() } catch (_: Throwable) {}
                        kotlinx.coroutines.delay(3000)
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "navigasi ke kebun gagal: ${t.message}")
                navOk = false
            }
        }
        return navOk
    }

    private suspend fun executeIdleWaitDecision(decision: BotDecision.IdleWait, isAlreadyAtGarden: Boolean) {
        orchestrator.setPhase(BotPhase.IDLE_WAIT)
        hud("⏳ ${decision.reason} (${decision.waitMs / 1000}s)")
        setGardenPaused(false)
        val wake = Runnable {
            if (isRunning()) launchOrchestratorDecide(isAlreadyAtGarden)
        }
        idleWakeupRunnable = wake
        handler.postDelayed(wake, decision.waitMs)
    }

    fun startHuntMonster(
        reason: String,
        durationMs: Long,
        monsterSlotIndex: Int,
        waitForGardenWindow: Boolean
    ) {
        if (isGardenPaused() || isHandlingCaptcha()) {
            Log.w(TAG, "Hunt monster ditolak: bot sedang sibuk (paused=${isGardenPaused()} captcha=${isHandlingCaptcha()})")
            return
        }
        cancelAllActiveWork(cancelOrchestrator = false, cancelDaily = true, cancelOdin = true, cancelHunt = true)
        orchestrator.setPhase(BotPhase.HUNT_MONSTER)
        setGardenPaused(true)
        huntMonsterJob = scope.launch {
            var ok = false
            try {
                ok = odinManager.huntMonsters(
                    durationMs = durationMs,
                    monsterSlotIndex = monsterSlotIndex,
                    alreadyAtSpot = atMonsterSpot,
                    reason = reason,
                    shouldStop = {
                        !isRunning() || orchestrator.hasDayRolledOver() ||
                            (waitForGardenWindow &&
                                (screenAnalyzer.shouldGardenNow() || screenAnalyzer.millisUntilNextWindow() <= BotOrchestrator.HUNT_RETURN_LEAD_MS))
                    }
                )
            } catch (_: kotlinx.coroutines.CancellationException) {
                Log.d(TAG, "Hunt monster dihentikan oleh user (STOP)")
            } catch (t: Throwable) {
                Log.e(TAG, "Hunt monster crash: ${t.javaClass.simpleName}: ${t.message}")
                hud("💥 hunt monster error")
            } finally {
                huntMonsterJob = null
                if (!isRunning()) {
                    atMonsterSpot = false
                    setGardenPaused(false)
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
                    setGardenPaused(false)
                    handler.post {
                        if (isRunning()) launchOrchestratorDecide(isAlreadyAtGarden = false)
                    }
                    Log.d(TAG, "=== HUNT MONSTER selesai (ok=$ok, atMonsterSpot=$atMonsterSpot), evaluasi ulang ===")
                }
                floatingControl()?.refreshState()
            }
        }
    }
}