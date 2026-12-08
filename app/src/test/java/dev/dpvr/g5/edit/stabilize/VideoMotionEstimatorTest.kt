package dev.dpvr.g5.edit.stabilize

import java.nio.ByteBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 設計 §6 P4-①「16px 整列計算・解析スケジュール」のうち、純粋な解析前処理の JVM 検証。 */
class VideoMotionEstimatorTest {

    @Test
    fun analysisSizeIsEighthOfFrame() {
        // G5 1508×2016 → 188×252（設計 §4.3 の解析解像度と一致）
        assertEquals(188 to 252, VideoMotionEstimator.analysisSize(1508, 2016))
        assertEquals(240 to 135, VideoMotionEstimator.analysisSize(1920, 1080))
        // 端数は切り捨て、極小入力は 3px を下限にする（P1-32: OpticalFlowLk の窓が収まる最小）
        assertEquals(188 to 252, VideoMotionEstimator.analysisSize(1509, 2019))
        assertEquals(3 to 3, VideoMotionEstimator.analysisSize(4, 4))
        assertEquals(3 to 3, VideoMotionEstimator.analysisSize(1, 1))
        // 極小動画でも解析サイズは 3 以上（2 だと OpticalFlowLk が IllegalArgumentException）
        assertTrue(VideoMotionEstimator.analysisSize(8, 8).first >= 3)
    }

    @Test
    fun nonMonotonicPtsIsClampedForPassTwo() {
        // B フレーム等で PTS が逆行しても StabilizeNdcMatrix の require(sorted) を破らない（P0-09）
        assertEquals(0L, VideoMotionEstimator.monotonicKey(0L, null))
        assertEquals(100L, VideoMotionEstimator.monotonicKey(100L, 0L))
        assertEquals(100L, VideoMotionEstimator.monotonicKey(40L, 100L))
        assertEquals(100L, VideoMotionEstimator.monotonicKey(100L, 100L))
        var last: Long? = null
        val raw = longArrayOf(0L, 33L, 16L, 50L, 49L, 51L)
        val keys = raw.map { key ->
            val k = VideoMotionEstimator.monotonicKey(key, last)
            last = k
            k
        }
        assertEquals(listOf(0L, 33L, 33L, 50L, 50L, 51L), keys)
        assertTrue(keys.zipWithNext().all { (a, b) -> b >= a })
    }

    @Test
    fun downscaleReadsFromBufferPosition() {
        // crop 付き Image では plane.buffer の position が進んでいる（P1-32）
        val width = 16
        val height = 16
        val rowStride = 16
        val skip = rowStride * 2
        val bytes = ByteBuffer.allocate(skip + rowStride * height)
        for (y in 0 until height) {
            for (x in 0 until width) {
                bytes.put(skip + y * rowStride + x, (x + y).toByte())
            }
        }
        bytes.position(skip)
        // analysisSize(16, 16) は 3×3（DECIMATION 8、下限 3）
        val out = FloatArray(9)
        assertTrue(VideoMotionEstimator.downscaleY(bytes, rowStride, 1, width, height, out))
        // 先頭は (4, 4) の画素 = x + y
        assertEquals(8f, out[0], 0f)
        assertEquals(16f, out[1], 0f)
    }

    @Test
    fun downscaleSamplesYPlaneWithRowStridePadding() {
        // rowStride 40 > width 32（デコーダの 16px パディング想定）
        val width = 32
        val height = 16
        val rowStride = 40
        val bytes = ByteBuffer.allocate(rowStride * height)
        for (y in 0 until height) {
            for (x in 0 until width) {
                bytes.put(y * rowStride + x, (y * 8 + x).toByte())
            }
        }
        // analysisSize(32, 16) は 4×3（高さ 16/8 = 2 だが下限 3）
        assertEquals(4 to 3, VideoMotionEstimator.analysisSize(width, height))
        val out = FloatArray(4 * 3)
        assertTrue(VideoMotionEstimator.downscaleY(bytes, rowStride, 1, width, height, out))

        // 8×8 間引きのサンプル位置は (8x+4, 8y+4)（末尾は height-1 へクランプ）
        assertEquals(4 * 8 + 4f, out[0], 0f)
        assertEquals(4 * 8 + 12f, out[1], 0f)
        assertEquals(4 * 8 + 20f, out[2], 0f)
        assertEquals(4 * 8 + 28f, out[3], 0f)
        assertEquals(12 * 8 + 4f, out[4], 0f)
        assertEquals(12 * 8 + 28f, out[7], 0f)
        // 3 行目は y = 20 → height-1 = 15 にクランプ
        assertEquals(15 * 8 + 4f, out[8], 0f)
    }

