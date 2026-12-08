package dev.dpvr.g5.edit.stabilize

import dev.dpvr.g5.edit.GeometryMath
import kotlin.math.cos
import kotlin.math.sin

/**
 * NDC 補間行列の純行列計算部（設計 §4.3.2）。Android API 非依存。
 *
 * Media3 1.9.2 の `MatrixTransformation.getMatrix(presentationTimeUs)` は
 * OpenGL NDC（`[-1, +1] × [-1, +1]`、中央原点・Y 上向き）で動くため、ここでは
 * `android.graphics.Matrix` を一切使わず 3×3 行リストの FloatArray（行優先）を返す。
 * Pass 2 側（P4）はこの行列を `android.graphics.Matrix#setValues` に流し込むだけの薄いラッパにする。
 *
 * 行列の適用順序（設計 §4.3.2 の postXxx 呼び出し順 = 点に適用される順）:
 * ```
 * 1. postScale(ar, 1)            正方形空間へ
 * 2. postRotate(-totalRotDeg)    OpenGL 反時計回り補正
 * 3. postScale(1/ar, 1)         元アスペクトへ戻す
 * 4. postScale(totalZoom)       黒縁隠し拡大
 * 5. postTranslate(txNdc, tyNdc) 並進補正（拡大の影響を受けない）
 * ```
 */
class StabilizeNdcMatrix(
    /** [TrajectorySmoother] の出力（[FrameTransform.ptsUs] 昇順）。 */
    frameTransforms: List<FrameTransform>,
    /** 入力フレーム幅 [px]（`configure(inputWidth, ...)` と同値）。 */
    private val widthPx: Int,
    /** 入力フレーム高さ [px]。 */
    private val heightPx: Int,
    /** [TrajectorySmoother] が確定したズーム。 */
    zoom: Float,
    /** ユーザーの水平角補正 [度]（自動ズームにも使う）。 */
    private val userLevelDegrees: Float = 0f,
    /**
     * 90° 単位以外のユーザー回転 [度]。設計 §4.3.2 の推奨どおり、90°/270° は
     * `ScaleAndRotateTransformation` を別 Effect として積む前提で通常は 0。
     */
    private val userRotate90Deg: Float = 0f,
) {
    private val frames: List<FrameTransform> = frameTransforms
    private val pts: LongArray = LongArray(frameTransforms.size) { frameTransforms[it].ptsUs }

    init {
        require(widthPx > 0 && heightPx > 0) { "invalid size: ${widthPx}x$heightPx" }
        require(zoom > 0f && zoom.isFinite()) { "invalid zoom: $zoom" }
        for (i in 1 until pts.size) {
            require(pts[i] >= pts[i - 1]) { "frameTransforms must be sorted by ptsUs" }
        }
    }

    /** 入力アスペクト比（w / h）。 */
    val aspectRatio: Float = widthPx.toFloat() / heightPx.toFloat()

    /** ズーム込みの実際の拡大率（`zoom * autoZoomForAngle`）。 */
    val totalZoom: Float = zoom * GeometryMath.autoZoomForAngle(userLevelDegrees, aspectRatio)

    /** [ptsUs] 時点の補正量（隣接 2 フレームを二分探索して線形補間、範囲外は端でクランプ）。 */
    fun transformAt(ptsUs: Long): FrameTransform {
        if (frames.isEmpty()) return FrameTransform(ptsUs, 0f, 0f, 0f)
        if (ptsUs <= pts.first()) return withPts(frames.first(), ptsUs)
        if (ptsUs >= pts.last()) return withPts(frames.last(), ptsUs)
        val i = binarySearch(ptsUs)
        val a = frames[i]
        val b = frames[i + 1]
        val span = (b.ptsUs - a.ptsUs).toFloat()
        val f = if (span <= 0f) 0f else (ptsUs - a.ptsUs).toFloat() / span
        return FrameTransform(
            ptsUs = ptsUs,
            dxPx = a.dxPx + (b.dxPx - a.dxPx) * f,
            dyPx = a.dyPx + (b.dyPx - a.dyPx) * f,
            rotDeg = a.rotDeg + (b.rotDeg - a.rotDeg) * f,
        )
    }

    /** [ptsUs] 時点の NDC 行列（3×3 行優先、`x' = m0*x + m1*y + m2`）。 */
    fun matrixAt(ptsUs: Long): FloatArray {
        val t = transformAt(ptsUs)
        val txNdc = 2f * t.dxPx / widthPx
        val tyNdc = -2f * t.dyPx / heightPx // 画像座標 Y 下向き → NDC Y 上向き
        val totalRotDeg = t.rotDeg + userLevelDegrees + userRotate90Deg
        val ar = aspectRatio

        var m = IDENTITY.copyOf()
        m = post(m, scale(ar, 1f))
        m = post(m, rotateDegrees(-totalRotDeg))
        m = post(m, scale(1f / ar, 1f))
        m = post(m, scale(totalZoom, totalZoom))
        m = post(m, translate(txNdc, tyNdc))
        return m
    }

    private fun withPts(t: FrameTransform, ptsUs: Long) = t.copy(ptsUs = ptsUs)

    /** 最後の `pts[i] <= target` となる i を返す（`0 <= i < size - 1` を保証）。 */
    private fun binarySearch(target: Long): Int {
        var lo = 0
        var hi = pts.size - 1
        while (hi - lo > 1) {
            val mid = (lo + hi) ushr 1
            if (pts[mid] <= target) lo = mid else hi = mid
        }
        return lo
    }

    companion object {
        /** 3×3 行優先の単位行列。 */
        val IDENTITY = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)

        /** `a * b`（`a` を後に適用、`android.graphics.Matrix#postConcat` と同じ向き）。 */
        fun multiply(a: FloatArray, b: FloatArray): FloatArray {
            val r = FloatArray(9)
            for (row in 0..2) {
                for (col in 0..2) {
                    var s = 0f
                    for (k in 0..2) s += a[row * 3 + k] * b[k * 3 + col]
                    r[row * 3 + col] = s
                }
            }
            return r
        }

        /** `android.graphics.Matrix#postConcat` 相当（`m' = a * m`）。 */
        fun post(m: FloatArray, a: FloatArray): FloatArray = multiply(a, m)

        /** 2D 拡大行列。 */
        fun scale(sx: Float, sy: Float): FloatArray =
            floatArrayOf(sx, 0f, 0f, 0f, sy, 0f, 0f, 0f, 1f)

        /** 2D 並進行列。 */
        fun translate(tx: Float, ty: Float): FloatArray =
            floatArrayOf(1f, 0f, tx, 0f, 1f, ty, 0f, 0f, 1f)

        /** `android.graphics.Matrix#postRotate` と同じ行優先の回転行列（度、反時計回り）。 */
        fun rotateDegrees(degrees: Float): FloatArray {
            val r = Math.toRadians(degrees.toDouble())
            val c = cos(r).toFloat()
            val s = sin(r).toFloat()
            return floatArrayOf(c, -s, 0f, s, c, 0f, 0f, 0f, 1f)
        }

        /** 行列 [m] を点 (`x`,`y`) に適用する。 */
        fun mapPoint(m: FloatArray, x: Float, y: Float): FloatArray {
            require(m.size >= 9)
            return floatArrayOf(
                m[0] * x + m[1] * y + m[2],
                m[3] * x + m[4] * y + m[5],
            )
        }
    }
}
