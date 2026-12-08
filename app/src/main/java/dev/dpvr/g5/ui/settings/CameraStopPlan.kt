package dev.dpvr.g5.ui.settings

import io.github.wettyserial.g5.state.ConnectionState

/**
 * 機器画面「カメラ停止」の判定。BLE が READY のときだけ押せる。録画中・配信中は確認ダイアログを挟む
 * （止めるとその録画・配信が途切れるため）。
 */
data class CameraStopPlan(val enabled: Boolean, val needsConfirm: Boolean)

fun cameraStopPlan(connection: ConnectionState, recording: Boolean, streaming: Boolean): CameraStopPlan =
    CameraStopPlan(
        enabled = connection == ConnectionState.READY,
        needsConfirm = recording || streaming,
    )