    @Test
    fun downscaleHonoursPixelStride() {
        // pixelStride 2（UV インターリーブ等）でも Y の位置だけを読む
        val width = 16
        val height = 16
        val rowStride = 32
        val bytes = ByteBuffer.allocate(rowStride * height)
        for (y in 0 until height) {
            for (x in 0 until width) {
                bytes.put(y * rowStride + x * 2, (x + y).toByte())
            }
        }
        // analysisSize(16, 16) は 3×3（下限 3）
        val out = FloatArray(9)
        assertTrue(VideoMotionEstimator.downscaleY(bytes, rowStride, 2, width, height, out))
        assertEquals(8f, out[0], 0f)   // (4, 4)
        assertEquals(16f, out[1], 0f)  // (12, 4)
        assertEquals(19f, out[2], 0f)  // (20→15, 4)
        assertEquals(16f, out[3], 0f)  // (4, 12)
        assertEquals(24f, out[4], 0f)  // (12, 12)
    }

    @Test
    fun downscaleReportsUnreadableBufferInsteadOfCrashing() {
        val bytes = ByteBuffer.allocate(8)
        val out = FloatArray(188 * 252)
        assertFalse(VideoMotionEstimator.downscaleY(bytes, 1536, 1, 1508, 2016, out))
        // 出力配列が解析サイズより小さい場合も false
        assertFalse(VideoMotionEstimator.downscaleY(ByteBuffer.allocate(1024), 64, 1, 64, 64, FloatArray(3)))
    }

    @Test
    fun displaySizeSwapsForQuarterTurnsOnly() {
        assertEquals(1508 to 2016, VideoMotionEstimator.displaySize(1508, 2016, 0))
        assertEquals(1508 to 2016, VideoMotionEstimator.displaySize(1508, 2016, 180))
        assertEquals(2016 to 1508, VideoMotionEstimator.displaySize(1508, 2016, 90))
        assertEquals(2016 to 1508, VideoMotionEstimator.displaySize(1508, 2016, 270))
        assertEquals(0 to 0, VideoMotionEstimator.displaySize(0, 0, 90))
    }

    @Test
    fun motionIsRotatedIntoDisplayOrientation() {
        val dx = 4f
        val dy = -3f
        assertEquals(4f to -3f, VideoMotionEstimator.rotateMotionToDisplay(dx, dy, 0))
        // 90° 時計回り: (x, y) → (-y, x)
        assertEquals(3f to 4f, VideoMotionEstimator.rotateMotionToDisplay(dx, dy, 90))
        assertEquals(-4f to 3f, VideoMotionEstimator.rotateMotionToDisplay(dx, dy, 180))
        assertEquals(-3f to -4f, VideoMotionEstimator.rotateMotionToDisplay(dx, dy, 270))
        // 360° は恒等
        assertEquals(4f to -3f, VideoMotionEstimator.rotateMotionToDisplay(dx, dy, 360))
    }

    @Test
    fun rotatedMotionHasSameMagnitude() {
        val original = hypot(4f, -3f)
        for (rotation in intArrayOf(0, 90, 180, 270)) {
            val (dx, dy) = VideoMotionEstimator.rotateMotionToDisplay(4f, -3f, rotation)
            assertEquals(original, hypot(dx, dy), 1e-5f)
        }
    }

    private fun hypot(x: Float, y: Float): Float = kotlin.math.sqrt(x * x + y * y)
}
