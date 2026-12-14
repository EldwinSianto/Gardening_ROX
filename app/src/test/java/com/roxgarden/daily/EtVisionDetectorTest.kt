package com.roxgarden.daily

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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

    @Test
    fun frameResult_isWalkableAt_respectsBoundingBoxAndMaskPrototypes() {
        val spec = EtVisionDetector.computeLetterbox(1280, 720, 640)
        val protos = Array(32) { Array(160) { FloatArray(160) } }
        // Hanya area tengah-bawah prototipe yang positif (walkable)
        for (py in 75..125) {
            for (px in 50..110) {
                protos[0][py][px] = 4.0f
            }
        }
        val coeffs = FloatArray(32).apply { this[0] = 1.0f }
        val floorDet = EtVisionDetection(EtVisionClass.WALKABLE_FLOOR, 0.95f, 0.25f, 0.40f, 0.75f, 0.95f, coeffs)
        val frame = EtVisionFrameResult(listOf(floorDet), protos, 1280, 720, spec)

        assertTrue(frame.hasWalkableFloor())
        assertTrue(frame.isWalkableAt(0.50f, 0.65f))
        assertFalse(frame.isWalkableAt(0.05f, 0.50f)) // di luar bbox lantai (jurang kiri)

        // Frame tanpa walkable_floor -> hasWalkableFloor false, defaultIfNoFloorMask bekerja
        val emptyFrame = EtVisionFrameResult(emptyList(), emptyArray(), 1280, 720, spec)
        assertFalse(emptyFrame.hasWalkableFloor())
        assertTrue(emptyFrame.isWalkableAt(0.50f, 0.50f, defaultIfNoFloorMask = true))
        assertFalse(emptyFrame.isWalkableAt(0.50f, 0.50f, defaultIfNoFloorMask = false))
    }

    @Test
    fun chooseWalkableDirection_steersAroundBlockedRailings() {
        // Skenario: berjalan ke atas-kiri (dx=-0.10, dy=-0.15), tetapi area kiri x < 0.48 adalah jurang
        val dir = EtVisionDetector.chooseWalkableDirection(
            originX = 0.50f,
            originY = 0.60f,
            dirX = -0.10f,
            dirY = -0.15f
        ) { x, y -> x >= 0.48f && y >= 0.35f }

        // Arah hasil koreksi harus berbelok ke kanan/atas (nx >= 0) agar tidak jatuh ke jurang kiri
        assertTrue("Expected nx >= -0.05 to avoid left abyss, got ${dir.first}", dir.first >= -0.05f)
        assertTrue("Expected ny < 0 (still progressing forward), got ${dir.second}", dir.second < 0f)
    }

    @Test
    fun computeForwardWalkableHeading_centersDownNarrowBridge() {
        // Jembatan sempit miring ke kanan-atas: hanya x in [0.50..0.72] yang walkable
        val heading = EtVisionDetector.computeForwardWalkableHeading(0.50f, 0.62f) { x, y ->
            x in 0.50f..0.72f && y >= 0.32f
        }
        assertNotNull(heading)
        assertTrue("Expected heading to steer gently right into bridge center, got ${heading!!.first}", heading.first >= 0f)
        assertTrue("Expected forward heading ny < 0, got ${heading.second}", heading.second < 0f)
    }

    @Test
    fun decodeYoloOutputFlat_matches2dDecodeAndMaskProbabilityAtFlat() {
        val spec = EtVisionDetector.computeLetterbox(1280, 720, 640)
        val channels = 4 + EtVisionDetector.NUM_CLASSES + EtVisionDetector.NUM_MASK_COEFFS
        val anchors = 3
        // Layout flat: flat[ch * anchors + a]
        val flat = FloatArray(channels * anchors)

        // Anchor 0: PORTAL tepat di tengah layar (640, 360) -> letterbox (320, 320), size 40x20
        flat[0 * anchors + 0] = 320f
        flat[1 * anchors + 0] = 320f
        flat[2 * anchors + 0] = 40f
        flat[3 * anchors + 0] = 20f
        flat[(4 + EtVisionClass.PORTAL.id) * anchors + 0] = 0.92f

        // Anchor 1: PORTAL duplikat overlap tinggi dengan Anchor 0 (confidence lebih rendah -> terbuang NMS)
        flat[0 * anchors + 1] = 322f
        flat[1 * anchors + 1] = 321f
        flat[2 * anchors + 1] = 40f
        flat[3 * anchors + 1] = 20f
        flat[(4 + EtVisionClass.PORTAL.id) * anchors + 1] = 0.70f

        // Anchor 2: NPC_MERCHANT di kanan layar (960, 360) -> letterbox (480, 320)
        flat[0 * anchors + 2] = 480f
        flat[1 * anchors + 2] = 320f
        flat[2 * anchors + 2] = 32f
        flat[3 * anchors + 2] = 60f
        flat[(4 + EtVisionClass.NPC_MERCHANT.id) * anchors + 2] = 0.85f

        val dets = EtVisionDetector.decodeYoloOutputFlat(flat, channels, anchors, 1280, 720, spec)
        assertEquals(2, dets.size)

        assertEquals(EtVisionClass.PORTAL, dets[0].cls)
        assertEquals(0.50f, dets[0].cxFrac, 0.005f)
        assertEquals(0.50f, dets[0].cyFrac, 0.005f)

        assertEquals(EtVisionClass.NPC_MERCHANT, dets[1].cls)
        assertEquals(0.75f, dets[1].cxFrac, 0.005f)
        assertEquals(0.50f, dets[1].cyFrac, 0.005f)

        // Prototipe flat: aktifkan prototipe #0 positif di tengah (80, 80)
        val protosFlat = FloatArray(32 * 160 * 160)
        protosFlat[(0 * 160 + 80) * 160 + 80] = 4.0f
        val coeffs = FloatArray(32).apply { this[0] = 1.0f }
        val det = EtVisionDetection(EtVisionClass.WALKABLE_FLOOR, 0.9f, 0.2f, 0.2f, 0.8f, 0.8f, coeffs)

        val probCenter = EtVisionDetector.maskProbabilityAtFlat(det, protosFlat, 32, 160, 160, 1280, 720, spec, 0.5f, 0.5f)
        val probCorner = EtVisionDetector.maskProbabilityAtFlat(det, protosFlat, 32, 160, 160, 1280, 720, spec, 0.05f, 0.05f)
        assertTrue(probCenter > 0.95f)
        assertEquals(0.5f, probCorner, 0.001f)

        // EtVisionFrameResult dengan protos flat: isWalkableAt harus konsisten
        val floorDet = EtVisionDetection(EtVisionClass.WALKABLE_FLOOR, 0.95f, 0.25f, 0.40f, 0.75f, 0.95f, coeffs)
        val frame = EtVisionFrameResult(listOf(floorDet), emptyArray(), 1280, 720, spec, protosFlat, 32, 160, 160)
        assertTrue(frame.isWalkableAt(0.5f, 0.5f))
        assertFalse(frame.isWalkableAt(0.05f, 0.5f))
    }
}
