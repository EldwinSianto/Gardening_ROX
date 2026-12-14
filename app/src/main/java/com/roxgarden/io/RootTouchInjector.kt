package com.roxgarden.io

import android.util.Log
import android.view.Surface
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.io.Writer
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Injeksi sentuhan langsung ke perangkat touchscreen kernel (`/dev/input/eventX`) via root shell
 * persisten (Opsi 2).
 *
 * Kenapa perlu jalur ini:
 *   - `AccessibilityService.dispatchGesture()` menyuntikkan event lewat `DeviceId(-1)`.
 *   - Di emulator MuMu 12 (Android 13+), keymap keyboard / mouse juga memakai `DeviceId(-1)`
 *     sehingga sering memicu `Touching pointers:{1}` nyangkut dan semua tap bot ditolak diam-diam.
 *   - Mengirim event langsung ke `/dev/input/eventX` (mis. `Xiaomi Touchscreen`) memakai deviceId
 *     hardware touchscreen + slot tinggi khusus, sehingga kebal terhadap bug `DeviceId(-1)`.
 *   - Shell `su` dibuat terpisah dari `GardenService.rootShellCapture` agar stream `echo OK`
 *     antara `screencap` dan `sendevent` tidak pernah saling bertabrakan.
 */
class RootTouchInjector {
    companion object {
        private const val TAG = "RootTouch"
        private const val END_MARKER = "__ROX_END__"

        internal const val PROBE_TIMEOUT_MS = 5000L
        internal const val TAP_TIMEOUT_MS = 4000L
        internal const val SWIPE_TIMEOUT_MS = 6000L

        private val readExecutor = Executors.newCachedThreadPool { r ->
            Thread(r, "RootShellRead").apply { isDaemon = true }
        }

        /**
         * Baca satu baris dari [reader] dengan batas waktu [timeoutMs].
         * Murni JVM (tanpa android.util.Log) agar bisa dipakai ulang GardenService dan
         * diuji unit test dengan pipe yang sengaja macet.
         */
        internal fun readLineWithTimeout(
            reader: BufferedReader,
            timeoutMs: Long,
            onTimeout: () -> Unit = {}
        ): String? {
            val future = readExecutor.submit(Callable<String?> { reader.readLine() })
            return try {
                future.get(timeoutMs, TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                onTimeout()
                future.cancel(true)
                null
            } catch (_: Exception) {
                null
            }
        }

        /** Baca baris hingga menemukan [marker] (atau EOF) dengan batas waktu total [timeoutMs]. */
        internal fun readLinesUntilMarkerWithTimeout(
            reader: BufferedReader,
            marker: String,
            timeoutMs: Long,
            onTimeout: () -> Unit = {}
        ): List<String>? {
            val future = readExecutor.submit(Callable<List<String>> {
                val lines = mutableListOf<String>()
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.trim() == marker) break
                    lines.add(line)
                }
                lines
            })
            return try {
                future.get(timeoutMs, TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                onTimeout()
                future.cancel(true)
                null
            } catch (_: Exception) {
                null
            }
        }
    }

    data class TouchDevice(
        val path: String,
        val minX: Int,
        val maxX: Int,
        val minY: Int,
        val maxY: Int,
        val hasMtSlot: Boolean,
        val slot: Int,
        val hasBtnTouch: Boolean,
        val hasBtnToolFinger: Boolean
    )

    private val lock = Any()
    private var shell: Process? = null
    private var shellOut: Writer? = null
    private var shellIn: BufferedReader? = null
    private var probed = false
    @Volatile private var device: TouchDevice? = null
    private var trackIdSeq = 1000
    @Volatile private var isHolding = false

    fun isReady(): Boolean = device != null

