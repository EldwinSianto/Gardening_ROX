package com.roxgarden.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import com.roxgarden.garden.CityNavigator

class UiScreenGraphTest {

    @Test
    fun hudMainCollapsedAndExpandedIdentifyAsHudMain() {
        val hudCollapsed = (
            "14:02 17ms hp 934658/934658 sp 7285/7285 6379 lv.105 " +
            "quest [main] a folk remedy target location: sograt desert party " +
            "gardening backpack guild mount skills wardrobe life companion pet " +
            "shadow equipment tome of novice home awakening divinity settings world auto"
        ).lowercase()

        val idCollapsed = UiScreenGraph.identify(hudCollapsed)
        assertEquals(ScreenId.HUD_MAIN, idCollapsed.screen)
        assertFalse(UiScreenGraph.isStuckPanel(hudCollapsed))
        assertFalse(UiScreenGraph.isGamePopup(hudCollapsed))

        val hudExpandedTopBar = (
            "glast heim ch 1 exchange center season carnival academy handbook " +
            "mvp top-up kingdom pass rewards battle achievem. reward retrieval " +
            "return challenge kafra plus amazing events pack collection " +
            "backpack gardening quest world"
        ).lowercase()

        val idExpanded = UiScreenGraph.identify(hudExpandedTopBar)
        assertEquals(ScreenId.HUD_MAIN, idExpanded.screen)
        assertFalse(UiScreenGraph.isStuckPanel(hudExpandedTopBar))
        assertFalse(UiScreenGraph.isGamePopup(hudExpandedTopBar))
    }

    @Test
    fun everyCrawledPanelIdentifiesCorrectlyAndHasShortestExitPath() {
        val samples = mapOf(
            ScreenId.LEAVE_DIALOG to "tips are you sure you want to leave the game? cancel confirm",
            ScreenId.ODIN_STAMINA_FULL_DIALOG to "tips your stamina is full. are you sure you want to reactivate odin's blessing? cancel confirm obtain blessing",
            ScreenId.REWARD_RETRIEVAL to "reward retrieval free retrieval chances (0/1) awaiting retrieval retrieve now kafra's vip card",
            ScreenId.GAME_POPUP to "welcome back to midgard unclaimed rewards retrieve now do not remind",
            ScreenId.AUTO_ATTACK_POPUP to "auto attack nearby monsters all monsters alligator",
            ScreenId.GARDENING_ENCYCLOPEDIA to "gardening level:11 gardening encyclopedia:13/105 common area growth time currently gatherable",
            ScreenId.MISSION_BOARD to "mission board mission progress 2/10 quests refresh complete immediately",
            ScreenId.COC_MERCHANT_LIST to "merchant group list kafra cool event corporation cat hand services remaining orders: 7 remaining number of orders resets on every monday",
            ScreenId.WORLD_MAP to "glast heim geffen prontera show affiliated areas hide defending guild",
            ScreenId.ODIN_BLESSING to "odin's blessing killing monsters automatically consumes obtain blessing recommended training points turns off when stamina is full",
            ScreenId.ODIN_TRAINING_POINTS to "odin's blessing recommended training points alligator zenhai marsh seal go",
            ScreenId.CHARACTER_PROFILE to "base stats details other info stamina 3894/4000 stat points",
            ScreenId.LIFE_SKILLS to "life skills in games ro life the skills upgrade function fishing mining gardening",
            ScreenId.CARNIVAL to "carnival trial illusion coc mission endless tower tavern minigame mission board guild orders",
            ScreenId.REGION_MAP to "map info npcs on current map monsters on current map other nearby players lifeskill area quests on current map",
            ScreenId.BACKPACK to "all equipment consumable materials cards search by item name quick organize quick use main-hand off-hand",
            ScreenId.GUILD to "guild guild information guild technology contact guild leader create guild request to join",
            ScreenId.MOUNT to "mount earth dragon cavalry class riding mounted combat canceled mount colorist unlock condition",
            ScreenId.SKILLS to "skills class skills dragon training remaining skill points level up effect fixed cooldown",
            ScreenId.WARDROBE to "wardrobe current class weapon head face mouth outfit search by item name",
            ScreenId.COMPANION to "companion bubbly armor leecher clears all debuffs water/wind enhancement star upgrade",
            ScreenId.PET to "pet yoyo stone toss full energy deploy settings final physical def final aspd",
            ScreenId.SHADOW_EQUIPMENT to "shadow equipment shadow equipment only takes effect equipment requirement awakening quest",
            ScreenId.TOME_OF_NOVICE to "guides discussions profile featured basics build events search return",
            ScreenId.AWAKENING to "weapon awakening pet awakening refine awakening enchant awakening upgrade awakening",
            ScreenId.DIVINITY to "divinity tap the slot to equip divinity divinity set effects divinity attributes",
            ScreenId.SETTINGS to "settings basic graphics gameplay user center volume and sound effect return to character return to login",
            ScreenId.EXCHANGE_CENTER to "exchange center i want to purchase i want to sell bid storage remaining low tax quota",
            ScreenId.SEASON to "gilded sand chronicle tier display event calendar instance odyssey apex arena",
            ScreenId.ACADEMY_HANDBOOK to "adventurer's journey adventure level only view unlocked chasing your dreams",
            ScreenId.MVP_BOARD to "mvp view attempts previous kill item drop spawn location",
            ScreenId.KINGDOM_PASS to "kingdom pass glory pass purchase level purchase glory pass",
            ScreenId.REWARDS to "rewards gift of the kings academic progress daily sign-in bonus",
            ScreenId.BATTLE_ACHIEVEMENT to "battle achievements rookie medal display achievement stars view rewards",
            ScreenId.RETURN_CHALLENGE to "return event total logins challenge quest return pass return to battle and win great rewards",
            ScreenId.KAFRA_PLUS to "kafra plus kafra vip sweet encouragement heartfelt wish special connection view privilege",
            ScreenId.AMAZING_EVENTS to "novice giving back rewards daily diamonds novice chest instantly unlock",
            ScreenId.FROSTBOUND_EVENT to "frostbound exploration winter fortune drop rate snowland news repair the sleigh snowland quest snow shop",
            ScreenId.PACK_COLLECTION to "activity overview growth support pack match preparation pack permanent limited purchase",
            ScreenId.FRIENDS_PANEL to "friends search friends list recent contacts starred friends request list blocked list",
            ScreenId.MAIL_PANEL to "mail system 3/3 1202 update notice validity:5d the rox team claimed",
            ScreenId.CAMERA_MODE to "free lock lv.105 base job lv.38"
        )

        for ((expectedId, sampleText) in samples) {
            val res = UiScreenGraph.identify(sampleText.lowercase())
            assertEquals("Mismatch for $expectedId", expectedId, res.screen)

            val exitPath = UiScreenGraph.shortestExitPath(expectedId, ScreenId.HUD_MAIN)
            assertTrue("Exit path empty for $expectedId", exitPath.isNotEmpty())
            assertEquals("Exit path must end at HUD_MAIN for $expectedId", ScreenId.HUD_MAIN, exitPath.last().to)
        }
    }

