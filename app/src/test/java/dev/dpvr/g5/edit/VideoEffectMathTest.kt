package dev.dpvr.g5.edit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 動画書出の Effect 値（review v1.2 P0-05 / P1-31）。
 *
 * Media3 `Contrast` は `[-1, 1]`（`1.0` で `IllegalArgumentException`）、
 * `ScaleAndRotateTransformation.setRotationDegrees` は反時計回り。
 */
class VideoEffectMathTest {

    @Test
    fun contrastStaysInsideMinusOneToOne() {
        val values = listOf(-1f, -0.5f, 0f, 0.5f, 1f)
        for (contrast in values) {
            for (filter in VideoFilter.entries) {
                val request = VideoEditRequest(contrast = contrast, filter = filter)
                val actual = VideoEffectMath.contrast(request)
                assertTrue(
                    "contrast=$contrast filter=$filter -> $actual",
                    actual >= -1f && actual <= 1f,
                )
            }
        }
    }

    @Test
    fun contrastIsZeroWhenNeutral() {
        // 0 は「Effect を積まない」を意味する（無変化で Contrast を積まない）
        assertEquals(0f, VideoEffectMath.contrast(VideoEditRequest()), 0f)
        // VIVID / CINEMA は既定でも色調を持つ
        assertEquals(0.10f, VideoEffectMath.contrast(VideoEditRequest(filter = VideoFilter.VIVID)), 1e-6f)
        assertEquals(0.05f, VideoEffectMath.contrast(VideoEditRequest(filter = VideoFilter.CINEMA)), 1e-6f)
        assertEquals(0f, VideoEffectMath.contrast(VideoEditRequest(filter = VideoFilter.MONO)), 0f)
    }

    @Test
    fun positiveAndNegativeContrastKeepDirection() {
        assertTrue(VideoEffectMath.contrast(VideoEditRequest(contrast = 0.5f)) > 0f)
        assertTrue(VideoEffectMath.contrast(VideoEditRequest(contrast = -0.5f)) < 0f)
        // 強度 1.0 の正方向は 0.6 相当（旧実装は 1.6 を渡して必ず落ちた）
        assertEquals(0.6f, VideoEffectMath.contrast(VideoEditRequest(contrast = 1f)), 1e-6f)
    }

    @Test
    fun rotationIsMirroredForMedia3() {
        // 右 90°（時計回り）を保存すると同じ右 90° になる（Media3 は反時計回り）
        assertEquals(270f, VideoEffectMath.exportRotationDegrees(90), 0f)
        assertEquals(90f, VideoEffectMath.exportRotationDegrees(270), 0f)
        assertEquals(180f, VideoEffectMath.exportRotationDegrees(180), 0f)
        assertEquals(0f, VideoEffectMath.exportRotationDegrees(0), 0f)
        // -90 は 270° 時計回り = 90° 反時計回り
        assertEquals(90f, VideoEffectMath.exportRotationDegrees(-90), 0f)
        assertNotEquals(90f, VideoEffectMath.exportRotationDegrees(90), 0f)
    }
}
