package com.roxgarden.core

/**
 * Perakitan laporan DIAGNOSA (dipindah dari GardenService.runDiagnostics — Extract Class).
 * [formatReport] murni JVM (tanpa Android) supaya bisa diuji unit test; teks laporan
 * harus identik 100% dengan format lama.
 */
internal object ServiceDiagnostics {

    /** Snapshot semua data yang dibutuhkan laporan diagnostik. */
    internal data class DiagnosticsSnapshot(
        val sdkInt: Int,
        val release: String,
        val botRunning: Boolean,
        val root: Boolean,
        val gameDisplayId: Int,
        val realScreenWidth: Int,
        val realScreenHeight: Int,
        val captureOk: Boolean,
        val captureSource: String = "",
        val captureWidth: Int = 0,
        val captureHeight: Int = 0,
        val captureVariance: Double = 0.0,
        val ocrReady: Boolean = false,
        val ocrText: String = "",
        val mode: String = "",
        val inGardeningWindow: Boolean = false,
        val phaseBadge: String = "",
        val configSummary: String = "",
        val carnivalSummary: String = "",
        val rootShellOpen: Boolean = false,
        val tapPathSummary: String = "",
        val timingReport: String = "",
        val pickupReportLine: String = "",
        val auditReport: String = ""
    )

    /** Merakit teks laporan diagnostik — pure JVM, tanpa dependensi Android. */
    internal fun formatReport(s: DiagnosticsSnapshot): String {
        val sb = StringBuilder()
        sb.appendLine("Android API: ${s.sdkInt} (${s.release})")
        sb.appendLine("Accessibility: AKTIF (service jalan)")
        sb.appendLine("Bot running: ${if (s.botRunning) "YA" else "TIDAK — tekan START"}")
        sb.appendLine("Root: ${if (s.root) "ADA" else "TIDAK ADA"}")

        sb.appendLine("Display game: id=${s.gameDisplayId}, asli ${s.realScreenWidth}×${s.realScreenHeight}")

        if (!s.captureOk) {
            sb.appendLine("Capture: GAGAL ← INI MASALAHNYA")
            if (s.sdkInt < 30 && !s.root)
                sb.appendLine("  Android <11 tanpa root: nyalakan ROOT di panel cloud phone, atau STOP→START dan izinkan screen capture")
            if (s.sdkInt < 30 && s.root)
                sb.appendLine("  Root ada tapi screencap gagal — cek apakah su benar-benar di-grant untuk RoxGarden")
        } else {
            val varc = s.captureVariance
            sb.appendLine("Capture: OK via ${s.captureSource}")
            sb.appendLine("  kanonik ${s.captureWidth}×${s.captureHeight}, variance=${"%.0f".format(varc)}" +
                if (varc < 1.0) " ← LAYAR BLANK (capture jalan tapi isinya kosong)" else "")
            if (!s.ocrReady) {
                sb.appendLine("OCR: BELUM SIAP (model masih loading / gagal load)")
            } else {
                sb.appendLine("OCR baca: ${s.ocrText.ifBlank { "(kosong — game tidak terlihat?)" }}")
            }
        }
        sb.appendLine("Mode: ${s.mode}, dalam window gardening: ${if (s.inGardeningWindow) "YA" else "TIDAK"}")
        sb.appendLine("Fase aktif: ${s.phaseBadge}")
        sb.appendLine("Config: ${s.configSummary}")
        sb.appendLine("Carnival: ${s.carnivalSummary}")
        // Timing per langkah — di device tanpa adb ini pengganti logcat untuk menilai
        // di mana waktu siklus sebenarnya habis.
        sb.appendLine("Shell root persisten: ${if (s.rootShellOpen) "AKTIF" else "tidak (pakai fork per-capture)"}")
        sb.appendLine("Jalur tap: ${s.tapPathSummary}")
        sb.appendLine("Timing per langkah:")
        sb.appendLine(s.timingReport)
        sb.appendLine(s.pickupReportLine)
        if (s.auditReport.isNotEmpty()) {
            sb.appendLine("Audit template vs OCR (fast-path):")
            sb.appendLine(s.auditReport)
        }
        sb.appendLine("Riwayat 15 tap terakhir:")
        return sb.toString()
    }
}