package dev.dpvr.g5.core

import android.os.SystemClock
import dev.dpvr.g5.g5
import dev.dpvr.g5.input.InputEvents
import io.github.wettyserial.g5.G5Log
import io.github.wettyserial.g5.proto.G5Commands
import io.github.wettyserial.g5.state.ConnectionState

/**
 * 撮影・録画・録音の送信口。接続状態 (READY) と能力・Wi-Fi 転送中の排他を見てから transport へ渡す。
 * 送信後は状態が返らない回があるため、GlassRepository が 1 秒後に 0x45/0x40 を読む。
 */
object CaptureController {

    /** 録画・録音の切替の最短間隔。連打で 0x23→0x24 を続けて送らないようにする。 */
    private const val TOGGLE_DEBOUNCE_MS = 800L

    private var lastToggleAt = 0L

    private fun toggleAllowed(what: String): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (now - lastToggleAt < TOGGLE_DEBOUNCE_MS) {
            G5Log.i("CAPTURE $what ignored: debounce")
            return false
        }
        lastToggleAt = now
        return true
    }

    /** 撮影を送れたら true。未接続・カメラ無しは送らずに false（UI が「指示送信」を出さない）。 */
    fun takePhoto(): Boolean {
        if (!canCapture("photo", g5.capabilities.value.hasCamera, "camera")) return false
        InputEvents.noteAppCommand(G5Commands.PHOTO)
        LocationLog.recordAsync("photo")
        g5.commands.photo()
        return true
    }

    /** AI 添付用: 保存せず aa15 で JPEG を送らせる（0x22 0x31）。 */
    fun photoForAi(): Boolean {
        if (!canCapture("photo", g5.capabilities.value.hasCamera, "camera")) return false
        InputEvents.noteAppCommand(G5Commands.PHOTO)
        g5.commands.photo(sendToPhone = true)
        return true
    }

    fun toggleVideo() {
        if (!toggleAllowed("video")) return
        setVideo(!g5.capture.value.video)
    }

    /** 録画を明示的に開始/停止する。送れたら true。 */
    fun setVideo(start: Boolean): Boolean {
        if (!canCapture("video", g5.capabilities.value.hasVideo, "video")) return false
        InputEvents.noteAppCommand(if (start) G5Commands.VIDEO_START else G5Commands.VIDEO_STOP)
        LocationLog.recordAsync(if (start) "video_start" else "video_stop")
        g5.commands.video(start)
        return true
    }

    fun toggleAudioRec() {
        if (!toggleAllowed("audio")) return
        setAudioRec(!g5.capture.value.audio)
    }

    /** 録音を明示的に開始/停止する（0x34）。送れたら true。 */
    fun setAudioRec(start: Boolean): Boolean {
        if (!canCapture("audio", g5.capabilities.value.hasAudioRecord, "audio record")) return false
        InputEvents.noteAppCommand(G5Commands.AUDIO_REC)
        if (start) LocationLog.recordAsync("audio_start")
        g5.commands.audioRecord(start)
        return true
    }

    /** 切断中の送信はキューに滞留して再接続時に突然発火するため、入口で止める。 */
    private fun canCapture(what: String, supported: Boolean, missing: String): Boolean {
        if (g5.connection.value != ConnectionState.READY) {
            G5Log.i("CAPTURE $what blocked: ${g5.connection.value}")
            return false
        }
        if (!supported) {
            G5Log.i("CAPTURE $what blocked: no $missing")
            return false
        }
        if (g5.wifiTransferActive.value) {
            G5Log.i("CAPTURE $what blocked: wifi transfer")
            return false
        }
        return true
    }
}
