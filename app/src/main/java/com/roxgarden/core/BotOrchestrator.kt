package com.roxgarden.core

import android.util.Log
import kotlinx.coroutines.delay

enum class BotPhase(val badge: String) {
    IDLE("IDLE"),
    DECIDING("CEK"),
    BURN_ODIN("🔥 ODIN"),
    DAILY_MISSION("🎯 DAILY"),
    GUILD_ORDERS("📜 GUILD"),
    COC_MISSION("🪙 COC"),
    ENDLESS_TOWER("🗼 ET"),
    GARDENING("🌱 GARDEN"),
    HUNT_MONSTER("⚔ HUNT"),
    IDLE_WAIT("⏳ WAIT")
}

sealed class BotDecision {
    data class BurnOdin(
        val deficit: Int,
        val odin: Int,
        val stamCur: Int,
        val stamMax: Int,
        val monsterSlotIndex: Int
    ) : BotDecision()

    data class RunDailyMission(val remaining: Int) : BotDecision()

    data class RunGuildOrders(val remaining: Int) : BotDecision()

    data class RunCocMission(val merchantGroup: CocMerchantGroup) : BotDecision()

    data class StartGardening(val needsNavigate: Boolean, val highOdin: Boolean) : BotDecision()

    data class HuntMonster(
        val reason: String,
        val durationMs: Long,
        val monsterSlotIndex: Int,
        val waitForGardenWindow: Boolean
    ) : BotDecision()

    data class IdleWait(val reason: String, val waitMs: Long) : BotDecision()
}

/**
 * Otak terpusat Full-Auto 24/7.
 *
 * Setiap kali satu aktivitas selesai (atau saat START / pergantian hari 05:05),
 * [decide] mengevaluasi kondisi nyata di game (Odin, Stamina, dan status Carnival)
 * lalu memilih tugas berikutnya tanpa perlu STOP/START manual.
 */
