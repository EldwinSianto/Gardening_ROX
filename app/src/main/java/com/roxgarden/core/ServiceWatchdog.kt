package com.roxgarden.core

import android.util.Log

/**
 * Watchdog navigasi kebun (diekstrak dari GardenService — Extract Class).
 *
 * Karakter bisa berhenti di TENGAH map (disconnect saat pathfinding setelah pindah lokasi).
 * Kotanya benar, jadi navigasi biasa menganggap "sudah sampai" dan tidak berbuat apa-apa —
 * padahal tombol Gardening tak terlihat dan bot mengulang "tidak ada teks dikenali" selamanya.
 * Obatnya: kalau sekian lama TIDAK ADA aktivitas kebun padahal masih di dalam window gardening,
 * paksa navigasi ulang (force) supaya tombol lokasi menuntun karakter kembali ke kebun.
 *
 * Aturan package: kelas ini TIDAK boleh mengimpor apa pun dari `garden/`, `daily/`, `ui/`,
 * `io/`, atau `captcha/` — semua operasi navigasi/target diterima sebagai lambda.
 */
internal class ServiceWatchdog(
    private val stuckThresholdMs: Long,
    private val tag: String,
    /** Pause loop kebun (gardenPaused) — di-set true selama pemulihan, false setelahnya. */
    private val setGardenPaused: (Boolean) -> Unit,
    /** Hapus callback loop dari handler utama. */
    private val removeLoopCallbacks: () -> Unit,
    /** Jalankan pemulihan navigasi di scope service (suspend). */
    private val launchRecovery: (block: suspend () -> Unit) -> Unit,
    /** Generasi loop saat ini (dibaca sekali, dipakai untuk cek staleness di finally). */
    private val getLoopGeneration: () -> Long,
    /** Naikkan generasi loop (membatalkan pemulihan lama). */
    private val bumpLoopGeneration: () -> Long,
    /** Batalkan job pemulihan sebelumnya. */
    private val cancelAuxJob: () -> Unit,
    /** Apakah bot masih berjalan (saat finally pemulihan). */
    private val isRunning: () -> Boolean,
    /** Post loop berikutnya setelah pemulihan selesai (gen = generasi loop saat pemulihan mulai). */
    private val repostLoop: (loop: Runnable, gen: Long) -> Unit,
    /** Muat ulang pilihan tanaman sebelum memulihkan. */
    private val reloadPlantSelection: suspend () -> Unit,
    /**
     * Ke mana harus kembali saat nyangkut: rencana boost → kota tempat berdiri → lokasi
     * terakhir → prioritas tertinggi. Return null kalau tidak bisa memulihkan.
     */
    private val resolveRecoveryTarget: suspend () -> Any?,
    /** Navigasi paksa ke target yang sudah di-resolve; true kalau berhasil. */
    private val navigateToTarget: suspend (target: Any) -> Boolean,
    /** Terapkan hasil navigasi (mis. currentPlantId/currentCity) + log sukses. */
    private val onRecoverySuccess: (target: Any) -> Unit,
    /** Log gagal pemulihan. */
    private val onRecoveryFailure: () -> Unit
) {

    @Volatile
    var lastGardenActivityMs: Long = 0L
        private set

    fun markActivity(nowMs: Long = System.currentTimeMillis()) {
        lastGardenActivityMs = nowMs
    }

    /** Backdoor untuk test manual (STUCK_TEST): pura-pura sudah nyangkut sejak lama. */
    fun forceStuck(nowMs: Long = System.currentTimeMillis()) {
        lastGardenActivityMs = nowMs - stuckThresholdMs - 1000
    }

    fun isStuckTooLong(
        nowMs: Long = System.currentTimeMillis(),
        isRunning: Boolean = true,
        isPaused: Boolean = false,
        isHandlingCaptcha: Boolean = false
    ): Boolean {
        if (!isRunning || isPaused || isHandlingCaptcha) return false
        return isStuckElapsed(lastGardenActivityMs, nowMs, stuckThresholdMs)
    }

    fun recoverStuckNavigation(loop: Runnable) {
        val idleMin = (System.currentTimeMillis() - lastGardenActivityMs) / 60_000
        Log.w(tag, "WATCHDOG: ${idleMin} menit tanpa aktivitas kebun padahal di dalam window → paksa navigasi ulang")
        setGardenPaused(true)
        removeLoopCallbacks()
        markActivity()   // reset SEKARANG: kalau pemulihan gagal, tunggu 5 menit lagi (jangan spam)
        val gen = bumpLoopGeneration()
        cancelAuxJob()
        launchRecovery {
            try {
                reloadPlantSelection()
                val target = resolveRecoveryTarget()
                if (target == null) {
                    Log.w(tag, "WATCHDOG: tidak ada tanaman terpilih — tidak bisa memulihkan")
                    return@launchRecovery
                }
                // force = true: kotanya mungkin SUDAH benar; yang salah posisi karakter. Tanpa force,
                // navigateTo cuma bilang "sudah di kota ini" lalu diam.
                val ok = navigateToTarget(target)
                if (ok) {
                    onRecoverySuccess(target)
                } else {
                    onRecoveryFailure()
                }
            } finally {
                markActivity()
                setGardenPaused(false)
                if (isRunning() && gen == getLoopGeneration()) {
                    repostLoop(loop, gen)
                }
            }
        }
    }

    companion object {
        /** Pure function: sudah lewat ambang stuck atau belum? `last == 0` = belum pernah aktif. */
        internal fun isStuckElapsed(lastActivityMs: Long, nowMs: Long, thresholdMs: Long): Boolean {
            if (lastActivityMs == 0L) return false   // belum pernah aktif (baru START) → jangan langsung memaksa
            return nowMs - lastActivityMs > thresholdMs
        }
    }
}