package dev.dpvr.g5.edit

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

/**
 * 幾何計算（設計 §4.2.3）。Android 非依存の純 Kotlin。
 */
object GeometryMath {

    /**
     * 水平補正 [levelDegrees] 度・アスペクト比 [aspectRatio] (= w / h) のとき、
     * 回転後に黒縁が出ない最小の拡大率。
     *
     * `s(θ, a) = cosθ + sinθ * max(a, 1/a)`
     * プレビュー（graphicsLayer）と書出（Matrix）の両方がこの単一関数を使う。
     */
    fun autoZoomForAngle(levelDegrees: Float, aspectRatio: Float): Float {
        require(aspectRatio > 0f) { "aspectRatio must be > 0: $aspectRatio" }
        val theta = Math.toRadians(abs(levelDegrees).toDouble())
        val a = aspectRatio.toDouble()
        val s = cos(theta) + sin(theta) * max(a, 1.0 / a)
        return s.toFloat()
    }
}
