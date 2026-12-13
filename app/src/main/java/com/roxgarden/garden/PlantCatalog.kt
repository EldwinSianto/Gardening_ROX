package com.roxgarden.garden

import android.content.Context

/**
 * Katalog STATIS seluruh 105 tanaman gardening + persistensi pilihan user (multi-plant mode).
 *
 * Catatan:
 *   - Urutan [ALL] mengikuti posisi grid 4 kolom di Gardening Encyclopedia (gridIndex 0..104).
 *   - Ikon tiap tanaman tersimpan di app/src/main/assets/plants/<id>.png.
 *   - ID lama (cactus, dark_olive) dipertahankan agar konfigurasi user tetap kompatibel.
 */
data class PlantDef(
    val id: String,            // "cactus"
    val displayName: String,   // "Cactus"
    val iconAsset: String,     // "plants/cactus.png" (thumbnail encyclopedia)
    val cities: List<String>,  // ["Morroc", "Sograt Desert"]
    val gridIndex: Int = -1,   // urutan posisi 0-based di grid 4 kolom encyclopedia (makin besar = makin bawah)
    val gatherLevel: Int = 0   // level gathering di encyclopedia (urutan grid menaik mengikuti level)
)

object PlantCatalog {
    val ALL: List<PlantDef> = listOf(
        PlantDef("wheat", "Wheat", "plants/wheat.png", listOf("Prontera South Gate"), gridIndex = 0, gatherLevel = 1),
        PlantDef("shattering_shroom", "Shattering Shroom", "plants/shattering_shroom.png", listOf("Mjolnir Mountains"), gridIndex = 1, gatherLevel = 1),
        PlantDef("arcane_flower", "Arcane Flower", "plants/arcane_flower.png", listOf("Mjolnir Mountains"), gridIndex = 2, gatherLevel = 1),
        PlantDef("tough_vine", "Tough Vine", "plants/tough_vine.png", listOf("Mjolnir Mountains"), gridIndex = 3, gatherLevel = 1),
        PlantDef("pumpkin", "Pumpkin", "plants/pumpkin.png", listOf("Prontera South Gate"), gridIndex = 4, gatherLevel = 1),
        PlantDef("red_herb", "Red Herb", "plants/red_herb.png", listOf("Prontera South Gate"), gridIndex = 5, gatherLevel = 1),
        PlantDef("berry", "Berry", "plants/berry.png", listOf("Prontera West Gate"), gridIndex = 6, gatherLevel = 2),
        PlantDef("thicksoil_leaf", "Thicksoil Leaf", "plants/thicksoil_leaf.png", listOf("Mjolnir Mountains"), gridIndex = 7, gatherLevel = 2),
        PlantDef("blue_herb", "Blue Herb", "plants/blue_herb.png", listOf("Prontera West Gate"), gridIndex = 8, gatherLevel = 2),
        PlantDef("vital_flower", "Vital Flower", "plants/vital_flower.png", listOf("Mjolnir Mountains"), gridIndex = 9, gatherLevel = 2),
        PlantDef("chili", "Chili", "plants/chili.png", listOf("Prontera West Gate"), gridIndex = 10, gatherLevel = 2),
        PlantDef("breeze_orchid", "Breeze Orchid", "plants/breeze_orchid.png", listOf("Mjolnir Mountains"), gridIndex = 11, gatherLevel = 2),
        PlantDef("desert_tomato", "Desert Tomato", "plants/desert_tomato.png", listOf("Morroc"), gridIndex = 12, gatherLevel = 3),
        PlantDef("goldflower", "Goldflower", "plants/goldflower.png", listOf("Morroc"), gridIndex = 13, gatherLevel = 3),
        PlantDef("yellow_herb", "Yellow Herb", "plants/yellow_herb.png", listOf("Morroc"), gridIndex = 14, gatherLevel = 3),
        PlantDef("cactus", "Cactus", "plants/cactus.png", listOf("Morroc", "Sograt Desert"), gridIndex = 15, gatherLevel = 3),
        PlantDef("scorched_mushroom", "Scorched Mushroom", "plants/scorched_mushroom.png", listOf("Morroc"), gridIndex = 16, gatherLevel = 3),
        PlantDef("withered_chastetree", "Withered Chastetree", "plants/withered_chastetree.png", listOf("Morroc"), gridIndex = 17, gatherLevel = 3),
        PlantDef("guiding_grass", "Guiding Grass", "plants/guiding_grass.png", listOf("Pyramid 1F"), gridIndex = 18, gatherLevel = 4),
        PlantDef("aloe_vera", "Aloe Vera", "plants/aloe_vera.png", listOf("Pyramid 1F"), gridIndex = 19, gatherLevel = 4),
        PlantDef("stoneheart_shroom", "Stoneheart Shroom", "plants/stoneheart_shroom.png", listOf("Pyramid 2F"), gridIndex = 20, gatherLevel = 4),
        PlantDef("crimson_herb", "Crimson Herb", "plants/crimson_herb.png", listOf("Pyramid 1F"), gridIndex = 21, gatherLevel = 4),
        PlantDef("sea_buckthorn", "Sea Buckthorn", "plants/sea_buckthorn.png", listOf("Pyramid 2F"), gridIndex = 22, gatherLevel = 4),
        PlantDef("rot_root_grass", "Rot Root Grass", "plants/rot_root_grass.png", listOf("Pyramid 1F"), gridIndex = 23, gatherLevel = 4),
        PlantDef("kelp", "Kelp", "plants/kelp.png", listOf("Underwater Cave"), gridIndex = 24, gatherLevel = 5),
        PlantDef("sea_gem_grass", "Sea Gem Grass", "plants/sea_gem_grass.png", listOf("Underwater Cave"), gridIndex = 25, gatherLevel = 5),
        PlantDef("firefly_grass", "Firefly Grass", "plants/firefly_grass.png", listOf("Underwater Cave"), gridIndex = 26, gatherLevel = 5),
        PlantDef("water_seeking_flower", "Water Seeking Flower", "plants/water_seeking_flower.png", listOf("Underwater Cave"), gridIndex = 27, gatherLevel = 5),
        PlantDef("seaweed", "Seaweed", "plants/seaweed.png", listOf("Underwater Cave"), gridIndex = 28, gatherLevel = 5),
        PlantDef("algae", "Algae", "plants/algae.png", listOf("Underwater Cave"), gridIndex = 29, gatherLevel = 5),
        PlantDef("soultrap_pansy", "Soultrap Pansy", "plants/soultrap_pansy.png", listOf("Payon East Forest"), gridIndex = 30, gatherLevel = 6),
        PlantDef("velvet_grass", "Velvet Grass", "plants/velvet_grass.png", listOf("Payon East Forest"), gridIndex = 31, gatherLevel = 6),
        PlantDef("purple_herb", "Purple Herb", "plants/purple_herb.png", listOf("Payon East Forest"), gridIndex = 32, gatherLevel = 6),
        PlantDef("bamboo", "Bamboo", "plants/bamboo.png", listOf("Payon South"), gridIndex = 33, gatherLevel = 6),
        PlantDef("chrysanthemum", "Chrysanthemum", "plants/chrysanthemum.png", listOf("Payon East Forest"), gridIndex = 34, gatherLevel = 6),
        PlantDef("frosty_grass", "Frosty Grass", "plants/frosty_grass.png", listOf("Payon East Forest"), gridIndex = 35, gatherLevel = 6),
        PlantDef("green_mint", "Green Mint", "plants/green_mint.png", listOf("Munak Cave 1F"), gridIndex = 36, gatherLevel = 7),
        PlantDef("grim_grass", "Grim Grass", "plants/grim_grass.png", listOf("Munak Cave 1F"), gridIndex = 37, gatherLevel = 7),
        PlantDef("sour_fruit", "Sour Fruit", "plants/sour_fruit.png", listOf("Munak Cave 1F"), gridIndex = 38, gatherLevel = 7),
        PlantDef("quiet_flower", "Quiet Flower", "plants/quiet_flower.png", listOf("Munak Cave 1F"), gridIndex = 39, gatherLevel = 7),
        PlantDef("singing_plant", "Singing Plant", "plants/singing_plant.png", listOf("Orc Village"), gridIndex = 40, gatherLevel = 7),
        PlantDef("ochre_seedling", "Ochre Seedling", "plants/ochre_seedling.png", listOf("Munak Cave 1F"), gridIndex = 41, gatherLevel = 7),
        PlantDef("aquatic_reed", "Aquatic Reed", "plants/aquatic_reed.png", listOf("Goblin Forest"), gridIndex = 42, gatherLevel = 7),
        PlantDef("cavern_vanilla", "Cavern Vanilla", "plants/cavern_vanilla.png", listOf("Munak Cave 1F"), gridIndex = 43, gatherLevel = 7),
        PlantDef("winter_cherry", "Winter Cherry", "plants/winter_cherry.png", listOf("Goblin Forest"), gridIndex = 44, gatherLevel = 7),
        PlantDef("praying_flower", "Praying Flower", "plants/praying_flower.png", listOf("Geffen Dungeon 1F"), gridIndex = 45, gatherLevel = 8),
        PlantDef("white_herb", "White Herb", "plants/white_herb.png", listOf("Goblin Forest"), gridIndex = 46, gatherLevel = 8),
        PlantDef("lavender", "Lavender", "plants/lavender.png", listOf("Orc Village"), gridIndex = 47, gatherLevel = 8),
        PlantDef("tea_plant", "Tea Plant", "plants/tea_plant.png", listOf("Goblin Forest"), gridIndex = 48, gatherLevel = 8),
        PlantDef("crystal_rose", "Crystal Rose", "plants/crystal_rose.png", listOf("Geffen Dungeon 2F"), gridIndex = 49, gatherLevel = 8),
        PlantDef("moonflower", "Moonflower", "plants/moonflower.png", listOf("Geffen Dungeon 1F"), gridIndex = 50, gatherLevel = 8),
        PlantDef("dark_olive", "Dark Olive", "plants/dark_olive.png", listOf("Glast Heim"), gridIndex = 51, gatherLevel = 9),
        PlantDef("reminiscence_grass", "Reminiscence Grass", "plants/reminiscence_grass.png", listOf("Glast Heim Sewer"), gridIndex = 52, gatherLevel = 9),
        PlantDef("redmoon_rose", "Redmoon Rose", "plants/redmoon_rose.png", listOf("Glast Heim"), gridIndex = 53, gatherLevel = 9),
        PlantDef("resurrection_leaf", "Resurrection Leaf", "plants/resurrection_leaf.png", listOf("Glast Heim St. Abbey"), gridIndex = 54, gatherLevel = 9),
        PlantDef("radiance_flower", "Radiance Flower", "plants/radiance_flower.png", listOf("Glast Heim St. Abbey"), gridIndex = 55, gatherLevel = 9),
        PlantDef("coldsteel_orchid", "Coldsteel Orchid", "plants/coldsteel_orchid.png", listOf("Glast Heim Chivalry"), gridIndex = 56, gatherLevel = 9),
        PlantDef("snowfruit", "Snowfruit", "plants/snowfruit.png", listOf("Clock Tower 1F", "Clock Tower 2F"), gridIndex = 57, gatherLevel = 10),
        PlantDef("dark_goldflower", "Dark Goldflower", "plants/dark_goldflower.png", listOf("Clock Tower B2"), gridIndex = 58, gatherLevel = 10),
        PlantDef("time_leak_mushroom", "Time Leak Mushroom", "plants/time_leak_mushroom.png", listOf("Clock Tower B1"), gridIndex = 59, gatherLevel = 10),
        PlantDef("night_light_vine", "Night Light Vine", "plants/night_light_vine.png", listOf("Clock Tower B1"), gridIndex = 60, gatherLevel = 10),
        PlantDef("pungent_herb", "Pungent Herb", "plants/pungent_herb.png", listOf("Clock Tower 1F"), gridIndex = 61, gatherLevel = 10),
        PlantDef("sweetberry", "Sweetberry", "plants/sweetberry.png", listOf("Clock Tower 1F"), gridIndex = 62, gatherLevel = 10),
        PlantDef("fragrant_vine", "Fragrant Vine", "plants/fragrant_vine.png", listOf("Glast Heim"), gridIndex = 63, gatherLevel = 10),
        PlantDef("rusty_mushroom", "Rusty Mushroom", "plants/rusty_mushroom.png", listOf("Glast Heim Sewer"), gridIndex = 64, gatherLevel = 10),
        PlantDef("delusional_flower", "Delusional Flower", "plants/delusional_flower.png", listOf("Glast Heim St. Abbey"), gridIndex = 65, gatherLevel = 10),
        PlantDef("strelitzia", "Strelitzia", "plants/strelitzia.png", listOf("Comodo"), gridIndex = 66, gatherLevel = 11),
        PlantDef("udumbara", "Udumbara", "plants/udumbara.png", listOf("Zenhai Marsh"), gridIndex = 67, gatherLevel = 11),
        PlantDef("hyacinth", "Hyacinth", "plants/hyacinth.png", listOf("Kokomo Beach"), gridIndex = 68, gatherLevel = 11),
        PlantDef("flame_iris", "Flame Iris", "plants/flame_iris.png", listOf("Papuchicha Forest"), gridIndex = 69, gatherLevel = 11),
        PlantDef("speedwell", "Speedwell", "plants/speedwell.png", listOf("Kokomo Beach"), gridIndex = 70, gatherLevel = 11),
        PlantDef("evening_primrose", "Evening Primrose", "plants/evening_primrose.png", listOf("Comodo"), gridIndex = 71, gatherLevel = 11),
        PlantDef("gray_herb", "Gray Herb", "plants/gray_herb.png", listOf("Hoomga Jungle"), gridIndex = 72, gatherLevel = 12),
        PlantDef("ghost_resin", "Ghost Resin", "plants/ghost_resin.png", listOf("Hoomga Jungle"), gridIndex = 73, gatherLevel = 12),
        PlantDef("hallucinogenic_mushroom", "Hallucinogenic Mushroom", "plants/hallucinogenic_mushroom.png", listOf("Realm of the Dead"), gridIndex = 74, gatherLevel = 12),
        PlantDef("shimmer_daffodil", "Shimmer Daffodil", "plants/shimmer_daffodil.png", listOf("Luluka Forest"), gridIndex = 75, gatherLevel = 12),
        PlantDef("mandrake", "Mandrake", "plants/mandrake.png", listOf("Kalala Swamp"), gridIndex = 76, gatherLevel = 12),
        PlantDef("nocturnal_beauty", "Nocturnal Beauty", "plants/nocturnal_beauty.png", listOf("Hoomga Jungle"), gridIndex = 77, gatherLevel = 12),
        PlantDef("bloody_plum", "Bloody Plum", "plants/bloody_plum.png", listOf("Luluka Forest"), gridIndex = 78, gatherLevel = 12),
        PlantDef("spiky_scale_fruit", "Spiky Scale Fruit", "plants/spiky_scale_fruit.png", listOf("Border Inspection Station"), gridIndex = 79, gatherLevel = 13),
        PlantDef("illusional_heart_flower", "Illusional Heart Flower", "plants/illusional_heart_flower.png", listOf("Mineta Island"), gridIndex = 80, gatherLevel = 13),
        PlantDef("mutated_spore", "Mutated Spore", "plants/mutated_spore.png", listOf("Mineta Island"), gridIndex = 81, gatherLevel = 13),
        PlantDef("jagged_leaf", "Jagged Leaf", "plants/jagged_leaf.png", listOf("Kiel Khayr's Academy"), gridIndex = 82, gatherLevel = 13),
        PlantDef("shimmering_fern", "Shimmering Fern", "plants/shimmering_fern.png", listOf("Juperos Ruins 1F"), gridIndex = 83, gatherLevel = 13),
        PlantDef("purple_crystal_fruit", "Purple Crystal Fruit", "plants/purple_crystal_fruit.png", listOf("Kiel Khayr's Academy"), gridIndex = 84, gatherLevel = 13),
        PlantDef("gino_grass", "Gino Grass", "plants/gino_grass.png", listOf("Nogg Cave 1F"), gridIndex = 85, gatherLevel = 14),
        PlantDef("scarlet_fruit", "Scarlet Fruit", "plants/scarlet_fruit.png", listOf("Einbroch"), gridIndex = 86, gatherLevel = 14),
        PlantDef("chimebloom", "Chimebloom", "plants/chimebloom.png", listOf("Einbech Mine Dungeon 1F"), gridIndex = 87, gatherLevel = 14),
        PlantDef("bewitching_flower", "Bewitching Flower", "plants/bewitching_flower.png", listOf("Einbroch Field"), gridIndex = 88, gatherLevel = 14),
        PlantDef("silver_lotus", "Silver Lotus", "plants/silver_lotus.png", listOf("Einbroch Field"), gridIndex = 89, gatherLevel = 14),
        PlantDef("green_herb", "Green Herb", "plants/green_herb.png", listOf("Einbroch"), gridIndex = 90, gatherLevel = 14),
        PlantDef("trumpetweed", "Trumpetweed", "plants/trumpetweed.png", listOf("Einbroch"), gridIndex = 91, gatherLevel = 14),
        PlantDef("succulent", "Succulent", "plants/succulent.png", listOf("Rachel Plains"), gridIndex = 92, gatherLevel = 15),
        PlantDef("golden_dust", "Golden Dust", "plants/golden_dust.png", listOf("Rachel"), gridIndex = 93, gatherLevel = 15),
        PlantDef("emerald_berry", "Emerald Berry", "plants/emerald_berry.png", listOf("Rachel Plains"), gridIndex = 94, gatherLevel = 15),
        PlantDef("orange_herb", "Orange Herb", "plants/orange_herb.png", listOf("Rachel"), gridIndex = 95, gatherLevel = 15),
        PlantDef("glowshroom", "Glowshroom", "plants/glowshroom.png", listOf("Bio Lab"), gridIndex = 96, gatherLevel = 16),
        PlantDef("dried_pueraria", "Dried Pueraria", "plants/dried_pueraria.png", listOf("Bio Lab"), gridIndex = 97, gatherLevel = 16),
        PlantDef("nirvana_bloom", "Nirvana Bloom", "plants/nirvana_bloom.png", listOf("Tomb of the Fallen"), gridIndex = 98, gatherLevel = 16),
        PlantDef("succulent_pot", "Succulent Pot", "plants/succulent_pot.png", listOf("Tomb of the Fallen"), gridIndex = 99, gatherLevel = 16),
        PlantDef("glimmer_scale_fruit", "Glimmer Scale Fruit", "plants/glimmer_scale_fruit.png", listOf("Bio Lab"), gridIndex = 100, gatherLevel = 16),
        PlantDef("star_lily", "Star Lily", "plants/star_lily.png", listOf("Bio Lab"), gridIndex = 101, gatherLevel = 16),
        PlantDef("summer_bud", "Summer Bud", "plants/summer_bud.png", listOf("Veins"), gridIndex = 102, gatherLevel = 17),
        PlantDef("fire_moss", "Fire Moss", "plants/fire_moss.png", listOf("Veins"), gridIndex = 103, gatherLevel = 17),
        PlantDef("citrine_blossom", "Citrine Blossom", "plants/citrine_blossom.png", listOf("Veins"), gridIndex = 104, gatherLevel = 17)
    )

