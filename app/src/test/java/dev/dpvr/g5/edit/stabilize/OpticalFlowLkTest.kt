package dev.dpvr.g5.edit.stabilize

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/** 設計 §4.3.1-1, -2 / §6 P3「既知 (dx=+4.0px, dy=-3.0px, θ=+2.0°) の推定誤差」。 */
class OpticalFlowLkTest {

    private val width = SyntheticVideo.WIDTH
    private val height = SyntheticVideo.HEIGHT

    @Test
    fun selectsUpToTwoFeaturesPerCellInsideMargin() {
        val texture = SyntheticVideo.texture(width, height)
        val features = OpticalFlowLk.selectFeatures(texture, width, height)

        assertTrue("features must not be empty: ${features.size}", features.isNotEmpty())
        assertTrue(
            "at most ${OpticalFlowLk.GRID_COLS * OpticalFlowLk.GRID_ROWS * OpticalFlowLk.MAX_FEATURES_PER_CELL} features",
            features.size <= OpticalFlowLk.GRID_COLS * OpticalFlowLk.GRID_ROWS * OpticalFlowLk.MAX_FEATURES_PER_CELL,
        )
        val marginX = width * OpticalFlowLk.MARGIN_RATIO
        val marginY = height * OpticalFlowLk.MARGIN_RATIO
        for (f in features) {
            assertTrue("x=${f.x} outside margin", f.x >= marginX && f.x <= width - marginX)
            assertTrue("y=${f.y} outside margin", f.y >= marginY && f.y <= height - marginY)
            assertTrue("lambda=${f.lambdaMin}", f.lambdaMin > OpticalFlowLk.MIN_LAMBDA)
        }
        // 同じセルに 2 点を超えて置かない（実装と同じ切り出し範囲で数える）
        val x0 = marginX.toInt()
        val y0 = marginY.toInt()
        val x1 = width - x0
        val y1 = height - y0
        val cellW = (x1 - x0).toDouble() / OpticalFlowLk.GRID_COLS
        val cellH = (y1 - y0).toDouble() / OpticalFlowLk.GRID_ROWS
        for (row in 0 until OpticalFlowLk.GRID_ROWS) {
            val cy0 = (y0 + row * cellH).toInt()
            val cy1 = if (row == OpticalFlowLk.GRID_ROWS - 1) y1 else (y0 + (row + 1) * cellH).toInt()
            for (col in 0 until OpticalFlowLk.GRID_COLS) {
                val cx0 = (x0 + col * cellW).toInt()
                val cx1 = if (col == OpticalFlowLk.GRID_COLS - 1) x1 else (x0 + (col + 1) * cellW).toInt()
                val count = features.count { it.x >= cx0 && it.x < cx1 && it.y >= cy0 && it.y < cy1 }
                assertTrue("cell ($row,$col) has $count features", count <= OpticalFlowLk.MAX_FEATURES_PER_CELL)
            }
        }
    }

    @Test
    fun blackFrameSelectsNoFeature() {
        val black = FloatArray(width * height)
        assertTrue(OpticalFlowLk.selectFeatures(black, width, height).isEmpty())
        val flows = OpticalFlowLk.track(black, black, width, height, emptyList())
        assertTrue(flows.isEmpty())
    }

    @Test
    fun tracksKnownRigidMotionWithinDesignTolerance() {
        // 設計 §6 P3: 合成画像に (dx=+4.0px, dy=-3.0px, θ=+2.0°) → 並進 < 0.8px・回転 < 0.3°
        val base = SyntheticVideo.texture(width, height)
        val prev = base
        val next = SyntheticVideo.warp(base, width, height, SyntheticVideo.Pose(4f, -3f, 2f))

        val motion = RigidRansac.estimateMotion(prev, next, width, height)
        println(
            "rigid: dx=${motion.dxPx} dy=${motion.dyPx} " +
                "rot=${Math.toDegrees(motion.dThetaRad.toDouble())}° inliers=${motion.inlierCount}",
        )

        val dxError = abs(motion.dxPx - 4f)
        val dyError = abs(motion.dyPx - -3f)
        val rotError = abs(Math.toDegrees(motion.dThetaRad.toDouble()) - 2.0)
        assertTrue("translation error dx=$dxError", dxError < 0.8f)
        assertTrue("translation error dy=$dyError", dyError < 0.8f)
        assertTrue("rotation error $rotError°", rotError < 0.3)
        assertTrue("inliers=${motion.inlierCount}", motion.inlierCount >= RigidRansac.MIN_INLIERS)
    }

    @Test
    fun tracksSubPixelTranslation() {
        val base = SyntheticVideo.texture(width, height)
        val next = SyntheticVideo.warp(base, width, height, SyntheticVideo.Pose(0.35f, -0.6f, 0f))
        val motion = RigidRansac.estimateMotion(base, next, width, height)
        assertEquals(0.35f, motion.dxPx, 0.15f)
        assertEquals(-0.6f, motion.dyPx, 0.15f)
        assertEquals(0f, motion.dThetaRad, 0.05f * Math.PI.toFloat() / 180f)
    }

    @Test
    fun forwardBackwardCheckDropsPointsThatDoNotReturn() {
        val base = SyntheticVideo.texture(width, height)
        val moved = SyntheticVideo.warp(base, width, height, SyntheticVideo.Pose(3f, 0f, 0f))
        val features = OpticalFlowLk.selectFeatures(base, width, height)
        val flows = OpticalFlowLk.track(base, moved, width, height, features)
        assertTrue("flows must be non-empty: ${flows.size}", flows.isNotEmpty())
        // FB チェック通過点は前方向の変位が (3, 0) 付近に集中する
        val good = flows.count { abs(it.dx - 3f) < 0.5f && abs(it.dy) < 0.5f }
        assertTrue("good=${good} / ${flows.size}", good >= flows.size * 0.8)
    }
}
