package com.roxgarden.core

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build

/**
 * Extract Class dari GardenService: semua receiver broadcast test/ADB trigger
 * (SCAN_WEATHER, NAV_BOOST, PANEL_TEST, STUCK_TEST, DAILY_MISSION, BURN_ODIN,
 * RUN_GUILD_ORDER) dipindah ke sini supaya GardenService tidak lagi menampung
 * 7 properti receiver inline.
 *
 * Package `core/` sengaja TIDAK mengimpor apa pun dari `daily/`, `garden/`,
 * `captcha/`, `ui/`, atau `io/` — semua aksi diteruskan lewat lambda callback
 * dan string action diterima sebagai parameter constructor (konstanta string
 * murni) supaya tidak ada siklus impor.
 *
 * Perilaku identik 100% dengan implementasi lama:
 *  - register dengan `Context.RECEIVER_EXPORTED` di SDK >= 33
 *  - unregister dibungkus `try/catch (Throwable)` per receiver
 */
internal class ServiceReceiverRegistry(
    private val context: Context,
    private val onDailyMission: (max: Int, skipNav: Boolean) -> Unit,
    private val onGuildOrder: (max: Int) -> Unit,
    private val onCocMission: (groupId: String?, max: Int) -> Unit,
    private val onEndlessTower: (targetFloor: Int?, maxDeaths: Int?, autoBuyKey: Boolean?) -> Unit = { _, _, _ -> },
    private val onOdinTest: () -> Unit,
    private val onWeatherTest: () -> Unit,
    private val onNavTest: (plant: String?, city: String?) -> Unit,
    private val onStuckTest: () -> Unit,
    private val onPanelTest: () -> Unit,
    private val syncDisplayForTestBroadcast: () -> Unit
) {
    // Trigger test via ADB: adb shell am broadcast -a com.roxgarden.DAILY_MISSION --ei max 0
    // Tambah --ez skipnav true untuk langsung ke loop misi (lewati navigasi papan) saat menyetel.
    private val dailyMissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            syncDisplayForTestBroadcast()
            val max = intent?.getIntExtra("max", 10) ?: 10
            val skipNav = intent?.getBooleanExtra("skipnav", false) ?: false
            onDailyMission(max, skipNav)
        }
    }

    // Trigger test via ADB: adb shell am broadcast -a com.roxgarden.RUN_GUILD_ORDER --ei max 1
    private val guildOrderReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            syncDisplayForTestBroadcast()
            val max = intent?.getIntExtra("max", 8) ?: 8
            onGuildOrder(max)
        }
    }

    // Trigger test via ADB: adb shell am broadcast -a com.roxgarden.RUN_COC_MISSION [--es group CAT_HAND] [--ei max 1]
    private val cocMissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            syncDisplayForTestBroadcast()
            val groupId = intent?.getStringExtra("group")
            val max = intent?.getIntExtra("max", 10) ?: 10
            onCocMission(groupId, max)
        }
    }

    // Trigger test via ADB: adb shell am broadcast -a com.roxgarden.RUN_ENDLESS_TOWER [--ei target 40] [--ei maxdeaths 2] [--ez autobuy true]
    private val endlessTowerReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            syncDisplayForTestBroadcast()
            val target = if (intent?.hasExtra("target") == true) intent.getIntExtra("target", 0) else null
            val maxDeaths = if (intent?.hasExtra("maxdeaths") == true) intent.getIntExtra("maxdeaths", 2) else null
            val autoBuy = if (intent?.hasExtra("autobuy") == true) intent.getBooleanExtra("autobuy", false) else null
            onEndlessTower(target, maxDeaths, autoBuy)
        }
    }

    // Trigger test via ADB: adb shell am broadcast -a com.roxgarden.BURN_ODIN
    private val odinTestReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            syncDisplayForTestBroadcast()
            onOdinTest()
        }
    }

    // Trigger test via ADB: adb shell am broadcast -a com.roxgarden.SCAN_WEATHER
    private val weatherTestReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            syncDisplayForTestBroadcast()
            onWeatherTest()
        }
    }

    // Test navigasi: adb shell am broadcast -a com.roxgarden.NAV_BOOST [--es plant cactus] [--es city Morroc]
    private val navTestReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            syncDisplayForTestBroadcast()
            onNavTest(intent?.getStringExtra("plant"), intent?.getStringExtra("city"))
        }
    }

    // Test watchdog nyangkut TANPA menunggu 5 menit:
    //   adb shell am broadcast -a com.roxgarden.STUCK_TEST
    private val stuckTestReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            syncDisplayForTestBroadcast()
            onStuckTest()
        }
    }

    // Test panel kanan (skill ↔ menu) TANPA pindah map:
    //   adb shell am broadcast -a com.roxgarden.PANEL_TEST
    private val panelTestReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            syncDisplayForTestBroadcast()
            onPanelTest()
        }
    }

    private fun register(receiver: BroadcastReceiver, action: String) {
        val filter = IntentFilter(action)
        if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        else context.registerReceiver(receiver, filter)
    }

    fun registerAll() {
        // ── WEATHER SCAN test trigger (removable) ──
        register(weatherTestReceiver, ACTION_SCAN_WEATHER)
        // ── CITY NAV test trigger (removable) ──
        register(navTestReceiver, ACTION_NAV_BOOST)
        register(panelTestReceiver, ACTION_PANEL_TEST)
        register(stuckTestReceiver, ACTION_STUCK_TEST)
        // ── DAILY MISSION test trigger (removable) ──
        register(dailyMissionReceiver, ACTION_DAILY_MISSION)
        // ── ODIN BURN test trigger (removable) ──
        register(odinTestReceiver, ACTION_BURN_ODIN)
        // ── GUILD ORDER test trigger (removable) ──
        register(guildOrderReceiver, ACTION_RUN_GUILD_ORDER)
        // ── COC MISSION test trigger (removable) ──
        register(cocMissionReceiver, ACTION_RUN_COC_MISSION)
        // ── ENDLESS TOWER test trigger (removable) ──
        register(endlessTowerReceiver, ACTION_RUN_ENDLESS_TOWER)
        // ───────────────────────────────────────
    }

    fun unregisterAll() {
        try { context.unregisterReceiver(weatherTestReceiver) } catch (_: Throwable) {}  // WEATHER (removable)
        try { context.unregisterReceiver(navTestReceiver) } catch (_: Throwable) {}      // CITY NAV (removable)
        try { context.unregisterReceiver(panelTestReceiver) } catch (_: Throwable) {}    // CITY NAV (removable)
        try { context.unregisterReceiver(stuckTestReceiver) } catch (_: Throwable) {}    // CITY NAV (removable)
        try { context.unregisterReceiver(dailyMissionReceiver) } catch (_: Throwable) {}  // DAILY MISSION (removable)
        try { context.unregisterReceiver(odinTestReceiver) } catch (_: Throwable) {}      // ODIN BURN (removable)
        try { context.unregisterReceiver(guildOrderReceiver) } catch (_: Throwable) {}    // GUILD ORDER (removable)
        try { context.unregisterReceiver(cocMissionReceiver) } catch (_: Throwable) {}    // COC MISSION (removable)
        try { context.unregisterReceiver(endlessTowerReceiver) } catch (_: Throwable) {}  // ENDLESS TOWER (removable)
    }

    companion object {
        // Konstanta string murni (bukan ACTION_* milik GardenService) — nilai identik,
        // `adb broadcast` dari luar tetap sama persis.
        const val ACTION_SCAN_WEATHER = "com.roxgarden.SCAN_WEATHER"
        const val ACTION_NAV_BOOST = "com.roxgarden.NAV_BOOST"
        const val ACTION_PANEL_TEST = "com.roxgarden.PANEL_TEST"
        const val ACTION_STUCK_TEST = "com.roxgarden.STUCK_TEST"
        const val ACTION_DAILY_MISSION = "com.roxgarden.DAILY_MISSION"
        const val ACTION_BURN_ODIN = "com.roxgarden.BURN_ODIN"
        const val ACTION_RUN_GUILD_ORDER = "com.roxgarden.RUN_GUILD_ORDER"
        const val ACTION_RUN_COC_MISSION = "com.roxgarden.RUN_COC_MISSION"
        const val ACTION_RUN_ENDLESS_TOWER = "com.roxgarden.RUN_ENDLESS_TOWER"
    }
}