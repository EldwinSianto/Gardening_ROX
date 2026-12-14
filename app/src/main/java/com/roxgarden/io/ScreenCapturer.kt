package com.roxgarden.io

import android.accessibilityservice.AccessibilityService
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.util.Log
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.io.Writer
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import com.roxgarden.ui.BotHud
import com.roxgarden.core.PerfStats

/**
 * Ekstraksi dari GardenService: seluruh jalur capture layar (persistent root shell screencap
 * dengan timeout, fallback Accessibility takeScreenshot API 30+, fallback MediaProjection),
 * deteksi blank/variance, skala kanonik tinggi 720, serta masking overlay HUD/popup.
 */
class ScreenCapturer(
    private val context: Context,
    private val gamePackage: String,
    private val perf: PerfStats,
    private val getGameDisplayId: () -> Int,
    private val setGameDisplayId: (Int) -> Unit,
    private val getScreenWidth: () -> Int,
    private val getScreenHeight: () -> Int,
    private val onCanonicalSize: (canonW: Int, canonH: Int, realW: Int, realH: Int) -> Unit,
    private val isHudShowing: () -> Boolean,
    private val floatingMaskRectFrac: () -> FloatArray?,
    private val onStatsHud: (String) -> Unit,
    private val isWatchOverlayActive: () -> Boolean,
    private val suppressWatchOverlay: () -> Unit,
    private val restoreWatchOverlay: () -> Unit,
    private val takeScreenshotApi: (Int, Executor, AccessibilityService.TakeScreenshotCallback) -> Unit
) {

    private data class GameDisplay(val physId: Long, val logicalId: Int)

    private val screenshotExecutor = Executors.newSingleThreadExecutor()
    private val captureLock = Any()

    @Volatile private var rootDisplay: GameDisplay? = null
    @Volatile private var rootAvailable: Boolean? = null
    @Volatile private var lastRawVariance = 0.0
    @Volatile var lastCaptureSource: String = "-"; private set
    val isRootShellOpen: Boolean get() = rootShell != null

    private var rootShell: Process? = null
    private var rootShellOut: Writer? = null
    private var rootShellIn: BufferedReader? = null
    private var rawBuf: ByteArray? = null
    private var fullResCache: Bitmap? = null
    private var capChmodDone = false

    private val hudMaskPaint = Paint().apply { color = Color.BLACK }

    private var mediaProjection: MediaProjection? = null
    private var imageReader: ImageReader? = null
    private var virtualDisplay: VirtualDisplay? = null

    companion object {
        private const val TAG = "GardenService"
        internal const val CANON_H = 720
        private const val CAP_TMP = "/dev/roxgarden_cap.raw"
        private const val ROOT_CAPTURE_TIMEOUT_MS = 5000L
        private const val SCREEN_DENSITY = 320

        private val DISPLAY_HEADER_REGEX = Regex("""Display #(\d+)""")
        private val DISPLAY_ANY_REGEX = Regex("""Display #\d+""")

        /** Parse header mentah screencap (12 atau 16 byte LE: w, h, format[, colorspace]). */
        internal fun parseScreencapHeader(raw: ByteArray, len: Int): Triple<Int, Int, Int>? {
            if (len < 16 || raw.size < len) return null
            fun i32(off: Int) = (raw[off].toInt() and 0xff) or
                ((raw[off + 1].toInt() and 0xff) shl 8) or
                ((raw[off + 2].toInt() and 0xff) shl 16) or
                ((raw[off + 3].toInt() and 0xff) shl 24)
            val w = i32(0)
            val h = i32(4)
            if (w <= 0 || h <= 0 || w > 4096 || h > 4096) return null
            val need = w * h * 4
            val offset = when {
                len - 16 >= need -> 16
                len - 12 >= need -> 12
                else -> return null
            }
            return Triple(w, h, offset)
        }

        /** Variance luminance dari framebuffer MENTAH (RGBA_8888) — sampling tiap 32 piksel. */
        internal fun computeRawVariance(raw: ByteArray, offset: Int, w: Int, h: Int): Double {
            val step = 32
            var sum = 0.0; var sumSq = 0.0; var n = 0
            var y = 0
            while (y < h) {
                val rowBase = offset + y * w * 4
                var x = 0
                while (x < w) {
                    val i = rowBase + x * 4
                    val lum = ((raw[i].toInt() and 0xff) +
                        (raw[i + 1].toInt() and 0xff) +
                        (raw[i + 2].toInt() and 0xff)) / 3.0
                    sum += lum; sumSq += lum * lum; n++
                    x += step
                }
                y += step
            }
            if (n == 0) return 0.0
            val mean = sum / n
            return sumSq / n - mean * mean
        }

        /** Lebar kanonik mempertahankan aspek saat tinggi di-scale ke [canonH]. */
        internal fun canonicalWidth(w: Int, h: Int, canonH: Int = CANON_H): Int =
            if (h <= 0 || h == canonH) w else Math.round(w * canonH.toFloat() / h)

        /**
         * Bangun perintah capture untuk shell root persisten. `chmod 666` hanya dijalankan
         * sekali sesudah shell dibuka agar tidak spawn proses chmod di setiap capture.
         */
        internal fun buildRootCaptureCommand(physId: Long, needChmod: Boolean): String =
            if (needChmod) {
                "screencap -d $physId > $CAP_TMP 2>/dev/null; chmod 666 $CAP_TMP; echo OK\n"
            } else {
                "screencap -d $physId > $CAP_TMP 2>/dev/null; echo OK\n"
            }
    }

    // Cek root SEKALI. Tanpa guard ini, device non-root (cloud phone) memanggil `su` yang gagal
    // di TIAP iterasi loop — buang ~detik per capture cuma untuk exception.
    fun hasRoot(): Boolean {
        rootAvailable?.let { return it }
        val ok = try {
            rootExec("id")?.toString(Charsets.UTF_8)?.contains("uid=0") == true
        } catch (_: Throwable) { false }
        rootAvailable = ok
        Log.d(TAG, if (ok) "root tersedia — pakai screencap" else "root TIDAK tersedia — pakai screenshot API")
        return ok
    }

    fun invalidateRootDisplay() {
        rootDisplay = null
    }

    private fun rootExec(cmd: String): ByteArray? {
        var p: Process? = null
        return try {
            p = Runtime.getRuntime().exec(arrayOf("su", "-c", cmd))
            val out = p.inputStream.readBytes()
            p.waitFor()
            if (out.isNotEmpty()) out else null
        } catch (t: Throwable) {
            Log.w(TAG, "rootExec gagal: ${t.message}"); null
        } finally {
            // WAJIB tutup pipe + destroy — kalau tidak, tiap capture bocor 3 fd + resource native
            p?.let {
                try { it.inputStream.close() } catch (_: Throwable) {}
                try { it.outputStream.close() } catch (_: Throwable) {}
                try { it.errorStream.close() } catch (_: Throwable) {}
                try { it.destroy() } catch (_: Throwable) {}
            }
        }
    }

    private fun closeRootShell() {
        // Matikan proses `su` duluan agar pipe segera EOF dan readLine() lepas sebelum stream ditutup.
        try { rootShell?.destroyForcibly() } catch (_: Throwable) {}
        try { rootShellOut?.close() } catch (_: Throwable) {}
        try { rootShellIn?.close() } catch (_: Throwable) {}
        rootShellOut = null; rootShellIn = null; rootShell = null
        capChmodDone = false
    }

    private fun rootShellReady(): Boolean {
        rootShell?.let { p ->
            val alive = try { p.exitValue(); false } catch (_: IllegalThreadStateException) { true }
            if (alive) return true
            Log.w(TAG, "shell root mati → buka ulang")
            closeRootShell()
        }
        return try {
            val np = Runtime.getRuntime().exec(arrayOf("su"))
            rootShell = np
            rootShellOut = OutputStreamWriter(np.outputStream)
            rootShellIn = BufferedReader(InputStreamReader(np.inputStream))
            Log.d(TAG, "shell root persisten dibuka")
            true
        } catch (t: Throwable) {
            Log.w(TAG, "shell root gagal dibuka: ${t.message}")
            closeRootShell(); false
        }
    }

    private fun rootShellCapture(physId: Long): Pair<ByteArray, Int>? {
        if (!rootShellReady()) return null
        val out = rootShellOut ?: return null
        val inp = rootShellIn ?: return null
        return try {
            out.write(buildRootCaptureCommand(physId, !capChmodDone))
            out.flush()
            val line = RootTouchInjector.readLineWithTimeout(inp, ROOT_CAPTURE_TIMEOUT_MS) { closeRootShell() }
            if (line?.trim() != "OK") {
                Log.w(TAG, "capture via shell persisten timeout/gagal (>${ROOT_CAPTURE_TIMEOUT_MS}ms) → restart shell")
                closeRootShell()
                return null
            }
            capChmodDone = true
            val f = File(CAP_TMP)
            val len = f.length().toInt()
            if (len < 16) return null
            val buf = rawBuf?.takeIf { it.size >= len } ?: ByteArray(len).also { rawBuf = it }
            FileInputStream(f).use { ins ->
                var off = 0
                while (off < len) {
                    val n = ins.read(buf, off, len - off)
                    if (n <= 0) break
                    off += n
                }
                if (off < len) return null
            }
            buf to len
        } catch (t: Throwable) {
            Log.w(TAG, "capture via shell persisten gagal: ${t.message}")
            closeRootShell(); null
        }
    }

    private fun fullResBitmap(w: Int, h: Int): Bitmap {
        if (h == CANON_H) return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = fullResCache
        if (c != null && !c.isRecycled && c.width == w && c.height == h) return c
        if (c != null && !c.isRecycled) c.recycle()
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { fullResCache = it }
    }

    private fun releaseFullRes(b: Bitmap) {
        if (b !== fullResCache && !b.isRecycled) b.recycle()
    }

    private fun rootScreencap(physId: Long): Bitmap? {
        val fast = rootShellCapture(physId)
        val raw: ByteArray
        val len: Int
        if (fast != null) {
            raw = fast.first; len = fast.second
        } else {
            val legacy = rootExec("screencap -d $physId") ?: return null
            raw = legacy; len = legacy.size
        }
        val (w, h, offset) = parseScreencapHeader(raw, len) ?: return null
        val need = w * h * 4
        lastRawVariance = computeRawVariance(raw, offset, w, h)
        return try {
            val bmp = fullResBitmap(w, h)
            bmp.copyPixelsFromBuffer(ByteBuffer.wrap(raw, offset, need))
            bmp
        } catch (_: Throwable) { null }
    }

    private fun probeGameDisplayRoot(): GameDisplay? {
        val act = rootExec("dumpsys activity activities")?.toString(Charsets.UTF_8) ?: return null
        var logical = -1
        for (m in DISPLAY_HEADER_REGEX.findAll(act)) {
            val start = m.range.first
            val end = DISPLAY_ANY_REGEX.find(act, m.range.last + 1)?.range?.first ?: act.length
            if (act.substring(start, end).contains(gamePackage)) {
                logical = m.groupValues[1].toInt(); break
            }
        }
        if (logical < 0) { Log.w(TAG, "probe: game tidak ditemukan di display mana pun"); return null }

        val disp = rootExec("dumpsys display")?.toString(Charsets.UTF_8) ?: return null
        val m = Regex("""mUniqueId=local:(\d+)\s*[\s\S]{0,120}?mCurrentLayerStack=$logical\b""").find(disp)
        if (m == null) { Log.w(TAG, "probe: physical id utk logical $logical tidak ketemu"); return null }
        val phys = m.groupValues[1].toLong()
        Log.d(TAG, "probe: game di logical=$logical physical=$phys")
        return GameDisplay(phys, logical)
    }

    // Variance luminance (sampling kasar) — frame blank/hitam ≈ 0, layar game tinggi.
    fun frameVariance(b: Bitmap): Double {
        val w = b.width
        val h = b.height
        if (w <= 0 || h <= 0) return 0.0
        val step = 32
        val row = IntArray(w)
        var sum = 0.0; var sumSq = 0.0; var n = 0
        var y = 0
        while (y < h) {
            b.getPixels(row, 0, w, 0, y, w, 1)
            var x = 0
            while (x < w) {
                val p = row[x]
                val lum = ((p shr 16 and 0xff) + (p shr 8 and 0xff) + (p and 0xff)) / 3.0
                sum += lum; sumSq += lum * lum; n++
                x += step
            }
            y += step
        }
        if (n == 0) return 0.0
        val mean = sum / n
        return sumSq / n - mean * mean
    }

    private fun captureViaScreenshot(displayId: Int): Bitmap? {
        if (Build.VERSION.SDK_INT < 30) return null
        val latch = CountDownLatch(1)
        var out: Bitmap? = null
        try {
            takeScreenshotApi(
                displayId,
                screenshotExecutor,
                object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(res: AccessibilityService.ScreenshotResult) {
                        try {
                            val hw = Bitmap.wrapHardwareBuffer(res.hardwareBuffer, res.colorSpace)
                            out = hw?.copy(Bitmap.Config.ARGB_8888, true)   // mutable: perlu utk maskHud
                            hw?.recycle()
                        } catch (t: Throwable) {
                            Log.w(TAG, "screenshot convert error: ${t.message}")
                        } finally {
                            try { res.hardwareBuffer.close() } catch (_: Throwable) {}
                        }
                        latch.countDown()
                    }
                    override fun onFailure(errorCode: Int) {
                        Log.w(TAG, "takeScreenshot display=$displayId gagal code=$errorCode")
                        latch.countDown()
                    }
                }
            )
        } catch (t: Throwable) {
            Log.w(TAG, "takeScreenshot error: ${t.message}")
            return null
        }
        latch.await(2, TimeUnit.SECONDS)
        return out
    }

    private fun maskHud(b: Bitmap) {
        val hudOn = isHudShowing()
        val floatRect = floatingMaskRectFrac()
        if (!hudOn && floatRect == null) return
        try {
            val c = Canvas(b)
            if (hudOn) {
                c.drawRect(0f, b.height * BotHud.MASK_Y, b.width * BotHud.MASK_X, b.height.toFloat(), hudMaskPaint)
            }
            if (floatRect != null) {
                c.drawRect(
                    b.width * floatRect[0], b.height * floatRect[1],
                    b.width * floatRect[2], b.height * floatRect[3],
                    hudMaskPaint
                )
            }
        } catch (t: Throwable) {
            Log.w(TAG, "maskHud gagal (bitmap immutable?): ${t.message}")
        }
    }

    private fun toCanonical(b: Bitmap): Bitmap {
        val origW = b.width
        val origH = b.height
        if (origH == CANON_H) {
            onCanonicalSize(origW, origH, origW, origH)
            return b
        }
        val w = canonicalWidth(origW, origH)
        // Bilinear (filter=true) WAJIB dipertahankan: template orb dicrop di 1280×720.
        val scaled = Bitmap.createScaledBitmap(b, w, CANON_H, true)
        if (scaled !== b && b !== fullResCache) b.recycle()
        onCanonicalSize(w, CANON_H, origW, origH)
        return scaled
    }

    fun setupMediaProjection(data: Intent) {
        try {
            val sw = getScreenWidth()
            val sh = getScreenHeight()
            val manager = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            mediaProjection = manager.getMediaProjection(Activity.RESULT_OK, data)
            imageReader = ImageReader.newInstance(sw, sh, PixelFormat.RGBA_8888, 2)
            virtualDisplay = mediaProjection?.createVirtualDisplay(
                "RoxGarden", sw, sh, SCREEN_DENSITY,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                imageReader?.surface, null, null
            )
            Log.d(TAG, "MediaProjection setup selesai")
        } catch (e: Exception) {
            Log.e(TAG, "MediaProjection setup gagal: ${e.message}")
        }
    }

    fun releaseMediaProjection() {
        mediaProjection?.stop()
        virtualDisplay?.release()
        imageReader?.close()
        mediaProjection = null
        imageReader = null
        virtualDisplay = null
    }

    fun destroy() {
        closeRootShell()
        fullResCache?.let { if (!it.isRecycled) it.recycle() }
        fullResCache = null
        rawBuf = null
        releaseMediaProjection()
    }

    fun captureScreen(): Bitmap? {
        val t0 = System.currentTimeMillis()
        val b = captureScreenRaw()
        if (b != null) {
            perf.record(PerfStats.CAP, System.currentTimeMillis() - t0)
            onStatsHud(perf.hudLine())
        }
        return b
    }

    fun captureScreenRaw(): Bitmap? = synchronized(captureLock) {
        if (!isWatchOverlayActive()) return@synchronized captureScreenLocked()
        suppressWatchOverlay()
        try { captureScreenLocked() } finally { restoreWatchOverlay() }
    }

    private fun captureScreenLocked(): Bitmap? {
        if (hasRoot()) {
            var gd = rootDisplay
            if (gd == null) {
                gd = probeGameDisplayRoot()
                if (gd != null) { rootDisplay = gd; setGameDisplayId(gd.logicalId) }
            }
            if (gd != null) {
                var b = rootScreencap(gd.physId)
                if (b != null && lastRawVariance < 1.0) {
                    releaseFullRes(b); b = null
                    val fresh = probeGameDisplayRoot()
                    if (fresh != null) {
                        rootDisplay = fresh; setGameDisplayId(fresh.logicalId)
                        b = rootScreencap(fresh.physId)
                    }
                }
                if (b != null) {
                    lastCaptureSource = "root screencap"
                    return toCanonical(b).also { maskHud(it) }
                }
            }
        }
        if (Build.VERSION.SDK_INT >= 30) {
            val b = captureViaScreenshot(getGameDisplayId())
            if (b != null) {
                lastCaptureSource = "screenshot API"
                return toCanonical(b).also { maskHud(it) }
            }
        }
        val reader = imageReader ?: return null
        val image = reader.acquireLatestImage() ?: return null
        lastCaptureSource = "MediaProjection"
        val sw = getScreenWidth()
        val sh = getScreenHeight()
        return try {
            val planes = image.planes
            val buffer = planes[0].buffer
            val pixelStride = planes[0].pixelStride
            val rowStride = planes[0].rowStride
            val rowPadding = rowStride - pixelStride * sw
            val bitmapWidth = sw + rowPadding / pixelStride
            val bitmap = Bitmap.createBitmap(bitmapWidth, sh, Bitmap.Config.ARGB_8888)
            bitmap.copyPixelsFromBuffer(buffer)
            (if (rowPadding > 0) Bitmap.createBitmap(bitmap, 0, 0, sw, sh)
             else bitmap).also { maskHud(it) }
        } catch (e: Exception) {
            Log.e(TAG, "captureScreen error: ${e.message}")
            null
        } finally {
            image.close()
        }
    }
}