    @Test
    fun twoLevelExitPathsWorkAsCalibrated() {
        val worldPath = UiScreenGraph.shortestExitPath(ScreenId.WORLD_MAP, ScreenId.HUD_MAIN)
        assertEquals(2, worldPath.size)
        assertEquals(ScreenId.REGION_MAP, worldPath[0].to)
        assertEquals(ScreenId.HUD_MAIN, worldPath[1].to)

        val odinTpPath = UiScreenGraph.shortestExitPath(ScreenId.ODIN_TRAINING_POINTS, ScreenId.HUD_MAIN)
        assertEquals(2, odinTpPath.size)
        assertEquals(ScreenId.ODIN_BLESSING, odinTpPath[0].to)
        assertEquals(ScreenId.HUD_MAIN, odinTpPath[1].to)

        val gardenPath = UiScreenGraph.shortestExitPath(ScreenId.GARDENING_ENCYCLOPEDIA, ScreenId.HUD_MAIN)
        assertEquals(1, gardenPath.size)
        assertEquals(ScreenId.HUD_MAIN, gardenPath[0].to)
        assertTrue(UiScreenGraph.fallbackCloseAction(ScreenId.GARDENING_ENCYCLOPEDIA) is UiAction.TapFrac)

        val stamFullPath = UiScreenGraph.shortestExitPath(ScreenId.ODIN_STAMINA_FULL_DIALOG, ScreenId.HUD_MAIN)
        assertEquals(2, stamFullPath.size)
        assertEquals(ScreenId.ODIN_BLESSING, stamFullPath[0].to)
        assertTrue(stamFullPath[0].action is UiAction.TapFrac)
        assertEquals(ScreenId.HUD_MAIN, stamFullPath[1].to)
    }