    // Urutan kota untuk sweep WeatherScanner (3 kota utama di awal agar scan singkat)
    val CITY_ORDER: List<String> = listOf("Glast Heim", "Sograt Desert", "Morroc", "Prontera South Gate", "Mjolnir Mountains", "Prontera West Gate", "Pyramid 1F", "Pyramid 2F", "Underwater Cave", "Payon East Forest", "Payon South", "Munak Cave 1F", "Orc Village", "Goblin Forest", "Geffen Dungeon 1F", "Geffen Dungeon 2F", "Glast Heim Sewer", "Glast Heim St. Abbey", "Glast Heim Chivalry", "Clock Tower 1F", "Clock Tower 2F", "Clock Tower B2", "Clock Tower B1", "Comodo", "Zenhai Marsh", "Kokomo Beach", "Papuchicha Forest", "Hoomga Jungle", "Realm of the Dead", "Luluka Forest", "Kalala Swamp", "Border Inspection Station", "Mineta Island", "Kiel Khayr's Academy", "Juperos Ruins 1F", "Nogg Cave 1F", "Einbroch", "Einbech Mine Dungeon 1F", "Einbroch Field", "Rachel Plains", "Rachel", "Bio Lab", "Tomb of the Fallen", "Veins")

    fun byId(id: String): PlantDef? = ALL.firstOrNull { it.id == id }
}

