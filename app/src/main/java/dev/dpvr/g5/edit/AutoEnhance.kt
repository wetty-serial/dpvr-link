package dev.dpvr.g5.edit

/**
 * 解析結果から自動補正パラメータを決める（設計 §4.2.2）。Android 非依存の純 Kotlin。
 *
 * 出力はそのまま [PhotoEditParams] として編集画面・CPU/GPU 処理に渡せる。
 */
object AutoEnhance {

    fun suggest(analysis: PhotoAnalysis): PhotoEditParams = with(analysis) {
        val avg = (avgR + avgG + avgB) / 3f

        val brightness = ((128f - p50) / 140f).coerceIn(-0.35f, 0.45f)

        // 暗所持ち上げ（暗く眠い画像だけ）
        val shadows = if (p5 < 25f && p50 < 120f) {
            ((120f - p50) / 120f * 0.65f).coerceIn(0f, 0.65f)
        } else {
            0f
        }

        // 明部保護（白飛び気味の画像だけ）
        val highlights = if (p98 > 235f) {
            -((p98 - 235f) / 40f).coerceIn(0f, 0.5f)
        } else {
            0f
        }

        // 狭い階調レンジほど強く伸ばす
        val span = (p95 - p5).coerceAtLeast(30f)
        val contrast = ((200f - span) / 220f).coerceIn(0f, 0.55f)

        // 色かぶり（Gray World）。avgB < avgR の黄かぶりは寒色側へ、緑かぶりはマゼンタ側へ。
        val safeAvg = avg.coerceAtLeast(1f)
        val temperature = ((avgB - avgR) / safeAvg * 1.4f).coerceIn(-0.45f, 0.45f)
        val tint = ((avgG - (avgR + avgB) * 0.5f) / safeAvg * 1.8f).coerceIn(-0.35f, 0.35f)

        // ノイズが多いほどノイズ除去を強め、シャープは控えめに
        val denoise = ((noiseSigma - 4f) / 18f).coerceIn(0.15f, 0.70f)
        val sharpness = (0.55f - denoise * 0.35f).coerceIn(0.25f, 0.55f)

        PhotoEditParams(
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
}
