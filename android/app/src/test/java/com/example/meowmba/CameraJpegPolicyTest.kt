package com.example.meowmba

import com.example.meowmba.core.vision.CameraJpegPolicy
import org.junit.Assert.*
import org.junit.Test

class CameraJpegPolicyTest {
    @Test fun twelveMegapixelsAreSampledBeforePixelAllocation() {
        val plan = CameraJpegPolicy.plan(4032, 3024, 896, 90)
        assertEquals(4, plan.sample)
        assertEquals(1792, plan.decodeSideLimit)
        assertEquals(672 to 896, CameraJpegPolicy.outputSize(1008, 756, 896, plan.rotation))
    }

    @Test fun fortyEightMegapixelsStayWithinTheSameDecodeBound() {
        val plan = CameraJpegPolicy.plan(8000, 6000, 896, 0)
        assertEquals(8, plan.sample)
        assertEquals(896 to 672, CameraJpegPolicy.outputSize(1000, 750, 896, 0))
        assertTrue(CameraJpegPolicy.decodedPixelsFit(1000, 750, 3_000_000, plan.decodeSideLimit))
    }

    @Test fun decoderRoundingAndExtremeDimensionsCannotOverflowSampling() {
        val plan = CameraJpegPolicy.plan(Int.MAX_VALUE, 1, 1, -90)
        assertEquals(1 shl 30, plan.sample)
        assertEquals(270, plan.rotation)
        assertEquals(1 to 1, CameraJpegPolicy.outputSize(2, 1, 1, 270))
    }

    @Test fun smallFramesAreNotUpscaledAndAllCameraRotationsRemainUpright() {
        assertEquals(1, CameraJpegPolicy.plan(320, 240, 896, 0).sample)
        assertEquals(320 to 240, CameraJpegPolicy.outputSize(320, 240, 896, 0))
        assertEquals(320 to 240, CameraJpegPolicy.outputSize(320, 240, 896, 180))
        assertEquals(240 to 320, CameraJpegPolicy.outputSize(320, 240, 896, 90))
        assertEquals(240 to 320, CameraJpegPolicy.outputSize(320, 240, 896, 270))
    }

    @Test fun outputAndDecodedAllocationsHaveIndependentHardLimits() {
        val plan = CameraJpegPolicy.plan(8000, 6000, 2048, 0)
        assertEquals(4, plan.sample)
        assertEquals(2048, plan.decodeSideLimit)
        assertTrue(CameraJpegPolicy.decodedPixelsFit(2048, 2048, 16_777_216, 2048))
        assertFalse(CameraJpegPolicy.decodedPixelsFit(2049, 1, 8196, 2048))
        assertFalse(CameraJpegPolicy.decodedPixelsFit(2048, 2048, 16_777_217, 2048))
        assertFalse(CameraJpegPolicy.decodedPixelsFit(1, 1, -1, 2048))
    }

    @Test fun malformedDimensionsInvalidOutputAndNonQuarterTurnsFailClosed() {
        listOf(0 to 100, -1 to 100, 100 to 0).forEach { (width, height) ->
            expectInvalid { CameraJpegPolicy.plan(width, height, 896, 0) }
        }
        listOf(0, -1, 2049, Int.MAX_VALUE).forEach { output ->
            expectInvalid { CameraJpegPolicy.plan(4000, 3000, output, 0) }
        }
        expectInvalid { CameraJpegPolicy.plan(4000, 3000, 896, 45) }
    }

    private fun expectInvalid(action: () -> Unit) {
        try { action(); fail("Expected invalid camera JPEG dimensions or rotation") }
        catch (_: IllegalArgumentException) { }
    }
}