/**
 * Persistensi pilihan tanaman (terurut = prioritas tinggi->rendah).
 * Disimpan di SharedPreferences "roxgarden_prefs", key "selected_plants" = JSON array of id.
 * Dipakai bareng MainActivity (tulis) & GardenService (baca).
 */
object PlantConfig {
    private const val PREFS = "roxgarden_prefs"
    private const val KEY = "selected_plants"

    /** Daftar id terurut prioritas. Kosong = belum ada pilihan. */
    fun getSelectedIds(ctx: Context): List<String> {
        val json = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null)
            ?: return emptyList()
        return try {
            val arr = org.json.JSONArray(json)
            (0 until arr.length()).map { arr.getString(it) }
                .filter { PlantCatalog.byId(it) != null }   // buang id yang sudah tak ada di katalog
        } catch (_: Throwable) { emptyList() }
    }

    /** PlantDef terurut prioritas. */
    fun getSelected(ctx: Context): List<PlantDef> =
        getSelectedIds(ctx).mapNotNull { PlantCatalog.byId(it) }

    fun setSelectedIds(ctx: Context, ids: List<String>) {
        val arr = org.json.JSONArray()
        ids.forEach { arr.put(it) }
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY, arr.toString()).apply()
    }

    /** Union kota dari semua tanaman terpilih, diurutkan sesuai CITY_ORDER. */
    fun citiesFor(selected: List<PlantDef>): List<String> {
        val set = selected.flatMap { it.cities }.toSet()
        val ordered = PlantCatalog.CITY_ORDER.filter { it in set }
        val rest = set.filter { it !in PlantCatalog.CITY_ORDER }
        return ordered + rest
    }
}
