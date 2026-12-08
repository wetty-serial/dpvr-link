package dev.dpvr.g5.edit.stabilize

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.random.Random

/**
 * RANSAC による 2D 剛体（並進＋回転）推定と Procrustes による精密化（設計 §4.3.1-3）。
 *
 * Android API 非依存の純 Kotlin。座標系は画像座標（X 右・Y 下）で、
 * 回転は `R(θ) = [[cosθ, -sinθ], [sinθ, cosθ]]`（画面上で時計回りが正）。
 *
 * 出力 [FrameMotion] の並進は **フレーム中心の移動量**（設計の `q̄ - R p̄` を中心移動量へ換算済み）で、
 * [TrajectorySmoother] と [StabilizeNdcMatrix] はこの規約だけを使う。
 */
object RigidRansac {

    /** サンプリング回数。 */
    const val ITERATIONS = 60

    /** インライア判定距離 [px]。 */
    const val INLIER_THRESHOLD_PX = 2.0

    /** これ未満の点間距離を持つサンプルペアは使わない [px]（角度推定が不安定になるため）。 */
    const val MIN_PAIR_DISTANCE_PX = 10.0

    /** これ未満のインライア数は推定失敗として扱う。 */
    const val MIN_INLIERS = 6

    /** フレーム平均輝度がこれ未満（暗転）なら推定しない。 */
    const val DARK_MEAN_LUMA = 8.0f

    /** 異常ジャンプ判定（幅・高さに対する比率）。 */
    const val MAX_SHIFT_RATIO = 0.25f

    /** 異常ジャンプ判定（回転）。 */
    const val MAX_ROTATION_DEG = 15.0f

    /** 再現性のための固定シード。 */
    const val SEED = 42L

    /**
     * 1 フレームペアのカメラ運動。
     *
     * @param dxPx フレーム中心の X 移動量 [px]（画像座標、右が正）
     * @param dyPx フレーム中心の Y 移動量 [px]（画像座標、下が正）
     * @param dThetaRad フレームの回転量 [rad]（画面上で時計回りが正）
     * @param inlierCount 採用インライア数（0 はフォールバック）
     */
    data class FrameMotion(
        val dxPx: Float,
        val dyPx: Float,
        val dThetaRad: Float,
        val inlierCount: Int,
    ) {
        companion object {
            /** フォールバック値。 */
            val ZERO = FrameMotion(0f, 0f, 0f, 0)
        }
    }

    /**
     * 対応点ペア [flows] から剛体運動を推定する。
     *
     * 暗転（平均輝度 < [DARK_MEAN_LUMA]）・インライア不足・異常ジャンプのときは
     * 例外を投げず [FrameMotion.ZERO] を返す。
     */
    fun estimate(
        flows: List<OpticalFlowLk.Flow>,
        width: Int,
        height: Int,
        meanLuma: Float,
    ): FrameMotion {
        if (width <= 0 || height <= 0) return FrameMotion.ZERO
        if (meanLuma.isNaN() || meanLuma < DARK_MEAN_LUMA) return FrameMotion.ZERO
        val points = flows.filter {
            it.px.isFinite() && it.py.isFinite() && it.qx.isFinite() && it.qy.isFinite()
        }
        if (points.size < MIN_INLIERS) return FrameMotion.ZERO

        val model = ransac(points) ?: return FrameMotion.ZERO
        val inliers = points.filter { residual(it, model) < INLIER_THRESHOLD_PX }
        if (inliers.size < MIN_INLIERS) return FrameMotion.ZERO
        val refined = procrustes(inliers) ?: return FrameMotion.ZERO

        val theta = atan2(refined.sin, refined.cos)
        if (abs(Math.toDegrees(theta)) > MAX_ROTATION_DEG) return FrameMotion.ZERO

        val cx = width * 0.5
        val cy = height * 0.5
        // 中心移動量 = (R c + t) - c
        val centerX = refined.cos * cx - refined.sin * cy + refined.tx - cx
        val centerY = refined.sin * cx + refined.cos * cy + refined.ty - cy
        // 異常ジャンプ判定は左上原点の並進 (tx, ty) ではなく「フレーム中心の移動量」で行う。
        // 回転を伴うと tx/ty は中心が動いていなくても大きく動くため、tx 基準では正常な回転を誤棄却する。
        if (abs(centerX) > MAX_SHIFT_RATIO * width || abs(centerY) > MAX_SHIFT_RATIO * height) {
            return FrameMotion.ZERO
        }

        val count = points.count { residual(it, refined) < INLIER_THRESHOLD_PX }
        return FrameMotion(centerX.toFloat(), centerY.toFloat(), theta.toFloat(), count)
    }

