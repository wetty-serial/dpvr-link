package dev.dpvr.g5.input

import dev.dpvr.g5.core.GlassAction

/**
 * 設定（core/SettingsRepository）の割当表は唯一の正本で、[InputMapping] はその写し。
 * 常駐サービスの起動時に購読して流し込む。
 */
fun syncInputMapping(actionMap: Map<String, GlassAction>) {
    InputMapping.set(actionMap)
}

/** 画面表示用の実効割当。明示設定 → 既定割当（[ActionDispatcher.DEFAULT]）→ なし。 */
fun effectiveAction(event: InputEvent, actionMap: Map<String, GlassAction>): GlassAction =
    actionMap[event.id] ?: ActionDispatcher.DEFAULT[event.id] ?: GlassAction.NONE
