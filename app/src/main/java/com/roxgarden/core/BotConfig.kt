package com.roxgarden.core

import android.content.Context
import java.util.Calendar
import java.util.Locale
import com.roxgarden.MainActivity

/**
 * Pengaturan terpusat untuk mode Full-Auto 24/7.
 * Disimpan di SharedPreferences yang sama dengan [MainActivity] agar UI, bubble melayang,
 * dan [GardenService] selalu memakai satu sumber kebenaran.
 */
data class BotSettings(
    val enableOdinBurn: Boolean = true,
    val enableDailyMission: Boolean = true,
    val enableGuildOrders: Boolean = true,
    val guildOrderBuyZeny: Boolean = true,
    val guildOrderMaxZeny: Int = 500_000,
    val enableGardening: Boolean = true,
    val enableIdleHunt: Boolean = true,
    val enableCoc: Boolean = false,
    val cocMerchantGroup: CocMerchantGroup = CocMerchantGroup.CAT_HAND,
    val etTargetFloor: Int = 0,
    val etMaxDeaths: Int = 2,
    val etAutoBuyKey: Boolean = false,
    val odinHighThreshold: Int = 8400,
    val odinMinBurn: Int = 10,
    val staminaFullMargin: Int = 100,
    val monsterSlotIndex: Int = 0
)

object BotConfig {
    private const val KEY_ENABLE_ODIN = "fa_enable_odin"
    private const val KEY_ENABLE_DAILY = "fa_enable_daily"
    private const val KEY_ENABLE_GUILD_ORDERS = "fa_enable_guild_orders"
    private const val KEY_GUILD_ORDER_BUY_ZENY = "fa_guild_order_buy_zeny"
    private const val KEY_GUILD_ORDER_MAX_ZENY = "fa_guild_order_max_zeny"
    private const val KEY_ENABLE_GARDEN = "fa_enable_garden"
    private const val KEY_ENABLE_IDLE_HUNT = "fa_enable_idle_hunt"
    private const val KEY_ENABLE_COC = "fa_enable_coc"
    private const val KEY_COC_MERCHANT_GROUP = "fa_coc_merchant_group"
    private const val KEY_ET_TARGET_FLOOR = "fa_et_target_floor"
    private const val KEY_ET_MAX_DEATHS = "fa_et_max_deaths"
    private const val KEY_ET_AUTO_BUY_KEY = "fa_et_auto_buy_key"
    private const val KEY_ODIN_HIGH = "fa_odin_high"
    private const val KEY_ODIN_MIN = "fa_odin_min"
    private const val KEY_STAM_MARGIN = "fa_stam_margin"
    private const val KEY_MONSTER_SLOT = "fa_monster_slot"
    private const val KEY_GUILD_ORDERS_DONE_DAY = "fa_guild_orders_done_day"
    private const val KEY_DAILY_MISSION_DONE_DAY = "fa_daily_mission_done_day"
    private const val KEY_COC_DONE_DAY = "fa_coc_done_day"

    // Reset harian server ROX jatuh pada pukul 05:00 — kita geser ke 05:05 agar server
    // selesai melakukan refresh papan misi sebelum bot menandai hari baru.
    private const val RESET_SHIFT_MS = (5 * 60 + 5) * 60_000L