    /**
     * 2 フレームのグレイスケール画像から 1 ペア分の運動を推定する
     * （特徴点選択 → LK 追跡 → RANSAC）。Pass 1 の 1 フレーム分の処理。
     */
    fun estimateMotion(
        previous: FloatArray,
        current: FloatArray,
        width: Int,
        height: Int,
    ): FrameMotion {
        val meanLuma = 0.5f * (meanLuma(previous) + meanLuma(current))
        val features = OpticalFlowLk.selectFeatures(previous, width, height)
        if (features.isEmpty()) return FrameMotion.ZERO
        val flows = OpticalFlowLk.track(previous, current, width, height, features)
        return estimate(flows, width, height, meanLuma)
    }

    /** [gray] の平均輝度（値域 0..255 想定）。 */
    fun meanLuma(gray: FloatArray): Float {
        if (gray.isEmpty()) return 0f
        var sum = 0.0
        for (v in gray) sum += v
        return (sum / gray.size).toFloat()
    }

    // ---------------------------------------------------------------- internals

    private class Model(val cos: Double, val sin: Double, val tx: Double, val ty: Double)

    private fun ransac(points: List<OpticalFlowLk.Flow>): Model? {
        val rnd = Random(SEED)
        val n = points.size
        var best: Model? = null
        var bestCount = 0
        var sampled = 0
        var guard = 0
        while (sampled < ITERATIONS && guard < ITERATIONS * 8) {
            guard++
            val i = rnd.nextInt(n)
            val j = rnd.nextInt(n)
            if (i == j) continue
            val a = points[i]
            val b = points[j]
            if (hypot((b.px - a.px).toDouble(), (b.py - a.py).toDouble()) < MIN_PAIR_DISTANCE_PX) continue
            sampled++

            val theta = atan2((b.qy - a.qy).toDouble(), (b.qx - a.qx).toDouble()) -
                atan2((b.py - a.py).toDouble(), (b.px - a.px).toDouble())
            val cosT = cos(theta)
            val sinT = sin(theta)
            val pmx = 0.5 * (a.px + b.px)
            val pmy = 0.5 * (a.py + b.py)
            val qmx = 0.5 * (a.qx + b.qx)
            val qmy = 0.5 * (a.qy + b.qy)
            val model = Model(cosT, sinT, qmx - (cosT * pmx - sinT * pmy), qmy - (sinT * pmx + cosT * pmy))

            var count = 0
            for (p in points) {
                if (residual(p, model) < INLIER_THRESHOLD_PX) count++
            }
            if (count > bestCount) {
                bestCount = count
                best = model
            }
        }
        return best
    }

    private fun procrustes(inliers: List<OpticalFlowLk.Flow>): Model? {
        if (inliers.isEmpty()) return null
        var pmx = 0.0
        var pmy = 0.0
        var qmx = 0.0
        var qmy = 0.0
        for (p in inliers) {
            pmx += p.px
            pmy += p.py
            qmx += p.qx
            qmy += p.qy
        }
        val n = inliers.size.toDouble()
        pmx /= n
        pmy /= n
        qmx /= n
        qmy /= n

        var num = 0.0
        var den = 0.0
        for (p in inliers) {
            val pxx = p.px - pmx
            val pyy = p.py - pmy
            val qxx = p.qx - qmx
            val qyy = p.qy - qmy
            num += pxx * qyy - pyy * qxx
            den += pxx * qxx + pyy * qyy
        }
        if (num == 0.0 && den == 0.0) return null
        val theta = atan2(num, den)
        val cosT = cos(theta)
        val sinT = sin(theta)
        return Model(cosT, sinT, qmx - (cosT * pmx - sinT * pmy), qmy - (sinT * pmx + cosT * pmy))
    }

    private fun residual(p: OpticalFlowLk.Flow, m: Model): Double {
        val ex = m.cos * p.px - m.sin * p.py + m.tx - p.qx
        val ey = m.sin * p.px + m.cos * p.py + m.ty - p.qy
        return hypot(ex, ey)
    }
}
