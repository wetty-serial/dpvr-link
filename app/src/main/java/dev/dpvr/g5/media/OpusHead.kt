package dev.dpvr.g5.media

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * MediaCodec `audio/opus` に渡す CSD の組み立て。
 *
 * Android の Opus デコーダが要求する CSD は 3 つ（すべて必須）:
 *  - `csd-0`: 19 バイトの OpusHead（Ogg Opus の ID ヘッダと同じ形）
 *  - `csd-1`: 8 バイトの **native byte order** の整数 = pre-skip（ナノ秒）
 *  - `csd-2`: 8 バイトの **native byte order** の整数 = seek pre-roll（ナノ秒）
 *
 * 旧実装は `csd-1` に `OpusTags`（可変長のコメントヘッダ）を渡していたため、デコーダの構成に失敗するか
 * 巨大な pre-skip と誤認されて PCM が全破棄されていた。純粋関数なので単体テスト対象。
 */
object OpusHead {
    /** 3840 サンプル = 48kHz 換算で 80 ms。 */
    const val PRE_SKIP = 3840

    /** pre-skip 3840 サンプルをナノ秒にした値（Opus の pre-skip は常に 48kHz 単位で定義される）= 80 ms。 */
    const val PRE_SKIP_NS = PRE_SKIP.toLong() * 1_000_000_000L / 48_000L

    /** 既定の seek pre-roll（80 ms）。 */
    const val SEEK_PRE_ROLL_NS = 80_000_000L

    private const val MAGIC = "OpusHead"

    /** 19 バイトの OpusHead（csd-0）。 */
    fun head(sampleRate: Int = Wav.RATE, channels: Int = 1, preSkip: Int = PRE_SKIP): ByteArray {
        require(channels in 1..2) { "channels" }
        require(sampleRate > 0) { "sampleRate" }
        val b = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN)
        b.put(MAGIC.toByteArray())
        b.put(1)                                   // バージョン
        b.put(channels.toByte())
        b.putShort(preSkip.toShort())
        b.putInt(sampleRate)
        b.putShort(0)                              // 出力ゲイン
        b.put(0)                                   // チャンネルマップ（モノ/ステレオは 0）
        return b.array()
    }

    /** csd-1: pre-skip（ナノ秒、native byte order の 8 バイト）。 */
    fun codecDelayNs(preSkip: Int = PRE_SKIP): ByteArray =
        longBytes(preSkip.toLong() * 1_000_000_000L / 48_000L)

    /** csd-2: seek pre-roll（ナノ秒、native byte order の 8 バイト）。 */
    fun seekPreRollNs(ns: Long = SEEK_PRE_ROLL_NS): ByteArray = longBytes(ns)

    private fun longBytes(value: Long): ByteArray =
        ByteBuffer.allocate(8).order(ByteOrder.nativeOrder()).putLong(value).array()
}
