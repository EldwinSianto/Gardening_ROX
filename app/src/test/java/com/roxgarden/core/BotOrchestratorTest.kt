package com.roxgarden.core

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import com.roxgarden.daily.CarnivalScanner

class BotOrchestratorTest {

    private fun makeOrchestrator(
        settings: BotSettings,
        odin: Int?,
        stamina: Pair<Int, Int>?,
        dailyRemaining: Int = 0,
        guildRemaining: Int = 0,
        cocRemaining: Int = 0,
        inWindow: Boolean = true,
        nextWindowMs: Long = 0L,
        huntCooldown: Boolean = false,
        guildCooldown: Boolean = false,
        cocCooldown: Boolean = false
    ): BotOrchestrator {
        val snap = CarnivalSnapshot(
            panelOpen = true,
            tasks = mapOf(
                CarnivalTaskId.MISSION_BOARD to CarnivalTaskStatus(
                    id = CarnivalTaskId.MISSION_BOARD,
                    done = dailyRemaining <= 0,
                    current = 10 - dailyRemaining,
                    max = 10,
                    remaining = dailyRemaining,
                    cardX = null,
                    cardY = null
                ),
                CarnivalTaskId.GUILD_ORDERS to CarnivalTaskStatus(
                    id = CarnivalTaskId.GUILD_ORDERS,
                    done = guildRemaining <= 0,
                    current = 8 - guildRemaining,
                    max = 8,
                    remaining = guildRemaining,
                    cardX = null,
                    cardY = null
                ),
                CarnivalTaskId.CHAMBER_OF_COMMERCE to CarnivalTaskStatus(
                    id = CarnivalTaskId.CHAMBER_OF_COMMERCE,
                    done = cocRemaining <= 0,
                    current = 10 - cocRemaining,
                    max = 10,
                    remaining = cocRemaining,
                    cardX = null,
                    cardY = null
                )
            ),
            dayKey = "2026-12-11",
            scannedAtMs = 1_000_000L
        )
        return BotOrchestrator(
            loadSettings = { settings },
            readTopLeftHud = { HudTopLeftReading(odin, stamina) },
            readStaminaFromProfile = { stamina },
            scanCarnival = { snap },
            isOdinBurnInCooldown = { false },
            isInGardenWindow = { inWindow },
            millisUntilNextGardenWindow = { nextWindowMs },
            isHuntInCooldown = { huntCooldown },
            isGuildOrdersInCooldown = { guildCooldown },
            isCocInCooldown = { cocCooldown },
            hud = {},
            onPhaseChanged = {}
        )
    }

    @Test
    fun outsideWindowLongWaitWithHighOdinSwitchesToHuntAndReturnsBeforeWindow() = runBlocking {
        val orch = makeOrchestrator(
            settings = BotSettings(enableOdinBurn = true, enableDailyMission = true, enableGardening = true, enableIdleHunt = true),
            odin = 9200,
            stamina = 4000 to 4000,
            dailyRemaining = 10,
            inWindow = false,
            nextWindowMs = 30 * 60_000L
        )
        val decision = orch.decide(isAlreadyAtGarden = true, cachedStamCur = 4000, cachedStamMax = 4000)
        assertTrue(decision is BotDecision.HuntMonster)
        val hunt = decision as BotDecision.HuntMonster
        assertTrue(hunt.waitForGardenWindow)
        assertEquals(30 * 60_000L - BotOrchestrator.HUNT_RETURN_LEAD_MS, hunt.durationMs)
    }

    @Test
    fun outsideWindowShortWaitUnderThreeMinutesStaysGardening() = runBlocking {
        val orch = makeOrchestrator(
            settings = BotSettings(enableOdinBurn = true, enableDailyMission = true, enableGardening = true, enableIdleHunt = true),
            odin = 9200,
            stamina = 4000 to 4000,
            dailyRemaining = 0,
            inWindow = false,
            nextWindowMs = 2 * 60_000L
        )
        val decision = orch.decide(isAlreadyAtGarden = true, cachedStamCur = 4000, cachedStamMax = 4000)
        assertTrue(decision is BotDecision.StartGardening)
    }

    @Test
    fun outsideWindowWithLowOdinRunsDailyMissionFirst() = runBlocking {
        val orch = makeOrchestrator(
            settings = BotSettings(enableOdinBurn = true, enableDailyMission = true, enableGardening = true, enableIdleHunt = true),
            odin = 5000,
            stamina = 4000 to 4000,
            dailyRemaining = 5,
            inWindow = false,
            nextWindowMs = 30 * 60_000L
        )
        val decision = orch.decide(isAlreadyAtGarden = true, cachedStamCur = 4000, cachedStamMax = 4000)
        assertTrue(decision is BotDecision.RunDailyMission)
        assertEquals(5, (decision as BotDecision.RunDailyMission).remaining)
    }

