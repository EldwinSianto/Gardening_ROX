package com.roxgarden.garden

import android.util.Log

/**
 * Pilih (tanaman, kota) untuk digarap berdasarkan PRIORITAS pilihan user + weather boost.
 *
 * Aturan: iterasi tanaman dari prioritas tertinggi; untuk tiap tanaman, cek kota-kotanya
 * (urut sesuai daftar di PlantDef.cities); kembalikan pasangan pertama yang cuacanya
 * SEDANG boost menurut jam sekarang (WeatherScanner.currentSlots — bukan slot pertama scan,
 * yang basi begitu 20 menit lewat).
 */
object GardenPlanner {
    private const val TAG = "GardenPlanner"

    data class Choice(val plant: PlantDef, val city: String)

    fun choose(selected: List<PlantDef>, currentSlots: Map<String, WeatherSlot?>): Choice? {
        for (plant in selected) {
            for (city in plant.cities) {
                if (currentSlots[city]?.isBoost == true) {
                    Log.d(TAG, "pilih '${plant.displayName}' @ '$city' (prioritas tertinggi yg boost sekarang)")
                    return Choice(plant, city)
                }
            }
        }
        Log.d(TAG, "tidak ada tanaman terpilih yang punya boost saat ini")
        return null
    }

    /**
     * Pilih rute terbaik: boost aktif terlebih dahulu; jika tidak ada yang sedang boost,
     * pilih kota dengan jadwal boost terdekat agar karakter tidak terdampar di map monster;
     * jika forecast kosong, fallback ke tanaman & kota prioritas #1.
     */
    fun chooseOrFallback(
        selected: List<PlantDef>,
        currentSlots: Map<String, WeatherSlot?>,
        nextBoostMs: Map<String, Long>
    ): Choice? {
        choose(selected, currentSlots)?.let { return it }

        var bestChoice: Choice? = null
        var bestTime = Long.MAX_VALUE
        for (plant in selected) {
            for (city in plant.cities) {
                val t = nextBoostMs[city] ?: continue
                if (t < bestTime) {
                    bestTime = t
                    bestChoice = Choice(plant, city)
                }
            }
        }
        if (bestChoice != null) {
            Log.d(TAG, "fallback rute ke '${bestChoice.plant.displayName}' @ '${bestChoice.city}' (boost terdekat)")
            return bestChoice
        }

        val firstPlant = selected.firstOrNull() ?: return null
        val firstCity = firstPlant.cities.firstOrNull() ?: return null
        Log.d(TAG, "fallback rute ke '${firstPlant.displayName}' @ '$firstCity' (prioritas #1)")
        return Choice(firstPlant, firstCity)
    }
}
