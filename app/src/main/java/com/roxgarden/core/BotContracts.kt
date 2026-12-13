package com.roxgarden.core

enum class CarnivalTaskId(val label: String) {
    MISSION_BOARD("Mission Board"),
    CHAMBER_OF_COMMERCE("Chamber of Commerce"),
    GUILD_ORDERS("Guild Orders")
}

data class CarnivalTaskStatus(
    val id: CarnivalTaskId,
    val done: Boolean,
    val current: Int?,
    val max: Int?,
    val remaining: Int,
    val cardX: Float?,
    val cardY: Float?
)

data class CarnivalSnapshot(
    val panelOpen: Boolean,
    val tasks: Map<CarnivalTaskId, CarnivalTaskStatus>,
    val dayKey: String,
    val scannedAtMs: Long
) {
    fun isTaskDone(id: CarnivalTaskId): Boolean = tasks[id]?.done == true

    fun remainingFor(id: CarnivalTaskId, defaultMax: Int = 10): Int =
        tasks[id]?.remaining ?: defaultMax
}

data class HudTopLeftReading(
    val odin: Int?,
    val stamina: Pair<Int, Int>?
)

object StaminaRules {
    const val STAMINA_FULL_MARGIN = 100
    const val STAMINA_EMPTY_THRESHOLD = 10

    fun isStaminaFull(cur: Int, max: Int, margin: Int = STAMINA_FULL_MARGIN): Boolean =
        cur >= (max - margin).coerceAtLeast(1)
}

/**
 * 5 grup pedagang pada panel **Merchant Group List** (Chamber of Commerce / CoC Mission).
 * Koordinat fraksi dikalibrasi live pada resolusi kanonik 1280×720:
 *  - Grup 1–3 tampil di halaman kiri tanpa scroll.
 *  - Grup 4–5 tampil setelah swipe horizontal kanan→kiri (`y=500`, `x=1100→200`).
 *  - Grup 5 ([KINGDOM_ARMAMENT]) memakai Crystal untuk Quick Complete dan memunculkan
 *    modal konfirmasi `Tips` (`Cancel` / `Confirm`) sebelum mengeksekusi 10/10.
 */
enum class CocMerchantGroup(
    val id: String,
    val displayName: String,
    val requiresRightScroll: Boolean,
    val usesCrystals: Boolean,
    val acceptXFrac: Float,
    val quickCompleteXFrac: Float,
    val cardLeftFrac: Float,
    val cardRightFrac: Float,
    val ocrKeywords: List<String>
) {
    KAFRA(
        id = "KAFRA",
        displayName = "Kafra (Headgear Coin, Zeny)",
        requiresRightScroll = false,
        usesCrystals = false,
        acceptXFrac = 0.156f,
        quickCompleteXFrac = 0.225f,
        cardLeftFrac = 0.025f,
        cardRightFrac = 0.295f,
        ocrKeywords = listOf("kafra")
    ),
    COOL_EVENT(
        id = "COOL_EVENT",
        displayName = "Cool Event Corp (Equip Coin, Zeny)",
        requiresRightScroll = false,
        usesCrystals = false,
        acceptXFrac = 0.450f,
        quickCompleteXFrac = 0.519f,
        cardLeftFrac = 0.315f,
        cardRightFrac = 0.588f,
        ocrKeywords = listOf("coolevent", "corporation")
    ),
    CAT_HAND(
        id = "CAT_HAND",
        displayName = "Cat Hand Services (Card Coin, Zeny)",
        requiresRightScroll = false,
        usesCrystals = false,
        acceptXFrac = 0.744f,
        quickCompleteXFrac = 0.814f,
        cardLeftFrac = 0.610f,
        cardRightFrac = 0.883f,
        ocrKeywords = listOf("cathand")
    ),
    WIGNER(
        id = "WIGNER",
        displayName = "Wigner (Green Coin, Zeny)",
        requiresRightScroll = true,
        usesCrystals = false,
        acceptXFrac = 0.545f,
        quickCompleteXFrac = 0.613f,
        cardLeftFrac = 0.410f,
        cardRightFrac = 0.682f,
        ocrKeywords = listOf("wigner")
    ),
    KINGDOM_ARMAMENT(
        id = "KINGDOM_ARMAMENT",
        displayName = "Kingdom Armament (2x EXP + Chest, Crystal!)",
        requiresRightScroll = true,
        usesCrystals = true,
        acceptXFrac = 0.839f,
        quickCompleteXFrac = 0.906f,
        cardLeftFrac = 0.703f,
        cardRightFrac = 0.975f,
        ocrKeywords = listOf("kingdomarmament", "armament")
    );

    companion object {
        fun fromId(id: String?): CocMerchantGroup =
            values().firstOrNull { it.id == id } ?: CAT_HAND
    }
}