    @Test
    fun emptyStaminaAndOdinHuntsWhenIdleHuntEnabled() = runBlocking {
        val orch = makeOrchestrator(
            settings = BotSettings(enableOdinBurn = true, enableDailyMission = true, enableGardening = true, enableIdleHunt = true),
            odin = 0,
            stamina = 0 to 4000,
            dailyRemaining = 0,
            inWindow = true
        )
        val decision = orch.decide(isAlreadyAtGarden = true, cachedStamCur = 0, cachedStamMax = 4000)
        assertTrue(decision is BotDecision.HuntMonster)
        val hunt = decision as BotDecision.HuntMonster
        assertFalse(hunt.waitForGardenWindow)
        assertEquals(BotOrchestrator.IDLE_HUNT_CHUNK_MS, hunt.durationMs)
    }

    @Test
    fun emptyStaminaAndOdinWaitsWhenIdleHuntDisabledOrCooldown() = runBlocking {
        val orchDisabled = makeOrchestrator(
            settings = BotSettings(enableIdleHunt = false),
            odin = 0,
            stamina = 0 to 4000,
            dailyRemaining = 0
        )
        assertTrue(orchDisabled.decide(true, 0, 4000) is BotDecision.IdleWait)

        val orchCooldown = makeOrchestrator(
            settings = BotSettings(enableIdleHunt = true),
            odin = 0,
            stamina = 0 to 4000,
            dailyRemaining = 0,
            huntCooldown = true
        )
        assertTrue(orchCooldown.decide(true, 0, 4000) is BotDecision.IdleWait)
    }

    @Test
    fun insideWindowWithFullStaminaAndDailyDoneGardensNormally() = runBlocking {
        val orch = makeOrchestrator(
            settings = BotSettings(enableOdinBurn = true, enableDailyMission = true, enableGardening = true, enableIdleHunt = true),
            odin = 6000,
            stamina = 4000 to 4000,
            dailyRemaining = 0,
            inWindow = true
        )
        val decision = orch.decide(isAlreadyAtGarden = true, cachedStamCur = 4000, cachedStamMax = 4000)
        assertTrue(decision is BotDecision.StartGardening)
    }

    @Test
    fun lowOdinRunsGuildOrdersBeforeDailyAndFallsThroughWhenCooldown() = runBlocking {
        val orch = makeOrchestrator(
            settings = BotSettings(enableOdinBurn = true, enableDailyMission = true, enableGuildOrders = true, enableGardening = true),
            odin = 5000,
            stamina = 4000 to 4000,
            dailyRemaining = 5,
            guildRemaining = 6,
            guildCooldown = false
        )
        val first = orch.decide(isAlreadyAtGarden = true, cachedStamCur = 4000, cachedStamMax = 4000)
        assertTrue(first is BotDecision.RunGuildOrders)
        assertEquals(6, (first as BotDecision.RunGuildOrders).remaining)

        val orchCooldown = makeOrchestrator(
            settings = BotSettings(enableOdinBurn = true, enableDailyMission = true, enableGuildOrders = true, enableGardening = true),
            odin = 5000,
            stamina = 4000 to 4000,
            dailyRemaining = 5,
            guildRemaining = 6,
            guildCooldown = true
        )
        val second = orchCooldown.decide(isAlreadyAtGarden = true, cachedStamCur = 4000, cachedStamMax = 4000)
        assertTrue(second is BotDecision.RunDailyMission)
        assertEquals(5, (second as BotDecision.RunDailyMission).remaining)
    }

    @Test
    fun skipsCarnivalWhenBothGuildAndDailyDoneToday() = runBlocking {
        var carnivalScanned = false
        val orch = BotOrchestrator(
            loadSettings = { BotSettings(enableOdinBurn = true, enableDailyMission = true, enableGuildOrders = true, enableGardening = true) },
            readTopLeftHud = { HudTopLeftReading(5000, 4000 to 4000) },
            readStaminaFromProfile = { 4000 to 4000 },
            scanCarnival = {
                carnivalScanned = true
                CarnivalSnapshot(false, emptyMap(), "2026-12-12", 1_000_000L)
            },
            isOdinBurnInCooldown = { false },
            isInGardenWindow = { true },
            isGuildOrdersDoneToday = { true },
            isDailyMissionDoneToday = { true },
            hud = {},
            onPhaseChanged = {}
        )
        val decision = orch.decide(isAlreadyAtGarden = true, cachedStamCur = 4000, cachedStamMax = 4000)
        assertFalse("Carnival tidak boleh dibuka kalau Guild & Daily sudah selesai hari ini", carnivalScanned)
        assertTrue(decision is BotDecision.StartGardening)
    }

