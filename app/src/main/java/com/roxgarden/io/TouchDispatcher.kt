package com.roxgarden.io

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Path
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import com.roxgarden.core.TapTracker

/**
 * Ekstraksi murni dari GardenService (baris 1250-1282 & 3372-3456):
 * dispatcher sentuh/gesture dengan pemetaan koordinat kanonik → piksel display asli,
 * jalur root (/dev/input) dan fallback Accessibility, plus serialisasi gesture.
 * Perilaku, log, dan konstanta identik 100% dengan implementasi aslinya.
 */
class TouchDispatcher(
    private val context: Context,
    private val scope: CoroutineScope,
    private val handler: Handler,
    private val rootTouch: RootTouchInjector,
    private val tapTracker: TapTracker,
    private val hasRoot: () -> Boolean,
    private val gameDisplayId: () -> Int,
    private val screenWidth: () -> Int,
    private val screenHeight: () -> Int,
    private val lastHudText: () -> String,
    private val onFlashTap: (Float, Float) -> Unit,
    private val onHud: (String) -> Unit,
    private val dispatchGesture: (GestureDescription, AccessibilityService.GestureResultCallback?, Handler?) -> Boolean
) {

    @Volatile var realScreenWidth: Float = 1280f; private set
    @Volatile var realScreenHeight: Float = 720f; private set
    @Volatile var gameDisplayRotation: Int = android.view.Surface.ROTATION_0; private set

    private val gestureLock = Any()
    @Volatile private var lastA11yGestureMs = 0L

    companion object {
        private const val TAG = "GardenService"
        private const val MIN_GESTURE_GAP_MS = 100L

        /** Koordinat masuk dalam ruang KANONIK (tinggi 720, sama dengan bitmap capture) —
         *  dipetakan ke piksel asli display di sini. Di 1280×720 faktornya 1 (tanpa perubahan perilaku). */
        internal fun mapCoord(coord: Float, realDim: Float, canonDim: Int): Float =
            if (canonDim > 0) coord * realDim / canonDim else coord

        internal fun computeGapWaitMs(nowMs: Long, lastMs: Long, minGapMs: Long = MIN_GESTURE_GAP_MS): Long =
            (minGapMs - (nowMs - lastMs)).coerceAtLeast(0L)
    }

    /** Ambil ukuran asli display game dari DisplayManager — dipakai sebelum capture pertama
     *  dan untuk jalur MediaProjection (bitmap mirror-nya bukan ukuran display asli). */
    fun updateRealDisplaySize() {
        try {
            val dm = context.getSystemService(Context.DISPLAY_SERVICE) as android.hardware.display.DisplayManager
            val d = dm.getDisplay(gameDisplayId()) ?: return
            val p = android.graphics.Point()
            @Suppress("DEPRECATION") d.getRealSize(p)
            gameDisplayRotation = d.rotation
            if (p.x > 0 && p.y > 0) {
                realScreenWidth = p.x.toFloat(); realScreenHeight = p.y.toFloat()
                Log.d(TAG, "display game: ${p.x}×${p.y} rot=$gameDisplayRotation (kanonik ${screenWidth()}×${screenHeight()})")
            }
        } catch (t: Throwable) {
            Log.w(TAG, "updateRealDisplaySize error: ${t.message}")
        }
    }

    fun updateFromCaptureSize(width: Int, height: Int) {
        if (width > 0 && height > 0) {
            realScreenWidth = width.toFloat(); realScreenHeight = height.toFloat()
        }
    }

    fun toRealX(x: Float): Float = mapCoord(x, realScreenWidth, screenWidth())
    fun toRealY(y: Float): Float = mapCoord(y, realScreenHeight, screenHeight())

    fun performTap(x: Float, y: Float, source: String = "unknown") {
        // Penanda visual di HUD — koordinat kanonik → fraksi (overlay pakai fraksi layar view-nya)
        onFlashTap(x / screenWidth(), y / screenHeight())
        val rx = toRealX(x)
        val ry = toRealY(y)
        // Jangan pernah memblokir main thread dengan shell I/O atau Thread.sleep.
        if (Looper.myLooper() == Looper.getMainLooper()) {
            scope.launch(Dispatchers.IO) { executeTap(x, y, rx, ry, source) }
        } else {
            executeTap(x, y, rx, ry, source)
        }
    }

    private fun executeTap(x: Float, y: Float, rx: Float, ry: Float, source: String) {
        synchronized(gestureLock) {
            // Opsi 2: jika root tersedia & game di display utama, injeksi langsung ke /dev/input/eventX
            // agar bebas dari bug stuck pointer DeviceId(-1) milik Accessibility/keymap MuMu.
            if (hasRoot() && gameDisplayId() == 0 &&
                rootTouch.tap(rx, ry, realScreenWidth, realScreenHeight, gameDisplayRotation)) {
                tapTracker.recordTap(source, x, y, screenWidth(), screenHeight(), rx, ry, lastHudText(), true, via = "root")
                return
            }

            // Opsi 1 (fallback non-root / multi-display): serialisasi + jarak aman antar gesture
            // agar bot sendiri tidak pernah menumpuk dua gesture di DeviceId(-1).
            val waitMs = computeGapWaitMs(System.currentTimeMillis(), lastA11yGestureMs)
            if (waitMs > 0) {
                try { Thread.sleep(waitMs) } catch (_: InterruptedException) {}
            }
            val path = Path().apply { moveTo(rx, ry) }
            val builder = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, 50))
            if (Build.VERSION.SDK_INT >= 30) builder.setDisplayId(gameDisplayId())
            val cb = object : AccessibilityService.GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    super.onCompleted(gestureDescription)
                }
                override fun onCancelled(gestureDescription: GestureDescription?) {
                    Log.w(TAG, "gesture tap ($source ${x.toInt()},${y.toInt()}) DIBATALKAN sistem (stuck pointer MuMu?)")
                    tapTracker.recordCancelled(source, x, y)
                    onHud("⚠ tap diblokir sistem (restart emulator)")
                }
            }
            val ok = dispatchGesture(builder.build(), cb, handler)
            lastA11yGestureMs = System.currentTimeMillis()
            tapTracker.recordTap(source, x, y, screenWidth(), screenHeight(), rx, ry, lastHudText(), ok, via = "a11y")
            if (!ok) {
                Log.w(TAG, "dispatchGesture gagal langsung untuk ($source ${x.toInt()},${y.toInt()})")
            }
        }
    }

    fun performSwipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long) {
        val rx1 = toRealX(x1); val ry1 = toRealY(y1)
        val rx2 = toRealX(x2); val ry2 = toRealY(y2)
        if (Looper.myLooper() == Looper.getMainLooper()) {
            scope.launch(Dispatchers.IO) { executeSwipe(rx1, ry1, rx2, ry2, durationMs) }
        } else {
            executeSwipe(rx1, ry1, rx2, ry2, durationMs)
        }
    }

    private fun executeSwipe(rx1: Float, ry1: Float, rx2: Float, ry2: Float, durationMs: Long) {
        synchronized(gestureLock) {
            if (hasRoot() && gameDisplayId() == 0 &&
                rootTouch.swipe(rx1, ry1, rx2, ry2, durationMs, realScreenWidth, realScreenHeight, gameDisplayRotation)) {
                return
            }
            val waitMs = computeGapWaitMs(System.currentTimeMillis(), lastA11yGestureMs)
            if (waitMs > 0) {
                try { Thread.sleep(waitMs) } catch (_: InterruptedException) {}
            }
            val path = Path().apply { moveTo(rx1, ry1); lineTo(rx2, ry2) }
            val builder = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs))
            if (Build.VERSION.SDK_INT >= 30) builder.setDisplayId(gameDisplayId())
            dispatchGesture(builder.build(), null, handler)
            lastA11yGestureMs = System.currentTimeMillis()
        }
    }

    /** Analog joystick kontinu (khusus jalur root evdev): tekan di titik awal tanpa dilepas. */
    fun performTouchDown(x: Float, y: Float): Boolean {
        if (!hasRoot() || gameDisplayId() != 0) return false
        val rx = toRealX(x); val ry = toRealY(y)
        return synchronized(gestureLock) {
            rootTouch.holdStart(rx, ry, realScreenWidth, realScreenHeight, gameDisplayRotation)
        }
    }

    /** Geser arah jari analog yang sedang ditahan. */
    fun performTouchMove(x: Float, y: Float): Boolean {
        if (!hasRoot() || gameDisplayId() != 0) return false
        val rx = toRealX(x); val ry = toRealY(y)
        return synchronized(gestureLock) {
            rootTouch.holdMove(rx, ry, realScreenWidth, realScreenHeight, gameDisplayRotation)
        }
    }

    /** Lepaskan jari analog yang sedang ditahan. */
    fun performTouchUp(): Boolean = synchronized(gestureLock) {
        rootTouch.holdEnd()
    }
}