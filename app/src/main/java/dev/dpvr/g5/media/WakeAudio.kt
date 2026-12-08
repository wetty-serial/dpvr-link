package dev.dpvr.g5.media

import dev.dpvr.g5.ai.AiRuntime
import io.github.wettyserial.g5.ble.G5BleTransport

/**
 * ウェイクワードの生 Opus 列（aa14: 0x97 → 0x46… → 0x99）を WAV にして [AiRuntime] へ渡す。
 * 音声モードが LIVE のときは [AiRuntime] がライブセッションへ振り分ける。
 * G5ConnectionService が [attach] し、0x49 は破棄、0x51 は読み上げ停止として扱う（設計 §7.4-1）。
 *
 * [onFrame] は BLE 通知スレッドから、[detach] は Main から来るため、状態（[decoder]）は [lock] で直列化する。
 */
object WakeAudio {
    private const val CMD_VOICE_DATA = 0x46
    private const val CMD_SPEECH_START = 0x97
    private const val CMD_SPEECH_END = 0x99
    private const val CMD_DISCARD = 0x49
    private const val CMD_STOP_SPEAK = 0x51

    private val lock = Any()
    private var decoder: OpusDecoder? = null
    private var attached = false

    private val listener: (Int, ByteArray) -> Unit = { cmd, data -> onFrame(cmd, data) }

    fun attach() {
        synchronized(lock) {
            if (attached) return
            attached = true
        }
        G5BleTransport.addFrameListener(listener)
    }

    fun detach() {
        synchronized(lock) {
            if (attached) {
                attached = false
                G5BleTransport.removeFrameListener(listener)
            }
            decoder?.discard()
            decoder = null
        }
    }

    private fun onFrame(cmd: Int, data: ByteArray) {
        when (cmd) {
            CMD_SPEECH_START -> {
                synchronized(lock) {
                    decoder?.discard()
                    decoder = OpusDecoder().takeIf { it.open() }
                    if (decoder == null) G5BleTransport.log("WAKE opus decoder unavailable")
                }
                AiRuntime.wakeStarted()
            }
            CMD_VOICE_DATA -> {
                val d = synchronized(lock) { decoder } ?: return
                d.feed(data)
            }
            CMD_SPEECH_END -> {
                val wav = synchronized(lock) {
                    val w = decoder?.wav()
                    decoder = null
                    w
                }
                if (wav != null && wav.size > Wav.HEADER_BYTES) {
                    G5BleTransport.log("WAKE wav bytes=${wav.size}")
                    AiRuntime.wakeAudio(wav)
                } else {
                    G5BleTransport.log("WAKE no audio")
                    AiRuntime.wakeDiscarded()
                }
            }
            CMD_DISCARD -> {
                synchronized(lock) {
                    decoder?.discard()
                    decoder = null
                }
                G5BleTransport.log("WAKE discard")
                AiRuntime.wakeDiscarded()
            }
            CMD_STOP_SPEAK -> {
                G5BleTransport.log("WAKE stop playback")
                AiRuntime.stopPlayback()
            }
        }
    }
}
