package dev.dpvr.g5.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveRotationTest {

    @Test
    fun normalizesToQuarterTurns() {
        assertEquals(270, LiveRotation.normalize(270))
        assertEquals(0, LiveRotation.normalize(360))
        assertEquals(90, LiveRotation.normalize(450))
        assertEquals(270, LiveRotation.normalize(-90))
    }

    @Test
    fun portraitShotDecidesInitialRotation() {
        assertEquals(270, LiveRotation.fromPortrait(true))   // 0x61 = 0x30
        assertEquals(0, LiveRotation.fromPortrait(false))    // 0x61 = 0x31
        assertEquals(270, LiveRotation.fromPortrait(null))   // 応答なし
    }

    @Test
    fun quarterTurnsSwapDisplayRatio() {
        assertTrue(LiveRotation.swapsAxes(90))
        assertTrue(LiveRotation.swapsAxes(270))
        assertFalse(LiveRotation.swapsAxes(0))
        assertFalse(LiveRotation.swapsAxes(180))
        assertEquals(0.75f, LiveRotation.displayRatio(640, 480, 270), 1e-6f)
        assertEquals(480f / 640f, LiveRotation.displayRatio(640, 480, 90), 1e-6f)
        assertEquals(640f / 480f, LiveRotation.displayRatio(640, 480, 0), 1e-6f)
    }

    @Test
    fun missingVideoSizeFallsBackToSquare() {
        assertEquals(1f, LiveRotation.displayRatio(0, 0, 270), 1e-6f)
    }

    @Test
    fun preScaleUndoesTextureStretchBeforeRotation() {
        // 480×640 の枠に 640×480 のバッファが引き伸ばされている → 回転前に縦横を戻す
        val (sx, sy) = LiveRotation.preScale(480f, 640f, 270)
        assertEquals(640f / 480f, sx, 1e-6f)
        assertEquals(480f / 640f, sy, 1e-6f)
        // 0/180 は等倍
        assertEquals(1f to 1f, LiveRotation.preScale(480f, 640f, 0))
        assertEquals(1f to 1f, LiveRotation.preScale(480f, 640f, 180))
    }
}
