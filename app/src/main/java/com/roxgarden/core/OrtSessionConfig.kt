package com.roxgarden.core

import ai.onnxruntime.OrtSession

/**
 * Konfigurasi sesi ONNX Runtime hemat CPU untuk target 24/7 (cloud phone Redfinger &
 * emulator MuMu multi-instance yang berbagi CPU dengan game 3D Unity ROX).
 *
 * Dua sumber utama lonjakan CPU bawaan ORT:
 * 1. Thread pool default = seluruh core CPU (oversubscription di VM 2-core).
 * 2. Busy-spinning (`allow_spinning=1` default) membuat worker thread terus memutar CPU
 *    di sela operator/inferensi.
 */
object OrtSessionConfig {
    const val ALLOW_SPINNING_OFF = "0"

    /**
     * Jumlah thread intra-op aman agar bot tidak berebut core dengan game:
     * - <= 3 core (mis. emulator/cloud phone 2-core): 1 thread (tanpa contention, sisakan core untuk ROX).
     * - >= 4 core: maksimal 2 thread.
     */
    fun recommendedIntraOpThreads(
        availableCores: Int = Runtime.getRuntime().availableProcessors()
    ): Int = if (availableCores <= 3) 1 else minOf(2, availableCores / 2)

    fun createLowCpuOptions(
        availableCores: Int = Runtime.getRuntime().availableProcessors()
    ): OrtSession.SessionOptions = OrtSession.SessionOptions().apply {
        setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        setIntraOpNumThreads(recommendedIntraOpThreads(availableCores))
        setInterOpNumThreads(1)
        setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL)
        addConfigEntry("session.intra_op.allow_spinning", ALLOW_SPINNING_OFF)
        addConfigEntry("session.inter_op.allow_spinning", ALLOW_SPINNING_OFF)
    }
}
