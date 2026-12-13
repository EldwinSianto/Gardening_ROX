package com.roxgarden

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioGroup
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.roxgarden.core.BotConfig
import com.roxgarden.core.CocMerchantGroup
import com.roxgarden.garden.PlantCatalog
import com.roxgarden.garden.PlantConfig
import com.roxgarden.garden.PlantDef

class MainActivity : AppCompatActivity() {

    private lateinit var btnStart: Button
    private lateinit var btnStop: Button
    private lateinit var btnDebug: Button
    private lateinit var tvStatus: TextView
    private lateinit var rgMode: RadioGroup
    private lateinit var etPlantSearch: EditText
    private lateinit var llPlants: LinearLayout
    private lateinit var cbAutoOdin: CheckBox
    private lateinit var cbAutoDaily: CheckBox
    private lateinit var cbAutoGuildOrder: CheckBox
    private lateinit var cbAutoCoc: CheckBox
    private lateinit var cbAutoGarden: CheckBox
    private lateinit var cbAutoHunt: CheckBox
    private lateinit var btnCocMerchantGroup: Button
    private lateinit var cbEtAutoBuyKey: CheckBox
    private lateinit var btnEtTargetFloor: Button
    private lateinit var btnMonsterSlot: Button
    private lateinit var projectionManager: MediaProjectionManager

    // id tanaman terurut prioritas (tinggi→rendah)
    private val selectedPlants = mutableListOf<String>()
    private var plantSearchQuery: String = ""
    private var showAllPlants: Boolean = false

