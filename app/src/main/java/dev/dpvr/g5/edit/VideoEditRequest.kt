package dev.dpvr.g5.edit

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** 動画ブレ補正の強度（設計 §3.3・§4.3.1-4）。[zoom] は UI に出す拡大率の目安。 */
@Serializable
enum class VideoStabilize(val zoom: Float) {
    OFF(1.0f),
    STANDARD(1.12f),
    STRONG(1.22f),
}

/** 動画の色フィルタ（設計 §3.3。写真の 8 種とは別の 6 種）。 */
@Serializable
enum class VideoFilter { NONE, VIVID, NATURAL, WARM, CINEMA, MONO }

/**
 * 動画編集リクエスト（設計 §4.3・§5.1）。WorkManager の `InputData` に JSON で載せる。
 *
 * 値は UI 由来（範囲外・NaN もあり得る）なので、[sanitized] で必ず範囲内へ丸めてから使う。
 * トリム範囲は [trimRangeMs] が単一の正本（設計 §3.3 のクランプ・P5 の単体テスト対象）。
 */
@Serializable
data class VideoEditRequest(
    /** `filesDir/media/` 直下のファイル名（元動画）。 */
    val sourceName: String = "",
    val stabilize: VideoStabilize = VideoStabilize.OFF,
    /** トリム開始 [ms]。0 は先頭。 */
    val trimStartMs: Long = 0L,
    /** トリム終了 [ms]。0 以下は末尾まで。 */
    val trimEndMs: Long = 0L,
    /** 水平補正 [度]（-15..+15）。 */
    val levelDegrees: Float = 0f,
    /** 90° 単位の回転（0/90/180/270）。 */
    val rotate90: Int = 0,
    val brightness: Float = 0f,
    val contrast: Float = 0f,
    val saturation: Float = 0f,
    val temperature: Float = 0f,
    val filter: VideoFilter = VideoFilter.NONE,
) {
    /** 値域外・NaN を設計の範囲へ丸めた複製。 */
    fun sanitized(): VideoEditRequest = copy(
        stabilize = stabilize,
        trimStartMs = trimStartMs.coerceAtLeast(0L),
        trimEndMs = trimEndMs.coerceIn(0L, MAX_END_MS),
        levelDegrees = levelDegrees.finite().coerceIn(-MAX_LEVEL_DEG, MAX_LEVEL_DEG),
        rotate90 = normalizeRotation(rotate90),
        brightness = brightness.finite().coerceIn(-1f, 1f),
        contrast = contrast.finite().coerceIn(-1f, 1f),
        saturation = saturation.finite().coerceIn(-1f, 1f),
        temperature = temperature.finite().coerceIn(-1f, 1f),
    )

    /**
     * 実際に書き出すトリム範囲 [startMs, endMs)（設計 §3.3: 最小 1.0 秒・尺内へクランプ）。
     *
     * `durationMs <= 0`（尺不明）のときは開始だけ 0 に寄せ、終了は指定値をそのまま使う。
     */
    fun trimRangeMs(durationMs: Long): Pair<Long, Long> {
        if (durationMs <= 0L) return trimStartMs.coerceAtLeast(0L) to trimEndMs.coerceAtLeast(0L)
        var start = trimStartMs.coerceIn(0L, durationMs)
        var end = if (trimEndMs <= 0L) durationMs else trimEndMs.coerceIn(0L, durationMs)
        if (end - start < MIN_DURATION_MS) {
            end = (start + MIN_DURATION_MS).coerceAtMost(durationMs)
            if (end - start < MIN_DURATION_MS) start = (end - MIN_DURATION_MS).coerceAtLeast(0L)
        }
        return start to end
    }

    /**
     * `MediaItem.ClippingConfiguration` を設定すべきか（P0-10）。
     *
     * 尺が取れない（`durationMs <= 0`）・トリム未指定なら設定しない。
     * `setEndPositionMs(0)` を渡すと 0ms 出力や `build()` の `IllegalArgumentException` になるため、
     * トリムが実際に効くときだけ設定する。
     */
    fun needsClipping(durationMs: Long): Boolean {
        val (start, end) = trimRangeMs(durationMs)
        if (start > 0L) return true
        if (trimEndMs <= 0L) return false
        if (durationMs <= 0L) return true
        return end < durationMs
    }

    /**
     * `setEndPositionMs` に渡す終了位置。null は「末尾まで」＝呼ばない（`C.TIME_END_OF_SOURCE` と同じ）。
     */
    fun clipEndMs(durationMs: Long): Long? {
        val (_, end) = trimRangeMs(durationMs)
        return if (end > 0L && (durationMs <= 0L || end < durationMs)) end else null
    }

    /** 書出しても元動画と同一結果になるか（設計 §3.3: `保存` を無効化する判定）。 */
    fun isNoOp(durationMs: Long): Boolean {
        if (stabilize != VideoStabilize.OFF) return false
        if (normalizeRotation(rotate90) != 0) return false
        if (levelDegrees.finite() != 0f) return false
        if (filter != VideoFilter.NONE) return false
        if (brightness.finite() != 0f || contrast.finite() != 0f) return false
        if (saturation.finite() != 0f || temperature.finite() != 0f) return false
        val (start, end) = trimRangeMs(durationMs)
        if (start > 0L) return false
        // trimEndMs <= 0 は「末尾まで」。尺が分かる場合のみ実際の終端で比較する。
        if (durationMs > 0L) return end >= durationMs
        return trimEndMs <= 0L
    }

    /** 補正だけ（トリム・回転なし）のフル尺リクエストか。 */
    fun fullLength(): Boolean = trimStartMs <= 0L && trimEndMs <= 0L

    fun toJson(): String = json.encodeToString(serializer(), this)

    companion object {
        /** トリム最小尺 [ms]（設計 §3.3）。 */
        const val MIN_DURATION_MS = 1_000L

        private const val MAX_LEVEL_DEG = 15f
        private const val MAX_END_MS = 24L * 60 * 60 * 1_000

        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

        /** 壊れた JSON（旧版・手書き）は null。呼び出し側は既定値で続行する。 */
        fun fromJson(raw: String?): VideoEditRequest? {
            if (raw.isNullOrBlank()) return null
            return runCatching { json.decodeFromString(serializer(), raw) }.getOrNull()?.sanitized()
        }

        /** 0/90/180/270 へ正規化（負値・360 超も丸める）。 */
        fun normalizeRotation(degrees: Int): Int = ((degrees % 360) + 360) % 360
    }
}

