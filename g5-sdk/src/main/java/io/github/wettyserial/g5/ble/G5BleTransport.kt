// SPDX-License-Identifier: Apache-2.0
package io.github.wettyserial.g5.ble

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.*
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import io.github.wettyserial.g5.G5Log
import io.github.wettyserial.g5.hasBluetoothConnect
import io.github.wettyserial.g5.proto.Frame
import io.github.wettyserial.g5.proto.G5Commands
import io.github.wettyserial.g5.proto.G5Frame
import io.github.wettyserial.g5.proto.G5ForbiddenCommand
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

private fun u(s: String) = UUID.fromString("0000$s-0000-1000-8000-00805f9b34fb")

/**
 * G5 との GATT 接続 1 本を持つ。GATT 操作はすべて ops キューで直列化し、
 * 状態遷移とコールバックは main Handler 上でのみ触る（世代 ID で古い GATT の通知を捨てる）。
 */
// 権限の有無は hasBluetoothConnect()/hasBluetoothScan() で入口ごとに確認する。
@SuppressLint("MissingPermission")
internal object G5BleTransport {
    val SVC = u("aa12"); val WR = u("aa13"); val N_CMD = u("aa14"); val N_IMG = u("aa15")
    val BATT_SVC = u("180f"); val BATT_LVL = u("2a19"); private val CCCD = u("2902")

    /** 復号済みフレーム (cmd, data) の受け口 */
    @Volatile var onFrame: ((Int, ByteArray) -> Unit)? = null

    /** 複数の観測者（入力割当・入力プローブ）用。onFrame の後に呼ぶだけで挙動は変えない */
    private val frameListeners = CopyOnWriteArrayList<(Int, ByteArray) -> Unit>()
    fun addFrameListener(l: (Int, ByteArray) -> Unit) { frameListeners.add(l) }
    fun removeFrameListener(l: (Int, ByteArray) -> Unit) { frameListeners.remove(l) }
    /** aa14 で受けた全フレーム。複数購読可（連結フレームは decodeAll で展開） */
    private val _frames = MutableSharedFlow<Frame>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val frames: SharedFlow<Frame> = _frames.asSharedFlow()
    /** GATT 接続の段階。READY はサービス・通知設定まで完了した状態 */
    private val _link = MutableStateFlow(LinkState.DISCONNECTED)
    val link: StateFlow<LinkState> = _link.asStateFlow()
    enum class LinkState { DISCONNECTED, CONNECTING, READY }
    /** aa15 の生データの受け口 */
    @Volatile var onImage: ((ByteArray) -> Unit)? = null
    /** 切断(close 済み)の受け口。常駐サービスが再接続に使う */
    @Volatile var onDisconnected: ((BluetoothDevice) -> Unit)? = null
    val connected get() = gatt != null

    private val h = Handler(Looper.getMainLooper())
    @Volatile private var gatt: BluetoothGatt? = null
    @Volatile var ready = false; private set
    private val ops = ArrayDeque<(BluetoothGatt) -> Unit>()
    private var busy = false
    /** 現在の接続優先度（READY 時 LOW_POWER、aa15 転送中だけ HIGH） */
    @Volatile private var priority = BluetoothGatt.CONNECTION_PRIORITY_BALANCED
    private var priorityTask: Runnable? = null
    /** STATE_CONNECTED 後の握手（MTU・サービス探索・CCCD）が戻らないときのタイムアウト */
    private var handshakeTimeout: Runnable? = null

    fun log(s: String) = G5Log.i(s)

    fun connect(ctx: Context, d: BluetoothDevice, auto: Boolean = false) {
        if (gatt != null) { log("CONNECT skip: already ${d.address}"); return }
        if (!hasBluetoothConnect(ctx)) { log("ERR connect: BLUETOOTH_CONNECT 未付与"); return }
        log("CONNECT ${d.address} auto=$auto")
        val g = try {
            d.connectGatt(ctx.applicationContext, auto, cb, BluetoothDevice.TRANSPORT_LE)
        } catch (e: Exception) {
            log("ERR connectGatt ${e.javaClass.simpleName}: ${e.message}")
            null
        }
        if (g == null) return
        gatt = g
        // 新しい GATT は既定 BALANCED。READY で LOW_POWER を設定し直すため状態も戻す
        priority = BluetoothGatt.CONNECTION_PRIORITY_BALANCED
        _link.value = LinkState.CONNECTING
    }

