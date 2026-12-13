package com.roxgarden.daily

import com.roxgarden.daily.GuildOrderRunner.OrderCard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GuildOrderRunnerTest {

    @Test
    fun parseOwnedNeedParsesValidPairsAndRejectsUnknown() {
        assertEquals(2713 to 50, GuildOrderRunner.parseOwnedNeed("Owned:2713/50"))
        assertEquals(48 to 50, GuildOrderRunner.parseOwnedNeed("Owned: 48 / 50"))
        assertEquals(0 to 50, GuildOrderRunner.parseOwnedNeed("0/50"))
        assertNull(GuildOrderRunner.parseOwnedNeed("Owned:?"))
        assertNull(GuildOrderRunner.parseOwnedNeed("Order resets in: 18:30:40"))
    }

    @Test
    fun parsePriceHandlesSeparators() {
        assertEquals(7200, GuildOrderRunner.parsePrice("7200"))
        assertEquals(180000, GuildOrderRunner.parsePrice("180,000"))
        assertEquals(180000, GuildOrderRunner.parsePrice("180.000"))
        assertNull(GuildOrderRunner.parsePrice("Price"))
    }

    @Test
    fun isGoldZenyColorAcceptsGoldAndRejectsCrystalDiamondWhite() {
        assertTrue(GuildOrderRunner.isGoldZenyColor(228f, 182f, 58f))   // koin Zeny emas
        assertFalse(GuildOrderRunner.isGoldZenyColor(225f, 130f, 195f)) // Crystal pink/ungu
        assertFalse(GuildOrderRunner.isGoldZenyColor(115f, 195f, 240f)) // Diamond biru
        assertFalse(GuildOrderRunner.isGoldZenyColor(245f, 245f, 245f)) // putih latar
    }

    @Test
    fun isGoldZenyPixelDistinguishesGoldCoinFromBackgroundAndCrystal() {
        assertTrue(GuildOrderRunner.isGoldZenyPixel(228, 182, 58))   // koin Zeny emas
        assertFalse(GuildOrderRunner.isGoldZenyPixel(218, 224, 236)) // latar abu-abu lavender
        assertFalse(GuildOrderRunner.isGoldZenyPixel(225, 130, 195)) // Crystal pink/ungu
        assertFalse(GuildOrderRunner.isGoldZenyPixel(115, 195, 240)) // Diamond biru
    }

    @Test
    fun selectNextCandidatePrioritizesOwnedThenSmallestDeficit() {
        val cards = listOf(
            OrderCard(0, "Mineral Salt", owned = 0, need = 50, centerXFrac = 0.086f, centerYFrac = 0.453f),
            OrderCard(1, "Cured Meat", owned = 47, need = 50, centerXFrac = 0.219f, centerYFrac = 0.453f),
            OrderCard(2, "Ice Stone", owned = 193, need = 50, centerXFrac = 0.352f, centerYFrac = 0.453f),
            OrderCard(3, "Blood Ritual Flag", owned = 2663, need = 50, centerXFrac = 0.484f, centerYFrac = 0.453f, submitted = true),
            OrderCard(4, "Custom Order", owned = 0, need = 0, centerXFrac = 0.617f, centerYFrac = 0.453f, isCustom = true)
        )

        // 1. Prioritas utama: stok cukup (Ice Stone).
        val first = GuildOrderRunner.selectNextCandidate(cards, allowBuyZeny = true, skippedKeys = emptySet())
        assertEquals("Ice Stone", first?.name)

        // 2. Jika Ice Stone sudah di-skip dan beli Zeny aktif -> pilih defisit terkecil (Cured Meat, kurang 3).
        val skipIce = setOf(GuildOrderRunner.cardKey("Ice Stone", 50, 2))
        val second = GuildOrderRunner.selectNextCandidate(cards, allowBuyZeny = true, skippedKeys = skipIce)
        assertEquals("Cured Meat", second?.name)

        // 3. Jika beli Zeny dimatikan -> kembalikan null (jangan sentuh Cured Meat/Mineral Salt/Custom).
        val third = GuildOrderRunner.selectNextCandidate(cards, allowBuyZeny = false, skippedKeys = skipIce)
        assertNull(third)
    }
}