/** NaN / 無限大は 0（未設定）として扱う。 */
private fun Float.finite(): Float = if (isFinite()) this else 0f

/**
 * 再エンコード時の 16px 整列（設計 §0.1-②・§4.3.2）。
 *
 * G5 の `1508×2016` は幅が 16 の倍数でないため、そのまま再エンコードすると
 * 一部の `MediaCodec` で緑線・例外が出る。出力だけ 16 の倍数へ丸める（1508 → 1504）。
 */
object VideoAlignment {
    /** 整列単位 [px]。 */
    const val BLOCK = 16

    /** [value] 以下で最大の 16 の倍数（最低 [BLOCK]）。 */
    fun align(value: Int): Int {
        if (value <= 0) return BLOCK
        val aligned = (value / BLOCK) * BLOCK
        return if (aligned >= BLOCK) aligned else BLOCK
    }

    fun alignedSize(width: Int, height: Int): Pair<Int, Int> = align(width) to align(height)

    fun isAligned(width: Int, height: Int): Boolean =
        width > 0 && height > 0 && width % BLOCK == 0 && height % BLOCK == 0

    /**
     * H.264 エンコーダのどれかが [width]x[height]（縦横どちらの向きでも）をそのまま受け付けるか。
     * 偶数でない寸法は常に不可。取得に失敗したら安全側（不可）を返す。
     */
    fun encoderAccepts(width: Int, height: Int, mime: String = "video/avc"): Boolean {
        if (width <= 0 || height <= 0 || width % 2 != 0 || height % 2 != 0) return false
        if (isAligned(width, height)) return true
        return runCatching {
            android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS).codecInfos
                .filter { it.isEncoder && it.supportedTypes.any { t -> t.equals(mime, ignoreCase = true) } }
                .any { info ->
                    val caps = info.getCapabilitiesForType(mime).videoCapabilities
                    caps.isSizeSupported(width, height) || caps.isSizeSupported(height, width)
                }
        }.getOrDefault(false)
    }
}