    fun disconnect() {
        log("DISCONNECT")
        val g = gatt
        if (g == null) { _link.value = LinkState.DISCONNECTED; return }
        if (ready) {
            // 接続済み: 切断コールバックを受けてから捨てる
            runCatching { g.disconnect() }
        } else {
            // autoConnect 待機中は切断コールバックが来ない端末がある。ここで捨てて張り直せるようにする
            close(g, notify = true)
        }
    }

    /** BT OFF などでコールバックが来ないまま死んだ GATT を捨てる */
    fun reset(why: String) {
        log("RESET $why")
        val g = gatt
        h.post { resetOnMain(g) }
    }

    /** main スレッドでだけ呼ぶ。状態を捨てて GATT を閉じる。 */
    private fun resetOnMain(g: BluetoothGatt?) {
        run {
            ready = false
            busy = false
            ops.clear()
            priorityTask?.let { h.removeCallbacks(it) }
            priorityTask = null
            cancelHandshakeTimeout()
            h.removeCallbacksAndMessages(null) // op タイムアウト・書込待ちを捨てる
            priority = BluetoothGatt.CONNECTION_PRIORITY_BALANCED
            _link.value = LinkState.DISCONNECTED
            runCatching { g?.close() }
            if (gatt === g) gatt = null
        }
    }

    fun send(frame: ByteArray) {
        if (G5ForbiddenCommand.isForbiddenFrame(frame)) { log("BLOCKED cmd=0x%02X".format(frame[4].toInt() and 0xFF)); return }
        enqueue { g -> write(g, frame) }
    }

    private fun write(g: BluetoothGatt, frame: ByteArray) {
        val c = g.getService(SVC)?.getCharacteristic(WR) ?: run { log("ERR no aa13"); done(); return }
        log("TX ${G5Frame.hex(frame)}")
        // API 33 の writeCharacteristic は BluetoothStatusCodes を返す
        val st = runCatching { g.writeCharacteristic(c, frame, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) }
            .getOrDefault(-1)
        if (st != BluetoothStatusCodes.SUCCESS) { log("ERR writeCharacteristic st=$st"); done() }
    }

    fun readBattery() = enqueue { g ->
        val c = g.getService(BATT_SVC)?.getCharacteristic(BATT_LVL) ?: run { log("ERR no 2a19"); done(); return@enqueue }
        val ok = runCatching { g.readCharacteristic(c) }.getOrDefault(false)
        if (!ok) { log("ERR readCharacteristic 2a19"); done() }
    }

    private fun enqueue(op: (BluetoothGatt) -> Unit) = h.post {
        if (gatt == null) { log("ERR queue: not connected"); return@post }
        ops.addLast(op)
        pump()
    }

    private fun pump() {
        if (busy || !ready) return
        val g = gatt ?: return
        val op = ops.removeFirstOrNull() ?: return
        busy = true
        h.postDelayed(opTimeout, OP_TIMEOUT_MS)
        op(g)
    }

    /** op が 5 秒戻らなければ詰まりとみなして次へ進む（busy 永久固定の防止）。 */
    private val opTimeout = Runnable {
        log("ERR op timeout")
        busy = false
        pump()
    }

    /**
     * 実行中の op の完了。タイムアウトはここで必ず消す（消し忘れると 5 秒後に次の op の途中で busy を解いてしまう）。
     * [settleMs] は書込の後に GATT を休ませる時間。
     */
    private fun done(settleMs: Long = 0) {
        h.post {
            h.removeCallbacks(opTimeout)
            if (settleMs == 0L) { busy = false; pump() }
            else h.postDelayed({ busy = false; pump() }, settleMs)
        }
    }

    /** CCCD 失敗など、この接続では回復できない状態。捨ててサービスに張り直させる。 */
    private fun fail(why: String, g: BluetoothGatt) {
        log("ERR $why")
        // 状態の破棄と切断通知（G5Link の再接続予約）を main の同じ手順で行う。
        // 別々に post すると resetOnMain の removeCallbacksAndMessages が通知を消してしまう
        val device = g.device
        h.post {
            log("RESET $why")
            resetOnMain(g)
            onDisconnected?.invoke(device)
        }
    }

    private fun requestPriority(g: BluetoothGatt, wanted: Int, why: String) {
        if (g !== gatt) return
        if (priority == wanted) return
        val ok = runCatching { g.requestConnectionPriority(wanted) }.getOrDefault(false)
        if (ok) {
            priority = wanted
            log("PRIO ${priorityName(wanted)} $why")
        } else {
            log("ERR priority ${priorityName(wanted)} $why")
        }
    }

