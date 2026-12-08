package dev.dpvr.g5.input

/** 動作の実行口。T2 の core/GlassAction を実装側（設定画面・サービス）がつなぐ。 */
fun interface ActionSink {
    fun perform(actionName: String)
}

/** 割当表の読み口。設定の保存内容を返す（空 = 既定のみ）。 */
fun interface ActionMapping {
    fun current(): Map<String, String>
}

/**
 * 正規化入力 → 動作名の文字列。core/GlassAction.kt（T2）の enum 名と一致させる。
 * enum 側は T2 が作るため、ここでは文字列だけを持つ（マージ競合を避ける）。
 */
object ActionNames {
    const val NONE = "NONE"
    const val TAKE_PHOTO = "TAKE_PHOTO"
    const val TOGGLE_VIDEO = "TOGGLE_VIDEO"
    const val TOGGLE_AUDIO_REC = "TOGGLE_AUDIO_REC"
    const val INVOKE_AI = "INVOKE_AI"
    const val TOGGLE_LIVE_VIEW = "TOGGLE_LIVE_VIEW"
    const val TOGGLE_STREAM = "TOGGLE_STREAM"
    const val TOGGLE_LIVE_RECORD = "TOGGLE_LIVE_RECORD"
}

/**
 * 割当表の置き場。T9 の設定画面が [set] で保存内容を流し込む。今はメモリ内のみ（再起動で既定に戻る）。
 */
object InputMapping : ActionMapping {
    @Volatile
    private var table: Map<String, String> = emptyMap()

    override fun current(): Map<String, String> = table

    fun set(table: Map<String, String>) {
        this.table = table
        InputEvents.refreshActive()
    }
}

/**
 * 正規化入力から動作を決めて [ActionSink] に渡す。割当表に無い入力は既定割当、
 * それも無ければ [ActionNames.NONE]（何もしない）。
 */
class ActionDispatcher(
    private val mapping: ActionMapping,
    private val sink: ActionSink,
) {
    fun dispatch(event: InputEvent) {
        val action = mapping.current()[event.id] ?: DEFAULT[event.id] ?: ActionNames.NONE
        if (action == ActionNames.NONE) return
        sink.perform(action)
    }

    companion object {
        /** 既定割当（設計書 §5.3）: ウェイクワード → AI 呼出、その他 → なし */
        val DEFAULT: Map<String, String> = mapOf(InputEvent.WAKE_WORD.id to ActionNames.INVOKE_AI)
    }
}
