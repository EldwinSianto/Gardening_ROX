package com.roxgarden.vision

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantReadWriteLock

class RoxUiDetectorTest {

    @Test
    fun `all 18 RoxUiClass ids round-trip cleanly and match taxonomy`() {
        assertEquals(18, RoxUiClass.values().size)
        assertEquals(RoxUiDetector.NUM_CLASSES, RoxUiClass.values().size)
        for (id in 0 until 18) {
            val cls = RoxUiClass.fromId(id)
            assertNotNull("Missing RoxUiClass for id=$id", cls)
            assertEquals(id, cls!!.id)
        }
        assertNull(RoxUiClass.fromId(-1))
        assertNull(RoxUiClass.fromId(18))
        assertEquals(RoxUiClass.TOOLBAR_TOGGLE_OPEN, RoxUiClass.fromId(0))
        assertEquals(RoxUiClass.TOOLBAR_TOGGLE_CLOSED, RoxUiClass.fromId(1))
        assertEquals(RoxUiClass.CARNIVAL_ICON, RoxUiClass.fromId(2))
        assertEquals(RoxUiClass.BACK_ARROW_BTN, RoxUiClass.fromId(17))
    }

    @Test
    fun `computeLetterbox maps 1280x720 into 640x640 with exact 140px vertical pad`() {
        val spec = RoxUiDetector.computeLetterbox(1280, 720, 640)
        assertEquals(0.5f, spec.scale, 1e-4f)
        assertEquals(640, spec.scaledW)
        assertEquals(360, spec.scaledH)
        assertEquals(0f, spec.padX, 1e-4f)
        assertEquals(140f, spec.padY, 1e-4f)
    }

    @Test
    fun `decodeYoloOutput maps letterboxed anchors to normalized screen fractions and applies per-class NMS`() {
        val spec = RoxUiDetector.computeLetterbox(1280, 720, 640)
        // 22 channels (4 bbox + 18 classes), 4 anchors
        val out = Array(22) { FloatArray(4) }

        // Anchor 0: CARNIVAL_ICON (id=2) around screen center (896, 44) => letterbox (448, 162), size 40x32
        out[0][0] = 448f; out[1][0] = 162f; out[2][0] = 40f; out[3][0] = 32f
        out[4 + RoxUiClass.CARNIVAL_ICON.id][0] = 0.91f

        // Anchor 1: Overlapping CARNIVAL_ICON (lower conf) -> suppressed by NMS
        out[0][1] = 450f; out[1][1] = 163f; out[2][1] = 40f; out[3][1] = 32f
        out[4 + RoxUiClass.CARNIVAL_ICON.id][1] = 0.72f

        // Anchor 2: Different class (CLOSE_X_BTN, id=16) at same box -> NOT suppressed by per-class NMS
        out[0][2] = 448f; out[1][2] = 162f; out[2][2] = 40f; out[3][2] = 32f
        out[4 + RoxUiClass.CLOSE_X_BTN.id][2] = 0.85f

        // Anchor 3: Below threshold -> ignored
        out[0][3] = 200f; out[1][3] = 200f; out[2][3] = 30f; out[3][3] = 30f
        out[4 + RoxUiClass.LIFE_ICON.id][3] = 0.25f

        val dets = RoxUiDetector.decodeYoloOutput(out, 1280, 720, spec, confThreshold = 0.35f)
        assertEquals(2, dets.size)
        assertEquals(RoxUiClass.CARNIVAL_ICON, dets[0].cls)
        assertEquals(0.91f, dets[0].confidence, 1e-4f)
        assertEquals(896f / 1280f, dets[0].cxFrac, 1e-3f)
        assertEquals(44f / 720f, dets[0].cyFrac, 1e-3f)
        assertEquals(RoxUiClass.CLOSE_X_BTN, dets[1].cls)
    }