    /** Lepaskan jari analog yang sedang ditahan sebelum tap/swipe/close agar tidak pernah stuck. */
    private fun releaseHoldLocked() {
        if (!isHolding) return
        isHolding = false
        val dev = device ?: return
        val out = shellOut ?: return
        val inp = shellIn ?: return
        try {
            val cmd = StringBuilder()
            appendTouchUp(cmd, dev)
            cmd.append("; echo OK\n")
            out.write(cmd.toString())
            out.flush()
            readLineWithTimeout(inp, 1500L) { closeShellLocked() }
        } catch (_: Throwable) {
            closeShellLocked()
        }
    }

    private fun closeShellLocked() {
        // Matikan proses `su` DULUAN (destroyForcibly) agar pipe segera EOF dan thread
        // yang sedang tertahan di BufferedReader.readLine() melepas monitor sebelum close().
        try { shell?.destroyForcibly() } catch (_: Throwable) {}
        try { shellOut?.close() } catch (_: Throwable) {}
        try { shellIn?.close() } catch (_: Throwable) {}
        shellOut = null
        shellIn = null
        shell = null
    }

    private fun ensureShellLocked(): Boolean {
        shell?.let { p ->
            val alive = try { p.exitValue(); false } catch (_: IllegalThreadStateException) { true }
            if (alive && shellOut != null && shellIn != null) return true
            closeShellLocked()
        }
        return try {
            val np = Runtime.getRuntime().exec(arrayOf("su"))
            shell = np
            shellOut = OutputStreamWriter(np.outputStream)
            shellIn = BufferedReader(InputStreamReader(np.inputStream))
            true
        } catch (t: Throwable) {
            Log.w(TAG, "su tidak tersedia untuk RootTouchInjector: ${t.message}")
            closeShellLocked()
            false
        }
    }

    /**
     * Deteksi perangkat touchscreen di `/dev/input/event*` via `getevent -lp` sekali saja.
     * Memilih device dengan `INPUT_PROP_DIRECT` (atau fallback device MT pertama yang valid)
     * dan memesan slot MT tinggi agar tidak bertabrakan dengan slot 0/1 milik sentuhan/keymap MuMu.
     */
    private fun ensureDeviceLocked(): TouchDevice? {
        if (probed) return device
        probed = true
        if (!ensureShellLocked()) return null
        val out = shellOut ?: return null
        val inp = shellIn ?: return null

        try {
            out.write("getevent -lp 2>/dev/null; echo $END_MARKER\n")
            out.flush()
        } catch (t: Throwable) {
            Log.w(TAG, "getevent -lp gagal tulis: ${t.message}")
            closeShellLocked()
            return null
        }

        val lines = readLinesUntilMarkerWithTimeout(inp, END_MARKER, PROBE_TIMEOUT_MS) {
            closeShellLocked()
        }
        if (lines == null) {
            Log.w(TAG, "getevent -lp timeout/gagal (>${PROBE_TIMEOUT_MS}ms) — shell root ditutup")
            closeShellLocked()
            return null
        }

        val devRegex = Regex("""^add device \d+:\s+(/dev/input/event\d+)""")
        val rangeRegex = Regex("""min\s+(-?\d+),\s+max\s+(-?\d+)""")

        var curPath: String? = null
        var minX = 0; var maxX = 0
        var minY = 0; var maxY = 0
        var hasMtSlot = false; var minSlot = 0; var maxSlot = 0
        var hasBtnTouch = false; var hasBtnToolFinger = false
        var isDirect = false

        var directCandidate: TouchDevice? = null
        var fallbackCandidate: TouchDevice? = null

        fun commitCurrent() {
            val p = curPath ?: return
            if (maxX > minX && maxY > minY) {
                val slot = if (hasMtSlot) minOf(15, maxSlot).coerceAtLeast(minSlot) else 0
                val td = TouchDevice(
                    path = p,
                    minX = minX,
                    maxX = maxX,
                    minY = minY,
                    maxY = maxY,
                    hasMtSlot = hasMtSlot,
                    slot = slot,
                    hasBtnTouch = hasBtnTouch,
                    hasBtnToolFinger = hasBtnToolFinger
                )
                if (isDirect && directCandidate == null) directCandidate = td
                else if (fallbackCandidate == null) fallbackCandidate = td
            }
        }

        for (raw in lines) {
            val mDev = devRegex.find(raw.trim())
            if (mDev != null) {
                commitCurrent()
                curPath = mDev.groupValues[1]
                minX = 0; maxX = 0; minY = 0; maxY = 0
                hasMtSlot = false; minSlot = 0; maxSlot = 0
                hasBtnTouch = false; hasBtnToolFinger = false; isDirect = false
                continue
            }
            if (curPath == null) continue
            when {
                "ABS_MT_POSITION_X" in raw -> rangeRegex.find(raw)?.let {
                    minX = it.groupValues[1].toIntOrNull() ?: 0
                    maxX = it.groupValues[2].toIntOrNull() ?: 0
                }
                "ABS_MT_POSITION_Y" in raw -> rangeRegex.find(raw)?.let {
                    minY = it.groupValues[1].toIntOrNull() ?: 0
                    maxY = it.groupValues[2].toIntOrNull() ?: 0
                }
                "ABS_MT_SLOT" in raw -> rangeRegex.find(raw)?.let {
                    hasMtSlot = true
                    minSlot = it.groupValues[1].toIntOrNull() ?: 0
                    maxSlot = it.groupValues[2].toIntOrNull() ?: 0
                }
                "BTN_TOUCH" in raw -> hasBtnTouch = true
                "BTN_TOOL_FINGER" in raw -> hasBtnToolFinger = true
                "INPUT_PROP_DIRECT" in raw -> isDirect = true
            }
        }
        commitCurrent()

        device = directCandidate ?: fallbackCandidate
        device?.let { d ->
            Log.d(
                TAG,
                "Touchscreen evdev ditemukan: ${d.path} x=${d.minX}..${d.maxX} y=${d.minY}..${d.maxY} " +
                    "slot=${d.slot}(mt=${d.hasMtSlot}) btnTouch=${d.hasBtnTouch} toolFinger=${d.hasBtnToolFinger}"
            )
        } ?: Log.w(TAG, "Tidak ada perangkat touchscreen MT ditemukan lewat getevent -lp")
        return device
    }

