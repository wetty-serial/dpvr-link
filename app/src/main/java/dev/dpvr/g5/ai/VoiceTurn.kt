package dev.dpvr.g5.ai

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** 連鎖音声ターンの表示状態（設計 §7.4）。 */
sealed interface VoiceTurnState {
    data object Idle : VoiceTurnState
    data object Listening : VoiceTurnState
    data object Transcribing : VoiceTurnState
    data class Thinking(val partialText: String = "") : VoiceTurnState
    data object Speaking : VoiceTurnState
    data class Error(val message: String) : VoiceTurnState
}

/** TTS の音声データ。 */
class VoiceAudio(val bytes: ByteArray, val mimeType: String)

/** 音声取得（SCO＋VAD の WAV）。null = 発話なし・マイク無し・中止。 */
fun interface VoiceCapture {
    suspend fun capture(): ByteArray?

    /** 手動停止: 取得済みの音声で終える。 */
    fun stop() {}
}

/** STT。空文字は無音としてターンを終える。 */
fun interface VoiceTranscriber {
    suspend fun transcribe(wav: ByteArray): String
}

/** 1 ターン送信。onDelta で逐次本文、戻り値は最終本文。 */
fun interface VoiceChat {
    suspend fun submit(text: String, onDelta: (String) -> Unit): String
}

/** TTS。null = 読み上げる本文が無い。 */
fun interface VoiceSynthesizer {
    suspend fun speak(text: String): VoiceAudio?
}

/** 再生。完了時に onDone、停止は [stop]（即時）。 */
interface VoicePlayer {
    fun play(audio: VoiceAudio, onDone: () -> Unit)
    fun stop()
    val isPlaying: Boolean
}

/**
 * 連鎖音声ターン（設計 §7.4）: 音声取得 → STT → WS 会話（delta 逐次）→ TTS → 再生。
 * グラスのウェイクワードは 0x97 で [onWakeStarted]、0x99 のデコード済み WAV で [onWakeAudio]、
 * 0x49 で [cancel]、0x51・停止ボタンで [stopPlayback]。テストは偽の口を差し込んで行う。
 */
class VoiceTurn(
    private val scope: CoroutineScope,
    private val capture: VoiceCapture,
    private val transcriber: VoiceTranscriber,
    private val chat: VoiceChat,
    private val synthesizer: VoiceSynthesizer,
    private val player: VoicePlayer,
) {
    private val _state = MutableStateFlow<VoiceTurnState>(VoiceTurnState.Idle)
    val state: StateFlow<VoiceTurnState> = _state.asStateFlow()

    private var job: Job? = null

    /** 0x97 の後 0x99 が来ないときの待ちタイマー（P1-04）。 */
    private var wakeTimeoutJob: Job? = null

    @Volatile private var wakeListening = false

    /**
     * INVOKE_AI（操作割当・既定のウェイクワード割当）。待機中だけ 1 ターンを始める。
     * 動作中は何もしない（ウェイクワードの 0x97 と割当の INVOKE_AI が二重に来ても壊さない）。
     */
    fun invoke() {
        if (_state.value !is VoiceTurnState.Idle && _state.value !is VoiceTurnState.Error) return
        if (wakeListening) return
        run { capture.capture() }
    }

    /** 音声入力ボタン。待機中なら開始、動作中なら停止（録音の手動停止・読み上げ停止・中止）。 */
    fun toggle() {
        if (_state.value is VoiceTurnState.Idle || _state.value is VoiceTurnState.Error) invoke() else stop()
    }

    /** 0x97: ウェイクワード音声の受信開始。WAV は [onWakeAudio] で届く。 */
    fun onWakeStarted() {
        if (_state.value !is VoiceTurnState.Idle && _state.value !is VoiceTurnState.Error) return
        wakeListening = true
        _state.value = VoiceTurnState.Listening
        // グラス切断等で 0x99 が来ないとマイクが開きっぱなしになるため、待ちを打ち切る（P1-04）。
        wakeTimeoutJob?.cancel()
        wakeTimeoutJob = scope.launch {
            delay(WAKE_TIMEOUT_MS)
            if (wakeListening) {
                wakeListening = false
                if (_state.value is VoiceTurnState.Listening) _state.value = VoiceTurnState.Idle
            }
        }
    }

    /** 0x99: デコード済み WAV で STT 以降を開始。 */
    fun onWakeAudio(wav: ByteArray) {
        if (!wakeListening) return
        wakeListening = false
        wakeTimeoutJob?.cancel()
        wakeTimeoutJob = null
        run { wav }
    }

    /** 0x49: 認識の破棄。録音中なら取得も止める。 */
    fun cancel() {
        wakeListening = false
        wakeTimeoutJob?.cancel()
        wakeTimeoutJob = null
        job?.cancel()
        job = null
        runCatching { capture.stop() }
        player.stop()
        _state.value = VoiceTurnState.Idle
    }

    /** 音声入力ボタンの再押下。録音中は取得済み音声で送信、再生中は停止、それ以外は中止。 */
    fun stop() {
        when (_state.value) {
            is VoiceTurnState.Listening -> if (wakeListening) cancel() else capture.stop()
            is VoiceTurnState.Speaking -> stopPlayback()
            else -> cancel()
        }
    }

    /** 0x51・停止ボタン: 読み上げだけを即座に止める。 */
    fun stopPlayback() {
        if (_state.value !is VoiceTurnState.Speaking) return
        player.stop()
        job?.cancel()
        job = null
        _state.value = VoiceTurnState.Idle
    }

    private fun run(audio: suspend () -> ByteArray?) {
        job?.cancel()
        job = scope.launch {
            try {
                if (_state.value !is VoiceTurnState.Listening) _state.value = VoiceTurnState.Listening
                val wav = audio() ?: run {
                    _state.value = VoiceTurnState.Idle
                    return@launch
                }
                _state.value = VoiceTurnState.Transcribing
                val transcript = transcriber.transcribe(wav).trim()
                io.github.wettyserial.g5.G5Log.i("VOICE transcript chars=${transcript.length}")
                if (transcript.isEmpty()) {
                    _state.value = VoiceTurnState.Idle
                    return@launch
                }
                _state.value = VoiceTurnState.Thinking()
                var partial = ""
                val reply = chat.submit(transcript) { delta ->
                    partial += delta
                    _state.value = VoiceTurnState.Thinking(partial)
                }.trim()
                if (reply.isEmpty()) {
                    _state.value = VoiceTurnState.Idle
                    return@launch
                }
                _state.value = VoiceTurnState.Speaking
                val spoken = synthesizer.speak(reply) ?: run {
                    _state.value = VoiceTurnState.Idle
                    return@launch
                }
                if (_state.value !is VoiceTurnState.Speaking) return@launch
                player.play(spoken) {
                    if (_state.value is VoiceTurnState.Speaking) _state.value = VoiceTurnState.Idle
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                player.stop()
                io.github.wettyserial.g5.G5Log.i("VOICE error ${e.javaClass.simpleName}: ${e.message}")
                _state.value = VoiceTurnState.Error(e.message ?: "音声処理に失敗")
            }
        }
    }

    companion object {
        /** 0x97 から 0x99 までの最大待ち（グラス側の録音上限に合わせる）。 */
        const val WAKE_TIMEOUT_MS: Long = 35_000
    }
}
