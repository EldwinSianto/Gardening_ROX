package com.roxgarden.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit test murni JVM untuk ServiceDiagnostics.formatReport — memastikan format laporan
 * DIAGNOSA identik dengan format lama dan semua section tampil rapi.
 */
class ServiceDiagnosticsTest {

    private fun baseSnapshot(
        sdkInt: Int = 33,
        root: Boolean = true,
        rootShellOpen: Boolean = true,
        captureOk: Boolean = true,
        ocrReady: Boolean = true,
        auditReport: String = ""
    ) = ServiceDiagnostics.DiagnosticsSnapshot(
        sdkInt = sdkInt,
        release = "Android 13",
        botRunning = true,
        root = root,
        gameDisplayId = 0,
        realScreenWidth = 1080,
        realScreenHeight = 1920,
        captureOk = captureOk,
        captureSource = "root-screencap",
        captureWidth = 1080,
        captureHeight = 1920,
        captureVariance = 42.0,
        ocrReady = ocrReady,
        ocrText = "GARDEN | START",
        mode = "AUTO",
        inGardeningWindow = true,
        phaseBadge = "HARVEST",
        configSummary = "stamina=50",
        carnivalSummary = "idle",
        rootShellOpen = rootShellOpen,
        tapPathSummary = "Root input tap",
        timingReport = "capture=120ms",
        pickupReportLine = "pickup: 3",
        auditReport = auditReport
    )

    @Test
    fun `shell root aktif ditampilkan AKTIF`() {
        val report = ServiceDiagnostics.formatReport(baseSnapshot(rootShellOpen = true))
        assertTrue(report.contains("Shell root persisten: AKTIF"))
        assertFalse(report.contains("tidak (pakai fork per-capture)"))
    }

    @Test
    fun `shell root mati ditampilkan fork per-capture`() {
        val report = ServiceDiagnostics.formatReport(baseSnapshot(rootShellOpen = false))
        assertTrue(report.contains("Shell root persisten: tidak (pakai fork per-capture)"))
        assertFalse(report.contains("Shell root persisten: AKTIF"))
    }

    @Test
    fun `audit kosong tidak memunculkan section audit`() {
        val report = ServiceDiagnostics.formatReport(baseSnapshot(auditReport = ""))
        assertFalse(report.contains("Audit template vs OCR (fast-path):"))
    }

    @Test
    fun `audit berisi memunculkan section audit sebelum riwayat tap`() {
        val report = ServiceDiagnostics.formatReport(baseSnapshot(auditReport = "template hit 12/15"))
        assertTrue(report.contains("Audit template vs OCR (fast-path):"))
        assertTrue(report.contains("template hit 12/15"))
        val auditIdx = report.indexOf("Audit template vs OCR (fast-path):")
        val tapIdx = report.indexOf("Riwayat 15 tap terakhir:")
        assertTrue("Audit harus sebelum riwayat tap", auditIdx in 1 until tapIdx)
    }

    @Test
    fun `semua section header tampil berurutan`() {
        val report = ServiceDiagnostics.formatReport(baseSnapshot())
        val headers = listOf(
            "Android API: 33 (Android 13)",
            "Accessibility: AKTIF (service jalan)",
            "Bot running: YA",
            "Root: ADA",
            "Display game: id=0, asli 1080×1920",
            "Capture: OK via root-screencap",
            "Mode: AUTO, dalam window gardening: YA",
            "Fase aktif: HARVEST",
            "Config: stamina=50",
            "Carnival: idle",
            "Jalur tap: Root input tap",
            "Timing per langkah:",
            "Riwayat 15 tap terakhir:"
        )
        var lastIdx = -1
        for (h in headers) {
            val idx = report.indexOf(h)
            assertTrue("Header hilang: $h", idx >= 0)
            assertTrue("Header $h harus berurutan", idx > lastIdx)
            lastIdx = idx
        }
    }

    @Test
    fun `capture gagal android lawas tanpa root menampilkan saran root`() {
        val report = ServiceDiagnostics.formatReport(
            baseSnapshot(sdkInt = 28, root = false, captureOk = false)
        )
        assertTrue(report.contains("Capture: GAGAL ← INI MASALAHNYA"))
        assertTrue(report.contains("Android <11 tanpa root:"))
        assertFalse(report.contains("Root ada tapi screencap gagal"))
    }

    @Test
    fun `capture variance rendah menandai layar blank`() {
        val snap = baseSnapshot().copy(captureVariance = 0.2)
        val report = ServiceDiagnostics.formatReport(snap)
        assertTrue(report.contains("variance=0 ← LAYAR BLANK (capture jalan tapi isinya kosong)"))
    }

    @Test
    fun `ocr belum siap ditampilkan saat model tidak ready`() {
        val report = ServiceDiagnostics.formatReport(baseSnapshot(ocrReady = false))
        assertTrue(report.contains("OCR: BELUM SIAP (model masih loading / gagal load)"))
        assertFalse(report.contains("OCR baca:"))
    }
}