    /**
     * Petakan koordinat layar logis (mengikuti rotasi display saat ini) ke koordinat mentah panel
     * fisik touchscreen (`/dev/input/eventX`).
     */
    private fun toRawCoords(
        lx: Float,
        ly: Float,
        logicalW: Float,
        logicalH: Float,
        rotation: Int,
        dev: TouchDevice
    ): Pair<Int, Int> {
        val w = logicalW.coerceAtLeast(1f)
        val h = logicalH.coerceAtLeast(1f)
        val u = (lx / w).coerceIn(0f, 1f)
        val v = (ly / h).coerceIn(0f, 1f)
        val (nx, ny) = when (rotation) {
            Surface.ROTATION_90 -> (1f - v) to u
            Surface.ROTATION_180 -> (1f - u) to (1f - v)
            Surface.ROTATION_270 -> v to (1f - u)
            else -> u to v
        }
        val evX = (dev.minX + nx * (dev.maxX - dev.minX)).toInt().coerceIn(dev.minX, dev.maxX)
        val evY = (dev.minY + ny * (dev.maxY - dev.minY)).toInt().coerceIn(dev.minY, dev.maxY)
        return evX to evY
    }

    private fun nextTrackIdLocked(): Int {
        trackIdSeq++
        if (trackIdSeq > 60000) trackIdSeq = 1000
        return trackIdSeq
    }

    private fun appendTouchDown(sb: StringBuilder, dev: TouchDevice, evX: Int, evY: Int, trackId: Int) {
        if (dev.hasMtSlot) sb.append("sendevent ${dev.path} 3 47 ${dev.slot}; ")
        sb.append("sendevent ${dev.path} 3 57 $trackId; ")
        sb.append("sendevent ${dev.path} 3 53 $evX; ")
        sb.append("sendevent ${dev.path} 3 54 $evY; ")
        if (dev.hasBtnTouch) sb.append("sendevent ${dev.path} 1 330 1; ")
        if (dev.hasBtnToolFinger) sb.append("sendevent ${dev.path} 1 325 1; ")
        sb.append("sendevent ${dev.path} 0 0 0")
    }

