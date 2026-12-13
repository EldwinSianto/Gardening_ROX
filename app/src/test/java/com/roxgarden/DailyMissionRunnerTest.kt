package com.roxgarden

import com.roxgarden.DailyMissionRunner.Companion.NudgeDecision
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
}
