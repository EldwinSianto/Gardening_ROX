package com.roxgarden.ui

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs
import com.roxgarden.MainActivity

/**
 * Kontrol melayang bergaya Macrorify (bubble kecil draggable yang bisa dibuka jadi
 * mini-panel kontrol) di atas layar game, sehingga user tidak perlu pindah-pindah ke
 * MainActivity hanya untuk Start/Stop, Daily Mission, ganti mode, atau toggle HUD.
 *
 * Memakai TYPE_ACCESSIBILITY_OVERLAY lewat overlayContext() (display tempat game jalan,
 * sama seperti BotHud & DebugOverlayManager) — tidak butuh izin overlay tambahan dan
 * tetap muncul di tab MuMu multi-display.
 *
 * PENTING: bot memotret layarnya sendiri. GardenService.maskHud() wajib memanggil
 * maskRectFrac() supaya area bubble/panel dihitamkan dari setiap frame capture —
 * dengan begitu teks di popup ("Start", "Daily", dll.) tidak pernah terbaca OCR game.
 */
class FloatingControlManager(
    private val context: Context,
    private val overlayContext: () -> Context = { context },
    private val isRunning: () -> Boolean,
    private val isHudShowing: () -> Boolean,
    private val isWatchShowing: () -> Boolean,
    private val isDebugShowing: () -> Boolean,
    private val onStart: () -> Unit,
    private val onStop: () -> Unit,
    private val onRunDaily: () -> Unit,
    private val onRunGuildOrder: () -> Unit = {},
    private val onRunCoc: () -> Unit = {},
    private val onRunEndlessTower: () -> Unit = {},
    private val onToggleHud: () -> Unit,
    private val onToggleWatch: () -> Unit,
    private val onToggleDebug: () -> Unit,
    private val onOpenApp: () -> Unit,
    private val currentPhase: () -> String = { "" }
) {
    companion object {
        private const val TAG = "FloatingCtrl"
        private const val PREFS_NAME = "roxgarden_floating"
        private const val KEY_X = "pos_x"
        private const val KEY_Y = "pos_y"
        // Posisi default: ruang kosong kanan indikator Odin (375,14 di 1280×720) —
        // tidak menutupi avatar, quest tracker, toolbar kanan, minimap, maupun dialog.
        private const val DEFAULT_X_FRAC = 0.295f
        private const val DEFAULT_Y_FRAC = 0.020f
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var wm: WindowManager? = null
    private var attachedDisplayId: Int = -1
    private var rootView: LinearLayout? = null
    private var params: WindowManager.LayoutParams? = null

    private var bubbleView: TextView? = null
    private var panelView: LinearLayout? = null
    private var tvHeaderStatus: TextView? = null
    private var btnStartStop: TextView? = null
    private var btnMode: TextView? = null
    private var btnHud: TextView? = null
    private var btnWatch: TextView? = null
    private var btnDebug: TextView? = null

    @Volatile var isShowing = false
        private set
    @Volatile private var expanded = false

    // Dimensi layar tempat window menempel — dipakai mengubah posisi/ukuran pixel jadi fraksi
    // untuk maskHud(). Diperbarui saat show() dan setiap kali dipindah.
    @Volatile private var hostDisplayW = 1280
    @Volatile private var hostDisplayH = 720
    @Volatile private var lastWinX = 0
    @Volatile private var lastWinY = 0
    @Volatile private var lastWinW = 0
    @Volatile private var lastWinH = 0

    fun show() {
        mainHandler.post {
            if (isShowing) {
                refreshStateOnMain()
                return@post
            }
            val ctx = overlayContext()
            val windowManager = ctx.getSystemService(WindowManager::class.java)
            val dm = ctx.resources.displayMetrics
            hostDisplayW = dm.widthPixels.coerceAtLeast(1)
            hostDisplayH = dm.heightPixels.coerceAtLeast(1)
            attachedDisplayId = try {
                ctx.display?.displayId ?: 0
            } catch (_: Throwable) { 0 }

            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val initX = prefs.getInt(KEY_X, (hostDisplayW * DEFAULT_X_FRAC).toInt())
                .coerceIn(0, (hostDisplayW - dp(ctx, 48)).coerceAtLeast(0))
            val initY = prefs.getInt(KEY_Y, (hostDisplayH * DEFAULT_Y_FRAC).toInt())
                .coerceIn(0, (hostDisplayH - dp(ctx, 48)).coerceAtLeast(0))

            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = initX
                y = initY
            }

            val root = buildRootView(ctx, lp, windowManager)
            try {
                windowManager.addView(root, lp)
                wm = windowManager
                params = lp
                rootView = root
                isShowing = true
                expanded = false
                syncExpandedUI()
                refreshStateOnMain()
                updateTrackedBounds(root, lp)
                Log.d(TAG, "Floating popup ON (display=$attachedDisplayId pos=${lp.x},${lp.y})")
            } catch (t: Throwable) {
                Log.w(TAG, "Floating popup gagal tampil: ${t.message}")
            }
        }
    }

    fun hide() {
        mainHandler.post {
            rootView?.let { v ->
                runCatching { (wm ?: context.getSystemService(WindowManager::class.java)).removeView(v) }
            }
            wm = null
            params = null
            rootView = null
            bubbleView = null
            panelView = null
            isShowing = false
            expanded = false
            lastWinW = 0; lastWinH = 0
            Log.d(TAG, "Floating popup OFF")
        }
    }

    fun toggle() {
        if (isShowing) hide() else show()
    }

    /** Dipanggil saat state bot berubah (START/STOP/HUD/WATCH/DEBUG) supaya warna tombol sinkron. */
    fun refreshState() {
        if (!isShowing) return
        mainHandler.post { refreshStateOnMain() }
    }

    /**
     * Pindahkan overlay ke display baru jika game terdeteksi pindah tab/display di MuMu.
     * Tanpa ini, popup yang sempat muncul di display 0 tidak ikut terlihat di display game.
     */
    fun reattachIfDisplayChanged(targetDisplayId: Int) {
        if (!isShowing || targetDisplayId == attachedDisplayId) return
        mainHandler.post {
            if (!isShowing || targetDisplayId == attachedDisplayId) return@post
            val wasExpanded = expanded
            rootView?.let { v -> runCatching { wm?.removeView(v) } }
            wm = null; rootView = null; params = null; isShowing = false
            show()
            if (wasExpanded) mainHandler.post { expanded = true; syncExpandedUI() }
        }
    }

    /**
     * Area popup saat ini sebagai fraksi layar [left, top, right, bottom], atau null kalau
     * sedang tersembunyi. Dipakai GardenService.maskHud() untuk menghitamkan area popup
     * sebelum OCR/template matching agar bot tidak pernah membaca/men-tap menunya sendiri.
     */
    fun maskRectFrac(): FloatArray? {
        if (!isShowing) return null
        val w = lastWinW; val h = lastWinH
        val dw = hostDisplayW.toFloat(); val dh = hostDisplayH.toFloat()
        if (w <= 0 || h <= 0 || dw <= 0f || dh <= 0f) return null
        val pad = 4f
        return floatArrayOf(
            ((lastWinX - pad) / dw).coerceIn(0f, 1f),
            ((lastWinY - pad) / dh).coerceIn(0f, 1f),
            ((lastWinX + w + pad) / dw).coerceIn(0f, 1f),
            ((lastWinY + h + pad) / dh).coerceIn(0f, 1f)
        )
    }

    /**
     * Aktifkan sementara FLAG_NOT_TOUCHABLE agar tap bot (mis. mengetuk avatar kiri-atas untuk
     * membuka profil) bisa menembus jika bubble sedang diparkir di atas area tersebut.
     */
    fun setTouchPassThrough(passThrough: Boolean) {
        mainHandler.post {
            val v = rootView ?: return@post
            val lp = params ?: return@post
            val manager = wm ?: return@post
            lp.flags = if (passThrough) {
                lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            } else {
                lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            }
            try {
                manager.updateViewLayout(v, lp)
            } catch (_: Throwable) {
            }
        }
    }

    private fun updateTrackedBounds(root: View, lp: WindowManager.LayoutParams) {
        lastWinX = lp.x
        lastWinY = lp.y
        if (root.width > 0 && root.height > 0) {
            lastWinW = root.width
            lastWinH = root.height
        }
        root.post {
            lastWinX = lp.x
            lastWinY = lp.y
            if (root.width > 0 && root.height > 0) {
                lastWinW = root.width
                lastWinH = root.height
            }
        }
    }

    private fun buildRootView(
        ctx: Context,
        lp: WindowManager.LayoutParams,
        windowManager: WindowManager
    ): LinearLayout {
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
                lastWinX = lp.x
                lastWinY = lp.y
                lastWinW = v.width
                lastWinH = v.height
            }
        }

        // ── 1. BUBBLE KECIL (mode terlipat) ───────────────────────────────
        val bubbleSize = dp(ctx, 44)
        val bubble = TextView(ctx).apply {
            text = "🌿"
            textSize = 18f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(bubbleSize, bubbleSize)
            elevation = dp(ctx, 6).toFloat()
        }
        attachDragOrTap(ctx, bubble, root, lp, windowManager) {
            expanded = true
            syncExpandedUI()
        }
        bubbleView = bubble
        root.addView(bubble)

        // ── 2. MINI-PANEL KONTROL (mode terbuka) ──────────────────────────
        val panel = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(ctx, 8), dp(ctx, 7), dp(ctx, 8), dp(ctx, 8))
            background = roundedBg(Color.argb(232, 20, 24, 33), Color.argb(180, 90, 105, 130), dp(ctx, 12), dp(ctx, 1))
            layoutParams = LinearLayout.LayoutParams(dp(ctx, 184), ViewGroup.LayoutParams.WRAP_CONTENT)
            elevation = dp(ctx, 8).toFloat()
        }

        // Header (bisa di-drag untuk memindah panel) + tombol minimize
        val header = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(ctx, 2), 0, 0, dp(ctx, 6))
        }
        val title = TextView(ctx).apply {
            text = "🌿 RoxGarden"
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val statusBadge = TextView(ctx).apply {
            text = "● OFF"
            textSize = 10f
            setTypeface(null, Typeface.BOLD)
            setPadding(0, 0, dp(ctx, 6), 0)
        }
        tvHeaderStatus = statusBadge
        val btnMin = TextView(ctx).apply {
            text = "—"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.rgb(200, 210, 225))
            gravity = Gravity.CENTER
            background = roundedBg(Color.argb(160, 50, 58, 74), 0, dp(ctx, 6), 0)
            layoutParams = LinearLayout.LayoutParams(dp(ctx, 26), dp(ctx, 24))
            setOnClickListener {
                expanded = false
                syncExpandedUI()
            }
        }
        header.addView(title)
        header.addView(statusBadge)
        header.addView(btnMin)
        attachDragOrTap(ctx, title, root, lp, windowManager, onTap = null)
        panel.addView(header)

        // Tombol utama: START / STOP
        val startStop = makeActionButton(ctx, "▶ START BOT", Color.rgb(22, 163, 74), 12.5f) {
            if (isRunning()) {
                onStop()
                mainHandler.postDelayed({ refreshStateOnMain() }, 250)
            } else {
                // Ciutkan panel DULU sebelum onStart() supaya panel yang menutupi angka Odin
                // di kiri-atas benar-benar hilang dari layar sebelum capture pertama berjalan.
                expanded = false
                syncExpandedUI()
                mainHandler.postDelayed({
                    onStart()
                    mainHandler.postDelayed({ refreshStateOnMain() }, 250)
                }, 350)
            }
        }
        btnStartStop = startStop
        panel.addView(startStop, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(ctx, 34)
        ).apply { bottomMargin = dp(ctx, 6) })

        // Baris 2: Daily Mission + Guild Orders + CoC Mission
        val row2 = makeRow(ctx, bottomMarginDp = 6)
        val dailyBtn = makeActionButton(ctx, "🎯 Daily", Color.rgb(37, 99, 235), 11.5f) {
            expanded = false
            syncExpandedUI()
            mainHandler.postDelayed({
                onRunDaily()
                mainHandler.postDelayed({ refreshStateOnMain() }, 250)
            }, 350)
        }
        val guildBtn = makeActionButton(ctx, "📜 Guild", Color.rgb(124, 58, 237), 11.5f) {
            expanded = false
            syncExpandedUI()
            mainHandler.postDelayed({
                onRunGuildOrder()
                mainHandler.postDelayed({ refreshStateOnMain() }, 250)
            }, 350)
        }
        val cocBtn = makeActionButton(ctx, "🪙 CoC", Color.rgb(180, 83, 9), 11.5f) {
            expanded = false
            syncExpandedUI()
            mainHandler.postDelayed({
                onRunCoc()
                mainHandler.postDelayed({ refreshStateOnMain() }, 250)
            }, 350)
        }
        val etBtn = makeActionButton(ctx, "🗼 ET", Color.rgb(15, 118, 110), 11.5f) {
            expanded = false
            syncExpandedUI()
            mainHandler.postDelayed({
                onRunEndlessTower()
                mainHandler.postDelayed({ refreshStateOnMain() }, 250)
            }, 350)
        }
        row2.addView(dailyBtn, weightLp(ctx, rightMarginDp = 3))
        row2.addView(guildBtn, weightLp(ctx, rightMarginDp = 3))
        row2.addView(cocBtn, weightLp(ctx, rightMarginDp = 3))
        row2.addView(etBtn, weightLp(ctx, rightMarginDp = 0))
        panel.addView(row2)

        // Baris 3: Toggle overlay (HUD / Live Box / Kalibrasi)
        val row3 = makeRow(ctx, bottomMarginDp = 6)
        val hudBtn = makeActionButton(ctx, "👁 HUD", Color.rgb(55, 65, 81), 10.5f) {
            onToggleHud()
            mainHandler.postDelayed({ refreshStateOnMain() }, 150)
        }
        val watchBtn = makeActionButton(ctx, "🔲 Box", Color.rgb(55, 65, 81), 10.5f) {
            onToggleWatch()
            mainHandler.postDelayed({ refreshStateOnMain() }, 150)
        }
        val dbgBtn = makeActionButton(ctx, "⚙ Calib", Color.rgb(55, 65, 81), 10.5f) {
            onToggleDebug()
            expanded = false
            syncExpandedUI()
            mainHandler.postDelayed({ refreshStateOnMain() }, 150)
        }
        btnHud = hudBtn; btnWatch = watchBtn; btnDebug = dbgBtn
        row3.addView(hudBtn, weightLp(ctx, rightMarginDp = 3))
        row3.addView(watchBtn, weightLp(ctx, rightMarginDp = 3))
        row3.addView(dbgBtn, weightLp(ctx, rightMarginDp = 0))
        panel.addView(row3)

        // Baris 4: Mode G1/G2 + Buka App lengkap + Sembunyikan popup
        val row4 = makeRow(ctx, bottomMarginDp = 0)
        val modeBtn = makeActionButton(ctx, modeLabel(), Color.rgb(55, 65, 81), 10.5f) {
            cycleMode()
            refreshStateOnMain()
        }
        btnMode = modeBtn
        val appBtn = makeActionButton(ctx, "📱 App", Color.argb(190, 45, 55, 72), 10.5f) {
            expanded = false
            syncExpandedUI()
            onOpenApp()
        }
        val closeBtn = makeActionButton(ctx, "✕ Tutup", Color.argb(190, 90, 40, 45), 10.5f) {
            hide()
        }
        row4.addView(modeBtn, weightLp(ctx, rightMarginDp = 3))
        row4.addView(appBtn, weightLp(ctx, rightMarginDp = 3))
        row4.addView(closeBtn, weightLp(ctx, rightMarginDp = 0))
        panel.addView(row4)

        panelView = panel
        root.addView(panel)
        return root
    }

    private fun syncExpandedUI() {
        bubbleView?.visibility = if (expanded) View.GONE else View.VISIBLE
        panelView?.visibility = if (expanded) View.VISIBLE else View.GONE
        val r = rootView; val lp = params; val w = wm
        if (r != null && lp != null && w != null) {
            // Pastikan panel tidak melebar keluar kanan/bawah layar saat dibuka
            r.post {
                val maxX = (hostDisplayW - r.width).coerceAtLeast(0)
                val maxY = (hostDisplayH - r.height).coerceAtLeast(0)
                if (lp.x > maxX || lp.y > maxY) {
                    lp.x = lp.x.coerceIn(0, maxX)
                    lp.y = lp.y.coerceIn(0, maxY)
                    runCatching { w.updateViewLayout(r, lp) }
                }
                updateTrackedBounds(r, lp)
            }
        }
    }

    private fun refreshStateOnMain() {
        val ctx = rootView?.context ?: context
        val running = isRunning()
        val hudOn = isHudShowing()
        val watchOn = isWatchShowing()
        val dbgOn = isDebugShowing()

        // Bubble border & icon: hijau menyala saat jalan, abu tenang saat berhenti
        bubbleView?.apply {
            text = if (running) "🌿" else "▶"
            background = roundedBg(
                fill = if (running) Color.argb(215, 16, 42, 32) else Color.argb(205, 24, 28, 38),
                stroke = if (running) Color.rgb(52, 211, 153) else Color.rgb(148, 163, 184),
                radiusPx = dp(ctx, 22),
                strokePx = dp(ctx, 2)
            )
        }

        tvHeaderStatus?.apply {
            val phase = currentPhase()
            text = if (running) "● ${phase.ifBlank { "ON" }}" else "● OFF"
            setTextColor(if (running) Color.rgb(52, 211, 153) else Color.rgb(148, 163, 184))
        }

        btnStartStop?.apply {
            text = if (running) "⏹ STOP BOT" else "▶ START BOT"
            background = roundedBg(
                fill = if (running) Color.rgb(220, 38, 38) else Color.rgb(22, 163, 74),
                stroke = 0, radiusPx = dp(ctx, 8), strokePx = 0
            )
        }

        btnMode?.text = modeLabel()

        btnHud?.background = roundedBg(
            if (hudOn) Color.rgb(14, 116, 144) else Color.rgb(55, 65, 81),
            0, dp(ctx, 7), 0
        )
        btnWatch?.background = roundedBg(
            if (watchOn) Color.rgb(14, 116, 144) else Color.rgb(55, 65, 81),
            0, dp(ctx, 7), 0
        )
        btnDebug?.background = roundedBg(
            if (dbgOn) Color.rgb(217, 119, 6) else Color.rgb(55, 65, 81),
            0, dp(ctx, 7), 0
        )
    }

    private fun modeLabel(): String {
        val mode = context.getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE)
            .getString(MainActivity.KEY_MODE, "BOTH")
        return when (mode) {
            "G1_ONLY" -> "⏱ G1"
            "G2_ONLY" -> "⏱ G2"
            else -> "⏱ G1+G2"
        }
    }

    private fun cycleMode() {
        val prefs = context.getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE)
        val next = when (prefs.getString(MainActivity.KEY_MODE, "BOTH")) {
            "BOTH" -> "G1_ONLY"
            "G1_ONLY" -> "G2_ONLY"
            else -> "BOTH"
        }
        prefs.edit().putString(MainActivity.KEY_MODE, next).apply()
        Log.d(TAG, "Mode diganti dari popup -> $next")
    }

    private fun attachDragOrTap(
        ctx: Context,
        handle: View,
        root: View,
        lp: WindowManager.LayoutParams,
        windowManager: WindowManager,
        onTap: (() -> Unit)?
    ) {
        val slop = dp(ctx, 8)
        var startRawX = 0f; var startRawY = 0f
        var startX = 0; var startY = 0
        var moved = false

        handle.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startRawX = ev.rawX; startRawY = ev.rawY
                    startX = lp.x; startY = lp.y
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (ev.rawX - startRawX).toInt()
                    val dy = (ev.rawY - startRawY).toInt()
                    if (abs(dx) > slop || abs(dy) > slop) moved = true
                    if (moved) {
                        val maxX = (hostDisplayW - root.width).coerceAtLeast(0)
                        val maxY = (hostDisplayH - root.height).coerceAtLeast(0)
                        lp.x = (startX + dx).coerceIn(0, maxX)
                        lp.y = (startY + dy).coerceIn(0, maxY)
                        runCatching { windowManager.updateViewLayout(root, lp) }
                        lastWinX = lp.x; lastWinY = lp.y
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (moved) {
                        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                            .putInt(KEY_X, lp.x)
                            .putInt(KEY_Y, lp.y)
                            .apply()
                        updateTrackedBounds(root, lp)
                    } else {
                        onTap?.invoke()
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun makeRow(ctx: Context, bottomMarginDp: Int): LinearLayout =
        LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(ctx, 30)
            ).apply { bottomMargin = dp(ctx, bottomMarginDp) }
        }

    private fun weightLp(ctx: Context, rightMarginDp: Int): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
            rightMargin = dp(ctx, rightMarginDp)
        }

    private fun makeActionButton(
        ctx: Context,
        label: String,
        bgColor: Int,
        textSp: Float,
        onClick: () -> Unit
    ): TextView = TextView(ctx).apply {
        text = label
        textSize = textSp
        setTypeface(null, Typeface.BOLD)
        setTextColor(Color.WHITE)
        gravity = Gravity.CENTER
        maxLines = 1
        background = roundedBg(bgColor, 0, dp(ctx, 7), 0)
        setOnClickListener { onClick() }
    }

    private fun roundedBg(fill: Int, stroke: Int, radiusPx: Int, strokePx: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx.toFloat()
            setColor(fill)
            if (strokePx > 0 && stroke != 0) setStroke(strokePx, stroke)
        }

    private fun dp(ctx: Context, value: Int): Int =
        (value * ctx.resources.displayMetrics.density + 0.5f).toInt()
}