    @Test
    fun recordsDoneTaskFromCarnivalAndRespectsDailyCooldown() = runBlocking {
        val marked = mutableListOf<CarnivalTaskId>()
        val snap = CarnivalSnapshot(
            panelOpen = true,
            tasks = mapOf(
                CarnivalTaskId.GUILD_ORDERS to CarnivalTaskStatus(CarnivalTaskId.GUILD_ORDERS, done = true, current = null, max = null, remaining = 0, cardX = null, cardY = null),
                CarnivalTaskId.MISSION_BOARD to CarnivalTaskStatus(CarnivalTaskId.MISSION_BOARD, done = false, current = 4, max = 10, remaining = 6, cardX = null, cardY = null)
            ),
            dayKey = "2026-12-12",
            scannedAtMs = 1_000_000L
        )
        val orch = BotOrchestrator(
            loadSettings = { BotSettings(enableDailyMission = true, enableGuildOrders = true, enableGardening = true) },
            readTopLeftHud = { HudTopLeftReading(5000, 4000 to 4000) },
            readStaminaFromProfile = { 4000 to 4000 },
            scanCarnival = { snap },
            isOdinBurnInCooldown = { false },
            isInGardenWindow = { true },
            isDailyMissionInCooldown = { true },
            onTaskConfirmedDoneToday = { id, _ -> marked.add(id) },
            hud = {},
            onPhaseChanged = {}
        )
        val decision = orch.decide(isAlreadyAtGarden = true, cachedStamCur = 4000, cachedStamMax = 4000)
        assertTrue("Guild Orders yang centang hijau harus ditandai selesai hari ini", CarnivalTaskId.GUILD_ORDERS in marked)
        assertTrue("Saat Daily cooldown aktif, langsung lanjut Gardening", decision is BotDecision.StartGardening)
    }

    @Test
    fun computeVividGreenRatioDetectsGreenCheckmarkAndRejectsNeutralBackground() {
        val w = 40; val h = 40
        val neutral = IntArray(w * h) { (0xff shl 24) or (230 shl 16) or (225 shl 8) or 210 }
        assertEquals(0.0, CarnivalScanner.computeVividGreenRatio(neutral, w, h, 0, 0, w, h), 0.0001)

        val withCheck = neutral.copyOf()
        for (y in 15 until 25) {
            for (x in 15 until 25) {
                withCheck[y * w + x] = (0xff shl 24) or (50 shl 16) or (195 shl 8) or 60
            }
        }
        val ratio = CarnivalScanner.computeVividGreenRatio(withCheck, w, h, 0, 0, w, h)
        assertTrue("Rasio centang hijau harus >= threshold ($ratio)", ratio >= CarnivalScanner.GREEN_CHECK_RATIO_THRESHOLD)
    }

    @Test
    fun lowOdinRunsCocAfterGuildAndBeforeDailyAndRespectsCooldown() = runBlocking {
        val cfg = BotSettings(
            enableOdinBurn = true,
            enableDailyMission = true,
            enableGuildOrders = true,
            enableCoc = true,
            cocMerchantGroup = CocMerchantGroup.KINGDOM_ARMAMENT,
            enableGardening = true
        )
        val orch = makeOrchestrator(
            settings = cfg,
            odin = 5000,
            stamina = 4000 to 4000,
            dailyRemaining = 10,
            guildRemaining = 0,
            cocRemaining = 10,
            cocCooldown = false
        )
        val first = orch.decide(isAlreadyAtGarden = true, cachedStamCur = 4000, cachedStamMax = 4000)
        assertTrue("Harus memilih RunCocMission setelah Guild selesai dan sebelum Daily", first is BotDecision.RunCocMission)
        assertEquals(CocMerchantGroup.KINGDOM_ARMAMENT, (first as BotDecision.RunCocMission).merchantGroup)

        val orchCooldown = makeOrchestrator(
            settings = cfg,
            odin = 5000,
            stamina = 4000 to 4000,
            dailyRemaining = 10,
            guildRemaining = 0,
            cocRemaining = 10,
            cocCooldown = true
        )
        val second = orchCooldown.decide(isAlreadyAtGarden = true, cachedStamCur = 4000, cachedStamMax = 4000)
        assertTrue("Saat CoC cooldown, harus lanjut ke Daily Mission", second is BotDecision.RunDailyMission)
    }

    @Test
    fun skipsCarnivalWhenGuildCocAndDailyAllDoneToday() = runBlocking {
        var scanned = false
        val orch = BotOrchestrator(
            loadSettings = {
                BotSettings(enableGuildOrders = true, enableCoc = true, enableDailyMission = true, enableGardening = true)
            },
            readTopLeftHud = { HudTopLeftReading(5000, 4000 to 4000) },
            readStaminaFromProfile = { 4000 to 4000 },
            scanCarnival = {
                scanned = true
                CarnivalSnapshot(false, emptyMap(), "2026-12-13", 1_000_000L)
            },
            isOdinBurnInCooldown = { false },
            isInGardenWindow = { true },
            isGuildOrdersDoneToday = { true },
            isCocDoneToday = { true },
            isDailyMissionDoneToday = { true },
            hud = {},
            onPhaseChanged = {}
        )
        val decision = orch.decide(isAlreadyAtGarden = true, cachedStamCur = 4000, cachedStamMax = 4000)
        assertFalse("Carnival tidak boleh dibuka kalau Guild, CoC & Daily semua selesai hari ini", scanned)
        assertTrue(decision is BotDecision.StartGardening)
    }
}
