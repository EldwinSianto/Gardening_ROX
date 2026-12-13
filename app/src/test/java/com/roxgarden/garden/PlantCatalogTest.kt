package com.roxgarden.garden

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PlantCatalogTest {

    private fun resolveAssetFile(iconAsset: String): File {
        val candidates = listOf(
            File("src/main/assets/$iconAsset"),
            File("app/src/main/assets/$iconAsset")
        )
        return candidates.firstOrNull { it.exists() } ?: candidates.first()
    }

    @Test
    fun catalogHasAll105PlantsWithValidMetadataAndAssets() {
        assertEquals(105, PlantCatalog.ALL.size)

        val seenIds = mutableSetOf<String>()
        var prevLevel = 0

        PlantCatalog.ALL.forEachIndexed { idx, plant ->
            assertTrue("id kosong di index $idx", plant.id.isNotBlank())
            assertTrue("format id tidak valid: ${plant.id}", plant.id.matches(Regex("^[a-z0-9_]+$")))
            assertTrue("id duplikat: ${plant.id}", seenIds.add(plant.id))

            assertEquals("gridIndex harus urut 0..104", idx, plant.gridIndex)
            assertTrue("gatherLevel harus 1..20 (${plant.id}=${plant.gatherLevel})", plant.gatherLevel in 1..20)
            assertTrue(
                "gatherLevel tidak boleh turun di ${plant.id}: $prevLevel -> ${plant.gatherLevel}",
                plant.gatherLevel >= prevLevel
            )
            prevLevel = plant.gatherLevel

            assertTrue("displayName harus ASCII bersih: ${plant.displayName}", plant.displayName.all { it.code in 32..126 })
            assertTrue("cities kosong untuk ${plant.id}", plant.cities.isNotEmpty())
            assertEquals("cities duplikat di ${plant.id}", plant.cities.distinct().size, plant.cities.size)
            for (city in plant.cities) {
                assertFalse("masih ada suffix Channel di $city", city.contains("Channel", ignoreCase = true))
                assertTrue("nama kota harus ASCII bersih: $city", city.all { it.code in 32..126 })
                assertTrue("kota $city harus terdaftar di CITY_ORDER", city in PlantCatalog.CITY_ORDER)
            }

            val assetFile = resolveAssetFile(plant.iconAsset)
            assertTrue("asset hilang: ${plant.iconAsset} (${assetFile.absolutePath})", assetFile.exists())
            assertTrue("asset terlalu kecil: ${plant.iconAsset}", assetFile.length() > 100L)
        }
    }

    @Test
    fun legacyPlantIdsRemainIntact() {
        val cactus = PlantCatalog.byId("cactus")
        assertNotNull(cactus)
        assertEquals(listOf("Morroc", "Sograt Desert"), cactus?.cities)

        val darkOlive = PlantCatalog.byId("dark_olive")
        assertNotNull(darkOlive)
        assertEquals(listOf("Glast Heim"), darkOlive?.cities)

        assertNotNull(PlantCatalog.byId("chili"))
        assertNotNull(PlantCatalog.byId("snowfruit"))
    }
}
