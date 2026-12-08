package dev.dpvr.g5.edit.stabilize

import android.graphics.Matrix
import androidx.media3.common.util.Size
import androidx.media3.effect.MatrixTransformation

/**
 * [StabilizeNdcMatrix]（P3・純行列計算）を Media3 の Effect に包む薄いラッパ（設計 §4.3.2）。
 *
 * Media3 は各フレームを NDC でこの行列で変換する。[StabilizeNdcMatrix] は
 * `android.graphics.Matrix#setValues` と同順（3×3 行優先）を返すので `setValues` へそのまま流せる。
 *
 * 入力サイズは `configure(inputWidth, inputHeight)` で受け取った実寸を使う（デコーダの
 * crop/padding 差があっても NDC の尺度がずれない）。`presentationTimeUs` は Media3 が
 * トリム開始を 0 とした相対時刻で渡すため（`ExoAssetLoaderVideoRenderer` が
 * `decoderOutputBufferInfo.presentationTimeUs - streamStartPositionUs` を渡す）、
 * [StabilizationTrack] のキー（Pass 1 の `pts - trimStartUs`）とそのまま突き合わせられる。
 */
class StabilizeMatrixEffect(
    /** Pass 1 の結果（[VideoMotionEstimator.analyze] の `track`）。 */
    private val track: StabilizationTrack,
    /** ユーザーの水平補正 [度]。自動ズームもここから計算される。 */
    private val userLevelDegrees: Float = 0f,
) : MatrixTransformation {

    @Volatile
    private var ndc: StabilizeNdcMatrix? = null

    override fun configure(inputWidth: Int, inputHeight: Int): Size {
        ndc = if (inputWidth > 0 && inputHeight > 0) {
            StabilizeNdcMatrix(
                frameTransforms = track.frameTransforms,
                widthPx = inputWidth,
                heightPx = inputHeight,
                zoom = track.zoom,
                userLevelDegrees = userLevelDegrees,
            )
        } else {
            null
        }
        // ブレ補正は寸法を変えない（拡大は黒縁隠しのみで、入力サイズは維持する）。
        return Size(inputWidth, inputHeight)
    }

    override fun getMatrix(presentationTimeUs: Long): Matrix {
        val matrix = Matrix()
        val source = ndc ?: return matrix
        matrix.setValues(source.matrixAt(presentationTimeUs.coerceAtLeast(0L)))
        return matrix
    }
}
