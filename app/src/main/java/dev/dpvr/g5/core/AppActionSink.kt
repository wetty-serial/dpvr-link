package dev.dpvr.g5.core

import dev.dpvr.g5.input.ActionSink
import io.github.wettyserial.g5.G5Log
import java.util.concurrent.ConcurrentHashMap

/**
 * 入力（メディアボタン・BLE 通知・ジェスチャ）から来た動作を実行する。
 * 撮影・録画・録音は [CaptureController] へ。AI 呼出・ライブ・配信は常駐サービスが
 * [register] でフックを差し込む（未登録ならログだけ）。
 */
object AppActionSink : ActionSink {
    private val hooks = ConcurrentHashMap<GlassAction, () -> Unit>()

    fun register(action: GlassAction, hook: () -> Unit) { hooks[action] = hook }

    fun unregister(action: GlassAction) { hooks.remove(action) }

    override fun perform(action: GlassAction) {
        when (action) {
            GlassAction.TAKE_PHOTO -> CaptureController.takePhoto()
            GlassAction.TOGGLE_VIDEO -> CaptureController.toggleVideo()
            GlassAction.TOGGLE_AUDIO_REC -> CaptureController.toggleAudioRec()
            else -> {
                val hook = hooks[action]
                if (hook != null) hook() else G5Log.i("ACTION $action (hook 未登録)")
            }
        }
    }
}
