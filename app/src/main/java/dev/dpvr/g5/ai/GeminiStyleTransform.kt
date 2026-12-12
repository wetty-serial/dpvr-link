package dev.dpvr.g5.ai

import androidx.annotation.StringRes
import dev.dpvr.g5.R
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Gemini スタイル変換のプリセット（設計書 §5.4）。
 * ラベルは strings.xml（漢語名詞・短文）、API へ送るスタイル指示は [promptDirective] に持つ。
 */
enum class GeminiStylePreset(
    @StringRes val labelRes: Int,
    val promptDirective: String,
) {
    ANIME(
        labelRes = R.string.style_preset_anime,
        promptDirective = "Japanese anime illustration with clean line art, cel shading, and vibrant anime color palette",
    ),
    WATERCOLOR(
        labelRes = R.string.style_preset_watercolor,
        promptDirective = "Soft hand-painted watercolor illustration with delicate washes, pigment bleeding, and textured paper grain",
    ),
    OIL_PAINTING(
        labelRes = R.string.style_preset_oil_painting,
        promptDirective = "Classic oil painting on canvas with rich brushwork, impasto texture, and expressive lighting",
    ),
    SKETCH(
        labelRes = R.string.style_preset_sketch,
        promptDirective = "Detailed hand-drawn pencil and ink sketch on paper with fine hatching and natural shading",
    ),
    THREE_D(
        labelRes = R.string.style_preset_3d,
        promptDirective = "Stylized 3D CGI render with smooth volumetric lighting, soft shadows, and tactile materials",
    ),
    FILM(
        labelRes = R.string.style_preset_film,
        promptDirective = "35mm analog film photograph with subtle halation, organic film grain, and warm nostalgic tones",
    ),
    PIXEL(
        labelRes = R.string.style_preset_pixel,
        promptDirective = "Crisp retro pixel art with a cohesive limited color palette and clean pixel clusters",
    ),
    CYBERPUNK(
        labelRes = R.string.style_preset_cyberpunk,
        promptDirective = "Cyberpunk aesthetic with neon cyan and magenta accents, moody night atmosphere, and high-contrast reflections",
    ),
}

/**
 * Gemini スタイル変換の純粋ロジック（プロンプト組み立て・縮小判断・出力拡張子）。
 * Android 依存を持たず JVM 単体テストで検証できる。
 */
object GeminiStyleTransform {
    /**
     * inline_data のリクエスト上限（約 20MB）に対し、Base64 膨張（約 4/3 倍）と JSON オーバーヘッドを見込んだ
     * 生バイト閾値（12 MiB）。通常の 3000x4000 JPEG（数 MB）はそのまま無変換で送信する。
     */
    const val MAX_INLINE_IMAGE_BYTES: Int = 12 * 1024 * 1024

    /** 上限超過時の縮小先長辺（px）。 */
    const val MAX_DOWNSCALE_LONGEST_SIDE: Int = 2048

    /** 構図・被写体・色調の骨格を保つ固定の前置き。 */
    const val PROMPT_PREFIX: String =
        "Transform this photo into the requested visual style while preserving the original composition, subjects, poses, and overall color structure. Return the transformed image."

    /**
     * プリセットと自由入力から API へ送るプロンプトを組み立てる。
     * どちらも未指定（空）の場合は null を返す。
     */
    fun buildPrompt(preset: GeminiStylePreset?, customPrompt: String): String? {
        val trimmedCustom = customPrompt.trim()
        if (preset == null && trimmedCustom.isEmpty()) return null
        return buildString {
            append(PROMPT_PREFIX)
            if (preset != null) {
                append("\nStyle: ")
                append(preset.promptDirective)
                append('.')
            }
            if (trimmedCustom.isNotEmpty()) {
                append(if (preset == null) "\nStyle: " else "\nAdditional instruction: ")
                append(trimmedCustom)
            }
        }
    }

    /** 入力画像の生バイト数が inline_data 送信前に縮小を要するか。 */
    fun shouldDownscale(byteSize: Long, maxBytes: Int = MAX_INLINE_IMAGE_BYTES): Boolean =
        byteSize > maxBytes.toLong()

    /**
     * 長辺が [maxLongestSide] 以内に収まる縮小先サイズを計算する。
     * 既に収まっている場合は元のサイズをそのまま返す。
     */
    fun computeDownscaleDimensions(
        width: Int,
        height: Int,
        maxLongestSide: Int = MAX_DOWNSCALE_LONGEST_SIDE,
    ): Pair<Int, Int> {
        require(width > 0 && height > 0) { "dimensions must be positive: ${width}x${height}" }
        require(maxLongestSide > 0) { "maxLongestSide must be positive: $maxLongestSide" }
        val longest = max(width, height)
        if (longest <= maxLongestSide) return width to height
        val scale = maxLongestSide.toDouble() / longest.toDouble()
        val newW = (width * scale).roundToInt().coerceAtLeast(1)
        val newH = (height * scale).roundToInt().coerceAtLeast(1)
        return newW to newH
    }

    /** BitmapFactory.Options.inSampleSize 用の 2 の冪乗サンプル比を計算する。 */
    fun computeInSampleSize(
        width: Int,
        height: Int,
        maxLongestSide: Int = MAX_DOWNSCALE_LONGEST_SIDE,
    ): Int {
        if (width <= 0 || height <= 0 || maxLongestSide <= 0) return 1
        var sample = 1
        val longest = max(width, height)
        while (longest / (sample * 2) >= maxLongestSide) {
            sample *= 2
        }
        return sample
    }

    /** 応答画像の MIME タイプから保存用拡張子を決める。 */
    fun extensionForMimeType(mimeType: String): String = when (mimeType.lowercase().substringBefore(';').trim()) {
        "image/png" -> "png"
        "image/webp" -> "webp"
        else -> "jpg"
    }

    /** 入力ファイル拡張子から送信 MIME タイプを決める。 */
    fun mimeTypeForExtension(extension: String): String = when (extension.lowercase().trimStart('.')) {
        "png" -> "image/png"
        "webp" -> "image/webp"
        else -> "image/jpeg"
    }
}
