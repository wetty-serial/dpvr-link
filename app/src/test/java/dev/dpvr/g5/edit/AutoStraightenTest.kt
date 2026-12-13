package dev.dpvr.g5.edit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/** [AutoStraighten.estimateAngle] の合成画像テスト。 */
class AutoStraightenTest {

    /** 指定角度に回した正弦格子（縞の方向 = 角度）。 */
    private fun grating(width: Int, height: Int, degrees: Double): FloatArray {
        val a = Math.toRadians(degrees)
        val c = cos(a)
        val s = sin(a)
        val gray = FloatArray(width * height)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val v = -x * s + y * c
                gray[y * width + x] = (128.0 + 100.0 * cos(2.0 * PI * v / 24.0)).toFloat()
            }
        }
        return gray
    }

    @Test
    fun fiveDegreeLinesReturnFiveDegrees() {
        val angle = AutoStraighten.estimateAngle(grating(256, 256, 5.0), 256, 256)
        assertNotNull(angle)
        assertEquals(5.0, angle!!.toDouble(), 0.75)
    }

    @Test
    fun randomNoiseReturnsNull() {
        val r = Random(7)
        val gray = FloatArray(256 * 256) { r.nextFloat() * 255f }
        assertNull(AutoStraighten.estimateAngle(gray, 256, 256))
    }

    @Test
    fun axisAlignedLinesReturnNull() {
        assertNull(AutoStraighten.estimateAngle(grating(256, 256, 0.0), 256, 256))
    }
}
