package dev.dpvr.g5.edit.stabilize

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.sin

/**
 * JVM テスト用の合成フレーム生成（設計 §6 P3「合成画像（チェッカー/テクスチャ）」）。
 *
 * 実動画の Y プレーンと同じ 8×8 間引き相当のサイズ（188×252）を使う。
 */
internal object SyntheticVideo {

    const val WIDTH = 188
    const val HEIGHT = 252

    /** 画像座標（Y 下向き）での見かけの動き。内容が `R(θ)(p - c) + c + d` へ移る。 */
    data class Pose(val dxPx: Float, val dyPx: Float, val rotDeg: Float) {
        companion object {
            val IDENTITY = Pose(0f, 0f, 0f)
        }
    }

    /** チェッカー（14px 升）＋複数周波数の正弦で勾配を全画面に散らしたテクスチャ。 */
    fun texture(width: Int = WIDTH, height: Int = HEIGHT): FloatArray {
        val out = FloatArray(width * height)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val fx = x.toDouble()
                val fy = y.toDouble()
                var v = 118.0
                v += 40.0 * sin(0.19 * fx + 0.11 * fy)
                v += 30.0 * cos(0.31 * fx - 0.23 * fy)
                v += 18.0 * sin(0.53 * fx + 0.41 * fy)
                v += if (((x / 14) + (y / 14)) % 2 == 0) 12.0 else -12.0
                out[y * width + x] = v.coerceIn(0.0, 255.0).toFloat()
            }
        }
        return out
    }

    /** [base] に [pose] を適用したフレーム（境界外は端値を複製）。 */
    fun warp(base: FloatArray, width: Int, height: Int, pose: Pose): FloatArray {
        val theta = Math.toRadians(pose.rotDeg.toDouble())
        val c = cos(theta)
        val s = sin(theta)
        val cx = (width - 1) * 0.5
        val cy = (height - 1) * 0.5
        val out = FloatArray(width * height)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val qx = x - cx - pose.dxPx
                val qy = y - cy - pose.dyPx
                val px = c * qx + s * qy + cx
                val py = -s * qx + c * qy + cy
                out[y * width + x] = sample(base, width, height, px, py)
            }
        }
        return out
    }

    /**
     * 60 フレームの合成ブレ軌道（設計 §6 P3）: 低周波パン＋高周波ジッタ振幅 8px / 3°。
     * ジッタ周期は 20〜23 フレーム（STANDARD の σ=10 より十分高周波）。
     */
    fun jitterTrajectory(frames: Int = 60): List<Pose> = (0 until frames).map { t ->
        val panX = 1.5 * t
        val panY = 0.8 * t
        val jitterX = 8.0 * sin(2.0 * PI * t / 20.0 + 0.7)
        val jitterY = 8.0 * sin(2.0 * PI * t / 23.0 + 2.1)
        val jitterRot = 3.0 * sin(2.0 * PI * t / 21.0 + 0.3)
        Pose((panX + jitterX).toFloat(), (panY + jitterY).toFloat(), jitterRot.toFloat())
    }

    /** 30fps の表示時刻列 [us]。 */
    fun frameTimes(frames: Int): LongArray = LongArray(frames) { it * 33_333L }

    private fun sample(img: FloatArray, width: Int, height: Int, x: Double, y: Double): Float {
        val cx = x.coerceIn(0.0, (width - 1).toDouble())
        val cy = y.coerceIn(0.0, (height - 1).toDouble())
        val x0 = floor(cx).toInt()
        val y0 = floor(cy).toInt()
        val x1 = min(x0 + 1, width - 1)
        val y1 = min(y0 + 1, height - 1)
        val fx = cx - x0
        val fy = cy - y0
        val v00 = img[y0 * width + x0]
        val v10 = img[y0 * width + x1]
        val v01 = img[y1 * width + x0]
        val v11 = img[y1 * width + x1]
        val top = v00 + (v10 - v00) * fx
        val bottom = v01 + (v11 - v01) * fx
        return (top + (bottom - top) * fy).toFloat()
    }
}
