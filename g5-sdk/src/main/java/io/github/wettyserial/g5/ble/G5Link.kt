// SPDX-License-Identifier: Apache-2.0
package io.github.wettyserial.g5.ble

import io.github.wettyserial.g5.hasBluetoothConnect

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import io.github.wettyserial.g5.state.ConnectionState
import io.github.wettyserial.g5.state.GlassRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * ボンド済み G5 との GATT を保ち続ける。切断後は 2→5→15→30→60 秒のバックオフで張り直し、
 * BT OFF では GATT の切断コールバックが来ないので ACTION_STATE_CHANGED で捨てて ON で張り直す。
 */
@SuppressLint("MissingPermission")
internal object G5Link {
    private val h = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var app: Context? = null
    private var keep = false
    private var attempt = 0
    private var task: Runnable? = null
    private var readyJob: Job? = null
    private var btRegistered = false

    fun start(ctx: Context) {
        val c = ctx.applicationContext
        h.post {
            app = c
            keep = true
            G5BleTransport.onDisconnected = { d -> scheduleReconnect(d) }
            if (!btRegistered) {
                c.registerReceiver(btRx, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED), Context.RECEIVER_NOT_EXPORTED)
                btRegistered = true
            }
            if (readyJob == null) {
                // つながったら再接続の待ち時間を最短へ戻す
                readyJob = scope.launch { GlassRepository.connection.collect { if (it == ConnectionState.READY) attempt = 0 } }
            }
            ensureConnected()
        }
    }

    fun stop() {
        h.post {
            keep = false
            task?.let { h.removeCallbacks(it) }
            task = null
            G5BleTransport.onDisconnected = null
            readyJob?.cancel()
            readyJob = null
            if (btRegistered) {
                runCatching { app?.unregisterReceiver(btRx) }
                btRegistered = false
            }
            G5BleTransport.disconnect()
        }
    }

    private fun ensureConnected() {
        val c = app ?: return
        if (!keep || G5BleTransport.connected) return
        G5Pairing.bonded(c)?.let { G5BleTransport.connect(c, it, auto = true) } ?: G5BleTransport.log("LINK no bonded G5")
    }

    private fun scheduleReconnect(d: BluetoothDevice) {
        val c = app ?: return
        if (!keep || !hasBluetoothConnect(c)) return
        val adapter = c.getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter?.isEnabled != true) { G5BleTransport.log("SERVICE reconnect skipped: BT off"); return }
        if (G5Pairing.bonded(c)?.address != d.address) { G5BleTransport.log("SERVICE reconnect skipped: not bonded"); return }
        val delay = reconnectDelayMs(attempt)
        attempt++
        G5BleTransport.log("SERVICE reconnect in ${delay}ms")
        val r = Runnable {
            task = null
            if (keep) G5BleTransport.connect(c, d, auto = true)
        }
        task?.let { h.removeCallbacks(it) }
        task = r
        h.postDelayed(r, delay)
    }

    private val btRx = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)) {
                BluetoothAdapter.STATE_TURNING_OFF, BluetoothAdapter.STATE_OFF -> G5BleTransport.reset("bt off")
                BluetoothAdapter.STATE_ON -> {
                    attempt = 0
                    h.postDelayed({ G5BleTransport.log("BT on"); ensureConnected() }, 1500)
                }
            }
        }
    }
}

/**
 * 切断→再接続の待ち時間（2→5→15→30→60 秒、以降は 60 秒）。弱電界で 2 秒周期の接続嵐を起こさない。
 * グラスを起こし続けると BT SoC のスリープが阻害され発熱・放電の原因になる。
 */
internal val RECONNECT_DELAYS_MS = longArrayOf(2_000L, 5_000L, 15_000L, 30_000L, 60_000L)

internal fun reconnectDelayMs(attempt: Int): Long =
    RECONNECT_DELAYS_MS[attempt.coerceIn(0, RECONNECT_DELAYS_MS.lastIndex)]
