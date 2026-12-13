// SPDX-License-Identifier: Apache-2.0
package io.github.wettyserial.g5.ble

import io.github.wettyserial.g5.hasBluetoothScan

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

/** G5 のペアリングモードは BR/EDR inquiry にだけ出る(LE 広告なし)。クラシック探索→createBond。 */
// Bluetooth API を呼ぶ入口ごとに hasBluetoothConnect()/hasBluetoothScan() を確認する。
@SuppressLint("MissingPermission")
internal object G5Pairing {
    const val NAME_PREFIX = "DPVR"
    private val h = Handler(Looper.getMainLooper())
    private var registered = false
    @Volatile private var bonding = false
    /** createBond 中の MAC（BOND_STATE_CHANGED は name が null のことがあるためアドレスで照合する） */
    private var bondTarget: String? = null
    private var appCtx: Context? = null
    /** 関連付け・ボンド完了の通知（why = "associated" | "bonded"）。利用側はここで接続や常駐サービスを始める。 */
    @Volatile var onPaired: ((Context, String) -> Unit)? = null

    fun adapter(ctx: Context): BluetoothAdapter? =
        (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    /** ボンド済み G5。権限が無ければ null（初回起動で bondedDevices を触るとクラッシュする）。 */
    fun bonded(ctx: Context): BluetoothDevice? {
        if (!hasBluetoothConnect(ctx)) { G5BleTransport.log("PAIR bonded: BLUETOOTH_CONNECT 未付与"); return null }
        return runCatching {
            adapter(ctx)?.bondedDevices?.firstOrNull { it.name?.startsWith(NAME_PREFIX) == true }
        }.getOrNull()
    }

    const val REQ_ASSOCIATE = 42

    private fun cdm(ctx: Context) = ctx.getSystemService(android.companion.CompanionDeviceManager::class.java)

    /** CDM の G5 関連付け(無ければ null) */
    fun association(ctx: Context): android.companion.AssociationInfo? = runCatching {
        cdm(ctx)?.myAssociations?.firstOrNull {
            it.displayName?.startsWith(NAME_PREFIX) == true ||
                bonded(ctx)?.address.equals(it.deviceMacAddress?.toString(), true)
        }
    }.getOrNull()

    /**
     * CDM の関連付け(OS 標準の選択画面)。ボンド済み、またはペアリングモード(BR/EDR inquiry)の G5 が候補に出る。
     * 選ばれると onActivityResult(REQ_ASSOCIATE) に戻り、OS がボンドまで行う。
     */
    fun associate(act: android.app.Activity) {
        if (!hasBluetoothConnect(act) || !hasBluetoothScan(act)) {
            G5BleTransport.log("CDM skipped: 権限未付与")
            return
        }
        val filter = android.companion.BluetoothDeviceFilter.Builder()
            .setNamePattern(java.util.regex.Pattern.compile("^DPVR.*")).build()
        val req = android.companion.AssociationRequest.Builder().addDeviceFilter(filter).setSingleDevice(true).build()
        cdm(act)?.associate(req, act.mainExecutor, object : android.companion.CompanionDeviceManager.Callback() {
            @Suppress("DEPRECATION") // ActivityResultContracts への移行は MainActivity 側の登録が要る
            override fun onAssociationPending(s: android.content.IntentSender) {
                G5BleTransport.log("CDM pending"); act.startIntentSenderForResult(s, REQ_ASSOCIATE, null, 0, 0, 0)
            }

            override fun onAssociationCreated(a: android.companion.AssociationInfo) {
                G5BleTransport.log("CDM created id=${a.id} mac=${a.deviceMacAddress}")
                onAssociated(act, a)
            }

            override fun onFailure(e: CharSequence?) { G5BleTransport.log("CDM failure $e") }
        }) ?: G5BleTransport.log("CDM unavailable")
    }

    /** 関連付け後: 未ボンドなら createBond、存在監視を開始して常駐サービスを起こす */
    fun onAssociated(ctx: Context, a: android.companion.AssociationInfo) {
        if (!hasBluetoothConnect(ctx)) { G5BleTransport.log("CDM associated: 権限未付与"); return }
        val mac = a.deviceMacAddress?.toString()?.uppercase() ?: return
        val d = runCatching { adapter(ctx)?.getRemoteDevice(mac) }.getOrNull() ?: return
        if (d.bondState != BluetoothDevice.BOND_BONDED) { G5BleTransport.log("CDM not bonded: ペアリングモード待ち 3 分"); start(ctx, BOND_WAIT_MS) }
        @Suppress("DEPRECATION") // API 33 の startObservingDevicePresence を使う（API 36 の onDevicePresenceEvent は未追従）
        try { cdm(ctx)?.startObservingDevicePresence(mac); G5BleTransport.log("CDM observe $mac") }
        catch (e: Exception) { G5BleTransport.log("ERR observe ${e.message}") }
        onPaired?.invoke(ctx.applicationContext, "associated")
    }

    /** ボンド済みなら接続、無ければペアリングを始める */
    fun connectOrPair(ctx: Context) {
        val d = bonded(ctx)
        if (d != null) G5BleTransport.connect(ctx, d) else start(ctx)
    }

    fun ensureReceiver(ctx: Context) {
        if (registered) return
        appCtx = ctx.applicationContext
        val f = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_FOUND); addAction(BluetoothDevice.ACTION_PAIRING_REQUEST)
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED); addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
        }
        ctx.applicationContext.registerReceiver(rx, f, Context.RECEIVER_NOT_EXPORTED); registered = true
    }

    private fun unregister() {
        if (!registered) return
        registered = false
        h.removeCallbacks(timeoutTask)
        h.removeCallbacks(bondTimeoutTask)
        val c = appCtx ?: return
        runCatching { c.unregisterReceiver(rx) }
    }

    private var deadline = 0L

    /** クラシック探索→見つけたら createBond。waitMs の間はペアリングモードを待って探索を繰り返す */
    fun start(ctx: Context, waitMs: Long = 0) {
        if (!hasBluetoothConnect(ctx) || !hasBluetoothScan(ctx)) {
            G5BleTransport.log("ERR discovery: 権限未付与")
            return
        }
        val ad = adapter(ctx) ?: run { G5BleTransport.log("ERR no adapter"); return }
        ensureReceiver(ctx)
        bonding = false
        bondTarget = null
        deadline = System.currentTimeMillis() + waitMs
        h.removeCallbacks(timeoutTask)
        h.removeCallbacks(bondTimeoutTask)
        if (waitMs > 0) h.postDelayed(timeoutTask, waitMs)
        val started = runCatching { ad.startDiscovery() }.getOrDefault(false)
        G5BleTransport.log("DISCOVERY start=$started waitMs=$waitMs")
        // 開始失敗かつ待機なしだと DISCOVERY_FINISHED も来ないため受信登録を解除する
        if (!started && waitMs <= 0) unregister()
    }

    private fun waiting() = System.currentTimeMillis() < deadline
    private fun retry(c: Context) { G5BleTransport.log("DISCOVERY retry=${runCatching { adapter(c)?.startDiscovery() }.getOrNull()}") }

    /** ペアリングモード待ちの打ち切り。受信登録を残したままにしない。 */
    private val timeoutTask = Runnable {
        if (!bonding) { G5BleTransport.log("DISCOVERY timeout"); unregister() }
    }

    /** createBond 後に BOND_STATE_CHANGED が来ないときの打ち切り。 */
    private val bondTimeoutTask = Runnable {
        if (bonding) {
            G5BleTransport.log("BOND timeout")
            bonding = false
            bondTarget = null
            unregister()
        }
    }

    private val rx = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val d = i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
            val log = G5BleTransport::log
            when (i.action) {
                BluetoothDevice.ACTION_FOUND -> {
                    if (!hasBluetoothConnect(c)) return
                    val n = d?.name ?: i.getStringExtra(BluetoothDevice.EXTRA_NAME)
                    if (d != null && n?.startsWith(NAME_PREFIX) == true && !bonding) {
                        adapter(c)?.cancelDiscovery()
                        bondTarget = d.address
                        bonding = true
                        val created = runCatching { d.createBond() }.getOrDefault(false)
                        log("FOUND ${d.address} $n createBond=$created")
                        // createBond が false のまま bonding を立てると二度と探索し直さない
                        if (!created) {
                            bonding = false
                        } else {
                            h.removeCallbacks(bondTimeoutTask)
                            h.postDelayed(bondTimeoutTask, BOND_TIMEOUT_MS)
                        }
                    }
                }
                BluetoothDevice.ACTION_PAIRING_REQUEST ->
                    log("PAIRING_REQUEST variant=${i.getIntExtra(BluetoothDevice.EXTRA_PAIRING_VARIANT, -1)}")
                BluetoothDevice.ACTION_BOND_STATE_CHANGED -> {
                    val target = bondTarget ?: return
                    if (d == null || !d.address.equals(target, true)) return
                    val s = i.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1)
                    log("BOND ${d.address} -> $s")
                    if (s == BluetoothDevice.BOND_BONDED) {
                        h.removeCallbacks(bondTimeoutTask)
                        deadline = 0
                        bonding = false
                        unregister()
                        h.postDelayed({
                            onPaired?.invoke(c.applicationContext, "bonded")
                        }, 3000)
                    }
                    if (s == BluetoothDevice.BOND_NONE) {
                        h.removeCallbacks(bondTimeoutTask)
                        bonding = false
                        if (waiting()) retry(c) else { log("BOND failed: 探索終了"); unregister() }
                    }
                }
                BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> if (!bonding) {
                    if (waiting()) retry(c) else { log("DISCOVERY end: not found"); unregister() }
                }
            }
        }
    }

    private const val BOND_WAIT_MS = 180_000L
    private const val BOND_TIMEOUT_MS = 30_000L
}
