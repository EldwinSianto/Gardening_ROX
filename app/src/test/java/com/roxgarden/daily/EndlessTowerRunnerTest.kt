package com.roxgarden.daily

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
}
