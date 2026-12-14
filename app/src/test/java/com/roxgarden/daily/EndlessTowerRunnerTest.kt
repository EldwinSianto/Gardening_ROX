package com.roxgarden.daily

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EndlessTowerRunnerTest {

    @Test
    fun parseFloorNumber_readsSingleBoxTopRightBanner() {
        val hits = listOf(
            OcrTextHit("Endless Tower", 0.90f, 0.04f),
            OcrTextHit("Floor 20", 0.97f, 0.04f)
        )
        assertEquals(20, EndlessTowerRunner.parseFloorNumber(hits))
        assertTrue(EndlessTowerRunner.isEndlessTowerBannerVisible(hits))
    }

    @Test
    fun parseFloorNumber_readsSplitFloorAndNumberBoxes() {
        val hits = listOf(
            OcrTextHit("Endless Tower", 0.90f, 0.04f),
            OcrTextHit("Floor", 0.96f, 0.03f),
            OcrTextHit("21", 0.96f, 0.06f)
        )
        assertEquals(21, EndlessTowerRunner.parseFloorNumber(hits))

        // OCR kadang memotong kata "Floor" -> "Flo", tetap harus baca angka 24 selama banner Endless Tower tampil
        val glitchHits = listOf(
            OcrTextHit("Endless Tower", 0.90f, 0.03f),
            OcrTextHit("Flo", 0.96f, 0.02f),
            OcrTextHit("24", 0.97f, 0.05f)
        )
        assertEquals(24, EndlessTowerRunner.parseFloorNumber(glitchHits))
    }

    @Test
    fun parseFloorNumber_ignoresNumbersOutsideBanner() {
        val hits = listOf(
            OcrTextHit("Floor 99", 0.25f, 0.50f),
            OcrTextHit("Defeated 8/20", 0.75f, 0.35f)
        )
        assertNull(EndlessTowerRunner.parseFloorNumber(hits))
        assertFalse(EndlessTowerRunner.isEndlessTowerBannerVisible(hits))
    }

    @Test
    fun parseBlueCoins_readsHudAndStorePanel() {
        val hudHits = listOf(
            OcrTextHit("Players ready", 0.72f, 0.34f),
            OcrTextHit("60", 0.71f, 0.39f)
        )
        assertEquals(60, EndlessTowerRunner.parseBlueCoins(hudHits, inStorePanel = false))

        val storeHits = listOf(
            OcrTextHit("60", 0.08f, 0.05f),
            OcrTextHit("Store", 0.76f, 0.09f)
        )
        assertEquals(60, EndlessTowerRunner.parseBlueCoins(storeHits, inStorePanel = true))
    }

    @Test
    fun classifyRoom_detectsAllFloorTypes() {
        assertEquals(
            EtRoomType.BLESSING_MODAL,
            EndlessTowerRunner.classifyRoom(listOf(OcrTextHit("Blessing of God", 0.50f, 0.17f)))
        )
        assertEquals(
            EtRoomType.DEATH_DIALOG,
            EndlessTowerRunner.classifyRoom(listOf(OcrTextHit("Return to Save Point", 0.50f, 0.65f)))
        )
        assertEquals(
            EtRoomType.REST_SHOP_FLOOR,
            EndlessTowerRunner.classifyRoom(listOf(OcrTextHit("Players ready", 0.72f, 0.34f)))
        )
        // OCR terpotong oleh tombol Leave di Lantai 21 ("Mysterious Endl" + "yers read")
        assertEquals(
            EtRoomType.REST_SHOP_FLOOR,
            EndlessTowerRunner.classifyRoom(
                listOf(
                    OcrTextHit("Mysterious Endl", 0.75f, 0.27f),
                    OcrTextHit("yers read", 0.73f, 0.34f),
                    OcrTextHit("0/1", 0.79f, 0.34f)
                )
            )
        )
        assertEquals(
            EtRoomType.BOSS_PORTAL,
            EndlessTowerRunner.classifyRoom(
                listOf(
                    OcrTextHit("Exterminate", 0.72f, 0.34f),
                    OcrTextHit("Claimed", 0.72f, 0.40f)
                )
            )
        )
        // OCR huruf 'C' terpotong pada "Claimed" -> "laimed" / "laimec"
        assertEquals(
            EtRoomType.BOSS_PORTAL,
            EndlessTowerRunner.classifyRoom(
                listOf(
                    OcrTextHit("Dragon Fly", 0.82f, 0.35f),
                    OcrTextHit("laimed", 0.72f, 0.40f)
                )
            )
        )
        assertEquals(
            EtRoomType.BOSS_ACTIVE,
            EndlessTowerRunner.classifyRoom(
                listOf(
                    OcrTextHit("Exterminate", 0.72f, 0.34f),
                    OcrTextHit("Golden Thief Bug", 0.82f, 0.35f)
                )
            )
        )
        // Re-entry Boss floor yang reward-nya sudah Claimed tapi Boss masih hidup (HP bar 100% x30) -> BOSS_ACTIVE!
        assertEquals(
            EtRoomType.BOSS_ACTIVE,
            EndlessTowerRunner.classifyRoom(
                listOf(
                    OcrTextHit("100%", 0.55f, 0.11f),
                    OcrTextHit("x30", 0.67f, 0.11f),
                    OcrTextHit("Exterminate", 0.72f, 0.34f),
                    OcrTextHit("Claimed", 0.72f, 0.40f)
                )
            )
        )
        assertEquals(
            EtRoomType.CHOICE_TOTEM,
            EndlessTowerRunner.classifyRoom(
                listOf(OcrTextHit("Choose and defeat a Greatest General.", 0.75f, 0.35f))
            )
        )
        assertEquals(
            EtRoomType.CHOICE_CHEST,
            EndlessTowerRunner.classifyRoom(listOf(OcrTextHit("Opened 0/1", 0.75f, 0.35f)))
        )
        assertEquals(
            EtRoomType.NORMAL_MOB,
            EndlessTowerRunner.classifyRoom(listOf(OcrTextHit("Defeated 8/20", 0.75f, 0.35f)))
        )
        // Normal mob floor yang baru selesai menampilkan "Defeated 35/35" + "Claimed" saat countdown 3 detik.
        assertEquals(
            EtRoomType.NORMAL_MOB,
            EndlessTowerRunner.classifyRoom(
                listOf(
                    OcrTextHit("Defeated 35/35", 0.75f, 0.34f),
                    OcrTextHit("Claimed", 0.82f, 0.39f)
                )
            )
        )
    }

    @Test
    fun chooseBlessingRow_prioritizesHealThenBloodThirstThenFallback() {
        val withHealOnRow3 = listOf(
            OcrTextHit("Vidar - Blood Thirst", 0.50f, 0.26f),
            OcrTextHit("Loki - Slaughter", 0.50f, 0.46f),
            OcrTextHit("Freyr - Heal", 0.50f, 0.64f)
        )
        assertEquals(2, EndlessTowerRunner.chooseBlessingRow(withHealOnRow3))

        val withBloodThirstOnRow2 = listOf(
            OcrTextHit("Odin - Power", 0.50f, 0.26f),
            OcrTextHit("Vidar - Blood Thirst", 0.50f, 0.46f),
            OcrTextHit("Loki - Slaughter", 0.50f, 0.64f)
        )
        assertEquals(1, EndlessTowerRunner.chooseBlessingRow(withBloodThirstOnRow2))

        val noHealOption = listOf(
            OcrTextHit("Odin - Power", 0.50f, 0.26f),
            OcrTextHit("Loki - Slaughter", 0.50f, 0.46f)
        )
        assertEquals(0, EndlessTowerRunner.chooseBlessingRow(noHealOption))
    }

    @Test
    fun computeAngelingStacks_calculatesExactStacksAndCapsAtStock() {
        assertEquals(0, EndlessTowerRunner.computeAngelingStacks(0))
        assertEquals(0, EndlessTowerRunner.computeAngelingStacks(19))
        assertEquals(1, EndlessTowerRunner.computeAngelingStacks(20))
        assertEquals(3, EndlessTowerRunner.computeAngelingStacks(60))
        assertEquals(3, EndlessTowerRunner.computeAngelingStacks(75))
        assertEquals(20, EndlessTowerRunner.computeAngelingStacks(500, remainingStock = 20))
        assertEquals(2, EndlessTowerRunner.computeAngelingStacks(100, remainingStock = 2))
    }

    @Test
    fun computePortalJoystickSwipe_returnsNullWhenCenteredAndSteersWhenOffset() {
        assertNull(EndlessTowerRunner.computePortalJoystickSwipe(0.505f, 0.610f))

        val neMove = EndlessTowerRunner.computePortalJoystickSwipe(0.720f, 0.420f)
        assertNotNull(neMove)
        assertTrue(neMove!!.endX > neMove.startX)
        assertTrue(neMove.endY < neMove.startY)
        assertTrue(neMove.durationMs in 45L..1000L)

        val swMove = EndlessTowerRunner.computePortalJoystickSwipe(0.320f, 0.720f)
        assertNotNull(swMove)
        assertTrue(swMove!!.endX < swMove.startX)
        assertTrue(swMove.endY > swMove.startY)
    }

    @Test
    fun isButterflyWingDialogVisible_ignoresSelfTeleportGroundLabel() {
        val groundLabels = listOf(
            OcrTextHit("Byalan Island", 0.90f, 0.04f),
            OcrTextHit("Endless Tower", 0.56f, 0.38f),
            OcrTextHit("Sea Teleport", 0.70f, 0.41f),
            OcrTextHit("Carnival", 0.70f, 0.09f)
        )
        assertFalse(EndlessTowerRunner.isButterflyWingDialogVisible(groundLabels))
        assertFalse(EndlessTowerRunner.isCarnivalPanelOpen(groundLabels))

        val carnivalPanel = listOf(
            OcrTextHit("Endless Tower", 0.36f, 0.43f),
            OcrTextHit("Mission Board", 0.50f, 0.75f)
        )
        assertTrue(EndlessTowerRunner.isCarnivalPanelOpen(carnivalPanel))

        val bwModal = listOf(
            OcrTextHit("Use Butterfly Wing to teleport?", 0.50f, 0.45f),
            OcrTextHit("Confirm", 0.58f, 0.67f)
        )
        assertTrue(EndlessTowerRunner.isButterflyWingDialogVisible(bwModal))
    }

    @Test
    fun sundriesHelpers_locateNpcAndDetectOutOfStock() {
        val worldHits = listOf(
            OcrTextHit("Endless Tower", 0.41f, 0.40f),
            OcrTextHit("Sundries Store", 0.53f, 0.43f)
        )
        val pt = EndlessTowerRunner.findSundriesNpcTapPoint(worldHits)
        assertNotNull(pt)
        assertEquals(0.53f, pt!!.first, 0.001f)
        assertEquals(0.54f, pt.second, 0.001f)

        assertTrue(
            EndlessTowerRunner.isTowerKeyOutOfStock(
                listOf(OcrTextHit("Tower Key Remaining: 0", 0.74f, 0.31f))
            )
        )
        assertFalse(
            EndlessTowerRunner.isTowerKeyOutOfStock(
                listOf(OcrTextHit("Tower Key Remaining: 3", 0.74f, 0.31f))
            )
        )
        assertTrue(
            EndlessTowerRunner.isTopRightToolbarExpanded(
                listOf(OcrTextHit("Season", 0.63f, 0.11f), OcrTextHit("Carnival", 0.70f, 0.11f))
            )
        )
        assertFalse(
            EndlessTowerRunner.isTopRightToolbarExpanded(
                listOf(OcrTextHit("Byalan Island", 0.90f, 0.04f))
            )
        )
        val merchantPt = EndlessTowerRunner.findMerchantNpcTapPoint(
            listOf(OcrTextHit("Mysterious Endless Merchant", 0.65f, 0.34f))
        )
        assertNotNull(merchantPt)
        assertEquals(0.65f, merchantPt!!.first, 0.001f)
        assertEquals(0.46f, merchantPt.second, 0.001f)

        val angelingY = EndlessTowerRunner.findAngelingPriceTapY(
            listOf(OcrTextHit("Angeling's Blessing Remaining: 20", 0.74f, 0.82f))
        )
        assertNotNull(angelingY)
        assertEquals(0.85f, angelingY!!, 0.001f)
    }

    @Test
    fun portalPatrolStep_visitsAllFourQuadrantsAroundCenter() {
        var x = 0f
        var y = 0f
        val visited = mutableSetOf<String>()
        for (i in 0..4) {
            val (dx, dy, _) = EndlessTowerRunner.portalPatrolStep(i)
            x += dx
            y += dy
            val q = (if (x >= 0f) "E" else "W") + (if (y >= 0f) "S" else "N")
            visited.add(q)
        }
        assertEquals(setOf("EN", "ES", "WS", "WN"), visited)
    }

    @Test
    fun computeFloorAwareJoystickSwipe_deflectsAwayFromBlockedLeftWall() {
        // Target di kiri-atas (0.35, 0.42), tapi area kiri x < 0.49 terhalang air mancur/pagar
        val blocked = EndlessTowerRunner.computeFloorAwareJoystickSwipe(
            targetXFrac = 0.35f,
            targetYFrac = 0.42f,
            tolerance = 0.05f
        ) { x, y -> x >= 0.49f && y >= 0.35f }
        assertNotNull(blocked)
        // Seharusnya joystick tidak menarik tajam ke kiri (dibelokkan ke arah lantai aman)
        assertTrue("Expected deflected endX >= startX - 0.01, got ${blocked!!.endX} vs ${blocked.startX}", blocked.endX >= blocked.startX - 0.01f)
        assertTrue("Expected still moving forward (endY < startY)", blocked.endY < blocked.startY)
    }

    @Test
    fun waitUntilReady_waitsForAsyncProviderBeforeReturning() = runBlocking {
        var polls = 0
        val ready = EndlessTowerRunner.waitUntilReady(maxWaitMs = 500L, pollMs = 10L) {
            polls++
            polls >= 3
        }
        assertTrue(ready)
        assertEquals(3, polls)

        val timedOut = EndlessTowerRunner.waitUntilReady(maxWaitMs = 35L, pollMs = 10L) { false }
        assertFalse(timedOut)
    }

    @Test
    fun classifyRoom_handlesTruncatedFloor24TotemAndChestOcr() {
        val truncatedTotem = listOf(
            OcrTextHit("Endless Tower", 0.90f, 0.03f),
            OcrTextHit("Choose a", 0.71f, 0.34f),
            OcrTextHit("Greatest G", 0.72f, 0.36f)
        )
        assertEquals(EtRoomType.CHOICE_TOTEM, EndlessTowerRunner.classifyRoom(truncatedTotem))

        val noisyChest = listOf(
            OcrTextHit("Endless Tower", 0.90f, 0.03f),
            OcrTextHit("Openec", 0.71f, 0.34f),
            OcrTextHit("0/1", 0.82f, 0.34f)
        )
        assertEquals(EtRoomType.CHOICE_CHEST, EndlessTowerRunner.classifyRoom(noisyChest))

        val occludedChestCounterOnly = listOf(
            OcrTextHit("Endless Tower", 0.90f, 0.03f),
            OcrTextHit("0/@", 0.82f, 0.34f)
        )
        assertEquals(EtRoomType.CHOICE_CHEST, EndlessTowerRunner.classifyRoom(occludedChestCounterOnly))

        // Floor 21 "Players ready 0/1" harus tetap REST_SHOP_FLOOR, bukan CHOICE_CHEST
        val floor21Shop = listOf(
            OcrTextHit("Endless Tower", 0.90f, 0.03f),
            OcrTextHit("Players ready", 0.71f, 0.34f),
            OcrTextHit("0/1", 0.82f, 0.34f)
        )
        assertEquals(EtRoomType.REST_SHOP_FLOOR, EndlessTowerRunner.classifyRoom(floor21Shop))
    }

    @Test
    fun shouldEngageBossCenterFirst_requiresOneEngagePerBossFloor() {
        assertTrue(EndlessTowerRunner.shouldEngageBossCenterFirst(floor = 25, bossEngagedFloor = -1))
        assertTrue(EndlessTowerRunner.shouldEngageBossCenterFirst(floor = 25, bossEngagedFloor = 20))
        assertFalse(EndlessTowerRunner.shouldEngageBossCenterFirst(floor = 25, bossEngagedFloor = 25))
        assertFalse(EndlessTowerRunner.shouldEngageBossCenterFirst(floor = 0, bossEngagedFloor = -1))
    }

    @Test
    fun selectBestPortal_ignoresUnderFeetMageAuraWhenRealColoredPortalVisible() {
        val fakeAura = PortalPoint(0.500f, 0.598f, 100, "YOLO")
        val realGreen = PortalPoint(0.350f, 0.530f, 120, "GREEN")

        // False positive aura di bawah kaki (conf 0.55) harus kalah dari portal hijau asli di samping
        val chosen = EndlessTowerRunner.selectBestPortal(fakeAura, 0.55f, realGreen)
        assertEquals(realGreen, chosen)

        // False positive aura di bawah kaki sendirian (conf 0.55 < 0.78) harus ditolak (null)
        assertEquals(null, EndlessTowerRunner.selectBestPortal(fakeAura, 0.55f, null))

        // Portal YOLO asli di samping layar (conf 0.75) tetap diterima
        val realYolo = PortalPoint(0.280f, 0.510f, 100, "YOLO")
        assertEquals(realYolo, EndlessTowerRunner.selectBestPortal(realYolo, 0.75f, null))
    }

    @Test
    fun computeAnalogStickTarget_aimsContinuouslyAndReturnsNullAtCenter() {
        // Sudah di pusat portal -> null (lepaskan jari analog)
        assertEquals(null, EndlessTowerRunner.computeAnalogStickTarget(0.505f, 0.600f))

        // Portal di kanan atas (0.80, 0.48) -> jari analog diarahkan ke kanan-atas dari JOY_CX/JOY_CY (0.168, 0.778)
        val rightUp = EndlessTowerRunner.computeAnalogStickTarget(0.80f, 0.48f)
        assertNotNull(rightUp)
        assertTrue("Expected stick X > JOY_CX, got ${rightUp!!.first}", rightUp.first > 0.22f)
        assertTrue("Expected stick Y < JOY_CY, got ${rightUp.second}", rightUp.second < 0.74f)

        // Portal di kiri (0.20, 0.60) -> jari analog diarahkan ke kiri
        val left = EndlessTowerRunner.computeAnalogStickTarget(0.20f, 0.60f)
        assertNotNull(left)
        assertTrue("Expected stick X < JOY_CX, got ${left!!.first}", left.first < 0.10f)
    }

    @Test
    fun parseFloorNumber_handlesFuzzyFloor100AndRoomProgressReset() {
        assertEquals(100, EndlessTowerRunner.parseFloorNumber(listOf(OcrTextHit("Floar 100", 0.96f, 0.04f))))
        assertEquals(95, EndlessTowerRunner.parseFloorNumber(listOf(OcrTextHit("Floa 95", 0.96f, 0.04f))))
        assertEquals(
            100,
            EndlessTowerRunner.parseFloorNumber(
                listOf(
                    OcrTextHit("Endless Tower", 0.90f, 0.03f),
                    OcrTextHit("100", 0.96f, 0.05f)
                )
            )
        )
        assertTrue(EndlessTowerRunner.isRealRoomProgress(EtRoomType.NORMAL_MOB, EtRoomType.BOSS_ACTIVE))
        assertTrue(EndlessTowerRunner.isRealRoomProgress(EtRoomType.BOSS_ACTIVE, EtRoomType.BOSS_PORTAL))
        assertFalse(EndlessTowerRunner.isRealRoomProgress(EtRoomType.NORMAL_MOB, EtRoomType.NORMAL_MOB))
        assertFalse(EndlessTowerRunner.isRealRoomProgress(EtRoomType.NORMAL_MOB, EtRoomType.UNKNOWN))
        assertFalse(EndlessTowerRunner.isRealRoomProgress(EtRoomType.UNKNOWN, EtRoomType.NORMAL_MOB))
    }

    @Test
    fun shouldFallbackToFullFrame_staysFastForNormalRoomsAndFallsBackForModalsOrEmptyHp() {
        // Ruangan normal di dalam tower dengan HP sehat -> cukup ROI cepat (tanpa full-frame!)
        assertFalse(EndlessTowerRunner.shouldFallbackToFullFrame(true, EtRoomType.NORMAL_MOB, hpBarEmpty = false))
        assertFalse(EndlessTowerRunner.shouldFallbackToFullFrame(true, EtRoomType.BOSS_ACTIVE, hpBarEmpty = false))
        assertFalse(EndlessTowerRunner.shouldFallbackToFullFrame(true, EtRoomType.BOSS_PORTAL, hpBarEmpty = false))
        assertFalse(EndlessTowerRunner.shouldFallbackToFullFrame(true, EtRoomType.CHOICE_TOTEM, hpBarEmpty = false))
        assertFalse(EndlessTowerRunner.shouldFallbackToFullFrame(true, EtRoomType.CHOICE_CHEST, hpBarEmpty = false))
        assertFalse(EndlessTowerRunner.shouldFallbackToFullFrame(true, EtRoomType.REST_SHOP_FLOOR, hpBarEmpty = false))

        // Blessing modal -> wajib fallback full-frame agar 3 baris pilihan Blessing terbaca penuh
        assertTrue(EndlessTowerRunner.shouldFallbackToFullFrame(true, EtRoomType.BLESSING_MODAL, hpBarEmpty = false))
        // HP kosong -> wajib fallback full-frame agar dialog Death/Revive langsung tertangkap
        assertTrue(EndlessTowerRunner.shouldFallbackToFullFrame(true, EtRoomType.BOSS_ACTIVE, hpBarEmpty = true))
        // UNKNOWN atau di luar tower -> wajib fallback full-frame
        assertTrue(EndlessTowerRunner.shouldFallbackToFullFrame(true, EtRoomType.UNKNOWN, hpBarEmpty = false))
        assertTrue(EndlessTowerRunner.shouldFallbackToFullFrame(false, EtRoomType.NORMAL_MOB, hpBarEmpty = false))
    }

    @Test
    fun etHudRois_coverHeaderObjectiveAndBossWithUpscaleAndNoNoiseOverlap() {
        val byTag = EndlessTowerRunner.ET_HUD_ROIS.associateBy { it.tag }
        assertEquals(3, byTag.size)
        assertTrue(byTag.getValue("et_header").scaleFactor >= 2.0f)
        assertTrue(byTag.getValue("et_objective").scaleFactor >= 1.5f)
        assertTrue(byTag.containsKey("et_boss_hp"))
    }

    @Test
    fun resolveMonotonicFloor_blocksTruncatedFloorRegressionLike121To2() {
        assertEquals(121, EndlessTowerRunner.resolveMonotonicFloor(121, 0))
        assertEquals(121, EndlessTowerRunner.resolveMonotonicFloor(2, 121))
        assertEquals(121, EndlessTowerRunner.resolveMonotonicFloor(12, 121))
        assertEquals(121, EndlessTowerRunner.resolveMonotonicFloor(null, 121))
        assertEquals(122, EndlessTowerRunner.resolveMonotonicFloor(122, 121))
    }

    @Test
    fun rgbToHsv_matchesStandardColorSpace() {
        val hsv = FloatArray(3)
        // Merah murni -> H=0, S=1, V=1
        EndlessTowerRunner.rgbToHsv(255, 0, 0, hsv)
        assertEquals(0f, hsv[0], 0.01f)
        assertEquals(1f, hsv[1], 0.01f)
        assertEquals(1f, hsv[2], 0.01f)

        // Hijau murni -> H=120, S=1, V=1
        EndlessTowerRunner.rgbToHsv(0, 255, 0, hsv)
        assertEquals(120f, hsv[0], 0.01f)
        assertEquals(1f, hsv[1], 0.01f)
        assertEquals(1f, hsv[2], 0.01f)

        // Biru murni -> H=240, S=1, V=1
        EndlessTowerRunner.rgbToHsv(0, 0, 255, hsv)
        assertEquals(240f, hsv[0], 0.01f)
        assertEquals(1f, hsv[1], 0.01f)
        assertEquals(1f, hsv[2], 0.01f)

        // Oranye portal -> H di 12..26, S >= 0.72, V >= 0.62
        EndlessTowerRunner.rgbToHsv(255, 110, 20, hsv)
        assertTrue("H=${hsv[0]} harus di 12..26", hsv[0] in 12f..26f)
        assertTrue("S=${hsv[1]} harus >= 0.72", hsv[1] >= 0.72f)
        assertTrue("V=${hsv[2]} harus >= 0.62", hsv[2] >= 0.62f)

        // Abu-abu -> H=0, S=0
        EndlessTowerRunner.rgbToHsv(128, 128, 128, hsv)
        assertEquals(0f, hsv[0], 0.01f)
        assertEquals(0f, hsv[1], 0.01f)
        assertEquals(128f / 255f, hsv[2], 0.01f)
    }
}
