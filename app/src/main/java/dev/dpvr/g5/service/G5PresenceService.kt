package dev.dpvr.g5.service

import android.companion.AssociationInfo
import android.companion.CompanionDeviceService
import io.github.wettyserial.g5.ble.G5BleTransport
import io.github.wettyserial.g5.ble.hasBluetoothConnect

/** CDM の存在監視。G5 が見えた(BR/EDR 接続)ら常駐サービスを起こす。 */
class G5PresenceService : CompanionDeviceService() {
    @Deprecated("API 36+ は onDevicePresenceEvent 経由で呼ばれる")
    override fun onDeviceAppeared(a: AssociationInfo) {
        G5BleTransport.log("PRESENCE appeared ${a.deviceMacAddress}")
        // 権限が無いと FGS の connectedDevice 種別を取れず 5 秒後に強制終了する
        if (!hasBluetoothConnect(this)) return
        G5ConnectionService.start(this, "presence")
    }
    @Deprecated("API 36+ は onDevicePresenceEvent 経由で呼ばれる")
    override fun onDeviceDisappeared(a: AssociationInfo) {
        G5BleTransport.log("PRESENCE disappeared ${a.deviceMacAddress}")
    }
}