    @Test
    fun blankTextReturnsUnknown() {
        assertEquals(ScreenId.UNKNOWN, UiScreenGraph.identify("").screen)
        assertEquals(ScreenId.UNKNOWN, UiScreenGraph.identify("   ").screen)
    }

    @Test
    fun cityNavigatorPlantNameMatchesCorrectly() {
        assertTrue(CityNavigator.plantNameMatches(listOf("Cactus", "Lv.4 Gathering Materials"), "Cactus"))
        assertFalse(CityNavigator.plantNameMatches(listOf("Chili", "Lv.2 Gathering Materials"), "Cactus"))
        assertFalse(CityNavigator.plantNameMatches(listOf("Wheat", "Lv.1 Gathering Materials"), "Cactus"))
        assertTrue(CityNavigator.plantNameMatches(listOf("Dark Olive", "Lv.8 Gathering Materials"), "Dark Olive"))
        assertTrue(CityNavigator.plantNameMatches(listOf("Dark Oiive", "Lv.8 Gathering Materials"), "Dark Olive"))
    }

    @Test
    fun topToolbarDetectionRequiresHudMainAndToolbarLabels() {
        assertTrue(UiScreenGraph.isTopToolbarLabelsPresent("exchange center frostbound pack collection"))
        assertFalse(UiScreenGraph.isTopToolbarLabelsPresent("quest party backpack guild mount"))

        val hudWithToolbar = "quest party backpack guild mount reward frostbound return retrieval exploration pack collection"
        assertTrue(UiScreenGraph.isTopToolbarExpandedOnHud(hudWithToolbar))

        val hudCollapsed = "quest party backpack guild mount skills wardrobe"
        assertFalse(UiScreenGraph.isTopToolbarExpandedOnHud(hudCollapsed))

        // Modal penuh yang kebetulan memuat kata yang sama tidak boleh dianggap toolbar HUD
        val packCollectionModal = "pack collection event period limited pack"
        assertFalse(UiScreenGraph.isTopToolbarExpandedOnHud(packCollectionModal))
    }

    @Test
    fun characterDeadScreenHasResurrectPath() {
        val deadText = "quest party a star heralding your death flickers in the heavens. resurrect"
        assertEquals(ScreenId.CHARACTER_DEAD, UiScreenGraph.identify(deadText).screen)
        assertTrue(UiScreenGraph.isStuckPanel(deadText))

        val path = UiScreenGraph.shortestExitPath(ScreenId.CHARACTER_DEAD, ScreenId.HUD_MAIN)
        assertEquals(1, path.size)
        val action = path[0].action as UiAction.TapFrac
        assertEquals(UiScreenGraph.RESURRECT_BTN_FX, action.fx)
        assertEquals(UiScreenGraph.RESURRECT_BTN_FY, action.fy)
    }

    @Test
    fun shouldIncludeOcrBoxFiltersChatButAllowsBottomRightResurrect() {
        assertTrue(UiScreenGraph.shouldIncludeOcrBox(0.84f, 0.88f, "resurrect"))
        assertFalse(UiScreenGraph.shouldIncludeOcrBox(0.50f, 0.88f, "resurrect"))
        assertFalse(UiScreenGraph.shouldIncludeOcrBox(0.94f, 0.92f, "settings"))
        assertTrue(UiScreenGraph.shouldIncludeOcrBox(0.50f, 0.50f, "anything"))
    }

    @Test
    fun guildOrderScreensAreIdentifiedAndRecoverable() {
        val boardText = "guild order 75/100 guild pass exp:1 guild funds obtained:50 order resets in: 18:30:40"
        assertEquals(ScreenId.GUILD_ORDER, UiScreenGraph.identify(boardText).screen)
        assertTrue(UiScreenGraph.isStuckPanel(boardText))
        val boardExit = UiScreenGraph.shortestExitPath(ScreenId.GUILD_ORDER, ScreenId.HUD_MAIN)
        assertEquals(1, boardExit.size)
        assertEquals(UiAction.PressBack, boardExit[0].action)

        val submitItemText = "guild order submit item mineral salt no item that meets purchase now view source"
        assertEquals(ScreenId.GUILD_ORDER_SUBMIT_ITEM, UiScreenGraph.identify(submitItemText).screen)
        val subExit = UiScreenGraph.shortestExitPath(ScreenId.GUILD_ORDER_SUBMIT_ITEM, ScreenId.HUD_MAIN)
        assertTrue(subExit.isNotEmpty())
        assertEquals(ScreenId.HUD_MAIN, subExit.last().to)
    }

