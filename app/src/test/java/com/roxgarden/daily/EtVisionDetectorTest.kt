package com.roxgarden.daily

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EtVisionDetectorTest {

    @Test
    fun computeLetterbox_maps1280x720To640x640Centered() {
        val spec = EtVisionDetector.computeLetterbox(1280, 720, 640)
        assertEquals(0.5f, spec.scale, 0.0001f)
        assertEquals(640, spec.scaledW)
        assertEquals(360, spec.scaledH)
        assertEquals(0f, spec.padX, 0.0001f)
        assertEquals(140f, spec.padY, 0.0001f)
    }

    @Test
    fun decodeYoloOutput_unletterboxesAndAppliesNmsPerClass() {
        val spec = EtVisionDetector.computeLetterbox(1280, 720, 640)
        val channels = 4 + EtVisionDetector.NUM_CLASSES + EtVisionDetector.NUM_MASK_COEFFS
        val anchors = 3
        val output = Array(channels) { FloatArray(anchors) }

        // Anchor 0: PORTAL tepat di tengah layar (640, 360) -> letterbox (320, 140 + 180 = 320), size 80x40 -> (40x20)
        output[0][0] = 320f
        output[1][0] = 320f
        output[2][0] = 40f
        output[3][0] = 20f
        output[4 + EtVisionClass.PORTAL.id][0] = 0.92f

        // Anchor 1: PORTAL duplikat overlap tinggi dengan Anchor 0 (confidence lebih rendah -> harus terbuang NMS)
        output[0][1] = 322f
        output[1][1] = 321f
        output[2][1] = 40f
        output[3][1] = 20f
        output[4 + EtVisionClass.PORTAL.id][1] = 0.70f

        // Anchor 2: NPC_MERCHANT di kanan layar (960, 360) -> letterbox (480, 320)
        output[0][2] = 480f
        output[1][2] = 320f
        output[2][2] = 32f
        output[3][2] = 60f
        output[4 + EtVisionClass.NPC_MERCHANT.id][2] = 0.85f

        val dets = EtVisionDetector.decodeYoloOutput(output, 1280, 720, spec)
        assertEquals(2, dets.size)

        assertEquals(EtVisionClass.PORTAL, dets[0].cls)
        assertEquals(0.50f, dets[0].cxFrac, 0.005f)
        assertEquals(0.50f, dets[0].cyFrac, 0.005f)

        assertEquals(EtVisionClass.NPC_MERCHANT, dets[1].cls)
        assertEquals(0.75f, dets[1].cxFrac, 0.005f)
        assertEquals(0.50f, dets[1].cyFrac, 0.005f)
    }

    @Test
    fun maskProbabilityAt_evaluatesSigmoidDotProductAtPoint() {
        val spec = EtVisionDetector.computeLetterbox(1280, 720, 640)
        val protos = Array(32) { Array(160) { FloatArray(160) } }
        // Aktifkan prototipe #0 positif di tengah (80, 80)
        protos[0][80][80] = 4.0f
        val coeffs = FloatArray(32).apply { this[0] = 1.0f }
        val det = EtVisionDetection(EtVisionClass.WALKABLE_FLOOR, 0.9f, 0.2f, 0.2f, 0.8f, 0.8f, coeffs)

        val probCenter = EtVisionDetector.maskProbabilityAt(det, protos, 1280, 720, spec, 0.5f, 0.5f)
        val probCorner = EtVisionDetector.maskProbabilityAt(det, protos, 1280, 720, spec, 0.05f, 0.05f)
        assertTrue(probCenter > 0.95f)
        assertEquals(0.5f, probCorner, 0.001f)
    }
}
