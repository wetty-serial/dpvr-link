package dev.dpvr.g5.media

import kotlin.math.sqrt

/**
 * 簡易エネルギー VAD。RMS が閾値以上で発話開始、開始後 [silenceMs] の無音または [maxMs] で終了。
 * フレーム列を見るだけの純粋クラス（単体テスト対象）。時間は入力フレーム長の累積で数える。
 */
class EnergyVad(
    private val sampleRate: Int = Wav.RATE,
    private val rmsThreshold: Double = 500.0,
    private val silenceMs: Int = 1_200,
    private val maxMs: Int = 30_000,
) {
    enum class Signal { SILENCE, START, SPEECH, STOP }

    /** 一度でも発話を検出したか。true の間だけ PCM を蓄積すればよい。 */
    var started = false
        private set

    private var elapsedMs = 0L
    private var lastVoiceMs = 0L

    fun feed(samples: ShortArray, count: Int = samples.size): Signal {
        if (count <= 0) return if (started) Signal.SPEECH else Signal.SILENCE
        elapsedMs += count * 1000L / sampleRate
        val voiced = rms(samples, count) >= rmsThreshold
        if (!started) {
            // 発話が無いままでも最大時間で打ち切る（マイクを開きっぱなしにしない）
            if (!voiced) return if (elapsedMs >= maxMs) Signal.STOP else Signal.SILENCE
            started = true
            lastVoiceMs = elapsedMs
            return Signal.START
        }
        if (voiced) lastVoiceMs = elapsedMs
        if (elapsedMs - lastVoiceMs >= silenceMs || elapsedMs >= maxMs) return Signal.STOP
        return Signal.SPEECH
    }

    fun reset() {
        started = false
        elapsedMs = 0
        lastVoiceMs = 0
    }

    private fun rms(samples: ShortArray, count: Int): Double {
        var sum = 0.0
        for (i in 0 until count) {
            val s = samples[i].toDouble()
            sum += s * s
        }
        return sqrt(sum / count)
    }
}