    private fun appendTouchMove(sb: StringBuilder, dev: TouchDevice, evX: Int, evY: Int) {
        if (dev.hasMtSlot) sb.append("sendevent ${dev.path} 3 47 ${dev.slot}; ")
        sb.append("sendevent ${dev.path} 3 53 $evX; ")
        sb.append("sendevent ${dev.path} 3 54 $evY; ")
        sb.append("sendevent ${dev.path} 0 0 0")
    }

    private fun appendTouchUp(sb: StringBuilder, dev: TouchDevice) {
        if (dev.hasMtSlot) sb.append("sendevent ${dev.path} 3 47 ${dev.slot}; ")
        sb.append("sendevent ${dev.path} 3 57 -1; ")
        if (dev.hasBtnTouch) sb.append("sendevent ${dev.path} 1 330 0; ")
        if (dev.hasBtnToolFinger) sb.append("sendevent ${dev.path} 1 325 0; ")
        sb.append("sendevent ${dev.path} 0 0 0")
    }

    fun tap(lx: Float, ly: Float, logicalW: Float, logicalH: Float, rotation: Int): Boolean {
        synchronized(lock) {
            releaseHoldLocked()
            val dev = ensureDeviceLocked() ?: return false
            if (!ensureShellLocked()) return false
            val out = shellOut ?: return false
            val inp = shellIn ?: return false

            val (evX, evY) = toRawCoords(lx, ly, logicalW, logicalH, rotation, dev)
            val trackId = nextTrackIdLocked()
            val cmd = StringBuilder()
            appendTouchDown(cmd, dev, evX, evY, trackId)
            cmd.append("; sleep 0.04; ")
            appendTouchUp(cmd, dev)
            cmd.append("; echo OK\n")

            return try {
                out.write(cmd.toString())
                out.flush()
                val line = readLineWithTimeout(inp, TAP_TIMEOUT_MS) { closeShellLocked() }
                val ok = line?.trim() == "OK"
                if (!ok) {
                    Log.w(TAG, "root tap: konfirmasi OK gagal/timeout (${TAP_TIMEOUT_MS}ms)")
                    closeShellLocked()
                }
                ok
            } catch (t: Throwable) {
                Log.w(TAG, "root tap gagal: ${t.message}")
                closeShellLocked()
                false
            }
        }
    }

    fun swipe(
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        durationMs: Long,
        logicalW: Float,
        logicalH: Float,
        rotation: Int
    ): Boolean {
        synchronized(lock) {
            releaseHoldLocked()
            val dev = ensureDeviceLocked() ?: return false
            if (!ensureShellLocked()) return false
            val out = shellOut ?: return false
            val inp = shellIn ?: return false

            val (sx, sy) = toRawCoords(x1, y1, logicalW, logicalH, rotation, dev)
            val (ex, ey) = toRawCoords(x2, y2, logicalW, logicalH, rotation, dev)
            val trackId = nextTrackIdLocked()
            // 5–8 step sudah cukup untuk drag non-fling; tiap batch sendevent memakan ~60–80ms di shell.
            val steps = (durationMs / 90L).toInt().coerceIn(5, 8)
            val stepSec = "0.025"

            val cmd = StringBuilder()
            appendTouchDown(cmd, dev, sx, sy, trackId)
            for (i in 1..steps) {
                val t = i.toFloat() / steps
                val cx = (sx + (ex - sx) * t).toInt()
                val cy = (sy + (ey - sy) * t).toInt()
                cmd.append("; sleep $stepSec; ")
                appendTouchMove(cmd, dev, cx, cy)
            }
            cmd.append("; sleep 0.02; ")
            appendTouchUp(cmd, dev)
            cmd.append("; echo OK\n")

            return try {
                out.write(cmd.toString())
                out.flush()
                val line = readLineWithTimeout(inp, SWIPE_TIMEOUT_MS) { closeShellLocked() }
                val ok = line?.trim() == "OK"
                if (!ok) {
                    Log.w(TAG, "root swipe: konfirmasi OK gagal/timeout (${SWIPE_TIMEOUT_MS}ms)")
                    closeShellLocked()
                }
                ok
            } catch (t: Throwable) {
                Log.w(TAG, "root swipe gagal: ${t.message}")
                closeShellLocked()
                false
            }
        }
    }

