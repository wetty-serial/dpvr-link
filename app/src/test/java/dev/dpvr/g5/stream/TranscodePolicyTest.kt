package dev.dpvr.g5.stream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 回転配信の純粋な計算（[RotationMath]）と、受信スレッドを待たせない有界キュー（[AccessUnitQueue]）。 */
class TranscodePolicyTest {

    private fun au(ptsUs: Long, keyFrame: Boolean = false) =
        AccessUnit(byteArrayOf(0, 0, 0, 1, 0x41), keyFrame, ptsUs)

    private fun mapPoint(matrix: FloatArray, x: Float, y: Float): Pair<Float, Float> =
        (matrix[0] * x + matrix[4] * y + matrix[12]) to (matrix[1] * x + matrix[5] * y + matrix[13])

    // ------------------------------------------------------------------ サイズ

    @Test
    fun rotatedSizeSwapsAxesOnlyFor90And270() {
        assertEquals(VideoSize(640, 480), RotationMath.rotatedSize(640, 480, 0))
        assertEquals(VideoSize(480, 640), RotationMath.rotatedSize(640, 480, 90))
        assertEquals(VideoSize(640, 480), RotationMath.rotatedSize(640, 480, 180))
        assertEquals(VideoSize(480, 640), RotationMath.rotatedSize(640, 480, 270))
    }

    @Test
    fun rotatedSizeNormalizesAnglesAndGuardsZero() {
        assertEquals(VideoSize(480, 640), RotationMath.rotatedSize(640, 480, -90))
        assertEquals(VideoSize(480, 640), RotationMath.rotatedSize(640, 480, 450))
        assertEquals(VideoSize(1, 1), RotationMath.rotatedSize(0, 0, 90))
    }

    // ------------------------------------------------------------------ 行列

    @Test
    fun matrixIsIdentityAtZero() {
        val m = RotationMath.matrix(0)
        assertEquals(1f, m[0], 1e-6f)
        assertEquals(1f, m[5], 1e-6f)
        assertEquals(1f, m[10], 1e-6f)
        assertEquals(1f, m[15], 1e-6f)
        val (x, y) = mapPoint(m, 0.3f, -0.7f)
        assertEquals(0.3f, x, 1e-6f)
        assertEquals(-0.7f, y, 1e-6f)
    }

    /**
     * OpenGL ES の NDC は +Y が上なので、画素空間で時計回りに回すには NDC では逆回りにする。
     * 右中央 (1,0) が下中央 (0,-1) へ、上中央 (0,1) が右中央 (1,0) へ行けば時計回り。
     */
    @Test
    fun matrixRotatesClockwiseInPixelSpace() {
        val m90 = RotationMath.matrix(90)
        // 右 → 下（時計回り）
        val (x90, y90) = mapPoint(m90, 1f, 0f)
        assertEquals(0f, x90, 1e-6f)
        assertEquals(-1f, y90, 1e-6f)
        // 上 → 右（時計回り）
        val (ux90, uy90) = mapPoint(m90, 0f, 1f)
        assertEquals(1f, ux90, 1e-6f)
        assertEquals(0f, uy90, 1e-6f)

        // 270° は逆に 上 → 左
        val m270 = RotationMath.matrix(270)
        val (x270, y270) = mapPoint(m270, 0f, 1f)
        assertEquals(-1f, x270, 1e-6f)
        assertEquals(0f, y270, 1e-6f)

        // 180° は点対称
        val m180 = RotationMath.matrix(180)
        val (x180, y180) = mapPoint(m180, 1f, 0.5f)
        assertEquals(-1f, x180, 1e-6f)
        assertEquals(-0.5f, y180, 1e-6f)
    }

    /**
     * 90° 回すと 640x480 の左上が回転後 480x640 の右上に来る。
     * NDC の左上は (-1, +1)（+Y が上）。
     */
    @Test
    fun clockwise90PutsSourceTopLeftAtTopRight() {
        val m = RotationMath.matrix(90)
        val (nx, ny) = mapPoint(m, -1f, 1f)
        val x = (nx + 1f) / 2f * 480f
        val y = (1f - ny) / 2f * 640f
        assertEquals(480f, x, 1e-3f)
        assertEquals(0f, y, 1e-3f)
    }

    // ------------------------------------------------------------------ キュー

    @Test
    fun queueKeepsFifoWhileRoomRemains() {
        val q = AccessUnitQueue(2)
        assertTrue(q.offer(au(1)))
        assertTrue(q.offer(au(2)))
        assertEquals(2, q.size)
        assertEquals(1L, q.poll(0)?.ptsUs)
        assertEquals(2L, q.poll(0)?.ptsUs)
        assertNull(q.poll(0))
    }

    @Test
    fun queueDropsNewNonKeyFrameWhenFull() {
        val q = AccessUnitQueue(2)
        q.offer(au(1, keyFrame = true))
        q.offer(au(2))
        assertFalse(q.offer(au(3)))
        assertEquals(1L, q.poll(0)?.ptsUs)
        assertEquals(2L, q.poll(0)?.ptsUs)
    }

    @Test
    fun keyFrameEvictsOldestNonKeyFrame() {
        val q = AccessUnitQueue(3)
        q.offer(au(1, keyFrame = true))
        q.offer(au(2))
        q.offer(au(3))
        assertTrue(q.offer(au(4, keyFrame = true)))
        assertEquals(listOf(1L, 3L, 4L), listOf(q.poll(0)?.ptsUs, q.poll(0)?.ptsUs, q.poll(0)?.ptsUs))
    }

    @Test
    fun queueDropsNewKeyFrameWhenAllAreKeyFrames() {
        val q = AccessUnitQueue(2)
        q.offer(au(1, keyFrame = true))
        q.offer(au(2, keyFrame = true))
        assertFalse(q.offer(au(3, keyFrame = true)))
        assertEquals(1L, q.poll(0)?.ptsUs)
        assertEquals(2L, q.poll(0)?.ptsUs)
    }

    @Test
    fun queueWaitsThenReturnsNullWhenEmpty() {
        val q = AccessUnitQueue()
        val startNs = System.nanoTime()
        assertNull(q.poll(20))
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000
        assertTrue("waited ${elapsedMs}ms", elapsedMs >= 15)
    }

    @Test
    fun clearRemovesPendingFrames() {
        val q = AccessUnitQueue(3)
        q.offer(au(1))
        q.offer(au(2))
        q.clear()
        assertEquals(0, q.size)
        assertNull(q.poll(0))
    }
}