    @Test
    fun chatPanelAndCompanionPackAreIdentifiedAndRecoverable() {
        val chatText = "world nearby private chat guild party recruit system"
        assertEquals(ScreenId.CHAT_PANEL, UiScreenGraph.identify(chatText).screen)
        assertTrue(UiScreenGraph.isStuckPanel(chatText))
        val chatExit = UiScreenGraph.shortestExitPath(ScreenId.CHAT_PANEL, ScreenId.HUD_MAIN)
        assertEquals(1, chatExit.size)
        assertEquals(UiAction.PressBack, chatExit[0].action)

        val packText = "activity overview companion special pack snow boost pack permanent limited purchase"
        assertEquals(ScreenId.PACK_COLLECTION, UiScreenGraph.identify(packText).screen)
        assertTrue(UiScreenGraph.isStuckPanel(packText))
    }

    @Test
    fun positiveHudDetectionIdentifiesUnknownNewEventModalsSafely() {
        val w = 40; val h = 20
        val greenHp = IntArray(w * h) { (0xff shl 24) or (70 shl 16) or (200 shl 8) or 80 }
        assertTrue(UiScreenGraph.hpBarGreenRatio(greenHp, w, h) >= UiScreenGraph.HUD_HP_GREEN_THRESHOLD)

        val grayPanel = IntArray(w * h) { (0xff shl 24) or (220 shl 16) or (220 shl 8) or 220 }
        assertEquals(0.0, UiScreenGraph.hpBarGreenRatio(grayPanel, w, h), 0.0001)

        val dark = IntArray(60 * 60) { (0xff shl 24) or (8 shl 16) or (8 shl 8) or 8 }
        assertTrue(UiScreenGraph.isDarkPixels(dark, 60, 60))
        assertFalse(UiScreenGraph.isDarkPixels(grayPanel, w, h))

        // 1. HUD normal (HP bar ada) -> bukan modal nyangkut
        assertFalse(UiScreenGraph.isUnknownModalState(hpBarVisible = true, isDarkScreen = false, hasPinkClose = false, nonChatLower = "some text"))
        // 2. Loading screen gelap -> bukan modal nyangkut
        assertFalse(UiScreenGraph.isUnknownModalState(hpBarVisible = false, isDarkScreen = true, hasPinkClose = false, nonChatLower = "loading..."))
        // 3. Modal resmi gameplay (Submit / Fly Wing / Confirm) -> tidak boleh ditutup paksa
        assertFalse(UiScreenGraph.isUnknownModalState(hpBarVisible = false, isDarkScreen = false, hasPinkClose = false, nonChatLower = "submit item"))
        assertFalse(UiScreenGraph.isUnknownModalState(hpBarVisible = false, isDarkScreen = false, hasPinkClose = false, nonChatLower = "use fly wing"))
        // 4. Event baru ROX yang belum terdaftar di graf + HP bar tertutup -> terdeteksi!
        assertTrue(UiScreenGraph.isUnknownModalState(hpBarVisible = false, isDarkScreen = false, hasPinkClose = false, nonChatLower = "super brand new 2027 event shop 70% off"))
        // 5. Ada tombol X pink + HP bar tertutup -> terdeteksi walau ada sebagian teks HUD
        assertTrue(UiScreenGraph.isUnknownModalState(hpBarVisible = false, isDarkScreen = false, hasPinkClose = true, nonChatLower = "quest party"))
    }