    private fun priorityName(p: Int): String = when (p) {
        BluetoothGatt.CONNECTION_PRIORITY_HIGH -> "HIGH"
        BluetoothGatt.CONNECTION_PRIORITY_LOW_POWER -> "LOW_POWER"
        else -> "BALANCED"
    }

    /** 画像を送らせる撮影（0x22 0x31）の直前に呼ぶ。最初の通知を待たずに接続間隔を詰めておく。 */
    fun prepareImageTransfer() { h.post { boostForTransfer() } }

    /** aa15（画像の一括転送）の受信中だけ接続間隔を詰める。データが 5 秒途切れたら LOW_POWER に戻す。 */
    private fun boostForTransfer() {
        val g = gatt ?: return
        if (priority != BluetoothGatt.CONNECTION_PRIORITY_HIGH) {
            requestPriority(g, BluetoothGatt.CONNECTION_PRIORITY_HIGH, "aa15")
        }
        priorityTask?.let { h.removeCallbacks(it) }
        val r = Runnable {
            priorityTask = null
            requestPriority(g, BluetoothGatt.CONNECTION_PRIORITY_LOW_POWER, "aa15 end")
        }
        priorityTask = r
        h.postDelayed(r, PRIORITY_BOOST_MS)
    }

    private fun startHandshakeTimeout(g: BluetoothGatt) {
        h.post {
            if (g !== gatt) return@post
            cancelHandshakeTimeout()
            val r = Runnable {
                handshakeTimeout = null
                if (g === gatt && _link.value != LinkState.READY) fail("handshake timeout", g)
            }
            handshakeTimeout = r
            h.postDelayed(r, HANDSHAKE_TIMEOUT_MS)
        }
    }

    private fun cancelHandshakeTimeout() {
        handshakeTimeout?.let { h.removeCallbacks(it) }
        handshakeTimeout = null
    }

    private fun close(g: BluetoothGatt, notify: Boolean) {
        h.post {
            h.removeCallbacks(opTimeout)
            priorityTask?.let { h.removeCallbacks(it) }
            priorityTask = null
            cancelHandshakeTimeout()
            // この GATT が現在の接続（または既に gatt を null にした直後）なら状態を必ず捨てる
            if (gatt === g || gatt == null) {
                gatt = null
                ready = false
                busy = false
                ops.clear()
                priority = BluetoothGatt.CONNECTION_PRIORITY_BALANCED
                _link.value = LinkState.DISCONNECTED
            }
            runCatching { g.close() }
            if (notify) onDisconnected?.invoke(g.device)
        }
    }

    private fun enableNotify(g: BluetoothGatt, c: BluetoothGattCharacteristic?) {
        if (c == null) return
        ops.addLast { gg ->
            if (gg !== gatt) { done(); return@addLast }
            val notifying = runCatching { gg.setCharacteristicNotification(c, true) }.getOrDefault(false)
            if (!notifying) log("ERR setCharacteristicNotification ${short(c.uuid)}")
            val d = c.getDescriptor(CCCD) ?: run { log("ERR no CCCD ${short(c.uuid)}"); fail("cccd missing", gg); return@addLast }
            val st = runCatching { gg.writeDescriptor(d, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) }
                .getOrDefault(BluetoothGatt.GATT_FAILURE)
            if (st != BluetoothGatt.GATT_SUCCESS) fail("writeDescriptor ${short(c.uuid)} st=$st", gg)
        }
    }

    private fun short(u: UUID) = u.toString().substring(4, 8)

