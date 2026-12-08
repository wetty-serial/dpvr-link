package dev.dpvr.g5.media

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import io.github.wettyserial.g5.ble.G5BleTransport
import java.nio.ByteBuffer

/**
 * グラスの音声（AAC 16kHz モノラル）をスマホ側で鳴らすモニタ。
 * MediaCodec で PCM に戻し AudioTrack へ流す。プレビュー中だけ有効。
 *
 * [feed] は RTSP 受信スレッドから呼ばれる。ここで例外を投げると RTSP セッションごと落ちて
 * 配信・録画まで止まるので、内部で握ってモニタだけ止める。`AudioTrack.write` は
 * NON_BLOCKING にして音声詰まりで映像受信を止めない。
 */
class GlassAudioMonitor {
    @Volatile var enabled = false
    private var codec: MediaCodec? = null
    private var track: AudioTrack? = null
    private var sampleRate = 16_000
    private var channelCount = 1
    private val buffer = ByteArray(64 * 1024)
    private val info = MediaCodec.BufferInfo()

    /** [config] は SDP fmtp の config=（AAC AudioSpecificConfig）。初回にデコーダと出力を作る。 */
    @Synchronized
    fun feed(aac: ByteArray, ptsUs: Long, sampleRate: Int, config: ByteArray?) {
        if (!enabled || aac.isEmpty()) return
        try {
            if (!ensure(sampleRate, config)) return
            val c = codec ?: return
            val i = c.dequeueInputBuffer(INPUT_TIMEOUT_US)
            if (i >= 0) {
                val input = c.getInputBuffer(i)
                if (input != null && input.capacity() >= aac.size) {
                    input.clear()
                    input.put(aac)
                    c.queueInputBuffer(i, 0, aac.size, ptsUs, 0)
                } else {
                    // 入らないフレームは捨てる（キューに積み残さない）
                    c.queueInputBuffer(i, 0, 0, ptsUs, 0)
                }
            }
            drain(c)
        } catch (e: Exception) {
            G5BleTransport.log("MONITOR feed ERR ${e.javaClass.simpleName}: ${e.message}")
            release()
        }
    }

    @Synchronized
    fun release() {
        codec?.let { runCatching { it.stop() }; runCatching { it.release() } }
        codec = null
        track?.let {
            runCatching { it.pause() }
            runCatching { it.flush() }
            runCatching { it.stop() }
            runCatching { it.release() }
        }
        track = null
    }

    private fun ensure(rate: Int, config: ByteArray?): Boolean {
        if (codec != null && rate == sampleRate) return true
        release()
        sampleRate = rate
        channelCount = 1
        var created: MediaCodec? = null
        return try {
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, 1)
            format.setByteBuffer("csd-0", ByteBuffer.wrap(config ?: audioSpecificConfig(rate)))
            val c = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            created = c
            c.configure(format, null, null, 0)
            c.start()
            codec = c
            track = createTrack(rate, channelCount)
            true
        } catch (e: Exception) {
            G5BleTransport.log("MONITOR ERR ${e.javaClass.simpleName}: ${e.message}")
            runCatching { created?.release() }
            codec = null
            release()
            enabled = false
            false
        }
    }

    private fun createTrack(rate: Int, channels: Int): AudioTrack {
        val channelMask = if (channels > 1) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
        val min = AudioTrack.getMinBufferSize(rate, channelMask, AudioFormat.ENCODING_PCM_16BIT)
        return AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(rate)
                    .setChannelMask(channelMask)
                    .build()
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(min.coerceAtLeast(4096) * 2)
            .build()
            .also { it.play() }
    }

    /** 実出力の形式（端末によっては 44.1/48kHz）へ合わせ直す。 */
    private fun readOutputFormat(c: MediaCodec) {
        val f = c.outputFormat
        val rate = if (f.containsKey(MediaFormat.KEY_SAMPLE_RATE)) f.getInteger(MediaFormat.KEY_SAMPLE_RATE) else sampleRate
        val ch = if (f.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) f.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else channelCount
        if (rate == sampleRate && ch == channelCount) return
        sampleRate = rate.coerceAtLeast(1)
        channelCount = ch.coerceAtLeast(1)
        track?.let { runCatching { it.pause() }; runCatching { it.stop() }; runCatching { it.release() } }
        track = createTrack(sampleRate, channelCount)
        G5BleTransport.log("MONITOR out ${sampleRate}Hz ch=$channelCount")
    }

    private fun drain(c: MediaCodec) {
        while (true) {
            val o = c.dequeueOutputBuffer(info, 0)
            if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                readOutputFormat(c)
                continue
            }
            if (o < 0) return
            try {
                if (info.size > 0) {
                    c.getOutputBuffer(o)?.let { buf ->
                        val start = info.offset.coerceIn(0, buf.capacity())
                        val end = (info.offset + info.size).coerceIn(start, buf.capacity())
                        buf.position(start)
                        buf.limit(end)
                        val t = track
                        if (t != null) {
                            var written = 0
                            while (written < end - start) {
                                val n = minOf(buffer.size, end - start - written)
                                buf.get(buffer, 0, n)
                                // NON_BLOCKING: 音声が詰まっても RTSP 映像受信を止めない
                                val w = t.write(buffer, 0, n, AudioTrack.WRITE_NON_BLOCKING)
                                if (w <= 0) break
                                written += w
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                G5BleTransport.log("MONITOR drain ERR ${e.javaClass.simpleName}: ${e.message}")
            } finally {
                runCatching { c.releaseOutputBuffer(o, false) }
            }
        }
    }

    /** AAC-LC の AudioSpecificConfig（2bit オブジェクト種別 + 4bit 周波数 + 4bit チャンネル）。 */
    private fun audioSpecificConfig(rate: Int): ByteArray {
        val rates = intArrayOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350)
        val freqIndex = rates.indexOf(rate).let { if (it >= 0) it else 8 }
        val v = (2 shl 11) or (freqIndex shl 7) or (1 shl 3)
        return byteArrayOf((v ushr 8).toByte(), v.toByte())
    }

    private companion object {
        const val INPUT_TIMEOUT_US = 10_000L
    }
}
