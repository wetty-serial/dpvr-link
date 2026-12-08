package dev.dpvr.g5.core

import io.github.wettyserial.g5.state.ConnectionState
import io.github.wettyserial.g5.state.GlassRepository

import io.github.wettyserial.g5.ble.G5BleTransport
import dev.dpvr.g5.input.InputEvents
import io.github.wettyserial.g5.proto.G5Commands

/**
 * 撮影・録画・録音の送信口。接続状態 (READY) と能力・Wi-Fi 転送中の排他を見てから transport へ渡す。
 * 送信後は状態が返らない回があるため、GlassRepository が 1 秒後に 0x45/0x40 を読む。
 */
object CaptureController {

    /** 撮影を送れたら true。未接続・カメラ無しは送らずに false（UI が「指示送信」を出さない）。 */
    fun takePhoto(): Boolean {
        if (!ready("photo")) return false
        if (!GlassRepository.capabilities.value.hasCamera) {
            G5BleTransport.log("CAPTURE photo blocked: no camera")
            return false
        }
        G5BleTransport.send(G5Commands.photo(G5Commands.PHOTO_SAVE))
        InputEvents.noteAppCommand(G5Commands.PHOTO)
        GlassRepository.onPhotoSent()
        return true
    }

    /** AI 添付用: 保存せず aa15 で JPEG を送らせる（0x22 0x31）。 */
    fun photoForAi(): Boolean {
        if (!ready("photo")) return false
        if (!GlassRepository.capabilities.value.hasCamera) {
            G5BleTransport.log("CAPTURE photo blocked: no camera")
            return false
        }
        G5BleTransport.send(G5Commands.photo(G5Commands.PHOTO_SEND))
        InputEvents.noteAppCommand(G5Commands.PHOTO)
        return true
    }

    fun toggleVideo() {
        if (!ready("video")) return
        if (!GlassRepository.capabilities.value.hasVideo) {
            G5BleTransport.log("CAPTURE video blocked: no video")
            return
        }
        if (GlassRepository.wifiTransferActive.value) {
            G5BleTransport.log("CAPTURE video blocked: wifi transfer")
            return
        }
        val start = !GlassRepository.capture.value.video
        G5BleTransport.send(if (start) G5Commands.videoStart() else G5Commands.videoStop())
        InputEvents.noteAppCommand(if (start) G5Commands.VIDEO_START else G5Commands.VIDEO_STOP)
        GlassRepository.onVideoSent(start)
    }

    fun toggleAudioRec() {
        if (!ready("audio")) return
        if (!GlassRepository.capabilities.value.hasAudioRecord) {
            G5BleTransport.log("CAPTURE audio blocked: no audio record")
            return
        }
        if (GlassRepository.wifiTransferActive.value) {
            G5BleTransport.log("CAPTURE audio blocked: wifi transfer")
            return
        }
        val start = !GlassRepository.capture.value.audio
        G5BleTransport.send(if (start) G5Commands.audioRecStart() else G5Commands.audioRecStop())
        InputEvents.noteAppCommand(G5Commands.AUDIO_REC)
        GlassRepository.onAudioSent(start)
    }

    /** 切断中の送信はキューに滞留して再接続時に突然発火するため、入口で止める。 */
    private fun ready(what: String): Boolean {
        if (GlassRepository.connection.value == ConnectionState.READY) return true
        G5BleTransport.log("CAPTURE $what blocked: ${GlassRepository.connection.value}")
        return false
    }
}
