package dev.dpvr.g5.edit.stabilize

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

/** 設計 §4.3.1-3 / §6 P3「全黒（暗転）フレーム・特徴点 0 件で例外なく (0,0,0)」。 */
class RigidRansacTest {

    private val width = SyntheticVideo.WIDTH
    private val height = SyntheticVideo.HEIGHT

    @Test
    fun identityMotionIsNearZero() {
        val base = SyntheticVideo.texture(width, height)
        val motion = RigidRansac.estimateMotion(base, base.copyOf(), width, height)
        assertEquals(0f, motion.dxPx, 0.15f)
        assertEquals(0f, motion.dyPx, 0.15f)
        assertEquals(0f, motion.dThetaRad, 0.002f)
        assertTrue(motion.inlierCount >= RigidRansac.MIN_INLIERS)
    }

    @Test
    fun rigidEstimateMatchesKnownMotionWithOutliers() {
        val motion = rigidFlows(dx = 4f, dy = -3f, rotDeg = 1.5f) + outliers()
        val estimate = RigidRansac.estimate(motion, width, height, meanLuma = 120f)
        assertEquals(4f, estimate.dxPx, 0.3f)
        assertEquals(-3f, estimate.dyPx, 0.3f)
        assertEquals(1.5, Math.toDegrees(estimate.dThetaRad.toDouble()), 0.2)
        assertTrue("inliers=${estimate.inlierCount}", estimate.inlierCount >= RigidRansac.MIN_INLIERS)
    }

    @Test
    fun fewerThanMinimumInliersFallsBackToZero() {
        val few = rigidFlows(dx = 2f, dy = 1f, rotDeg = 0f).take(4)
        assertEquals(RigidRansac.FrameMotion.ZERO, RigidRansac.estimate(few, width, height, 120f))
        assertEquals(RigidRansac.FrameMotion.ZERO, RigidRansac.estimate(emptyList(), width, height, 120f))
    }

    @Test
    fun darkFrameFallsBackToZero() {
        val flows = rigidFlows(dx = 5f, dy = 5f, rotDeg = 0f)
        assertEquals(
            RigidRansac.FrameMotion.ZERO,
            RigidRansac.estimate(flows, width, height, RigidRansac.DARK_MEAN_LUMA - 0.5f),
        )
    }

    @Test
    fun allBlackFramesFallBackToZero() {
        val black = FloatArray(width * height)
        val motion = RigidRansac.estimateMotion(black, black.copyOf(), width, height)
        assertEquals(RigidRansac.FrameMotion.ZERO, motion)
        assertEquals(0f, RigidRansac.meanLuma(black), 1e-6f)
    }

    @Test
    fun abnormalJumpFallsBackToZero() {
        val jump = rigidFlows(dx = RigidRansac.MAX_SHIFT_RATIO * width + 5f, dy = 0f, rotDeg = 0f)
        assertEquals(RigidRansac.FrameMotion.ZERO, RigidRansac.estimate(jump, width, height, 120f))
        val spin = rigidFlows(dx = 0f, dy = 0f, rotDeg = RigidRansac.MAX_ROTATION_DEG + 5f)
        assertEquals(RigidRansac.FrameMotion.ZERO, RigidRansac.estimate(spin, width, height, 120f))
    }

    /** 既知の剛体運動（中心移動量 dx,dy・回転 rotDeg）に一致する対応点列。 */
    private fun rigidFlows(dx: Float, dy: Float, rotDeg: Float): List<OpticalFlowLk.Flow> {
        val theta = Math.toRadians(rotDeg.toDouble())
        val c = cos(theta)
        val s = sin(theta)
        val cx = width * 0.5
        val cy = height * 0.5
        val out = ArrayList<OpticalFlowLk.Flow>()
        for (y in intArrayOf(30, 60, 90, 120, 150, 180, 210)) {
            for (x in intArrayOf(25, 50, 75, 100, 125, 150, 165)) {
                val px = x.toFloat()
                val py = y.toFloat()
                val qx = (c * (px - cx) - s * (py - cy) + cx + dx).toFloat()
                val qy = (s * (px - cx) + c * (py - cy) + cy + dy).toFloat()
                out += OpticalFlowLk.Flow(px, py, qx, qy)
            }
        }
        return out
    }

    /** 誤対応・オクルージョン相当（20%）。 */
    private fun outliers(): List<OpticalFlowLk.Flow> = listOf(
        OpticalFlowLk.Flow(40f, 40f, 90f, 10f),
        OpticalFlowLk.Flow(80f, 30f, 30f, 100f),
        OpticalFlowLk.Flow(120f, 60f, 20f, 20f),
        OpticalFlowLk.Flow(60f, 120f, 150f, 60f),
        OpticalFlowLk.Flow(100f, 200f, 30f, 180f),
        OpticalFlowLk.Flow(160f, 150f, 60f, 210f),
        OpticalFlowLk.Flow(30f, 170f, 140f, 140f),
        OpticalFlowLk.Flow(140f, 220f, 40f, 40f),
    )
}