    @Test
    fun `RoxUiFrameResult semantic helpers resolve toolbar, autoFight, questTab, and dismiss buttons`() {
        val openFrame = RoxUiFrameResult(
            listOf(
                RoxUiDetection(RoxUiClass.CARNIVAL_ICON, 0.88f, 0.67f, 0.02f, 0.73f, 0.11f),
                RoxUiDetection(RoxUiClass.TOOLBAR_TOGGLE_CLOSED, 0.50f, 0.80f, 0.03f, 0.83f, 0.09f),
                RoxUiDetection(RoxUiClass.AUTO_FIGHT_ON, 0.93f, 0.62f, 0.72f, 0.66f, 0.79f),
                RoxUiDetection(RoxUiClass.QUEST_TAB_INACTIVE, 0.81f, 0.00f, 0.28f, 0.04f, 0.41f),
                RoxUiDetection(RoxUiClass.CLOSE_X_BTN, 0.76f, 0.92f, 0.05f, 0.98f, 0.13f),
                RoxUiDetection(RoxUiClass.BACK_ARROW_BTN, 0.91f, 0.91f, 0.07f, 0.96f, 0.15f)
            )
        )
        // CARNIVAL_ICON presence overrides closed toggle
        assertEquals(true, openFrame.toolbarExpanded())
        assertEquals(true, openFrame.autoFightOn())
        assertEquals(false, openFrame.isQuestTabActive())
        assertEquals(RoxUiClass.BACK_ARROW_BTN, openFrame.bestDismissButton()?.cls)

        val closedFrame = RoxUiFrameResult(
            listOf(
                RoxUiDetection(RoxUiClass.TOOLBAR_TOGGLE_CLOSED, 0.94f, 0.80f, 0.03f, 0.83f, 0.09f),
                RoxUiDetection(RoxUiClass.AUTO_FIGHT_OFF, 0.89f, 0.62f, 0.72f, 0.66f, 0.79f),
                RoxUiDetection(RoxUiClass.QUEST_TAB_ACTIVE, 0.95f, 0.00f, 0.28f, 0.04f, 0.41f)
            )
        )
        assertEquals(false, closedFrame.toolbarExpanded())
        assertEquals(false, closedFrame.autoFightOn())
        assertEquals(true, closedFrame.isQuestTabActive())
        assertNull(closedFrame.bestDismissButton())

        val emptyFrame = RoxUiFrameResult(emptyList())
        assertNull(emptyFrame.toolbarExpanded())
        assertNull(emptyFrame.autoFightOn())
        assertNull(emptyFrame.isQuestTabActive())
    }

    @Test
    fun `bestInRect filters detections strictly by center coordinates`() {
        val frame = RoxUiFrameResult(
            listOf(
                RoxUiDetection(RoxUiClass.MISSION_DONE_CHECK, 0.95f, 0.10f, 0.10f, 0.14f, 0.15f),
                RoxUiDetection(RoxUiClass.MISSION_DONE_CHECK, 0.84f, 0.49f, 0.65f, 0.53f, 0.70f)
            )
        )
        val mbRect = floatArrayOf(0.47f, 0.62f, 0.55f, 0.73f)
        val hit = frame.bestInRect(RoxUiClass.MISSION_DONE_CHECK, mbRect, minConf = 0.50f)
        assertNotNull(hit)
        assertEquals(0.84f, hit!!.confidence, 1e-4f)
    }