    private val cb = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, st: Int, ns: Int) {
            // Binder スレッドから来る。状態の読み書きは main に揃える
            h.post { onConnectionStateChangeOnMain(g, st, ns) }
        }

        private fun onConnectionStateChangeOnMain(g: BluetoothGatt, st: Int, ns: Int) {
            log("STATE $ns status=0x%X".format(st))
            if (g !== gatt) { log("STATE ignore stale"); runCatching { g.close() }; return }
            when (ns) {
                BluetoothProfile.STATE_CONNECTED -> {
                    // 接続できたがサービス・通知はまだ。CONNECTING のまま MTU → 探索へ進む
                    _link.value = LinkState.CONNECTING
                    startHandshakeTimeout(g)
                    val mtu = runCatching { g.requestMtu(512) }.getOrDefault(false)
                    if (mtu) return
                    if (!runCatching { g.discoverServices() }.getOrDefault(false)) fail("discoverServices", g)
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    gatt = null
                    close(g, notify = true)
                }
            }
        }
        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, st: Int) {
            log("MTU $mtu")
            if (g !== gatt) return
            if (!runCatching { g.discoverServices() }.getOrDefault(false)) fail("discoverServices", g)
        }
        override fun onServicesDiscovered(g: BluetoothGatt, st: Int) {
            if (g !== gatt) return
            if (st != BluetoothGatt.GATT_SUCCESS) { fail("discover st=$st", g); return }
            val s = g.getService(SVC) ?: run { fail("no aa12", g); return }
            h.post {
                if (g !== gatt) return@post
                ops.clear()
                h.removeCallbacks(opTimeout)
                busy = false
                ready = true
                enableNotify(g, s.getCharacteristic(N_CMD))
                enableNotify(g, s.getCharacteristic(N_IMG))
                // 2a19 は空値（SPEC §3）なので通知購読しない。readBattery() の単発 read だけ残す。
                ops.addLast {
                    log("READY")
                    // 待機中は BLE を眠らせる: 2M PHY（未対応端末は無視される）＋長い接続間隔
                    runCatching {
                        g.setPreferredPhy(
                            BluetoothDevice.PHY_LE_2M_MASK,
                            BluetoothDevice.PHY_LE_2M_MASK,
                            BluetoothDevice.PHY_OPTION_NO_PREFERRED,
                        )
                    }
                    requestPriority(g, BluetoothGatt.CONNECTION_PRIORITY_LOW_POWER, "ready")
                    cancelHandshakeTimeout()
                    _link.value = LinkState.READY
                    done()
                }
                pump()
            }
        }
        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, st: Int) {
            log("CCCD ${short(d.characteristic.uuid)} st=$st")
            if (g !== gatt) return
            // 通知が有効化できないまま READY にすると応答が一切来ない。再接続してやり直す
            if (st != BluetoothGatt.GATT_SUCCESS) { fail("cccd st=$st", g); return }
            done()
        }
        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, st: Int) {
            if (st != BluetoothGatt.GATT_SUCCESS) log("ERR write st=$st")
            if (g !== gatt) return
            done(WRITE_SETTLE_MS)
        }
        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, v: ByteArray, st: Int) {
            if (st != BluetoothGatt.GATT_SUCCESS) log("ERR read st=$st")
            if (c.uuid == BATT_LVL) log("BATT2A19=${v.firstOrNull()?.toInt()?.and(0xFF)} st=$st")
            else log("READ ${short(c.uuid)} ${G5Frame.hex(v)}")
            if (g !== gatt) return
            done()
        }
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, v: ByteArray) {
            when (c.uuid) {
                N_CMD -> {
                    val list = G5Frame.decodeAll(v)
                    if (list.isEmpty()) log("RAW aa14 ${G5Frame.hex(v)}")
                    else list.forEach { f ->
                        log("RX cmd=0x%02X %s data=%s".format(f.cmd, G5Commands.name(f.cmd), G5Frame.hex(f.data)))
                        onFrame?.invoke(f.cmd, f.data); _frames.tryEmit(f)
                        frameListeners.forEach { it(f.cmd, f.data) }
                    }
                }
                N_IMG -> {
                    log("RAW aa15 len=${v.size} ${G5Frame.hex(v.copyOf(minOf(v.size, 16)))}")
                    // 画像の一括転送中だけ接続間隔を詰める（終了は 5 秒無受信で判定）
                    h.post { boostForTransfer() }
                    onImage?.invoke(v)
                }
                BATT_LVL -> log("BATT2A19=${v.firstOrNull()?.toInt()?.and(0xFF)}")
                else -> log("NOTIFY ${short(c.uuid)} ${G5Frame.hex(v)}")
            }
        }
    }

    /** 書込コールバック後の待ち。連続書込で GATT を詰まらせない最小限（公式アプリ相当）。 */
    private const val WRITE_SETTLE_MS = 80L
    /** 1 op の上限。超えたら busy を解いて次へ進む（書込応答が来ない端末対策）。 */
    private const val OP_TIMEOUT_MS = 5_000L
    /** aa15 転送中の HIGH 優先度を戻すまでの無受信時間 */
    private const val PRIORITY_BOOST_MS = 5_000L
    /** STATE_CONNECTED から READY までの握手タイムアウト */
    private const val HANDSHAKE_TIMEOUT_MS = 15_000L
}
