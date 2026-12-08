package dev.dpvr.g5.service

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.github.wettyserial.g5.ble.G5BleTransport
import io.github.wettyserial.g5.ble.G5Pairing
import io.github.wettyserial.g5.ble.hasBluetoothConnect

/** 起動完了と G5 の ACL 接続(OS の自動再接続)を常駐サービスの起動契機にする。CDM の存在監視の予備。 */
// Bluetooth API を呼ぶ前に BLUETOOTH_CONNECT を確認する（初回起動・権限剥奪で落とさない）。
@SuppressLint("MissingPermission")
class G5BootReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        when (i.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> {
                // 起動直後は権限未付与・未関連付けのことがある。FGS を起こせない状態なら何もしない
                if (!canRun(c)) return
                G5ConnectionService.start(c, i.action!!.substringAfterLast('.'))
            }
            BluetoothDevice.ACTION_ACL_CONNECTED -> {
                if (!hasBluetoothConnect(c)) { G5BleTransport.log("BOOTRX acl: BLUETOOTH_CONNECT 未付与"); return }
                val d = runCatching {
                    i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                }.getOrNull()
                if (d?.name?.startsWith("DPVR") == true && canRun(c)) G5ConnectionService.start(c, "acl")
            }
            else -> G5BleTransport.log("BOOTRX ${i.action}")
        }
    }

    /** 常駐サービスは BLUETOOTH_CONNECT とボンド（または CDM 関連付け）が無いと起動しても接続できない。 */
    private fun canRun(c: Context): Boolean {
        if (!hasBluetoothConnect(c)) { G5BleTransport.log("BOOTRX skip: BLUETOOTH_CONNECT 未付与"); return false }
        if (G5Pairing.bonded(c) == null && G5Pairing.association(c) == null) {
            G5BleTransport.log("BOOTRX skip: G5 未関連付け"); return false
        }
        return true
    }
}