    companion object {
        const val REQUEST_MEDIA_PROJECTION = 1001
        const val PREFS_NAME = "roxgarden_prefs"
        const val KEY_MODE = "gardening_mode"
        var mediaProjectionIntent: Intent? = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        btnStart = findViewById(R.id.btnStart)
        btnStop = findViewById(R.id.btnStop)
        btnDebug = findViewById(R.id.btnDebug)
        tvStatus = findViewById(R.id.tvStatus)
        rgMode = findViewById(R.id.rgMode)
        etPlantSearch = findViewById(R.id.etPlantSearch)
        llPlants = findViewById(R.id.llPlants)
        projectionManager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager

        etPlantSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                plantSearchQuery = s?.toString()?.trim().orEmpty()
                renderPlantList()
            }
        })

        // Restore pilihan tanaman + render checklist
        selectedPlants.clear()
        selectedPlants.addAll(PlantConfig.getSelectedIds(this))
        renderPlantList()

        // Restore mode dari SharedPreferences
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        when (prefs.getString(KEY_MODE, "BOTH")) {
            "G1_ONLY" -> rgMode.check(R.id.rbG1)
            "G2_ONLY" -> rgMode.check(R.id.rbG2)
            else -> rgMode.check(R.id.rbBoth)
        }
        rgMode.setOnCheckedChangeListener { _, checkedId ->
            val mode = when (checkedId) {
                R.id.rbG1 -> "G1_ONLY"
                R.id.rbG2 -> "G2_ONLY"
                else -> "BOTH"
            }
            prefs.edit().putString(KEY_MODE, mode).apply()
            tvStatus.text = "Mode: $mode"
        }

        // Kecualikan dari battery optimization — kurangi peluang sistem membunuh proses bot.
        requestBatteryExemption()

        // Seksi pengaturan Full-Auto (modul aktif + pilihan slot kartu monster Odin).
        val autoHeader = TextView(this).apply {
            text = "Pengaturan Full-Auto:"
            textSize = 14f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setPadding(0, 8, 0, 4)
        }
        cbAutoOdin = CheckBox(this).apply {
            text = "🔥 Auto Bakar Odin (isi stamina dulu)"
            setOnCheckedChangeListener { _, isChecked -> BotConfig.setEnableOdinBurn(this@MainActivity, isChecked) }
        }
        cbAutoDaily = CheckBox(this).apply {
            text = "🎯 Auto Daily Mission Board (via Carnival)"
            setOnCheckedChangeListener { _, isChecked -> BotConfig.setEnableDailyMission(this@MainActivity, isChecked) }
        }
        cbAutoGuildOrder = CheckBox(this).apply {
            text = "📜 Auto Guild Orders (via Carnival, beli Zeny)"
            setOnCheckedChangeListener { _, isChecked -> BotConfig.setEnableGuildOrders(this@MainActivity, isChecked) }
        }
        cbAutoCoc = CheckBox(this).apply {
            text = "🪙 Auto CoC Mission (Quick Complete semua order)"
            setOnCheckedChangeListener { _, isChecked -> BotConfig.setEnableCoc(this@MainActivity, isChecked) }
        }
        btnCocMerchantGroup = Button(this).apply {
            setOnClickListener { showCocMerchantPickerDialog() }
        }
        cbEtAutoBuyKey = CheckBox(this).apply {
            text = "🗼 Endless Tower: Auto-beli Tower Key (50k Zeny)"
            setOnCheckedChangeListener { _, isChecked -> BotConfig.setEtAutoBuyKey(this@MainActivity, isChecked) }
        }
        btnEtTargetFloor = Button(this).apply {
            setOnClickListener { showEtTargetFloorDialog() }
        }
        cbAutoGarden = CheckBox(this).apply {
            text = "🌱 Auto Gardening"
            setOnCheckedChangeListener { _, isChecked -> BotConfig.setEnableGardening(this@MainActivity, isChecked) }
        }
        cbAutoHunt = CheckBox(this).apply {
            text = "⚔ Auto Hunt Monster (jeda G1/G2 & stamina habis)"
            setOnCheckedChangeListener { _, isChecked -> BotConfig.setEnableIdleHunt(this@MainActivity, isChecked) }
        }
        btnMonsterSlot = Button(this).apply {
            setOnClickListener {
                val next = (BotConfig.load(this@MainActivity).monsterSlotIndex + 1) % 3
                BotConfig.setMonsterSlotIndex(this@MainActivity, next)
                text = "⚔ Slot Monster Odin: Kartu #${next + 1}"
            }
        }
        (btnStart.parent as ViewGroup).let { p ->
            val idx = p.indexOfChild(btnStart)
            p.addView(autoHeader, idx)
            p.addView(cbAutoOdin, idx + 1)
            p.addView(cbAutoDaily, idx + 2)
            p.addView(cbAutoGuildOrder, idx + 3)
            p.addView(cbAutoCoc, idx + 4)
            p.addView(btnCocMerchantGroup, idx + 5)
            p.addView(cbEtAutoBuyKey, idx + 6)
            p.addView(btnEtTargetFloor, idx + 7)
            p.addView(cbAutoGarden, idx + 8)
            p.addView(cbAutoHunt, idx + 9)
            p.addView(btnMonsterSlot, idx + 10)
        }
        syncBotSettingsUi()

        // Tombol POPUP MELAYANG — tampilkan bubble kontrol bergaya Macrorify di atas game
        // lalu langsung kembali ke layar game tanpa harus bolak-balik ke MainActivity.
        val btnFloating = Button(this).apply { text = "🫧 POPUP MELAYANG (MACRORIFY)" }
        (btnStart.parent as ViewGroup).let { p -> p.addView(btnFloating, p.indexOfChild(btnStart)) }
        btnFloating.setOnClickListener {
            when {
                GardenService.instance != null -> {
                    startService(Intent(this, GardenService::class.java).apply { action = "FLOATING_SHOW" })
                    tvStatus.text = "Status: Popup melayang aktif"
                    moveTaskToBack(true)
                }
                !isAccessibilityEnabled() -> {
                    tvStatus.text = "Status: Aktifkan Accessibility dulu"
                    openAccessibilitySettings()
                }
                else -> {
                    // Kondisi "ON palsu" (setting ON tapi binding service putus setelah update/boot).
                    tvStatus.text = "Status: Menyambungkan ulang Accessibility..."
                    btnFloating.isEnabled = false
                    Thread {
                        val svcName = "${packageName}/${GardenService::class.java.canonicalName}"
                        runCatching {
                            val p = Runtime.getRuntime().exec(
                                arrayOf(
                                    "su", "-c",
                                    "settings put secure enabled_accessibility_services '' && sleep 0.4 && " +
                                        "settings put secure enabled_accessibility_services $svcName && " +
                                        "settings put secure accessibility_enabled 1"
                                )
                            )
                            p.waitFor()
                        }
                        var bound = false
                        for (i in 0 until 10) {
                            if (GardenService.instance != null) {
                                bound = true
                                break
                            }
                            Thread.sleep(250)
                        }
                        runOnUiThread {
                            btnFloating.isEnabled = true
                            if (bound) {
                                startService(Intent(this, GardenService::class.java).apply { action = "FLOATING_SHOW" })
                                tvStatus.text = "Status: Popup melayang aktif"
                                moveTaskToBack(true)
                            } else {
                                tvStatus.text = "Status: Accessibility perlu OFF → ON"
                                androidx.appcompat.app.AlertDialog.Builder(this)
                                    .setTitle("Service Belum Tersambung")
                                    .setMessage("RoxGarden terlihat ON di Accessibility tapi service belum tersambung. Matikan (OFF) lalu nyalakan lagi (ON).")
                                    .setPositiveButton("Buka Settings") { _, _ -> openAccessibilitySettings() }
                                    .setNegativeButton("Tutup", null)
                                    .show()
                            }
                        }
                    }.start()
                }
            }
        }

        // Tombol DIAGNOSA — satu-satunya alat debug di device tanpa adb (cloud phone).
        // Ditambah programatik supaya tak menyentuh layout XML.
        val btnDiag = Button(this).apply { text = "🔍 DIAGNOSA" }
        (btnDebug.parent as ViewGroup).let { p -> p.addView(btnDiag, p.indexOfChild(btnDebug) + 1) }

        // Toggle HUD status live (panel kiri-bawah + penanda tap)
        val btnHud = Button(this).apply { text = "👁 HUD STATUS" }
        (btnDiag.parent as ViewGroup).let { p -> p.addView(btnHud, p.indexOfChild(btnDiag) + 1) }
        btnHud.setOnClickListener {
            if (GardenService.instance == null) {
                tvStatus.text = "Status: Aktifkan Accessibility dulu"
            } else {
                startService(Intent(this, GardenService::class.java).apply { action = "HUD" })
            }
        }
        // Toggle kotak region HIDUP sementara bot jalan. Beda dari tombol DEBUG di bawah:
        // DEBUG membuka mode kalibrasi yang MENJEDA bot supaya region bisa digeser jari,
        // sedangkan ini hanya menonton — bot terus bekerja dan overlay tidak menerima
        // sentuhan sama sekali, jadi gesture bot tetap tembus ke game.
        val btnWatch = Button(this).apply { text = "🔲 KOTAK REGION (LIVE)" }
        (btnHud.parent as ViewGroup).let { p -> p.addView(btnWatch, p.indexOfChild(btnHud) + 1) }
        btnWatch.setOnClickListener {
            if (GardenService.instance == null) {
                tvStatus.text = "Status: Aktifkan Accessibility dulu"
            } else {
                startService(Intent(this, GardenService::class.java).apply { action = "WATCH" })
                tvStatus.text = "Status: kotak region live di-toggle"
            }
        }

        btnDiag.setOnClickListener {
            val svc = GardenService.instance
            if (svc == null) {
                androidx.appcompat.app.AlertDialog.Builder(this)
                    .setTitle("Diagnosa")
                    .setMessage("Accessibility Service BELUM AKTIF.\n\nIni sebabnya bot tidak bergerak sama sekali. Nyalakan dulu:\nSettings → Accessibility → RoxGarden → ON")
                    .setPositiveButton("Buka Settings") { _, _ -> openAccessibilitySettings() }
                    .setNegativeButton("Tutup", null)
                    .show()
            } else {
                tvStatus.text = "Status: menjalankan diagnosa..."
                svc.runDiagnostics { report ->
                    runOnUiThread {
                        tvStatus.text = "Status: diagnosa selesai"
                        androidx.appcompat.app.AlertDialog.Builder(this)
                            .setTitle("Diagnosa")
                            .setMessage(report)
                            .setPositiveButton("Tutup", null)
                            .show()
                    }
                }
            }
        }

        btnStart.setOnClickListener {
            when {
                !isAccessibilityEnabled() -> {
                    tvStatus.text = "Status: Aktifkan Accessibility dulu"
                    openAccessibilitySettings()
                }
                mediaProjectionIntent == null -> {
                    tvStatus.text = "Status: Minta izin screen capture..."
                    startActivityForResult(
                        projectionManager.createScreenCaptureIntent(),
                        REQUEST_MEDIA_PROJECTION
                    )
                }
                else -> startGarden()
            }
        }

        btnStop.setOnClickListener {
            tvStatus.text = "Status: Stopped"
            val intent = Intent(this, GardenService::class.java)
            intent.action = "STOP"
            startService(intent)
        }

        btnDebug.setOnClickListener {
            val intent = Intent(this, GardenService::class.java)
            intent.action = "DEBUG"
            startService(intent)
            tvStatus.text = "Status: Debug overlay toggled"
        }
    }

    override fun onResume() {
        super.onResume()
        // Sinkronkan RadioGroup mode kalau user sempat mengubahnya lewat popup melayang.
        val mode = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getString(KEY_MODE, "BOTH")
        val targetId = when (mode) {
            "G1_ONLY" -> R.id.rbG1
            "G2_ONLY" -> R.id.rbG2
            else -> R.id.rbBoth
        }
        if (rgMode.checkedRadioButtonId != targetId) rgMode.check(targetId)
        syncBotSettingsUi()
    }

    private fun syncBotSettingsUi() {
        val cfg = BotConfig.load(this)
        cbAutoOdin.isChecked = cfg.enableOdinBurn
        cbAutoDaily.isChecked = cfg.enableDailyMission
        cbAutoGuildOrder.isChecked = cfg.enableGuildOrders
        cbAutoCoc.isChecked = cfg.enableCoc
        btnCocMerchantGroup.text = "🪙 Grup CoC: ${cfg.cocMerchantGroup.displayName}"
        cbEtAutoBuyKey.isChecked = cfg.etAutoBuyKey
        btnEtTargetFloor.text = formatEtTargetLabel(cfg.etTargetFloor)
        cbAutoGarden.isChecked = cfg.enableGardening
        cbAutoHunt.isChecked = cfg.enableIdleHunt
        btnMonsterSlot.text = "⚔ Slot Monster Odin: Kartu #${cfg.monsterSlotIndex + 1}"
    }

    private fun showCocMerchantPickerDialog() {
        val groups = CocMerchantGroup.values()
        val labels = groups.map { it.displayName }.toTypedArray()
        val currentIdx = groups.indexOf(BotConfig.load(this).cocMerchantGroup).coerceAtLeast(0)
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Pilih Merchant Group CoC")
            .setSingleChoiceItems(labels, currentIdx) { dialog, which ->
                val chosen = groups[which]
                BotConfig.setCocMerchantGroup(this, chosen)
                btnCocMerchantGroup.text = "🪙 Grup CoC: ${chosen.displayName}"
                tvStatus.text = "Grup CoC: ${chosen.displayName}"
                dialog.dismiss()
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun formatEtTargetLabel(floor: Int): String =
        if (floor <= 0) "🗼 Target Endless Tower: Panjat terus (sampai mati)"
        else "🗼 Target Endless Tower: Berhenti di Lantai $floor"

    private fun showEtTargetFloorDialog() {
        val options = intArrayOf(0, 21, 40, 60, 80, 100)
        val labels = options.map { f ->
            if (f == 0) "Panjat terus (sampai batas mati)" else "Berhenti di Lantai $f"
        }.toTypedArray()
        val cur = BotConfig.load(this).etTargetFloor
        val curIdx = options.indexOf(cur).coerceAtLeast(0)
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Target Lantai Endless Tower")
            .setSingleChoiceItems(labels, curIdx) { dialog, which ->
                val chosen = options[which]
                BotConfig.setEtTargetFloor(this, chosen)
                btnEtTargetFloor.text = formatEtTargetLabel(chosen)
                tvStatus.text = formatEtTargetLabel(chosen)
                dialog.dismiss()
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_MEDIA_PROJECTION && resultCode == Activity.RESULT_OK && data != null) {
            mediaProjectionIntent = data
            tvStatus.text = "Status: Izin diberikan, mulai..."
            startGarden()
        } else {
            tvStatus.text = "Status: Izin ditolak"
        }
    }

    // ── Checklist tanaman + reorder prioritas + pencarian ─────────────────
    private fun matchesPlantQuery(plant: PlantDef, query: String): Boolean {
        if (query.isEmpty()) return true
        val q = query.lowercase()
        if (plant.displayName.lowercase().contains(q)) return true
        if (plant.cities.any { it.lowercase().contains(q) }) return true
        val lvDot = "lv.${plant.gatherLevel}"
        val lvSpace = "lv ${plant.gatherLevel}"
        return lvDot.contains(q) || lvSpace.contains(q) || plant.gatherLevel.toString() == q
    }

    private fun renderPlantList() {
        llPlants.removeAllViews()
        // urut tampil: terpilih (sesuai prioritas) dulu, lalu sisanya (urutan katalog)
        val selectedDefs = selectedPlants.mapNotNull { PlantCatalog.byId(it) }
        val unselectedDefs = PlantCatalog.ALL.filter { it.id !in selectedPlants }
        val q = plantSearchQuery

        val toRender: List<PlantDef> = if (q.isNotEmpty()) {
            (selectedDefs + unselectedDefs).filter { matchesPlantQuery(it, q) }
        } else if (showAllPlants) {
            selectedDefs + unselectedDefs
        } else {
            selectedDefs
        }

        if (q.isEmpty() && showAllPlants) {
            llPlants.addView(Button(this).apply {
                text = "Sembunyikan daftar (${PlantCatalog.ALL.size} tanaman) ▲"
                setOnClickListener { showAllPlants = false; renderPlantList() }
            })
        }

        for (plant in toRender) {
            val checked = plant.id in selectedPlants
            val prio = selectedPlants.indexOf(plant.id)
            val meta = "Lv.${plant.gatherLevel} · ${plant.cities.joinToString(", ")}"

            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            }

            val cb = CheckBox(this).apply {
                text = if (checked) "${prio + 1}. ${plant.displayName} ($meta)" else "${plant.displayName} ($meta)"
                isChecked = checked
                setTextColor(0xFF222222.toInt())
                textSize = 14f
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener { togglePlant(plant.id) }
            }
            row.addView(cb)

            if (checked) {
                row.addView(smallBtn("▲") { movePlant(plant.id, -1) })
                row.addView(smallBtn("▼") { movePlant(plant.id, +1) })
            }
            llPlants.addView(row)
        }

        if (q.isEmpty()) {
            llPlants.addView(Button(this).apply {
                text = if (showAllPlants) {
                    "Sembunyikan daftar ▲"
                } else {
                    "Lihat semua ${PlantCatalog.ALL.size} tanaman ▼"
                }
                setOnClickListener { showAllPlants = !showAllPlants; renderPlantList() }
            })
        }
    }

    private fun smallBtn(label: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            minWidth = 0; minimumWidth = 0
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setOnClickListener { onClick() }
        }

    private fun togglePlant(id: String) {
        if (id in selectedPlants) selectedPlants.remove(id) else selectedPlants.add(id)
        persistAndRender()
    }

    private fun movePlant(id: String, delta: Int) {
        val i = selectedPlants.indexOf(id)
        val j = i + delta
        if (i < 0 || j < 0 || j >= selectedPlants.size) return
        selectedPlants[i] = selectedPlants[j].also { selectedPlants[j] = selectedPlants[i] }
        persistAndRender()
    }

    private fun persistAndRender() {
        PlantConfig.setSelectedIds(this, selectedPlants)
        renderPlantList()
    }

    private fun startGarden() {
        tvStatus.text = "Status: Running..."
        val intent = Intent(this, GardenService::class.java)
        intent.action = "START"
        intent.putExtra("projection_data", mediaProjectionIntent)
        startService(intent)
    }

    private fun isAccessibilityEnabled(): Boolean {
        val service = "${packageName}/${GardenService::class.java.canonicalName}"
        val enabled = Settings.Secure.getString(
            contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        return enabled.contains(service)
    }

    private fun requestBatteryExemption() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
            if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                startActivity(Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    android.net.Uri.parse("package:$packageName")
                ))
            }
        } catch (t: Throwable) {
            // Sebagian ROM/cloud phone tidak punya dialog ini — bukan masalah fatal.
        }
    }

    private fun openAccessibilitySettings() {
        startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
    }
}