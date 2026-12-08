package dev.dpvr.g5.edit

/**
 * 解析結果から自動補正パラメータを決める（設計 §4.2.2）。Android 非依存の純 Kotlin。
 *
 * 出力はそのまま [PhotoEditParams] として編集画面・CPU/GPU 処理に渡せる。
 */
object AutoEnhance {

    fun suggest(analysis: PhotoAnalysis): PhotoEditParams {
        val p5 = analysis.p5
        val p50 = analysis.p50
        val p95 = analysis.p95
        val p98 = analysis.p98
        val avgR = analysis.avgR
        val avgG = analysis.avgG
        val avgB = analysis.avgB
        val avg = (avgR + avgG + avgB) / 3f

        val brightness = clamp((128f - p50) / 140f, -0.35f, 0.45f)

        // 暗所持ち上げ（暗く眠い画像だけ）
        val shadows = if (p5 < 25f && p50 < 120f) {
            clamp((120f - p50) / 120f * 0.65f, 0f, 0.65f)
        } else {
            0f
        }

        // 明部保護（白飛び気味の画像だけ）
        val highlights = if (p98 > 235f) {
            -clamp((p98 - 235f) / 40f, 0f, 0.5f)
        } else {
            0f
        }

        // 狭い階調レンジほど強く伸ばす
        val span = (p95 - p5).coerceAtLeast(30f)
        val contrast = clamp((200f - span) / 220f, 0f, 0.55f)

        // 色かぶり（Gray World）。avgB < avgR の黄かぶりは寒色側へ、緑かぶりはマゼンタ側へ。
        val safeAvg = if (avg > 1f) avg else 1f
        val temperature = clamp((avgB - avgR) / safeAvg * 1.4f, -0.45f, 0.45f)
        val tint = clamp((avgG - (avgR + avgB) * 0.5f) / safeAvg * 1.8f, -0.35f, 0.35f)

        // ノイズが多いほどノイズ除去を強め、シャープは控えめに
        val sigma = analysis.noiseSigma
        val denoise = clamp((sigma - 4f) / 18f, 0.15f, 0.70f)
        val sharpness = clamp(0.55f - denoise * 0.35f, 0.25f, 0.55f)

        return PhotoEditParams(
            brightness = brightness,
            contrast = contrast,
            saturation = 0.15f,
            temperature = temperature,
            tint = tint,
            shadows = shadows,
            highlights = highlights,
            sharpness = sharpness,
            denoise = denoise,
        )
    }

    private fun clamp(v: Float, lo: Float, hi: Float): Float = v.coerceIn(lo, hi)
}
