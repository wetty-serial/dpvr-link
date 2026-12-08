package dev.dpvr.g5.edit.stabilize

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.tanh

/** 1 フレーム分の補正量（[StabilizeNdcMatrix] の入力、[TrajectorySmoother] の出力）。 */
data class FrameTransform(
    val ptsUs: Long,
    val dxPx: Float,
    val dyPx: Float,
    val rotDeg: Float,
)

/** Pass 1 の出力（補正量列＋確定ズーム）。 */
data class StabilizationTrack(
    val frameTransforms: List<FrameTransform>,
    val zoom: Float,
)

/**
 * 軌道平滑化・tanh ソフトクランプ・必要ズーム計算（設計 §4.3.1-4）。
 *
 * Android API 非依存の純 Kotlin。[RigidRansac.FrameMotion]（フレーム中心の移動量）を
 * 積分した軌道をガウス窓で平滑化し、補正量を滑らかにクランプして
 * [StabilizeNdcMatrix] に渡す [StabilizationTrack] を組み立てる。
 */
object TrajectorySmoother {

    /** 必要ズームの上限（設計 §4.3.1-4）。 */
    const val MAX_ZOOM = 1.30f

    /** 補正強度プリセット（設計 §4.3.1-4 の数値）。 */
    enum class Preset(
        /** ガウス窓 σ [フレーム]。 */
        val sigmaFrames: Int,
        /** ガウス窓の半径 [フレーム]。 */
        val radiusFrames: Int,
        /** 片側あたりの最大並進補正（フレーム幅・高さに対する比率）。 */
        val maxShiftRatio: Float,
        /** 最大回転補正 [度]。 */
        val maxRotDeg: Float,
        /** 最小ズーム。 */
        val minZoom: Float,
    ) {
        STANDARD(
            sigmaFrames = 10,
            radiusFrames = 30,
            maxShiftRatio = 0.05f,
            maxRotDeg = 3.5f,
            minZoom = 1.12f,
        ),
        STRONG(
            sigmaFrames = 20,
            radiusFrames = 60,
            maxShiftRatio = 0.08f,
            maxRotDeg = 6.0f,
            minZoom = 1.22f,
        ),
    }

    /**
     * 1 フレームあたりの運動列（[motions] は前フレームからの中心移動量、先頭は通常 0）から
     * 補正量とズームを計算する。
     *
     * @param ptsUs 各フレームの表示時刻 [us]（昇順・[motions] と同数）
     */
    fun buildTrack(
        motions: List<RigidRansac.FrameMotion>,
        ptsUs: LongArray,
        width: Int,
        height: Int,
        preset: Preset,
    ): StabilizationTrack {
        require(width > 0 && height > 0) { "invalid size: ${width}x$height" }
        require(ptsUs.size == motions.size) { "ptsUs ${ptsUs.size} != motions ${motions.size}" }
        if (motions.isEmpty()) return StabilizationTrack(emptyList(), preset.minZoom)

        val n = motions.size
        // 1. 累積軌道（設計: X_t = Σ Δx_k）
        val rawX = DoubleArray(n)
        val rawY = DoubleArray(n)
        val rawTheta = DoubleArray(n)
        var ax = 0.0
        var ay = 0.0
        var ath = 0.0
        for (i in 0 until n) {
            ax += motions[i].dxPx
            ay += motions[i].dyPx
            // 軌道・上限はすべて度で扱う（FrameMotion は rad）
            ath += Math.toDegrees(motions[i].dThetaRad.toDouble())
            rawX[i] = ax
            rawY[i] = ay
            rawTheta[i] = ath
        }

        // 2. ガウス窓平滑化
        val weights = gaussianWeights(preset.sigmaFrames.toDouble(), preset.radiusFrames)
        val smoothX = smooth(rawX, weights, preset.radiusFrames)
        val smoothY = smooth(rawY, weights, preset.radiusFrames)
        val smoothTheta = smooth(rawTheta, weights, preset.radiusFrames)

        // 3. tanh ソフトクランプで端が切れない範囲に収める
        val maxShiftX = (preset.maxShiftRatio * width).toDouble()
        val maxShiftY = (preset.maxShiftRatio * height).toDouble()
        val maxRot = preset.maxRotDeg.toDouble()
        val corrX = DoubleArray(n) { clampTanh(smoothX[it] - rawX[it], maxShiftX) }
        val corrY = DoubleArray(n) { clampTanh(smoothY[it] - rawY[it], maxShiftY) }
        val corrTheta = DoubleArray(n) { clampTanh(smoothTheta[it] - rawTheta[it], maxRot) }

        // 4. 四隅が画面内に収まる必要ズーム
        var required = 1.0
        for (i in 0 until n) {
            val rz = requiredZoom(corrX[i], corrY[i], Math.toRadians(corrTheta[i]), width, height)
            if (rz > required) required = rz
        }
        val zoom = max(preset.minZoom.toDouble(), required)
            .coerceAtMost(MAX_ZOOM.toDouble())
            .toFloat()

        val transforms = ArrayList<FrameTransform>(n)
        for (i in 0 until n) {
            transforms += FrameTransform(
                ptsUs = ptsUs[i],
                dxPx = corrX[i].toFloat(),
                dyPx = corrY[i].toFloat(),
                rotDeg = corrTheta[i].toFloat(),
            )
        }
        return StabilizationTrack(transforms, zoom)
    }

    /**
     * [corrX],[corrY]（中心移動量 [px]）と [thetaRad] の補正を掛けたとき、
     * 四隅がフレーム内に残る最小拡大率。1.0 以上。
     */
    fun requiredZoom(corrX: Double, corrY: Double, thetaRad: Double, width: Int, height: Int): Double {
        val hw = width * 0.5
        val hh = height * 0.5
        val c = cos(thetaRad)
        val s = sin(thetaRad)
        var need = 1.0
        for (qx in doubleArrayOf(-hw, hw)) {
            for (qy in doubleArrayOf(-hh, hh)) {
                val ux = qx - corrX
                val uy = qy - corrY
                // 表示座標 → ソース座標（逆回転）
                val px = c * ux + s * uy
                val py = -s * ux + c * uy
                need = max(need, max(abs(px) / hw, abs(py) / hh))
            }
        }
        return need
    }

    /** `M * tanh(c / M)`。[max] が 0 以下なら 0。 */
    fun clampTanh(c: Double, max: Double): Double = if (max <= 0.0) 0.0 else max * tanh(c / max)

    private fun gaussianWeights(sigma: Double, radius: Int): DoubleArray {
        val w = DoubleArray(2 * radius + 1)
        for (k in -radius..radius) {
            val z = k / sigma
            w[k + radius] = exp(-0.5 * z * z)
        }
        return w
    }

    private fun smooth(raw: DoubleArray, weights: DoubleArray, radius: Int): DoubleArray {
        val n = raw.size
        val out = DoubleArray(n)
        for (i in 0 until n) {
            var sum = 0.0
            var wsum = 0.0
            val from = max(0, i - radius)
            val to = minOf(n - 1, i + radius)
            for (j in from..to) {
                val w = weights[j - i + radius]
                sum += raw[j] * w
                wsum += w
            }
            out[i] = if (wsum > 0.0) sum / wsum else raw[i]
        }
        return out
    }
}
