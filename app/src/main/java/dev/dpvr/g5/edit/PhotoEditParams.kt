package dev.dpvr.g5.edit

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** 写真フィルタのプリセット（設計 §4.2.1）。[PhotoEditParams.filter] と組み合わせて使う。 */
@Serializable
enum class FilterPreset { NONE, VIVID, NATURAL, WARM, COOL, CINEMA, MONO, HIGH_CONTRAST }

/** 正規化した切抜矩形。0..1 の割合で、左上が (0,0)。 */
@Serializable
data class CropRect(
    val left: Float = 0f,
    val top: Float = 0f,
    val right: Float = 1f,
    val bottom: Float = 1f,
) {
    fun isFull(): Boolean = left <= 0.001f && top <= 0.001f && right >= 0.999f && bottom >= 0.999f
}

/**
 * 写真編集の全パラメータ（設計 §4.2.1）。
 *
 * 色調系（brightness .. denoise）は [CpuPhotoProcessor] / AGSL シェーダが担当し、
 * 幾何系（rotate90, flipH, levelDegrees, crop）は書出時の Matrix 変換が担当する。
 */
@Serializable
data class PhotoEditParams(
    val brightness: Float = 0f,      // -1.0 .. +1.0（露出オフセット ±0.35 相当）
    val contrast: Float = 0f,        // -1.0 .. +1.0（S 字トーンカーブ強度）
    val saturation: Float = 0f,      // -1.0 .. +1.0（倍率 0.0 .. 1.8）
    val temperature: Float = 0f,     // -1.0（寒色）.. +1.0（暖色）
    val tint: Float = 0f,            // -1.0（緑）.. +1.0（マゼンタ）
    val shadows: Float = 0f,         // -1.0 .. +1.0（暗部リフト）
    val highlights: Float = 0f,      // -1.0 .. +1.0（明部圧縮）
    val sharpness: Float = 0f,       //  0.0 .. +1.0（閾値付き USM 強度）
    val denoise: Float = 0f,         //  0.0 .. +1.0（Y/CbCr バイラテラル強度）
    val filter: FilterPreset = FilterPreset.NONE,
    val filterStrength: Float = 0.8f,//  0.0 ..  1.0
    val rotate90: Int = 0,           // 0, 90, 180, 270
    val flipH: Boolean = false,
    val levelDegrees: Float = 0f,    // -45.0 .. +45.0
    val crop: CropRect = CropRect(),
) {
    /** SavedStateHandle などへ載せる小さな表現（回転・プロセス死からの復元用）。 */
    fun toJson(): String = json.encodeToString(serializer(), this)

    companion object {
        val DEFAULT = PhotoEditParams()

        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

        /** 壊れた JSON（旧版・手書き）は null。呼び出し側は既定値で続行する。 */
        fun fromJson(raw: String?): PhotoEditParams? {
            if (raw.isNullOrBlank()) return null
            return runCatching { json.decodeFromString(serializer(), raw) }.getOrNull()
        }
    }
}
