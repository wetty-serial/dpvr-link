package dev.dpvr.g5.edit

/**
 * 動画書出で Media3 Effect に渡す値を組み立てる純関数（JVM テスト対象）。
 *
 * 値域・符号の取り違えは 100% クラッシュまたは向き反転になるため、Effect を組む側から分離して
 * 単体テストで固定する（review v1.2 P0-05 / P1-31）。
 */
object VideoEffectMath {

    /** コントラスト 1.0 差あたりの Media3 `Contrast` 換算量。 */
    const val CONTRAST_GAIN = 0.6f

    /**
     * Media3 `Contrast(float)` に渡す値（`[-1, 1]`、`0` が無変化）。
     *
     * `Contrast` の引数は「1.0 からの差分」で、`1.0` を渡すと `IllegalArgumentException` になる。
     * フィルタは差分へ加算する（`VIVID +0.10`、`CINEMA +0.05`）。
     */
    fun contrast(request: VideoEditRequest): Float {
        var value = if (request.contrast.isFinite()) request.contrast * CONTRAST_GAIN else 0f
        when (request.filter) {
            VideoFilter.VIVID -> value += 0.10f
            VideoFilter.CINEMA -> value += 0.05f
            else -> Unit
        }
        return value.coerceIn(-1f, 1f)
    }

    /**
     * Compose の `rotationZ`（時計回り）で表した 90° 単位の回転 [rotate90] を、
     * Media3 `ScaleAndRotateTransformation.setRotationDegrees`（反時計回り）の角度へ変換する。
     */
    fun exportRotationDegrees(rotate90: Int): Float =
        ((360 - VideoEditRequest.normalizeRotation(rotate90)) % 360).toFloat()
}
