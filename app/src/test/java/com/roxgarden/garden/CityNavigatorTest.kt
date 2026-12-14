package com.roxgarden.garden

import com.roxgarden.garden.CityNavigator.Companion.LifeOpenState
import com.roxgarden.garden.CityNavigator.Companion.ScrollDirection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CityNavigatorTest {

    private fun rgb(r: Int, g: Int, b: Int): Int =
        (0xff shl 24) or (r.coerceIn(0, 255) shl 16) or (g.coerceIn(0, 255) shl 8) or b.coerceIn(0, 255)

    private fun makePlantTemplate(tw: Int = 40, th: Int = 40): IntArray {
        val px = IntArray(tw * th) { rgb(235, 235, 242) } // latar tile putih unlocked
        for (y in 8 until th - 8) {
            for (x in 10 until tw - 10) {
                // Gambar pola daun/batang hijau bergradasi agar puncak ZNCC unik di posisi tepat
                px[y * tw + x] = if (y < 16) {
                    rgb(90 + (x % 5) * 8, 185 - (y % 4) * 6, 65)
                } else {
                    rgb(55 + (x % 4) * 5, 130 + (y % 5) * 6, 45)
                }
            }
        }
        return px
    }

    private fun placeInGrid(
        grid: IntArray,
        gw: Int,
        tmpl: IntArray,
        tw: Int,
        th: Int,
        ox: Int,
        oy: Int,
        alpha: Double = 1.0,
        beta: Int = 0,
        blueBorder: Boolean = false
    ) {
        for (y in 0 until th) {
            for (x in 0 until tw) {
                val c = tmpl[y * tw + x]
                val r = (((c shr 16) and 0xff) * alpha + beta).toInt()
                val g = (((c shr 8) and 0xff) * alpha + beta).toInt()
                val b = ((c and 0xff) * alpha + beta).toInt()
                val isBorder = blueBorder && (x < 4 || x >= tw - 4 || y < 4 || y >= th - 4)
                grid[(oy + y) * gw + (ox + x)] = if (isBorder) rgb(40, 140, 255) else rgb(r, g, b)
            }
        }
    }

    @Test
    fun znccMatchesUnlockedLockedTintedAndSelectedTilesEqually() {
        val tw = 40; val th = 40
        val gw = 120; val gh = 120
        val tmpl = makePlantTemplate(tw, th)
        val ox = 47; val oy = 53

        // 1. Unlocked (1.0x)
        val gridUnlocked = IntArray(gw * gh) { rgb(230, 232, 238) }
        placeInGrid(gridUnlocked, gw, tmpl, tw, th, ox, oy, alpha = 1.0, beta = 0)
        val (s1, x1, y1) = CityNavigator.searchBestPlantZncc(gridUnlocked, gw, gh, tmpl, tw, th, 0, 0, gw, gh)
        assertTrue("Unlocked score=$s1", s1 >= 0.99)
        assertEquals(ox, x1)
        assertEquals(oy, y1)

        // 2. Locked gelap (~0.42x)
        val gridLocked = IntArray(gw * gh) { rgb(95, 99, 102) }
        placeInGrid(gridLocked, gw, tmpl, tw, th, ox, oy, alpha = 0.42, beta = 0)
        val (s2, x2, y2) = CityNavigator.searchBestPlantZncc(gridLocked, gw, gh, tmpl, tw, th, 0, 0, gw, gh)
        assertTrue("Locked score=$s2", s2 >= 0.98)
        assertEquals(ox, x2)
        assertEquals(oy, y2)

        // 3. Locked + tint abu-abu (0.42x + 12)
        val gridTinted = IntArray(gw * gh) { rgb(95, 99, 102) }
        placeInGrid(gridTinted, gw, tmpl, tw, th, ox, oy, alpha = 0.42, beta = 12)
        val (s3, x3, y3) = CityNavigator.searchBestPlantZncc(gridTinted, gw, gh, tmpl, tw, th, 0, 0, gw, gh)
        assertTrue("Tinted locked score=$s3", s3 >= 0.98)
        assertEquals(ox, x3)
        assertEquals(oy, y3)

        // 4. Selected (bingkai biru di pinggir luar 4px)
        val gridSelected = IntArray(gw * gh) { rgb(230, 232, 238) }
        placeInGrid(gridSelected, gw, tmpl, tw, th, ox, oy, alpha = 1.0, beta = 0, blueBorder = true)
        val (s4, x4, y4) = CityNavigator.searchBestPlantZncc(gridSelected, gw, gh, tmpl, tw, th, 0, 0, gw, gh)
        assertTrue("Selected score=$s4", s4 >= 0.95)
        assertEquals(ox, x4)
        assertEquals(oy, y4)
    }

    @Test
    fun znccRejectsDifferentPlantAndFlatRegion() {
        val tw = 40; val th = 40
        val gw = 120; val gh = 120
        val tmpl = makePlantTemplate(tw, th)

        // Tanaman lain dengan bentuk & warna berbeda
        val other = IntArray(tw * th) { rgb(235, 235, 242) }
        for (y in 12 until th - 12) {
            for (x in 8 until tw - 8) {
                other[y * tw + x] = rgb(210, 40, 45) // cabai merah horizontal
            }
        }
        val gridOther = IntArray(gw * gh) { rgb(230, 232, 238) }
        placeInGrid(gridOther, gw, other, tw, th, 40, 40)
        val (sOther, _, _) = CityNavigator.searchBestPlantZncc(gridOther, gw, gh, tmpl, tw, th, 0, 0, gw, gh)
        assertTrue("Different plant score=$sOther should be below threshold", sOther < CityNavigator.PLANT_ZNCC_THRESHOLD)

        // Grid polos
        val flat = IntArray(gw * gh) { rgb(120, 120, 120) }
        val (sFlat, _, _) = CityNavigator.searchBestPlantZncc(flat, gw, gh, tmpl, tw, th, 0, 0, gw, gh)
        assertTrue("Flat region score=$sFlat", sFlat <= 0.0)
    }

    @Test
    fun chooseScrollDirectionUsesVisualAnchorFirstThenLastKnownThenLevel() {
        // 1. Anchor visual Cactus (15) saat cari Dark Olive (40) -> scroll DOWN tanpa reset
        assertEquals(
            ScrollDirection.DOWN,
            CityNavigator.chooseScrollDirection(targetOrder = 40, visibleAnchorOrder = 15, lastKnownOrder = null)
        )
        // 2. Anchor visual Dark Olive (40) saat cari Cactus (15) -> scroll UP tanpa reset
        assertEquals(
            ScrollDirection.UP,
            CityNavigator.chooseScrollDirection(targetOrder = 15, visibleAnchorOrder = 40, lastKnownOrder = null)
        )
        // 3. Anchor visual mengalahkan lastKnownOrder yang usang
        assertEquals(
            ScrollDirection.UP,
            CityNavigator.chooseScrollDirection(targetOrder = 15, visibleAnchorOrder = 40, lastKnownOrder = 5)
        )
        // 4. Tanpa anchor visual -> gunakan lastKnownOrder
        assertEquals(
            ScrollDirection.UP,
            CityNavigator.chooseScrollDirection(targetOrder = 15, visibleAnchorOrder = null, lastKnownOrder = 40)
        )
        assertEquals(
            ScrollDirection.DOWN,
            CityNavigator.chooseScrollDirection(targetOrder = 40, visibleAnchorOrder = null, lastKnownOrder = 15)
        )
        // 5. Tanpa anchor & lastKnownOrder -> gunakan level detail kanan
        assertEquals(
            ScrollDirection.DOWN,
            CityNavigator.chooseScrollDirection(
                targetOrder = 40, visibleAnchorOrder = null, lastKnownOrder = null,
                targetLevel = 8, detailSelectedLevel = 1
            )
        )
        assertEquals(
            ScrollDirection.UP,
            CityNavigator.chooseScrollDirection(
                targetOrder = 15, visibleAnchorOrder = null, lastKnownOrder = null,
                targetLevel = 4, detailSelectedLevel = 8
            )
        )
        // 6. Semua tidak diketahui -> RESET_THEN_DOWN
        assertEquals(
            ScrollDirection.RESET_THEN_DOWN,
            CityNavigator.chooseScrollDirection(targetOrder = 15, visibleAnchorOrder = null, lastKnownOrder = null)
        )
    }

    @Test
    fun parseGatheringLevelAndGridOrdersSerialization() {
        assertEquals(4, CityNavigator.parseGatheringLevel(listOf("Cactus", "Lv.4 Gathering Materials")))
        assertEquals(8, CityNavigator.parseGatheringLevel(listOf("Dark Olive", "Lv. 8 Gathering Materials")))
        assertEquals(null, CityNavigator.parseGatheringLevel(listOf("Gardening Encyclopedia")))

        val saved = CityNavigator.serializeGridOrders(mapOf("cactus" to 15, "dark_olive" to 40))
        val parsed = CityNavigator.parseGridOrders(saved)
        assertEquals(15, parsed["cactus"])
        assertEquals(40, parsed["dark_olive"])
        assertTrue(CityNavigator.parseGridOrders(null).isEmpty())
    }

    @Test
    fun selectAnchorCandidatesIsSparseAndExcludesTarget() {
        val candidates = CityNavigator.selectAnchorCandidates(
            all = PlantCatalog.ALL,
            excludePlantId = "dark_olive",
            nearOrder = 51,
            stride = 8
        )
        assertTrue("Jumlah kandidat terlalu banyak: ${candidates.size}", candidates.size <= 25)
        assertTrue("Target tidak boleh masuk kandidat", candidates.none { it.id == "dark_olive" })
        val indices = candidates.map { it.gridIndex }.sorted()
        assertEquals(0, indices.first())
        assertEquals(104, indices.last())
        for (i in 1 until indices.size) {
            val gap = indices[i] - indices[i - 1]
            assertTrue("Jarak antar anchor terlalu lebar ($gap) di ${indices[i - 1]}..${indices[i]}", gap <= 9)
        }
    }

    @Test
    fun classifyAfterLifeTapDetectsDirectGardeningEncyclopediaAndOtherSubPanels() {
        // Kasus nyata di device 16384: tap Life langsung membuka Gardening Encyclopedia (Level 11)
        val directEncyc = listOf(
            "Gardening Level:11",
            "9597/80000",
            "Gardening Encyclopedia:13/105",
            "Wheat",
            "Common Area",
            "Prontera South Gate [Channel 1]"
        )
        assertEquals(LifeOpenState.ALREADY_GARDENING_ENCYCLOPEDIA, CityNavigator.classifyAfterLifeTap(directEncyc))

        // Kasus sub-panel Life lain (mis. Mining atau Fishing terakhir dibuka)
        val miningEncyc = listOf("Mining Level:8", "Mining Encyclopedia:5/30", "Copper Ore")
        assertEquals(LifeOpenState.OTHER_LIFE_SUBPANEL, CityNavigator.classifyAfterLifeTap(miningEncyc))

        // Kasus halaman kartu Ro Life normal
        val lifeOverview = listOf("RO Life", "Mining", "Fishing", "Gardening", "Smelting", "Cooking")
        assertEquals(LifeOpenState.LIFE_OVERVIEW, CityNavigator.classifyAfterLifeTap(lifeOverview))

        // Kasus tap Life meleset (masih di HUD utama)
        val hudMain = listOf("St. Darmaint East", "Quest", "Party", "World")
        assertEquals(LifeOpenState.UNKNOWN, CityNavigator.classifyAfterLifeTap(hudMain))
    }

    @Test
    fun findGardeningCardPointFindsCardLabelAndIgnoresEncyclopediaHeaders() {
        val overviewItems = listOf(
            Triple("Mining", 0.25f, 0.45f),
            Triple("Fishing", 0.50f, 0.45f),
            Triple("Gardening", 0.38f, 0.72f),
            Triple("Lv.11", 0.42f, 0.78f)
        )
        val pt = CityNavigator.findGardeningCardPoint(overviewItems)
        assertNotNull(pt)
        assertEquals(0.38f, pt!!.first, 0.001f)
        assertEquals(0.72f, pt.second, 0.001f)

        // Header di dalam Gardening Encyclopedia tidak boleh dikira kartu Gardening di Ro Life
        val encycItems = listOf(
            Triple("Gardening Level:11", 0.20f, 0.17f),
            Triple("Gardening Encyclopedia:13/105", 0.23f, 0.28f),
            Triple("Gardening EXP", 0.64f, 0.20f)
        )
        assertNull(CityNavigator.findGardeningCardPoint(encycItems))
    }
}
