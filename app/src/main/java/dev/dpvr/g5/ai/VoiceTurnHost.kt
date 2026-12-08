package dev.dpvr.g5.ai

/**
 * 画面外（ウェイクワード 0x97/0x99/0x49/0x51・操作割当 INVOKE_AI）から現在の [VoiceTurn] を叩く口。
 * 連鎖ターンの実体は常駐サービスが所有する [AiRuntime] が [bind] する。未バインドなら何もしない。
 * 音声モード LIVE の振り分けは [AiRuntime] 側で行う。
 */
object VoiceTurnHost {
    @Volatile
    private var turn: VoiceTurn? = null

    fun bind(value: VoiceTurn?) {
        turn = value
    }

    /** INVOKE_AI（既定のウェイクワード割当）や音声入力ボタン相当。 */
    fun invoke() {
        turn?.invoke()
    }

    /** 0x97 音声送信開始。 */
    fun wakeStarted() {
        turn?.onWakeStarted()
    }

    /** 0x99 終了。デコード済み WAV でターンを開始する。 */
    fun wakeAudio(wav: ByteArray) {
        turn?.onWakeAudio(wav)
    }

    /** 0x49 破棄。 */
    fun wakeDiscarded() {
        turn?.cancel()
    }

    /** 0x51 読み上げ中止。 */
    fun stopPlayback() {
        turn?.stopPlayback()
    }
}
