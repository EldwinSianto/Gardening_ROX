package com.roxgarden.daily

import com.roxgarden.daily.DailyMissionRunner.Companion.NudgeDecision
import com.roxgarden.daily.DailyMissionRunner.Companion.TransportWait
import com.roxgarden.daily.DailyMissionRunner.Companion.nextSubmitPollDelayMs
import com.roxgarden.daily.DailyMissionRunner.Companion.shouldRunSubmitYolo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DailyMissionRunnerTest {

    @Test
    fun hasContinueBadgeDetectsContinueVariants() {
        assertTrue(DailyMissionRunner.hasContinueBadge(listOf("continue>>", "[Daily] Sky Raider")))
        assertTrue(DailyMissionRunner.hasContinueBadge(listOf("Continue")))
        assertFalse(DailyMissionRunner.hasContinueBadge(listOf("[Daily] Sky Raider", "Kill Hill Wind 0/20", "Distance to target: 27 m")))
    }

    @Test
    fun emptyBaselineIsCapturedInsteadOfTreatedAsProgress() {
        val decision = DailyMissionRunner.decideNudge(
            isEarlyCheck = true,
            lastTrackerFp = "",
            curDigits = "02027020510201",
            hasContinue = false,
            autoFightOn = false
        )
        assertEquals(NudgeDecision.CAPTURE_BASELINE, decision)

        val normalDecision = DailyMissionRunner.decideNudge(
            isEarlyCheck = false,
            lastTrackerFp = "",
            curDigits = "02027020510201",
            hasContinue = true,
            autoFightOn = true
        )
        assertEquals(NudgeDecision.CAPTURE_BASELINE, normalDecision)
    }

    @Test
    fun realDigitChangeIsProgress() {
        val decision = DailyMissionRunner.decideNudge(
            isEarlyCheck = true,
            lastTrackerFp = "02027020510201",
            curDigits = "12027020510201",
            hasContinue = false,
            autoFightOn = false
        )
        assertEquals(NudgeDecision.PROGRESS, decision)
    }

    @Test
    fun earlyCheckDefersWhenContinueOrAutoFightActive() {
        assertEquals(
            NudgeDecision.DEFER_TO_NORMAL,
            DailyMissionRunner.decideNudge(
                isEarlyCheck = true,
                lastTrackerFp = "02027020510201",
                curDigits = "02027020510201",
                hasContinue = true,
                autoFightOn = false
            )
        )
        assertEquals(
            NudgeDecision.DEFER_TO_NORMAL,
            DailyMissionRunner.decideNudge(
                isEarlyCheck = true,
                lastTrackerFp = "02027020510201",
                curDigits = "02027020510201",
                hasContinue = false,
                autoFightOn = true
            )
        )
    }

    @Test
    fun earlyCheckNudgesImmediatelyWhenStuckWithoutContinueOrAutoFight() {
        assertEquals(
            NudgeDecision.NUDGE,
            DailyMissionRunner.decideNudge(
                isEarlyCheck = true,
                lastTrackerFp = "02027020510201",
                curDigits = "02027020510201",
                hasContinue = false,
                autoFightOn = false
            )
        )
    }

    @Test
    fun normalCheckNudgesWhenDigitsUnchangedEvenIfContinueOrAutoFightActive() {
        assertEquals(
            NudgeDecision.NUDGE,
            DailyMissionRunner.decideNudge(
                isEarlyCheck = false,
                lastTrackerFp = "02027020510201",
                curDigits = "02027020510201",
                hasContinue = true,
                autoFightOn = true
            )
        )
    }

    @Test
    fun interactActionLabelAcceptsVerbsAndRejectsToolbarLabels() {
        assertTrue(DailyMissionRunner.isInteractActionLabel("explore"))
        assertTrue(DailyMissionRunner.isInteractActionLabel("gather"))
        assertTrue(DailyMissionRunner.isInteractActionLabel("collect"))
        assertTrue(DailyMissionRunner.isInteractActionLabel("collecting"))
        assertTrue(DailyMissionRunner.isInteractActionLabel("search"))

        assertFalse(DailyMissionRunner.isInteractActionLabel("collection"))
        assertFalse(DailyMissionRunner.isInteractActionLabel("collectionachievem"))
        assertFalse(DailyMissionRunner.isInteractActionLabel("packcollection"))
        assertFalse(DailyMissionRunner.isInteractActionLabel("companion"))
    }

    /** Putar ulang rangkaian frame (true = bar HP terlihat), satu frame per detik mulai detik ke-4. */
    private fun replayTransport(frames: List<Boolean>): Pair<TransportWait, Int> {
        var sawLoading = false
        var streak = 0
        frames.forEachIndexed { i, hudVisible ->
            if (hudVisible) streak++ else { sawLoading = true; streak = 0 }
            val d = DailyMissionRunner.decideTransportWait(sawLoading, streak, 4000L + i * 1000L)
            if (d != TransportWait.WAIT) return d to i
        }
        return TransportWait.WAIT to frames.size
    }

    @Test
    fun transportWaitIgnoresOldMapHudBeforeLoadingStarts() {
        // HUD map lama masih tampil 3 detik, loading 13 detik, baru HUD map baru.
        val frames = List(3) { true } + List(13) { false } + List(5) { true }
        assertEquals(TransportWait.READY to 17, replayTransport(frames))
    }

    @Test
    fun transportWaitNeedsStableHud() {
        // Satu frame HUD di tengah loading belum cukup.
        assertEquals(TransportWait.WAIT to 6, replayTransport(listOf(false, false, true, false, false, true)))
    }

    @Test
    fun transportWaitGivesUpInsteadOfHanging() {
        val (neverLoaded, at) = replayTransport(List(60) { true })
        assertEquals(TransportWait.GIVE_UP, neverLoaded)
        assertEquals(11, at)     // 15 detik sejak Confirm
        val (neverEnds, at2) = replayTransport(List(60) { false })
        assertEquals(TransportWait.GIVE_UP, neverEnds)
        assertEquals(41, at2)    // 45 detik sejak Confirm
    }

    @Test
    fun transportWaitCoversLongestMeasuredLoading() {
        assertEquals(TransportWait.READY, replayTransport(List(29) { false } + List(3) { true }).first)
    }

    @Test
    fun completedBoardTextIsRecognized() {
        assertTrue(DailyMissionRunner.isBoardAllDone("untyquest5mission163813urgentalloftodaysquestshavebeencompletedquestsrefreshat0500daily"))
        // Papan yang misinya masih ada juga memuat "Quests refresh"; jangan disimpulkan selesai.
        assertFalse(DailyMissionRunner.isBoardAllDone("bountyquesttodaysmissionprogress010acceptallquestsrefreshat0500daily"))
        assertFalse(DailyMissionRunner.isBoardAllDone("questpartybackpackguildmount"))
    }

    // ---------- FlyWingController.shouldRunYoloOnPoll (Task 4: hemat inferensi YOLO) ----------

    @Test
    fun shouldRunYoloOnPoll_singleShotAlwaysRunsYolo() {
        // timeoutMs = 0 berarti "cek sekali, jangan menunggu" -> YOLO langsung boleh.
        assertTrue(FlyWingController.shouldRunYoloOnPoll(1, 0L, 0L))
    }

    @Test
    fun shouldRunYoloOnPoll_skipsYoloOnEarlyPolls() {
        // Poll awal (elapsed < 1380ms) bukan kelipatan everyN=6 -> cukup template matching.
        for (poll in 1..5) {
            assertFalse(
                "poll #$poll awal seharusnya TANPA YOLO",
                FlyWingController.shouldRunYoloOnPoll(poll, 100L * poll, 1500L)
            )
        }
    }

    @Test
    fun shouldRunYoloOnPoll_runsYoloOnEveryNthPoll() {
        // Poll ke-6 (kelipatan YOLO_FALLBACK_POLL_EVERY=6) -> fallback YOLO wajib jalan.
        assertTrue(FlyWingController.shouldRunYoloOnPoll(6, 500L, 1500L))
    }

    @Test
    fun shouldRunYoloOnPoll_runsYoloNearEndOfTimeout() {
        // Mendekati akhir timeout (elapsed + 2*poll >= timeout) -> YOLO sebagai jaring terakhir.
        assertTrue(FlyWingController.shouldRunYoloOnPoll(5, 1400L, 1500L))
    }

    @Test
    fun shouldRunYoloOnPoll_invalidPollNumberNeverRunsYolo() {
        // pollNumber <= 0 tidak valid -> jangan pernah memicu YOLO.
        assertFalse(FlyWingController.shouldRunYoloOnPoll(0, 0L, 0L))
        assertFalse(FlyWingController.shouldRunYoloOnPoll(-1, 100L, 1500L))
    }

    @Test
    fun flyWingYoloFallbackThrottledDuringPollWindow() {
        // Poll 0 tidak pernah memicu YOLO.
        assertFalse(FlyWingController.shouldRunYoloOnPoll(0, 0L, 1500L))
        // Poll 1 dengan timeoutMs=0 -> single-shot, selalu true.
        assertTrue(FlyWingController.shouldRunYoloOnPoll(1, 0L, 0L))
        // Poll 1..5 pada elapsed 0..600ms -> false (throttle aktif).
        assertFalse(FlyWingController.shouldRunYoloOnPoll(1, 0L, 1500L))
        assertFalse(FlyWingController.shouldRunYoloOnPoll(2, 100L, 1500L))
        assertFalse(FlyWingController.shouldRunYoloOnPoll(3, 200L, 1500L))
        assertFalse(FlyWingController.shouldRunYoloOnPoll(4, 400L, 1500L))
        assertFalse(FlyWingController.shouldRunYoloOnPoll(5, 600L, 1500L))
        // Poll 6 pada elapsed 600ms -> true (melewati batas throttle).
        assertTrue(FlyWingController.shouldRunYoloOnPoll(6, 600L, 1500L))
        // Poll 3 dekat akhir window (elapsed 1400ms) -> true.
        assertTrue(FlyWingController.shouldRunYoloOnPoll(3, 1400L, 1500L))
    }

    @Test
    fun nextSubmitPollDelayMs_throttlesWhenAutoFightOn() {
        assertEquals(2000L, nextSubmitPollDelayMs(false))
        assertEquals(DailyMissionRunner.SUBMIT_POLL_AUTOFIGHT_MS, nextSubmitPollDelayMs(true))
    }

    @Test
    fun shouldRunSubmitYolo_throttlesOnlyWhenAutoFightCyanOn() {
        // Saat auto-fight OFF, YOLO selalu jalan di setiap poll.
        for (poll in 1..6) {
            assertTrue("poll #$poll saat auto-fight OFF harus jalan YOLO", shouldRunSubmitYolo(poll, false))
        }
        // Saat auto-fight ON (everyN = 3): poll 1, 4, 7 true; 2, 3, 5, 6 false.
        assertTrue(shouldRunSubmitYolo(1, true, 3))
        assertFalse(shouldRunSubmitYolo(2, true, 3))
        assertFalse(shouldRunSubmitYolo(3, true, 3))
        assertTrue(shouldRunSubmitYolo(4, true, 3))
        assertFalse(shouldRunSubmitYolo(5, true, 3))
        assertFalse(shouldRunSubmitYolo(6, true, 3))
        assertTrue(shouldRunSubmitYolo(7, true, 3))
        // everyN <= 1 -> selalu jalan.
        assertTrue(shouldRunSubmitYolo(2, true, 1))
    }
}