    /**
     * Tekan jari tanpa dilepas (untuk analog joystick kontinu yang diarahkan live ke portal/target).
     * Harus selalu diakhiri dengan [holdEnd] di blok `finally`.
     */
    fun holdStart(lx: Float, ly: Float, logicalW: Float, logicalH: Float, rotation: Int): Boolean {
        synchronized(lock) {
            releaseHoldLocked()
            val dev = ensureDeviceLocked() ?: return false
            if (!ensureShellLocked()) return false
            val out = shellOut ?: return false
            val inp = shellIn ?: return false

            val (evX, evY) = toRawCoords(lx, ly, logicalW, logicalH, rotation, dev)
            val trackId = nextTrackIdLocked()
            val cmd = StringBuilder()
            appendTouchDown(cmd, dev, evX, evY, trackId)
            cmd.append("; echo OK\n")
            return try {
                out.write(cmd.toString())
                out.flush()
                val ok = readLineWithTimeout(inp, TAP_TIMEOUT_MS) { closeShellLocked() }?.trim() == "OK"
                if (ok) {
                    isHolding = true
                } else {
                    closeShellLocked()
                }
                ok
            } catch (t: Throwable) {
                Log.w(TAG, "root holdStart gagal: ${t.message}")
                closeShellLocked()
                false
            }
        }
    }

    /** Geser arah jari analog yang sedang ditahan (mulus & real-time tanpa mengangkat jari). */
    fun holdMove(lx: Float, ly: Float, logicalW: Float, logicalH: Float, rotation: Int): Boolean {
        synchronized(lock) {
            if (!isHolding) return false
            val dev = device ?: return false
            val out = shellOut ?: return false
            val inp = shellIn ?: return false

            val (evX, evY) = toRawCoords(lx, ly, logicalW, logicalH, rotation, dev)
            val cmd = StringBuilder()
            appendTouchMove(cmd, dev, evX, evY)
            cmd.append("; echo OK\n")
            return try {
                out.write(cmd.toString())
                out.flush()
                val ok = readLineWithTimeout(inp, TAP_TIMEOUT_MS) { closeShellLocked() }?.trim() == "OK"
                if (!ok) {
                    isHolding = false
                    closeShellLocked()
                }
                ok
            } catch (t: Throwable) {
                Log.w(TAG, "root holdMove gagal: ${t.message}")
                isHolding = false
                closeShellLocked()
                false
            }
        }
    }

    /** Lepaskan jari analog yang sedang ditahan. Aman dipanggil berulang kali. */
    fun holdEnd(): Boolean {
        synchronized(lock) {
            if (!isHolding) return true
            releaseHoldLocked()
            return true
        }
    }

    fun close() {
        synchronized(lock) {
            releaseHoldLocked()
            closeShellLocked()
            probed = false
            device = null
        }
    }

    fun statusSummary(rootAvailable: Boolean, gameDisplayId: Int): String = when {
        !rootAvailable -> "Accessibility (non-root — aktifkan Root di MuMu agar bebas stuck pointer)"
        gameDisplayId != 0 -> "Accessibility (multi-display id=$gameDisplayId)"
        device != null -> "Root evdev (${device!!.path}, slot=${device!!.slot})"
        else -> "Accessibility (root ada, evdev belum terdeteksi / siap probe)"
    }
}
