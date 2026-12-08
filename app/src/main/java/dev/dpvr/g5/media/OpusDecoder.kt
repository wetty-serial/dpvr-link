package dev.dpvr.g5.media

import android.media.MediaCodec
import android.media.MediaFormat
import android.util.Log
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/**
 * 0x46 の raw Opus パケット（16 kHz モノラル）を MediaCodec で PCM16 へ復号し、WAV にまとめる。
 * 0x97 で [open]、0x46 ごとに [feed]、0x99 で [wav]、0x49 で [discard] を呼ぶ（[WakeAudio] が使う）。
 *
 * Android の Opus デコーダは **48kHz ステレオ** で返すことが多い。`INFO_OUTPUT_FORMAT_CHANGED` の
 * 実出力レート／チャンネルを読み、WAV は既定（16kHz モノラル）へ落として書き出す。
 */
class OpusDecoder(
    private val sampleRate: Int = Wav.RATE,
    private val channels: Int = 1,
) {
    private val pcm = ByteArrayOutputStream()
    private var codec: MediaCodec? = null
    private var ptsUs = 0L
    private val info = MediaCodec.BufferInfo()
    /** デコーダ実出力の形式（分かるまでは既定値）。 */
    private var outRate = sampleRate
    private var outChannels = channels

    val isOpen: Boolean get() = codec != null

    /** 端末に `audio/opus` デコーダが無ければ false（呼び出し側は破棄に回す）。 */
    fun open(): Boolean {
        if (codec != null) return true
        var created: MediaCodec? = null
        return try {
            val c = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
            created = c
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, sampleRate, channels).apply {
                setByteBuffer("csd-0", ByteBuffer.wrap(OpusHead.head(sampleRate, channels)))
                // csd-1 / csd-2 は native byte order の 8 バイト整数（ナノ秒）。OpusTags は仕様違反
                setByteBuffer("csd-1", ByteBuffer.wrap(OpusHead.codecDelayNs()))
                setByteBuffer("csd-2", ByteBuffer.wrap(OpusHead.seekPreRollNs()))
            }
            c.configure(format, null, null, 0)
            c.start()
            codec = c
            ptsUs = 0
            outRate = sampleRate
            outChannels = channels
            pcm.reset()
            true
        } catch (e: Exception) {
            Log.w("G5App", "OPUS decoder unavailable: ${e.javaClass.simpleName}: ${e.message}")
            runCatching { created?.release() }
            codec = null
            false
        }
    }

    fun feed(packet: ByteArray) {
        val c = codec ?: return
        if (packet.isEmpty()) return
        try {
            val index = c.dequeueInputBuffer(INPUT_TIMEOUT_US)
            if (index >= 0) {
                val buffer = c.getInputBuffer(index)
                if (buffer != null && buffer.capacity() >= packet.size) {
                    buffer.clear()
                    buffer.put(packet)
                    c.queueInputBuffer(index, 0, packet.size, ptsUs, 0)
                    ptsUs += FRAME_US
                } else {
                    c.queueInputBuffer(index, 0, 0, ptsUs, 0)
                }
            }
            drain(0)
        } catch (e: Exception) {
            // 1 パケットの失敗で収録全体を落とさない（デコーダだけ捨てて以降も続ける）
            Log.w("G5App", "OPUS feed failed: ${e.javaClass.simpleName}: ${e.message}")
            runCatching { c.release() }
            if (codec === c) codec = null
        }
    }

    /** 復号済み PCM を全部吐き出してデコーダを閉じる。 */
    fun drainToPcm(): ByteArray {
        val c = codec ?: return pcm.toByteArray()
        try {
            val index = c.dequeueInputBuffer(INPUT_TIMEOUT_US)
            if (index >= 0) c.queueInputBuffer(index, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            val deadline = System.nanoTime() + DRAIN_TIMEOUT_NS
            var eos = false
            while (!eos && System.nanoTime() < deadline) {
                val out = try {
                    c.dequeueOutputBuffer(info, INPUT_TIMEOUT_US)
                } catch (e: IllegalStateException) {
                    break
                }
                when {
                    out >= 0 -> {
                        copyOutput(c, out)
                        eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    }
                    out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> readOutputFormat(c)
                    out == MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                    else -> break
                }
            }
        } catch (e: IllegalStateException) {
            Log.w("G5App", "OPUS drain failed: ${e.message}")
        }
        closeCodec(c)
        return pcm.toByteArray()
    }

    /** ここまでの PCM を WAV にして返す（デコーダは閉じる）。 */
    fun wav(): ByteArray {
        val raw = drainToPcm()
        val mono = Wav.toMono(raw, outChannels)
        return Wav.pcm16(Wav.resample(mono, outRate, sampleRate), sampleRate, 1)
    }

    /** 破棄。EOS 待ちで最大 0.5 秒ブロックしない（BLE 通知スレッドから呼ばれるため）。 */
    fun discard() {
        val c = codec ?: run { pcm.reset(); return }
        codec = null
        runCatching { c.stop() }
        runCatching { c.release() }
        pcm.reset()
        ptsUs = 0
    }

    private fun closeCodec(c: MediaCodec) {
        runCatching { c.stop() }
        runCatching { c.release() }
        if (codec === c) codec = null
    }

    private fun readOutputFormat(c: MediaCodec) {
        runCatching {
            val f = c.outputFormat
            if (f.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                val r = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                if (r > 0) outRate = r
            }
            if (f.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                val ch = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                if (ch > 0) outChannels = ch
            }
        }
    }

    private fun drain(timeoutUs: Long) {
        val c = codec ?: return
        while (true) {
            val out = try {
                c.dequeueOutputBuffer(info, timeoutUs)
            } catch (e: IllegalStateException) {
                return
            }
            when {
                out >= 0 -> {
                    copyOutput(c, out)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                }
                out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> readOutputFormat(c)
                else -> return
            }
        }
    }

    private fun copyOutput(codec: MediaCodec, index: Int) {
        if (info.size > 0) {
            codec.getOutputBuffer(index)?.let { buffer ->
                val start = info.offset.coerceIn(0, buffer.capacity())
                val end = (info.offset + info.size).coerceIn(start, buffer.capacity())
                buffer.position(start)
                buffer.limit(end)
                val chunk = ByteArray(end - start)
                buffer.get(chunk)
                pcm.write(chunk)
            }
        }
        codec.releaseOutputBuffer(index, false)
    }

    private companion object {
        const val INPUT_TIMEOUT_US = 20_000L
        const val DRAIN_TIMEOUT_NS = 500_000_000L

        /** Opus の 1 パケットは 20 ms 想定（タイムスタンプは並び順にしか使わない）。 */
        const val FRAME_US = 20_000L
    }
}
