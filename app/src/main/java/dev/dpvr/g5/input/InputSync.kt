package dev.dpvr.g5.input

import dev.dpvr.g5.core.GlassAction

/**
 * 設定（core/SettingsRepository）の割当表は唯一の正本で、[InputMapping] はその写し。
 * 常駐サービスの起動時に購読して流し込む。
 */
fun syncInputMapping(actionMap: Map<String, GlassAction>) {
    InputMapping.set(actionTable(actionMap))
}

/** 割当表を [InputMapping] が持つ文字列表へ変換する。 */
fun actionTable(actionMap: Map<String, GlassAction>): Map<String, String> =
    actionMap.mapValues { it.value.name }

/** 画面表示用の実効割当。明示設定 → 既定割当 → なし。 */
fun effectiveAction(event: InputEvent, actionMap: Map<String, GlassAction>): GlassAction =
    actionMap[event.id] ?: DEFAULT_ACTION[event] ?: GlassAction.NONE

/** 既定割当は [ActionDispatcher.DEFAULT] を唯一の正本とする。 */
private val DEFAULT_ACTION: Map<InputEvent, GlassAction> = buildMap {
    ActionDispatcher.DEFAULT.forEach { (id, name) ->
        val event = InputEvent.of(id) ?: return@forEach
        val action = runCatching { GlassAction.valueOf(name) }.getOrNull() ?: return@forEach
        put(event, action)
    }
}
