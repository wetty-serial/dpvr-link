package dev.dpvr.g5.edit.stabilize

import dev.dpvr.g5.edit.GeometryMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/** 設計 §4.3.2 / §6 P3「NDC 行列生成テスト（Y 反転・アスペクト補正回転）」。 */
class StabilizeNdcMatrixTest {

    private val width = 200
    private val height = 100
    private val aspect = width.toFloat() / height.toFloat()

    private fun matrix(
        frames: List<FrameTransform>,
        zoom: Float = 1f,
        levelDeg: Float = 0f,
        rotate90: Float = 0f,
    ) = StabilizeNdcMatrix(frames, width, height, zoom, levelDeg, rotate90)

    private fun map(m: StabilizeNdcMatrix, ptsUs: Long, x: Float, y: Float): FloatArray =
        StabilizeNdcMatrix.mapPoint(m.matrixAt(ptsUs), x, y)

    @Test
    fun translationIsConvertedToNdcWithYFlip() {
        // 画像座標 (dx=+4 右, dy=-3 上) → NDC (+0.04, +0.06)
        val m = matrix(listOf(FrameTransform(0L, 4f, -3f, 0f)))
        val center = map(m, 0L, 0f, 0f)
        assertEquals(2f * 4f / width, center[0], 1e-6f)
        assertEquals(-2f * -3f / height, center[1], 1e-6f)
        assertEquals(0.04f, center[0], 1e-6f)
        assertEquals(0.06f, center[1], 1e-6f)
    }

    @Test
    fun translationIsAppliedAfterZoomSoItIsNotScaled() {
        val m = matrix(listOf(FrameTransform(0L, 4f, 0f, 0f)), zoom = 1.2f)
        val center = map(m, 0L, 0f, 0f)
        assertEquals(0.04f, center[0], 1e-6f)
        assertEquals(0f, center[1], 1e-6f)
        // ズームは四隅に効き、並進は最後に加わる（拡大されない）
        val corner = map(m, 0L, 1f, 1f)
        assertEquals(1.2f + 0.04f, corner[0], 1e-5f)
        assertEquals(1.2f, corner[1], 1e-5f)
    }

    @Test
    fun rotationIsAspectCorrectedInSquareSpace() {
        // 画像座標で +2°（時計回り）→ NDC では -2°。アスペクト補正のため
        // NDC(1,0)（右辺中央）は (cos2°, -ar*sin2°) へ、NDC(0,1)（上辺中央）は (sin2°/ar, cos2°) へ移る。
        val deg = 2f
        val rad = Math.toRadians(deg.toDouble())
        val right = map(matrix(listOf(FrameTransform(0L, 0f, 0f, deg))), 0L, 1f, 0f)
        val top = map(matrix(listOf(FrameTransform(0L, 0f, 0f, deg))), 0L, 0f, 1f)

        assertEquals(cos(rad).toFloat(), right[0], 1e-5f)
        assertEquals((-aspect * sin(rad)).toFloat(), right[1], 1e-5f)
        assertEquals((sin(rad) / aspect).toFloat(), top[0], 1e-5f)
        assertEquals(cos(rad).toFloat(), top[1], 1e-5f)
    }

    @Test
    fun rotationKeepsCenterFixed() {
        val m = matrix(listOf(FrameTransform(0L, 0f, 0f, 3.5f)), zoom = 1.1f)
        val center = map(m, 0L, 0f, 0f)
        assertEquals(0f, center[0], 1e-6f)
        assertEquals(0f, center[1], 1e-6f)
    }

    @Test
    fun mapsSquareToSquareUnderUnitConditions() {
        // 正方形入力（ar=1）・補正 0 なら NDC は恒等
        val square = StabilizeNdcMatrix(listOf(FrameTransform(0L, 0f, 0f, 0f)), 100, 100, 1f)
        val p = StabilizeNdcMatrix.mapPoint(square.matrixAt(0L), 0.3f, -0.7f)
        assertEquals(0.3f, p[0], 1e-6f)
        assertEquals(-0.7f, p[1], 1e-6f)
    }

    @Test
    fun interpolatesLinearlyBetweenFramesAndClampsAtEnds() {
        val frames = listOf(
            FrameTransform(0L, 0f, 0f, 0f),
            FrameTransform(1_000L, 10f, 0f, 2f),
        )
        val m = matrix(frames)
        // 中間 500us → dx=5px
        assertEquals(2f * 5f / width, StabilizeNdcMatrix.mapPoint(m.matrixAt(500L), 0f, 0f)[0], 1e-6f)
        // 25% 地点 250us → dx=2.5px
        assertEquals(2f * 2.5f / width, StabilizeNdcMatrix.mapPoint(m.matrixAt(250L), 0f, 0f)[0], 1e-6f)
        // 範囲外は端でクランプ
        assertEquals(0f, StabilizeNdcMatrix.mapPoint(m.matrixAt(-5_000L), 0f, 0f)[0], 1e-6f)
        assertEquals(
            2f * 10f / width,
            StabilizeNdcMatrix.mapPoint(m.matrixAt(9_000L), 0f, 0f)[0],
            1e-5f,
        )
        assertEquals(1f, m.transformAt(250L).rotDeg / 0.5f, 1e-5f)
    }

    @Test
    fun emptyTrackBehavesLikeZoomOnly() {
        val m = matrix(emptyList(), zoom = 1.12f)
        val p = StabilizeNdcMatrix.mapPoint(m.matrixAt(123L), 0.5f, 0.5f)
        assertEquals(0.56f, p[0], 1e-5f)
        assertEquals(0.56f, p[1], 1e-5f)
        assertEquals(0f, m.transformAt(123L).dxPx, 0f)
    }

    @Test
    fun userLevelDegreesAddsToRotationAndAutoZoom() {
        val level = 3f
        val m = matrix(listOf(FrameTransform(0L, 0f, 0f, 0f)), zoom = 1f, levelDeg = level)
        val right = StabilizeNdcMatrix.mapPoint(m.matrixAt(0L), 1f, 0f)
        val expectedZoom = 1f * GeometryMath.autoZoomForAngle(level, aspect)
        val rad = Math.toRadians(level.toDouble())
        assertEquals((expectedZoom * cos(rad)).toFloat(), right[0], 1e-5f)
        assertEquals((-expectedZoom * aspect * sin(rad)).toFloat(), right[1], 1e-4f)
        assertTrue("level correction must zoom in: ${m.totalZoom}", m.totalZoom > 1f)
    }

    @Test
    fun postConcatMatchesAndroidConvention() {
        // post(a) は「a を後から適用」= m' = a * m
        val m = StabilizeNdcMatrix.post(StabilizeNdcMatrix.IDENTITY, StabilizeNdcMatrix.scale(2f, 2f))
        val p = StabilizeNdcMatrix.mapPoint(m, 1f, 1f)
        assertEquals(2f, p[0], 1e-6f)
        assertEquals(2f, p[1], 1e-6f)
        val both = StabilizeNdcMatrix.post(m, StabilizeNdcMatrix.translate(1f, 0f))
        val q = StabilizeNdcMatrix.mapPoint(both, 1f, 1f)
        assertEquals(3f, q[0], 1e-6f)
        assertTrue(abs(q[1] - 2f) < 1e-6f)
    }
}
