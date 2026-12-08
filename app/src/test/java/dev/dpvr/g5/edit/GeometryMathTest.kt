package dev.dpvr.g5.edit

import org.junit.Assert.assertEquals
import org.junit.Test

class GeometryMathTest {

    @Test
    fun zeroAngleIsIdentity() {
        assertEquals(1.0f, GeometryMath.autoZoomForAngle(0f, 0.75f), 1e-6f)
        assertEquals(1.0f, GeometryMath.autoZoomForAngle(0f, 4f / 3f), 1e-6f)
    }

    @Test
    fun tenDegreesOnPortraitThreeByFourNeedsAbout1_216() {
        // 設計 §4.2.3 の例: 3000x4000 (a=0.75), θ=10° → s ≈ 1.216
        assertEquals(1.216f, GeometryMath.autoZoomForAngle(10f, 0.75f), 0.002f)
        // 横位置では 1/a が効くため同じ 10° でも拡大率が変わる
        assertEquals(1.216f, GeometryMath.autoZoomForAngle(10f, 4f / 3f), 0.002f)
    }

    @Test
    fun angleSignIsIgnoredAndZoomGrowsWithAngle() {
        val left = GeometryMath.autoZoomForAngle(-10f, 0.75f)
        val right = GeometryMath.autoZoomForAngle(10f, 0.75f)
        assertEquals(right, left, 1e-6f)
        val zoom45 = GeometryMath.autoZoomForAngle(45f, 0.75f)
        // 45°: cos + sin*4/3 = 0.7071 * (1 + 4/3)
        assertEquals(1.6499f, zoom45, 0.003f)
    }
}