    @Test
    fun `closeWithWriteLock waits for in-flight inference and is idempotent`() {
        val lock = ReentrantReadWriteLock()
        val closedFlag = AtomicBoolean(false)
        val nativeClosed = AtomicBoolean(false)
        val closeCalls = AtomicInteger(0)
        val inferenceStarted = CountDownLatch(1)
        val allowFinish = CountDownLatch(1)
        val closeFinished = CountDownLatch(1)

        val worker = Thread {
            RoxUiDetector.runWithReadLock(
                lock = lock,
                isClosed = { closedFlag.get() },
                fallback = { "fallback" }
            ) {
                inferenceStarted.countDown()
                allowFinish.await(2, TimeUnit.SECONDS)
                "ok"
            }
        }
        worker.start()
        assertTrue(inferenceStarted.await(2, TimeUnit.SECONDS))

        val closer = Thread {
            RoxUiDetector.closeWithWriteLock(
                lock = lock,
                markClosed = { closedFlag.set(true) },
                alreadyClosed = { !nativeClosed.compareAndSet(false, true) },
                closeBlock = { closeCalls.incrementAndGet() }
            )
            closeFinished.countDown()
        }
        closer.start()
        // Close must wait while read lock is held
        assertFalse(closeFinished.await(150, TimeUnit.MILLISECONDS))
        assertEquals(0, closeCalls.get())

        // Subsequent inference immediately hits fallback while closing
        val duringClose = RoxUiDetector.runWithReadLock(
            lock = lock,
            isClosed = { closedFlag.get() },
            fallback = { "fallback" }
        ) { "should-not-run" }
        assertEquals("fallback", duringClose)

        allowFinish.countDown()
        assertTrue(closeFinished.await(2, TimeUnit.SECONDS))
        assertEquals(1, closeCalls.get())

        // Second close is idempotent
        RoxUiDetector.closeWithWriteLock(
            lock = lock,
            markClosed = { closedFlag.set(true) },
            alreadyClosed = { !nativeClosed.compareAndSet(false, true) },
            closeBlock = { closeCalls.incrementAndGet() }
        )
        assertEquals(1, closeCalls.get())
        worker.join(1000)
        closer.join(1000)
    }

    @Test
    fun `decodeYoloOutputFlat matches 2D decodeYoloOutput identically`() {
        val spec = RoxUiDetector.computeLetterbox(1280, 720, 640)
        // 22 channels (4 bbox + 18 classes), 4 anchors -> flat layout: flat[ch * 4 + a]
        val flat = FloatArray(22 * 4)

        // Anchor 0: CARNIVAL_ICON (id=2) sekitar tengah layar (896, 44) => letterbox (448, 162), size 40x32
        flat[0 * 4 + 0] = 448f; flat[1 * 4 + 0] = 162f; flat[2 * 4 + 0] = 40f; flat[3 * 4 + 0] = 32f
        flat[(4 + RoxUiClass.CARNIVAL_ICON.id) * 4 + 0] = 0.91f

        // Anchor 1: CARNIVAL_ICON overlap (confidence lebih rendah) -> ditekan oleh NMS
        flat[0 * 4 + 1] = 450f; flat[1 * 4 + 1] = 163f; flat[2 * 4 + 1] = 40f; flat[3 * 4 + 1] = 32f
        flat[(4 + RoxUiClass.CARNIVAL_ICON.id) * 4 + 1] = 0.72f

        // Anchor 2: CLOSE_X_BTN (id=16) di box yang sama -> tidak ditekan karena NMS per-kelas
        flat[0 * 4 + 2] = 448f; flat[1 * 4 + 2] = 162f; flat[2 * 4 + 2] = 40f; flat[3 * 4 + 2] = 32f
        flat[(4 + RoxUiClass.CLOSE_X_BTN.id) * 4 + 2] = 0.85f

        // Anchor 3: di bawah ambang -> diabaikan
        flat[0 * 4 + 3] = 200f; flat[1 * 4 + 3] = 200f; flat[2 * 4 + 3] = 30f; flat[3 * 4 + 3] = 30f
        flat[(4 + RoxUiClass.LIFE_ICON.id) * 4 + 3] = 0.25f

        val dets = RoxUiDetector.decodeYoloOutputFlat(flat, 22, 4, 1280, 720, spec, confThreshold = 0.35f)
        assertEquals(2, dets.size)
        assertEquals(RoxUiClass.CARNIVAL_ICON, dets[0].cls)
        assertEquals(0.91f, dets[0].confidence, 1e-4f)
        assertEquals(896f / 1280f, dets[0].cxFrac, 1e-3f)
        assertEquals(44f / 720f, dets[0].cyFrac, 1e-3f)
        assertEquals(RoxUiClass.CLOSE_X_BTN, dets[1].cls)
    }
}
