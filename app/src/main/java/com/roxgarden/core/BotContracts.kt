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