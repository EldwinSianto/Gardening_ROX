package com.roxgarden.daily

import com.roxgarden.core.CocMerchantGroup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit test JVM murni untuk helper [CocMissionRunner] — tidak butuh device/Bitmap.
 */
class CocMissionRunnerTest {

    // ---------- parseRemainingOrders ----------

    @Test
    fun parseRemainingOrders_normalFormat() {
        assertEquals(
            7,
            CocMissionRunner.parseRemainingOrders("Remaining orders: 7 (increases by 1/day)")
        )
    }

    @Test
    fun parseRemainingOrders_zero() {
        assertEquals(0, CocMissionRunner.parseRemainingOrders("Remaining orders: 0"))
    }

    @Test
    fun parseRemainingOrders_noSpaces() {
        assertEquals(5, CocMissionRunner.parseRemainingOrders("Remainingorders:5"))
    }

    @Test
    fun parseRemainingOrders_randomText_returnsNull() {
        assertNull(CocMissionRunner.parseRemainingOrders("Chamber of Commerce merchant group list"))
    }

    @Test
    fun parseRemainingOrders_absurdNumber_returnsNull() {
        assertNull(CocMissionRunner.parseRemainingOrders("Remaining orders: 999"))
    }

    // ---------- isMerchantListOpen / isTamdiaCocDialog / isButterflyWingPrompt ----------

    @Test
    fun isMerchantListOpen_positive() {
        assertTrue(CocMissionRunner.isMerchantListOpen("merchantgrouplist kafra wigner"))
        assertTrue(CocMissionRunner.isMerchantListOpen("merchant group list"))
        assertTrue(CocMissionRunner.isMerchantListOpen("Remaining orders: 6 (increases by 1/day)"))
    }

    @Test
    fun isMerchantListOpen_negative() {
        assertFalse(CocMissionRunner.isMerchantListOpen("carnival guild orders mission board"))
        assertFalse(CocMissionRunner.isMerchantListOpen(""))
    }

    @Test
    fun isTamdiaCocDialog_positiveAndNegative() {
        assertTrue(CocMissionRunner.isTamdiaCocDialog("tamdia chamber of commerce"))
        assertFalse(CocMissionRunner.isTamdiaCocDialog("merchantgrouplist"))
    }

    @Test
    fun isButterflyWingPrompt_positiveAndNegative() {
        assertTrue(CocMissionRunner.isButterflyWingPrompt("butterflywing teleport confirm"))
        assertTrue(CocMissionRunner.isButterflyWingPrompt("butterfly wing"))
        assertFalse(CocMissionRunner.isButterflyWingPrompt("merchantgrouplist"))
    }

    // ---------- isCrystalConfirmPopup ----------

    @Test
    fun isCrystalConfirmPopup_liveTipsModal() {
        assertTrue(
            CocMissionRunner.isCrystalConfirmPopup(
                "tips spend 3240 crystals to quick complete the current round of coc missions cancel confirm"
            )
        )
        assertTrue(
            CocMissionRunner.isCrystalConfirmPopup(
                "Tips Spend 3240 Crystal quick complete Confirm"
            )
        )
    }

    @Test
    fun isCrystalConfirmPopup_rejectsNormalPanel() {
        assertFalse(
            CocMissionRunner.isCrystalConfirmPopup("merchantgrouplist kafra wigner accept quick complete")
        )
        assertFalse(CocMissionRunner.isCrystalConfirmPopup("confirm cancel"))
    }

    // ---------- isInsufficientCurrencyText / isTopUpOrShopRedirect ----------

    @Test
    fun isInsufficientCurrencyText_positive() {
        assertTrue(CocMissionRunner.isInsufficientCurrencyText("not enough zeny"))
        assertTrue(CocMissionRunner.isInsufficientCurrencyText("insufficient crystals"))
    }

    @Test
    fun isInsufficientCurrencyText_negative() {
        assertFalse(CocMissionRunner.isInsufficientCurrencyText("merchantgrouplist accept"))
        assertFalse(CocMissionRunner.isInsufficientCurrencyText(""))
    }

    @Test
    fun isTopUpOrShopRedirect_positive() {
        assertTrue(CocMissionRunner.isTopUpOrShopRedirect("top up crystals now"))
        assertTrue(CocMissionRunner.isTopUpOrShopRedirect("recharge your wallet"))
    }

    @Test
    fun isTopUpOrShopRedirect_negative() {
        assertFalse(CocMissionRunner.isTopUpOrShopRedirect("merchantgrouplist quick complete"))
    }