    private fun prefs(ctx: Context) =
        ctx.getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE)

    fun load(ctx: Context): BotSettings {
        val p = prefs(ctx)
        return BotSettings(
            enableOdinBurn = p.getBoolean(KEY_ENABLE_ODIN, true),
            enableDailyMission = p.getBoolean(KEY_ENABLE_DAILY, true),
            enableGuildOrders = p.getBoolean(KEY_ENABLE_GUILD_ORDERS, true),
            guildOrderBuyZeny = p.getBoolean(KEY_GUILD_ORDER_BUY_ZENY, true),
            guildOrderMaxZeny = p.getInt(KEY_GUILD_ORDER_MAX_ZENY, 500_000).coerceIn(10_000, 5_000_000),
            enableGardening = p.getBoolean(KEY_ENABLE_GARDEN, true),
            enableIdleHunt = p.getBoolean(KEY_ENABLE_IDLE_HUNT, true),
            enableCoc = p.getBoolean(KEY_ENABLE_COC, false),
            cocMerchantGroup = CocMerchantGroup.fromId(p.getString(KEY_COC_MERCHANT_GROUP, null)),
            etTargetFloor = p.getInt(KEY_ET_TARGET_FLOOR, 0).coerceIn(0, 200),
            etMaxDeaths = p.getInt(KEY_ET_MAX_DEATHS, 2).coerceIn(1, 10),
            etAutoBuyKey = p.getBoolean(KEY_ET_AUTO_BUY_KEY, false),
            odinHighThreshold = p.getInt(KEY_ODIN_HIGH, 8400).coerceIn(2000, 9900),
            odinMinBurn = p.getInt(KEY_ODIN_MIN, 10).coerceIn(1, 2000),
            staminaFullMargin = p.getInt(KEY_STAM_MARGIN, 100).coerceIn(10, 1000),
            monsterSlotIndex = p.getInt(KEY_MONSTER_SLOT, 0).coerceIn(0, 2)
        )
    }

    fun setEnableOdinBurn(ctx: Context, v: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_ENABLE_ODIN, v).apply()
    }

    fun setEnableDailyMission(ctx: Context, v: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_ENABLE_DAILY, v).apply()
    }

    fun setEnableGuildOrders(ctx: Context, v: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_ENABLE_GUILD_ORDERS, v).apply()
    }

    fun setGuildOrderBuyZeny(ctx: Context, v: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_GUILD_ORDER_BUY_ZENY, v).apply()
    }

    fun setEnableGardening(ctx: Context, v: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_ENABLE_GARDEN, v).apply()
    }

    fun setEnableIdleHunt(ctx: Context, v: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_ENABLE_IDLE_HUNT, v).apply()
    }

    fun setEnableCoc(ctx: Context, v: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_ENABLE_COC, v).apply()
    }

    fun setCocMerchantGroup(ctx: Context, group: CocMerchantGroup) {
        prefs(ctx).edit().putString(KEY_COC_MERCHANT_GROUP, group.id).apply()
    }

    fun setEtTargetFloor(ctx: Context, floor: Int) {
        prefs(ctx).edit().putInt(KEY_ET_TARGET_FLOOR, floor.coerceIn(0, 200)).apply()
    }

    fun setEtMaxDeaths(ctx: Context, maxDeaths: Int) {
        prefs(ctx).edit().putInt(KEY_ET_MAX_DEATHS, maxDeaths.coerceIn(1, 10)).apply()
    }

    fun setEtAutoBuyKey(ctx: Context, v: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_ET_AUTO_BUY_KEY, v).apply()
    }

    fun setMonsterSlotIndex(ctx: Context, slot: Int) {
        prefs(ctx).edit().putInt(KEY_MONSTER_SLOT, slot.coerceIn(0, 2)).apply()
    }

    fun setOdinHighThreshold(ctx: Context, threshold: Int) {
        prefs(ctx).edit().putInt(KEY_ODIN_HIGH, threshold.coerceIn(2000, 9900)).apply()
    }

    /**
     * Kunci tanggal harian mengikuti reset 05:05 waktu lokal agar pergantian hari tidak
     * salah terhitung saat tengah malam (00:00) ketika papan misi belum reset.
     */
    fun dailyResetKey(nowMs: Long = System.currentTimeMillis()): String {
        val cal = Calendar.getInstance().apply { timeInMillis = nowMs - RESET_SHIFT_MS }
        return String.format(
            Locale.US,
            "%04d-%02d-%02d",
            cal.get(Calendar.YEAR),
            cal.get(Calendar.MONTH) + 1,
            cal.get(Calendar.DAY_OF_MONTH)
        )
    }

    fun isGuildOrdersDoneToday(ctx: Context, dayKey: String = dailyResetKey()): Boolean =
        prefs(ctx).getString(KEY_GUILD_ORDERS_DONE_DAY, null) == dayKey

    fun markGuildOrdersDoneToday(ctx: Context, dayKey: String = dailyResetKey()) {
        prefs(ctx).edit().putString(KEY_GUILD_ORDERS_DONE_DAY, dayKey).apply()
    }

    fun isDailyMissionDoneToday(ctx: Context, dayKey: String = dailyResetKey()): Boolean =
        prefs(ctx).getString(KEY_DAILY_MISSION_DONE_DAY, null) == dayKey

    fun markDailyMissionDoneToday(ctx: Context, dayKey: String = dailyResetKey()) {
        prefs(ctx).edit().putString(KEY_DAILY_MISSION_DONE_DAY, dayKey).apply()
    }

    fun isCocDoneToday(ctx: Context, dayKey: String = dailyResetKey()): Boolean =
        prefs(ctx).getString(KEY_COC_DONE_DAY, null) == dayKey

    fun markCocDoneToday(ctx: Context, dayKey: String = dailyResetKey()) {
        prefs(ctx).edit().putString(KEY_COC_DONE_DAY, dayKey).apply()
    }

    fun summary(s: BotSettings): String =
        "Odin=${if (s.enableOdinBurn) "ON" else "OFF"}(slot#${s.monsterSlotIndex + 1}, max=${s.odinHighThreshold}), " +
            "Daily=${if (s.enableDailyMission) "ON" else "OFF"}, " +
            "Guild=${if (s.enableGuildOrders) "ON" else "OFF"}, " +
            "CoC=${if (s.enableCoc) "ON(${s.cocMerchantGroup.id})" else "OFF"}, " +
            "Garden=${if (s.enableGardening) "ON" else "OFF"}, " +
            "Hunt=${if (s.enableIdleHunt) "ON" else "OFF"}"
}