    // Teks disalin dari screenshot live MuMu 2026-12-13, hanya bagian di luar pita chat.
    @Test
    fun frostboundEventPageIsNotMistakenForHud() {
        val winterFortuneTab = "11:16 17ms 24973622/24973622 season carnival academy morroc ch 1 frostbound exploration " +
            "2229 winter fortune drop rate 2.5% 10% 0.025% snowland news repair the sleigh snowland quest " +
            "0.024% win rate blue bell wish box snow shop"
        // Label tab yang sedang aktif tampil di pita pink bertumpuk lonceng, jadi bisa luput dari OCR.
        val activeTabUnread = winterFortuneTab.replace("winter fortune ", "")
        val snowShopTab = "11:16 17ms morroc ch 1 frostbound advanced shop normal shop winter fortune snowland news " +
            "exchange remain: 1 repair the sleigh snowland quest"
        for (text in listOf(winterFortuneTab, activeTabUnread, snowShopTab)) {
            assertEquals(text, ScreenId.FROSTBOUND_EVENT, UiScreenGraph.identify(text).screen)
            assertTrue(UiScreenGraph.isStuckPanel(text))
            // Judulnya memuat "frostbound", label yang juga ada di toolbar HUD. Kalau dikira toolbar,
            // bot men-tap tombol toggle di atas halaman yang punya tombol beli diamond.
            assertFalse(UiScreenGraph.isTopToolbarExpandedOnHud(text))
        }

        // Tombol X dulu; Back hanya cadangan kalau halamannya masih terbaca terbuka sesudah itu.
        val exit = UiScreenGraph.shortestExitPath(ScreenId.FROSTBOUND_EVENT)
        assertEquals(1, exit.size)
        assertTrue(exit[0].action is UiAction.TapFrac)
        assertEquals(UiAction.PressBack, UiScreenGraph.fallbackCloseAction(ScreenId.FROSTBOUND_EVENT))
    }

    @Test
    fun hudWithFrostboundIconStaysHud() {
        val hud = "11:18 18ms hp 24973622/24973622 exchange center season carnival academy handbook morroc ch 1 " +
            "mvp top-up kingdom pass rewards reward retrieval frostbound exploration return challenge kafra-plus " +
            "shopping carnival pack collection battle achievem. gardening snowy night savings gvg league " +
            "quest [daily] sell fishing yield backpack guild mount skills wardrobe life companion pet"
        val variants = listOf(
            hud,
            "$hud congratulations! someone obtained a costume from winter fortune",   // pita News di atas
            "$hud [event] repair the sleigh go to snowland"                            // daftar quest kiri
        )
        for (text in variants) {
            assertEquals(text, ScreenId.HUD_MAIN, UiScreenGraph.identify(text).screen)
            assertTrue(UiScreenGraph.isTopToolbarExpandedOnHud(text))
            assertFalse(UiScreenGraph.isStuckPanel(text))
        }
    }

    // Posisi dan teks dari screenshot live MuMu 2026-12-13.
    @Test
    fun completedMissionBoardIsRecognizedDespiteChatBand() {
        val done = "all of today's quests have been completed."
        assertTrue(UiScreenGraph.shouldIncludeOcrBox(0.209f, 0.924f, done))
        assertTrue(UiScreenGraph.shouldIncludeOcrBox(0.209f, 0.924f, "all of today'squestshavebeencompleted."))
        // Kalimat yang sama di kotak chat (x mulai 0.355) ditulis pemain lain, harus tetap dibuang.
        assertFalse(UiScreenGraph.shouldIncludeOcrBox(0.50f, 0.924f, done))
        // Teks lain di pojok yang sama tidak ikut terbawa.
        assertFalse(UiScreenGraph.shouldIncludeOcrBox(0.209f, 0.968f, "lv.100 base"))

        val board = "unty quest 5 mission.. 16:38:13 urgent $done"
        assertEquals(ScreenId.MISSION_BOARD, UiScreenGraph.identify(board).screen)
        assertTrue(UiScreenGraph.isStuckPanel(board))
        assertEquals(ScreenId.HUD_MAIN, UiScreenGraph.shortestExitPath(ScreenId.MISSION_BOARD).last().to)
    }

    @Test
    fun endlessTowerHudBannerIsNotMisclassifiedAsCarnival() {
        val insideTowerHud = "11:55 18ms hp 3282600/3282600 sp 989492/989492 lv.145 " +
            "quest party endless tower floor 24 choose and defeat a greatest general. 70 leave backpack auto"
        assertEquals(ScreenId.HUD_MAIN, UiScreenGraph.identify(insideTowerHud).screen)
        assertFalse(UiScreenGraph.isStuckPanel(insideTowerHud))

        val byalanStoneHud = "11:55 18ms hp 28123682/28123682 sp 8690/8690 byalan island ch 1 " +
            "quest party endless tower sundries store sea teleport backpack auto"
        assertEquals(ScreenId.HUD_MAIN, UiScreenGraph.identify(byalanStoneHud).screen)
        assertFalse(UiScreenGraph.isStuckPanel(byalanStoneHud))
    }
}
