package com.roxgarden.core

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Pelacak riwayat tap bot (koordinat kanonik & real, fraksi, zona UI RoX, pemanggil,
 * status HUD saat tap terjadi, serta status dispatch/cancel).
 *
 * Dipakai untuk melacak salah-klik di device — misalnya saat bot tiba-tiba membuka
 * menu Pack Collection / Top-Up / toolbar lain — baik lewat `adb logcat -s TapTrack`,
 * file persisten `tap_log.txt`, maupun dialog 🔍 DIAGNOSA di cloud phone tanpa adb.
 */
class TapTracker(private val context: Context) {
    companion object {
        private const val TAG = "TapTrack"
        private const val MAX_MEMORY = 50
        private const val MAX_FILE_BYTES = 200_000L
        private const val LOG_FILENAME = "tap_log.txt"
    }

    private val lock = Any()
    private val recent = ArrayDeque<String>(MAX_MEMORY)
    private val timeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    private fun logFile(): File? = runCatching {
        val dir = context.getExternalFilesDir(null) ?: context.filesDir
        dir.mkdirs()
        File(dir, LOG_FILENAME)
    }.getOrNull()

    /**
     * Klasifikasi zona UI Ragnarok X (ruang kanonik 1280×720) untuk menandai tap yang
     * jatuh di area sensitif (mis. toolbar kanan / shop saat jalur gardening).
     */
    private fun classifyZone(fx: Float, fy: Float): String = when {
        fx in 0.52f..0.84f && fy in 0.00f..0.46f -> "TOOLBAR_KANAN"
        fx >= 0.84f && fy <= 0.32f -> "MINIMAP"
        fx <= 0.27f && fy in 0.18f..0.64f -> "QUEST_TRACKER"
        fx in 0.21f..0.30f && fy <= 0.17f -> "ODIN_ATAS"
        fx <= 0.26f && fy >= 0.65f -> "JOYSTICK"
        fx in 0.30f..0.66f && fy >= 0.78f -> "CHAT"
        fx >= 0.72f && fy >= 0.45f -> "SKILL_KANAN"
        fx in 0.28f..0.72f && fy in 0.20f..0.85f -> "MODAL_TENGAH"
        else -> "LAINNYA"
    }

    fun recordTap(
        source: String,
        cx: Float,
        cy: Float,
        canonW: Int,
        canonH: Int,
        realX: Float,
        realY: Float,
        hudText: String,
        dispatched: Boolean,
        via: String = "a11y"
    ) {
        val w = canonW.coerceAtLeast(1).toFloat()
        val h = canonH.coerceAtLeast(1).toFloat()
        val fx = (cx / w).coerceIn(0f, 1f)
        val fy = (cy / h).coerceIn(0f, 1f)
        val zone = classifyZone(fx, fy)
        val ts = synchronized(lock) { timeFmt.format(Date()) }
        val failTag = if (dispatched) "" else " | DISPATCH_FAIL"
        val line = "$ts | [$source:$via] (${cx.toInt()},${cy.toInt()}) " +
            "frac=(${"%.3f".format(Locale.US, fx)},${"%.3f".format(Locale.US, fy)}) " +
            "real=(${realX.toInt()},${realY.toInt()}) zone=$zone | hud='$hudText'$failTag"

        if (!dispatched || (source.startsWith("Garden") && zone == "TOOLBAR_KANAN")) {
            Log.w(TAG, line)
        } else {
            Log.d(TAG, line)
        }
        appendLine(line)
    }

    fun recordCancelled(source: String, cx: Float, cy: Float) {
        val ts = synchronized(lock) { timeFmt.format(Date()) }
        val line = "$ts | [$source] (${cx.toInt()},${cy.toInt()}) | CANCELLED"
        Log.w(TAG, line)
        appendLine(line)
    }

    fun recordWarning(msg: String) {
        val ts = synchronized(lock) { timeFmt.format(Date()) }
        val line = "$ts | [WARN] $msg"
        Log.w(TAG, line)
        appendLine(line)
    }

    private fun appendLine(line: String) {
        synchronized(lock) {
            if (recent.size >= MAX_MEMORY) recent.removeFirst()
            recent.addLast(line)
            runCatching {
                val f = logFile() ?: return@runCatching
                if (f.exists() && f.length() > MAX_FILE_BYTES) {
                    val lines = f.readLines()
                    val keep = lines.takeLast((lines.size / 2).coerceAtLeast(1))
                    f.writeText(keep.joinToString("\n", postfix = "\n"))
                }
                f.appendText(line + "\n")
            }
        }
    }

    fun recentReport(limit: Int = 15): String {
        val snapshot = synchronized(lock) { recent.toList() }
        val path = logFile()?.absolutePath ?: LOG_FILENAME
        if (snapshot.isEmpty()) return "  (belum ada tap tercatat)\n  log: $path"
        val tail = snapshot.takeLast(limit.coerceAtLeast(1))
        return tail.joinToString("\n") { "  $it" } + "\n  log: $path"
    }
}