class BotOrchestrator(
    private val loadSettings: () -> BotSettings,
    private val readTopLeftHud: suspend () -> HudTopLeftReading,
    private val readStaminaFromProfile: suspend () -> Pair<Int, Int>?,
    private val scanCarnival: suspend (forceRefresh: Boolean) -> CarnivalSnapshot,
    private val isOdinBurnInCooldown: () -> Boolean,
    private val isInGardenWindow: () -> Boolean = { true },
    private val millisUntilNextGardenWindow: () -> Long = { 0L },
    private val isHuntInCooldown: () -> Boolean = { false },
    private val isGuildOrdersInCooldown: () -> Boolean = { false },
    private val isDailyMissionInCooldown: () -> Boolean = { false },
    private val isCocInCooldown: () -> Boolean = { false },
    private val isGuildOrdersDoneToday: (String) -> Boolean = { false },
    private val isDailyMissionDoneToday: (String) -> Boolean = { false },
    private val isCocDoneToday: (String) -> Boolean = { false },
    private val onTaskConfirmedDoneToday: (CarnivalTaskId, String) -> Unit = { _, _ -> },
    private val hud: (String) -> Unit,
    private val onPhaseChanged: (BotPhase) -> Unit
) {
    companion object {
        private const val TAG = "BotOrchestrator"
        // Minimal jeda 3 menit di luar window G1/G2 agar sebanding dengan waktu jalan bolak-balik map.
        const val MIN_IDLE_HUNT_WINDOW_MS = 3 * 60_000L
        // Pulang 90 detik sebelum window gardening buka supaya tiba di kebun tepat waktu.
        const val HUNT_RETURN_LEAD_MS = 90_000L
        // Durasi per sesi hunt sela saat stamina & Odin habis sebelum evaluasi ulang.
        const val IDLE_HUNT_CHUNK_MS = 15 * 60_000L
    }

    @Volatile var phase: BotPhase = BotPhase.IDLE
        private set

    @Volatile var lastDayKey: String = BotConfig.dailyResetKey()
        private set

    fun hasDayRolledOver(): Boolean = BotConfig.dailyResetKey() != lastDayKey

    fun setPhase(p: BotPhase) {
        if (phase != p) {
            phase = p
            onPhaseChanged(p)
        }
    }

    suspend fun decide(
        isAlreadyAtGarden: Boolean,
        cachedStamCur: Int?,
        cachedStamMax: Int?
    ): BotDecision {
        setPhase(BotPhase.DECIDING)
        val cfg = loadSettings()
        val todayKey = BotConfig.dailyResetKey()
        val dayChanged = todayKey != lastDayKey
        lastDayKey = todayKey

        var hudReading = try { readTopLeftHud() } catch (_: Throwable) { HudTopLeftReading(null, null) }
        if (hudReading.odin == null) {
            delay(1100)
            hudReading = try { readTopLeftHud() } catch (_: Throwable) { hudReading }
        }
        val odin = hudReading.odin

        var profStam: Pair<Int, Int>? = null
        if (hudReading.stamina == null && cfg.enableOdinBurn &&
            (odin == null || odin >= cfg.odinMinBurn)) {
            hud("🔍 cek stamina via Profil...")
            profStam = try { readStaminaFromProfile() } catch (_: Throwable) { null }
        }

        val effectiveStam = hudReading.stamina
            ?: profStam
            ?: cachedStamCur?.let { it to (cachedStamMax ?: 2000) }

        // Prioritas 1: Jika Odin ada dan Stamina belum penuh -> isi penuh Stamina lewat monster dulu.
        if (cfg.enableOdinBurn && !isOdinBurnInCooldown() &&
            odin != null && odin >= cfg.odinMinBurn &&
            effectiveStam != null &&
            !StaminaRules.isStaminaFull(effectiveStam.first, effectiveStam.second, cfg.staminaFullMargin)) {
            val deficit = (effectiveStam.second - effectiveStam.first).coerceAtLeast(0)
            Log.d(TAG, "DECIDE -> BURN_ODIN (stam=${effectiveStam.first}/${effectiveStam.second}, odin=$odin)")
            return BotDecision.BurnOdin(
                deficit = deficit,
                odin = odin,
                stamCur = effectiveStam.first,
                stamMax = effectiveStam.second,
                monsterSlotIndex = cfg.monsterSlotIndex
            )
        }

        // Prioritas 2: Stamina sudah penuh & Odin >= ambang tinggi -> tunda Daily, habiskan stamina di kebun dulu.
        if (cfg.enableGardening && odin != null && odin >= cfg.odinHighThreshold) {
            if (!isInGardenWindow()) {
                val waitMs = millisUntilNextGardenWindow()
                if (cfg.enableIdleHunt && !isHuntInCooldown() && waitMs >= MIN_IDLE_HUNT_WINDOW_MS) {
                    val huntMs = (waitMs - HUNT_RETURN_LEAD_MS).coerceAtLeast(60_000L)
                    Log.d(TAG, "DECIDE -> HUNT_MONSTER (jeda window G1/G2 ${waitMs / 1000}s, hunt=${huntMs / 1000}s, odin=$odin)")
                    return BotDecision.HuntMonster("jeda window G1/G2", huntMs, cfg.monsterSlotIndex, waitForGardenWindow = true)
                }
            }
            Log.d(TAG, "DECIDE -> GARDENING (stamina penuh, Odin=$odin >= ${cfg.odinHighThreshold})")
            return BotDecision.StartGardening(
                needsNavigate = !isAlreadyAtGarden && hudReading.stamina == null,
                highOdin = true
            )
        }

        // Prioritas 3: Cek Carnival untuk Guild Orders, CoC Mission & Daily Mission Board (ketika Odin < ambang tinggi).
        if (odin == null || odin < cfg.odinHighThreshold) {
            val wantGuild = cfg.enableGuildOrders && !isGuildOrdersInCooldown() && !isGuildOrdersDoneToday(todayKey)
            val wantCoc = cfg.enableCoc && !isCocInCooldown() && !isCocDoneToday(todayKey)
            val wantDaily = cfg.enableDailyMission && !isDailyMissionInCooldown() && !isDailyMissionDoneToday(todayKey)
            if (wantGuild || wantCoc || wantDaily) {
                val snap = try { scanCarnival(dayChanged) } catch (_: Throwable) {
                    CarnivalSnapshot(false, emptyMap(), todayKey, System.currentTimeMillis())
                }
                if (snap.panelOpen) {
                    if (snap.tasks.containsKey(CarnivalTaskId.GUILD_ORDERS) &&
                        snap.isTaskDone(CarnivalTaskId.GUILD_ORDERS)) {
                        onTaskConfirmedDoneToday(CarnivalTaskId.GUILD_ORDERS, todayKey)
                    }
                    if (snap.tasks.containsKey(CarnivalTaskId.CHAMBER_OF_COMMERCE) &&
                        snap.isTaskDone(CarnivalTaskId.CHAMBER_OF_COMMERCE)) {
                        onTaskConfirmedDoneToday(CarnivalTaskId.CHAMBER_OF_COMMERCE, todayKey)
                    }
                    if (snap.tasks.containsKey(CarnivalTaskId.MISSION_BOARD) &&
                        snap.isTaskDone(CarnivalTaskId.MISSION_BOARD)) {
                        onTaskConfirmedDoneToday(CarnivalTaskId.MISSION_BOARD, todayKey)
                    }
                    if (wantGuild &&
                        snap.tasks.containsKey(CarnivalTaskId.GUILD_ORDERS) &&
                        !snap.isTaskDone(CarnivalTaskId.GUILD_ORDERS)) {
                        val rem = snap.remainingFor(CarnivalTaskId.GUILD_ORDERS, 8)
                        if (rem > 0) {
                            Log.d(TAG, "DECIDE -> GUILD_ORDERS (sisa=$rem, odin=$odin)")
                            return BotDecision.RunGuildOrders(rem)
                        }
                    }
                    if (wantCoc &&
                        snap.tasks.containsKey(CarnivalTaskId.CHAMBER_OF_COMMERCE) &&
                        !snap.isTaskDone(CarnivalTaskId.CHAMBER_OF_COMMERCE)) {
                        Log.d(TAG, "DECIDE -> COC_MISSION (group=${cfg.cocMerchantGroup.id}, odin=$odin)")
                        return BotDecision.RunCocMission(cfg.cocMerchantGroup)
                    }
                    if (wantDaily && !snap.isTaskDone(CarnivalTaskId.MISSION_BOARD)) {
                        val rem = snap.remainingFor(CarnivalTaskId.MISSION_BOARD, 10)
                        Log.d(TAG, "DECIDE -> DAILY_MISSION (sisa=$rem, odin=$odin)")
                        return BotDecision.RunDailyMission(rem)
                    }
                }
            }
        }

        // Prioritas 4: Gardening memakai sisa stamina, atau Hunt Sela saat luar window G1/G2 / stamina+Odin habis.
        if (cfg.enableGardening) {
            if (effectiveStam != null &&
                effectiveStam.first < StaminaRules.STAMINA_EMPTY_THRESHOLD &&
                (odin == null || odin < cfg.odinMinBurn)) {
                if (cfg.enableIdleHunt && !isHuntInCooldown()) {
                    Log.d(TAG, "DECIDE -> HUNT_MONSTER (stamina=${effectiveStam.first} & odin=${odin ?: 0} habis)")
                    return BotDecision.HuntMonster("stamina & Odin habis", IDLE_HUNT_CHUNK_MS, cfg.monsterSlotIndex, waitForGardenWindow = false)
                }
                Log.d(TAG, "DECIDE -> IDLE_WAIT (stamina=${effectiveStam.first} & odin=${odin ?: 0} habis)")
                return BotDecision.IdleWait("stamina & Odin habis", 120_000L)
            }
            if (!isInGardenWindow()) {
                val waitMs = millisUntilNextGardenWindow()
                if (cfg.enableIdleHunt && !isHuntInCooldown() && waitMs >= MIN_IDLE_HUNT_WINDOW_MS) {
                    val huntMs = (waitMs - HUNT_RETURN_LEAD_MS).coerceAtLeast(60_000L)
                    Log.d(TAG, "DECIDE -> HUNT_MONSTER (jeda window G1/G2 ${waitMs / 1000}s, hunt=${huntMs / 1000}s)")
                    return BotDecision.HuntMonster("jeda window G1/G2", huntMs, cfg.monsterSlotIndex, waitForGardenWindow = true)
                }
            }
            Log.d(TAG, "DECIDE -> GARDENING (odin=${odin ?: -1}, stam=${effectiveStam?.first ?: -1})")
            return BotDecision.StartGardening(
                needsNavigate = !isAlreadyAtGarden && hudReading.stamina == null,
                highOdin = false
            )
        }

        if (cfg.enableIdleHunt && !isHuntInCooldown()) {
            Log.d(TAG, "DECIDE -> HUNT_MONSTER (gardening OFF, AFK hunt monster)")
            return BotDecision.HuntMonster("AFK hunt monster", IDLE_HUNT_CHUNK_MS, cfg.monsterSlotIndex, waitForGardenWindow = false)
        }

        Log.d(TAG, "DECIDE -> IDLE_WAIT (semua tugas aktif selesai)")
        return BotDecision.IdleWait("semua tugas selesai", 120_000L)
    }
}