    // ---------- detectCardButtonState & findCardButtonHit ----------

    private fun hit(text: String, cxFrac: Float, cyFrac: Float) = OcrTextHit(text, cxFrac, cyFrac)

    /** Hits kartu kiri (KAFRA/COOL_EVENT/CAT_HAND) + kartu tetangga, pita bawah kartu. */
    private fun leftCardHits(state: CardButtonState): List<OcrTextHit> = when (state) {
        CardButtonState.ACCEPT -> listOf(
            hit("Kafra", 0.160f, 0.30f),
            hit("Accept", 0.156f, 0.825f),
            hit("Cool Event Corporation", 0.450f, 0.30f),
            hit("Accept", 0.450f, 0.825f),
            hit("Cat Hand Services", 0.744f, 0.30f),
            hit("Accept", 0.744f, 0.825f)
        )
        CardButtonState.QUICK_COMPLETE -> listOf(
            hit("Kafra", 0.160f, 0.30f),
            hit("Quick Complete", 0.225f, 0.826f),
            hit("Cool Event Corporation", 0.450f, 0.30f),
            hit("Quick Complete", 0.519f, 0.826f),
            hit("Cat Hand Services", 0.744f, 0.30f),
            hit("Quick Complete", 0.814f, 0.826f)
        )
        CardButtonState.UNKNOWN -> listOf(hit("Kafra", 0.160f, 0.30f))
    }

    /** Hits kartu kanan setelah scroll (WIGNER/KINGDOM_ARMAMENT). */
    private fun rightCardHits(state: CardButtonState): List<OcrTextHit> = when (state) {
        CardButtonState.ACCEPT -> listOf(
            hit("Wigner", 0.545f, 0.30f),
            hit("Accept", 0.545f, 0.825f),
            hit("Kingdom Armament", 0.839f, 0.30f),
            hit("Accept", 0.839f, 0.825f)
        )
        CardButtonState.QUICK_COMPLETE -> listOf(
            hit("Wigner", 0.545f, 0.30f),
            hit("Quick Complete", 0.613f, 0.826f),
            hit("Kingdom Armament", 0.839f, 0.30f),
            hit("Quick Complete", 0.906f, 0.826f)
        )
        CardButtonState.UNKNOWN -> listOf(hit("Wigner", 0.545f, 0.30f))
    }

    @Test
    fun detectCardButtonState_leftCard_accept() {
        assertEquals(
            CardButtonState.ACCEPT,
            CocMissionRunner.detectCardButtonState(leftCardHits(CardButtonState.ACCEPT), CocMerchantGroup.KAFRA)
        )
    }

    @Test
    fun detectCardButtonState_leftCard_quickComplete() {
        assertEquals(
            CardButtonState.QUICK_COMPLETE,
            CocMissionRunner.detectCardButtonState(leftCardHits(CardButtonState.QUICK_COMPLETE), CocMerchantGroup.KAFRA)
        )
    }

    @Test
    fun detectCardButtonState_notConfusedWithNeighborCard() {
        // Kartu KAFRA hanya punya Accept sendiri; tombol COOL_EVENT/CAT_HAND di luar pita KAFRA.
        val hits = listOf(
            hit("Kafra", 0.160f, 0.30f),
            hit("Quick Complete", 0.450f, 0.826f), // kartu tetangga (COOL_EVENT)
            hit("Quick Complete", 0.814f, 0.826f)  // kartu tetangga (CAT_HAND)
        )
        assertEquals(
            CardButtonState.UNKNOWN,
            CocMissionRunner.detectCardButtonState(hits, CocMerchantGroup.KAFRA)
        )
    }

    @Test
    fun detectCardButtonState_rightCard_acceptAndQuickComplete() {
        assertEquals(
            CardButtonState.ACCEPT,
            CocMissionRunner.detectCardButtonState(rightCardHits(CardButtonState.ACCEPT), CocMerchantGroup.WIGNER)
        )
        assertEquals(
            CardButtonState.QUICK_COMPLETE,
            CocMissionRunner.detectCardButtonState(rightCardHits(CardButtonState.QUICK_COMPLETE), CocMerchantGroup.KINGDOM_ARMAMENT)
        )
    }

    @Test
    fun findCardButtonHit_returnsPositionInsideCardBand() {
        val hits = leftCardHits(CardButtonState.ACCEPT)
        val pos = CocMissionRunner.findCardButtonHit(hits, CocMerchantGroup.KAFRA, CardButtonState.ACCEPT)
        assertEquals(0.156f, pos!!.first, 0.0001f)
        assertEquals(0.825f, pos.second, 0.0001f)
    }

