package dev.dpvr.g5.input

import android.view.KeyEvent

/**
 * AVRCP のメディアキー → [MediaButton] の唯一の変換点（[TapDetector] の手前）。
 *
 * タップとして扱うのは再生/一時停止系とヘッドセットフック。どのキーが届くかは端末依存なので
 * 1 つの「タップ」family（[MediaButton.PLAY_PAUSE]）へ寄せる。次曲/前曲は別ボタンのまま。
 */
object MediaKeyMap {
    fun buttonOf(keyCode: Int): MediaButton? = when (keyCode) {
        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
        KeyEvent.KEYCODE_MEDIA_PLAY,
        KeyEvent.KEYCODE_MEDIA_PAUSE,
        KeyEvent.KEYCODE_HEADSETHOOK,
        -> MediaButton.PLAY_PAUSE
        KeyEvent.KEYCODE_MEDIA_NEXT -> MediaButton.NEXT
        KeyEvent.KEYCODE_MEDIA_PREVIOUS -> MediaButton.PREVIOUS
        else -> null
    }
}
