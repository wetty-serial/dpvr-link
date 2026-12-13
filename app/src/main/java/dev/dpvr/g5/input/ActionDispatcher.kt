package dev.dpvr.g5.input

import dev.dpvr.g5.core.GlassAction

/** 動作の実行口。設定画面・常駐サービス側で実装する。 */
fun interface ActionSink {
    fun perform(action: GlassAction)
}

/** 割当表の読み口。設定の保存内容を返す（空 = 既定のみ）。 */
fun interface ActionMapping {
    fun current(): Map<String, GlassAction>
}

/** 割当表の実行側キャッシュ（メモリ内のみ。正本は SettingsRepository）。 */
object InputMapping : ActionMapping {
    @Volatile
    private var table: Map<String, GlassAction> = emptyMap()

    override fun current(): Map<String, GlassAction> = table

    fun set(table: Map<String, GlassAction>) {
        this.table = table
        InputEvents.refreshActive()
    }
}

/**
 * 正規化入力から動作を決めて [ActionSink] に渡す。割当表に無い入力は既定割当、
 * それも無ければ [GlassAction.NONE]（何もしない）。
 */
class ActionDispatcher(
    private val mapping: ActionMapping,
    private val sink: ActionSink,
) {
    fun dispatch(event: InputEvent) {
        val action = mapping.current()[event.id] ?: DEFAULT[event.id] ?: GlassAction.NONE
        if (action == GlassAction.NONE) return
        sink.perform(action)
    }

    companion object {
        /** 既定割当（設計書 §5.3）: ウェイクワード → AI 呼出、その他 → なし */
        val DEFAULT: Map<String, GlassAction> = mapOf(InputEvent.WAKE_WORD.id to GlassAction.INVOKE_AI)
    }
}