    @Test
    fun findCardButtonHit_nullWhenTargetNotInCard() {
        val hits = leftCardHits(CardButtonState.ACCEPT)
        assertNull(
            CocMissionRunner.findCardButtonHit(hits, CocMerchantGroup.KAFRA, CardButtonState.QUICK_COMPLETE)
        )
    }

    // ---------- computeNextActionForCard ----------

    @Test
    fun computeNextAction_remainingZeroWithAccept_isStopDone() {
        assertEquals(
            CardAction.STOP_DONE,
            CocMissionRunner.computeNextActionForCard(0, CardButtonState.ACCEPT)
        )
    }

    @Test
    fun computeNextAction_remainingZeroWithQuickComplete_isTapQuickComplete() {
        // Selesaikan order terakhir yang sudah ter-accept!
        assertEquals(
            CardAction.TAP_QUICK_COMPLETE,
            CocMissionRunner.computeNextActionForCard(0, CardButtonState.QUICK_COMPLETE)
        )
    }

    @Test
    fun computeNextAction_remainingFiveWithAccept_isTapAccept() {
        assertEquals(
            CardAction.TAP_ACCEPT,
            CocMissionRunner.computeNextActionForCard(5, CardButtonState.ACCEPT)
        )
    }

    @Test
    fun computeNextAction_remainingNullWithAccept_isTapAccept() {
        assertEquals(
            CardAction.TAP_ACCEPT,
            CocMissionRunner.computeNextActionForCard(null, CardButtonState.ACCEPT)
        )
    }

    @Test
    fun computeNextAction_remainingFiveWithQuickComplete_isTapQuickComplete() {
        assertEquals(
            CardAction.TAP_QUICK_COMPLETE,
            CocMissionRunner.computeNextActionForCard(5, CardButtonState.QUICK_COMPLETE)
        )
    }

    @Test
    fun computeNextAction_unknownState_isStopUnreadable() {
        assertEquals(
            CardAction.STOP_UNREADABLE,
            CocMissionRunner.computeNextActionForCard(5, CardButtonState.UNKNOWN)
        )
    }

    // ---------- CocMerchantGroup enum ----------

    @Test
    fun merchantGroup_allFiveOptionsExist() {
        val ids = CocMerchantGroup.values().map { it.id }
        assertEquals(5, ids.size)
        assertTrue(ids.containsAll(listOf("KAFRA", "COOL_EVENT", "CAT_HAND", "WIGNER", "KINGDOM_ARMAMENT")))
    }

    @Test
    fun merchantGroup_fromId_fallbackToCatHand() {
        assertEquals(CocMerchantGroup.CAT_HAND, CocMerchantGroup.fromId("TIDAK_ADA"))
        assertEquals(CocMerchantGroup.CAT_HAND, CocMerchantGroup.fromId(null))
        assertEquals(CocMerchantGroup.WIGNER, CocMerchantGroup.fromId("WIGNER"))
    }

    @Test
    fun merchantGroup_onlyWignerAndKingdomArmamentRequireRightScroll() {
        val scrollGroups = CocMerchantGroup.values().filter { it.requiresRightScroll }.map { it.id }
        assertEquals(listOf("WIGNER", "KINGDOM_ARMAMENT"), scrollGroups)
    }

    @Test
    fun merchantGroup_onlyKingdomArmamentUsesCrystals() {
        val crystalGroups = CocMerchantGroup.values().filter { it.usesCrystals }.map { it.id }
        assertEquals(listOf("KINGDOM_ARMAMENT"), crystalGroups)
    }

    @Test
    fun isGroupVisibleInSlot_rejectsCatHandWhenScrolledRight() {
        // Saat layar digeser ke kanan, Cat Hand tampil di kiri (cx=0.25), BUKAN di slot 0.610..0.883.
        val scrolledRightHits = listOf(
            hit("Cat Hand Services", 0.25f, 0.35f),
            hit("Wigner", 0.59f, 0.35f),
            hit("Kingdom Armament Division", 0.90f, 0.35f)
        )
        assertFalse(CocMissionRunner.isGroupVisibleInSlot(scrolledRightHits, CocMerchantGroup.CAT_HAND))
        assertTrue(CocMissionRunner.isGroupVisibleInSlot(scrolledRightHits, CocMerchantGroup.WIGNER))
        assertTrue(CocMissionRunner.isGroupVisibleInSlot(scrolledRightHits, CocMerchantGroup.KINGDOM_ARMAMENT))
    }
}