package dev.dpvr.g5.core

import io.github.wettyserial.g5.ble.G5BleTransport
import dev.dpvr.g5.input.ActionNames
import dev.dpvr.g5.input.ActionSink
import java.util.concurrent.ConcurrentHashMap

/**
 * 入力（メディアボタン・BLE 通知・ジェスチャ）から来た動作名を実行する。
 * 撮影・録画・録音は [CaptureController] へ。AI 呼出・ライブ・配信は他タスクが
 * [register] でフックを差し込む（未登録ならログだけ）。
 */
object AppActionSink : ActionSink {
    private val hooks = ConcurrentHashMap<String, () -> Unit>()

    fun register(action: String, hook: () -> Unit) { hooks[action] = hook }

    fun unregister(action: String) { hooks.remove(action) }

    override fun perform(actionName: String) {
        when (actionName) {
            ActionNames.TAKE_PHOTO -> CaptureController.takePhoto()
            ActionNames.TOGGLE_VIDEO -> CaptureController.toggleVideo()
            ActionNames.TOGGLE_AUDIO_REC -> CaptureController.toggleAudioRec()
            else -> {
                val hook = hooks[actionName]
                if (hook != null) hook() else G5BleTransport.log("ACTION $actionName (hook 未登録)")
            }
        }
    }
}
