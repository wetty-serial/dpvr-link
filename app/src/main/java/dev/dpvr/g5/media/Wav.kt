package dev.dpvr.g5.media

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * PCM16 → WAV（RIFF/WAVE・44 バイトヘッダ）の純粋ヘルパー。録音・Opus 復号・単体テストで共有する。
 * 16 kHz モノラル 16bit が既定（グラス／端末マイクも STT もこの形式）。
 */
object Wav {
    const val RATE = 16000
    const val HEADER_BYTES = 44
    private const val BITS = 16

    /** 16bit PCM の生バイト列にヘッダを付ける。 */
    fun pcm16(pcm: ByteArray, sampleRate: Int = RATE, channels: Int = 1): ByteArray =
        header(pcm.size, sampleRate, channels) + pcm

    /** データ長だけを持つ 44 バイトヘッダ（data 部は書かない）。 */
    fun header(dataBytes: Int, sampleRate: Int = RATE, channels: Int = 1): ByteArray {
        val blockAlign = channels * BITS / 8
        val byteRate = sampleRate * blockAlign
        val h = ByteBuffer.allocate(HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        h.put("RIFF".toByteArray())
        h.putInt(36 + dataBytes)
        h.put("WAVE".toByteArray())
        h.put("fmt ".toByteArray())
        h.putInt(16)                     // fmt チャンク長
        h.putShort(1)                    // PCM
        h.putShort(channels.toShort())
        h.putInt(sampleRate)
        h.putInt(byteRate)
        h.putShort(blockAlign.toShort())
        h.putShort(BITS.toShort())
        h.put("data".toByteArray())
        h.putInt(dataBytes)
        return h.array()
    }

    /**
     * 16bit PCM のバイト列を [channels] からモノラルへ落とす（各チャンネルの平均）。
     * Opus デコーダは端末によってステレオで返すことがあるため、WAV は常にモノラルで作る。
     */
    fun toMono(pcm: ByteArray, channels: Int): ByteArray {
        if (channels <= 1) return pcm
        val frames = pcm.size / (2 * channels)
        val out = ByteArray(frames * 2)
        val bb = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN)
        val ob = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until frames) {
            var sum = 0
            for (c in 0 until channels) sum += bb.getShort(i * 2 * channels + c * 2).toInt()
            ob.putShort((sum / channels).toShort())
        }
        return out
    }

    /**
     * 16bit モノラル PCM を [from] Hz から [to] Hz へ線形補間でリサンプルする（同レートなら素通し）。
     * Android の Opus デコーダは 48kHz を返すので、16kHz 前提の WAV 出力に合わせるために使う。
     */
    fun resample(pcm: ByteArray, from: Int, to: Int): ByteArray {
        if (from <= 0 || to <= 0 || from == to) return pcm
        val inFrames = pcm.size / 2
        if (inFrames <= 1) return pcm
        val bb = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN)
        val outFrames = (inFrames.toLong() * to / from).toInt().coerceAtLeast(1)
        val out = ByteArray(outFrames * 2)
        val ob = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        val step = from.toDouble() / to
        for (i in 0 until outFrames) {
            val pos = i * step
            val i0 = pos.toInt().coerceIn(0, inFrames - 1)
            val i1 = (i0 + 1).coerceAtMost(inFrames - 1)
            val frac = pos - i0
            val s0 = bb.getShort(i0 * 2).toDouble()
            val s1 = bb.getShort(i1 * 2).toDouble()
            val v = (s0 + (s1 - s0) * frac).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            ob.putShort(v.toShort())
        }
        return out
    }
}
