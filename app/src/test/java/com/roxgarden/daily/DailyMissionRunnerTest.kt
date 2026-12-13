package com.roxgarden.daily

import com.roxgarden.daily.DailyMissionRunner.Companion.NudgeDecision
import com.roxgarden.daily.DailyMissionRunner.Companion.TransportWait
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
}
