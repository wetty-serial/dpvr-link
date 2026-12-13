// SPDX-License-Identifier: Apache-2.0
package io.github.wettyserial.g5

import android.app.Activity
import android.bluetooth.BluetoothDevice
import android.companion.AssociationInfo
import android.content.Context
import io.github.wettyserial.g5.ble.G5BleTransport
import io.github.wettyserial.g5.ble.G5Link
import io.github.wettyserial.g5.ble.G5Pairing
import io.github.wettyserial.g5.proto.G5Commands
import io.github.wettyserial.g5.proto.G5FileSync
import io.github.wettyserial.g5.proto.VolumeTarget
import io.github.wettyserial.g5.state.ActionState
import io.github.wettyserial.g5.state.Battery
import io.github.wettyserial.g5.state.Capabilities
import io.github.wettyserial.g5.state.CaptureState
import io.github.wettyserial.g5.state.ConnectionState
import io.github.wettyserial.g5.state.GlassRepository
import io.github.wettyserial.g5.state.VolumeState
import io.github.wettyserial.g5.state.WearState
import io.github.wettyserial.g5.state.parseBatteryStatus
import io.github.wettyserial.g5.wifi.G5WifiClient
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import java.time.LocalDateTime
import java.util.concurrent.CopyOnWriteArrayList

/** SDK の入口。1 台のスマホにつなぐ G5 は 1 台なので、プロセス内で 1 つ。 */
object G5 {
    @Volatile private var client: G5Client? = null

    fun get(context: Context): G5Client =
        client ?: synchronized(this) { client ?: G5Client(context.applicationContext).also { client = it } }
}

/** グラスから届いた 1 フレーム（aa14 通知・応答）。 */
class G5Notification(val cmd: Int, val data: ByteArray)

/**
 * aa15 で受け取った画像（撮影 0x22 0x31 など）。[type] 1=サムネ, 2=HD 画像, 3=動画サムネ。
 * [complete] が false ならデータ通知が抜けている（抜けは 0 埋め。JPEG は途中から崩れる）。
 */
class G5Image(val type: Int, val bytes: ByteArray, val complete: Boolean = true)

/** グラスからの通知を型にしたもの。型に無い通知は [Other]。 */
sealed interface G5Event {
    /** グラスのボタンで撮影した（0x22）。 */
    data object PhotoTaken : G5Event
    /** グラスの操作で録画を始めた（0x23）。 */
    data object VideoStarted : G5Event
    /** 録音の開始/停止（0x34）。 */
    data class AudioRecording(val on: Boolean) : G5Event
    /** 音量（0x69）。 */
    data class Volume(val notification: Int, val media: Int, val call: Int) : G5Event
    /** 動作状態（0x45）。 */
    data class Action(val state: ActionState) : G5Event
    /** 充電・残量の自発通知（0x53）。 */
    data class BatteryStatus(val battery: Battery) : G5Event
    data class Other(val cmd: Int, val data: ByteArray) : G5Event
}

class G5Client internal constructor(private val app: Context) {
    // --- 状態 ---
    val connection: StateFlow<ConnectionState> get() = GlassRepository.connection
    val battery: StateFlow<Battery?> get() = GlassRepository.battery
    val wear: StateFlow<WearState> get() = GlassRepository.wear
    val capture: StateFlow<CaptureState> get() = GlassRepository.capture
    val fileCount: StateFlow<Int> get() = GlassRepository.fileCount
    val capabilities: StateFlow<Capabilities> get() = GlassRepository.capabilities
    /** Wi-Fi 転送中（このあいだ録画・録音は控える）。 */
    val wifiTransferActive: StateFlow<Boolean> get() = GlassRepository.wifiTransferActive
    /** グラス本体の音量（0x69）。まだ届いていなければ null。 */
    val volume: StateFlow<VolumeState?> get() = GlassRepository.volume

    /** 画面が前面の間だけ 0x45 / 0x40 を定期的に問い合わせる（呼んだ数だけ [stopPolling]）。 */
    fun startPolling() = GlassRepository.startPolling()
    fun stopPolling() = GlassRepository.stopPolling()
    fun pollOnce() = GlassRepository.pollOnce()
    /** アプリ全体が前面か（裏ではポーリングしない）。ProcessLifecycleOwner などから渡す。 */
    fun setAppForeground(foreground: Boolean) = GlassRepository.setAppForeground(foreground)

    // --- 通知 ---
    private val _events = MutableSharedFlow<G5Event>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val events: SharedFlow<G5Event> = _events.asSharedFlow()
    private val _images = MutableSharedFlow<G5Image>(extraBufferCapacity = 8, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val images: SharedFlow<G5Image> = _images.asSharedFlow()
    private val listeners = CopyOnWriteArrayList<(G5Notification) -> Unit>()

    /** 全フレームを受信スレッドで同期的に受け取る（順序が要る入力処理向け）。 */
    fun addNotificationListener(l: (G5Notification) -> Unit) { listeners.add(l) }
    fun removeNotificationListener(l: (G5Notification) -> Unit) { listeners.remove(l) }

    private val sync = G5FileSync(G5BleTransport::log) { type, data, complete -> _images.tryEmit(G5Image(type, data, complete)) }

    init {
        G5BleTransport.addFrameListener { cmd, data ->
            val n = G5Notification(cmd, data)
            listeners.forEach { it(n) }
            _events.tryEmit(toEvent(cmd, data))
        }
        G5BleTransport.onImage = { sync.feed(it) }
    }

    // --- 接続 ---
    /** ボンド済み G5 との接続を張り、切れたら張り直し続ける（BT OFF/ON を含む）。 */
    fun connect() = G5Link.start(app)
    /** 張り直しをやめて切断する。 */
    fun disconnect() = G5Link.stop()

    val pairing = Pairing()
    val commands = Commands()
    /** Wi-Fi 転送（一覧・取得・削除）とライブ用の Wi-Fi 接続。 */
    val wifi: G5WifiClient get() = G5WifiClient

    inner class Pairing {
        /** CDM の関連付け画面を出す。選ばれたら OS がボンドし、ボンド完了で [onPaired]。 */
        fun associate(activity: Activity) = G5Pairing.associate(activity)
        /** 関連付け画面の結果（onActivityResult）を受けたとき、または起動時に呼ぶ。未ボンドならペアリングモードを 3 分待つ。 */
        fun onAssociated() { G5Pairing.association(app)?.let { G5Pairing.onAssociated(app, it) } }
        fun association(): AssociationInfo? = G5Pairing.association(app)
        fun bondedDevice(): BluetoothDevice? = G5Pairing.bonded(app)
        /** 関連付けかボンドがあるか。 */
        val isPaired: Boolean get() = bondedDevice() != null || association() != null
        /** CDM を使わず、クラシック探索 → createBond を 1 回試す（ペアリングモードの G5 が要る）。 */
        fun discoverAndBond() = G5Pairing.start(app)
        /** 関連付け・ボンド完了（why = "associated" | "bonded"）。 */
        var onPaired: ((why: String) -> Unit)?
            get() = G5Pairing.onPaired?.let { f -> { why: String -> f(app, why) } }
            set(v) { G5Pairing.onPaired = v?.let { f -> { _: Context, why: String -> f(why) } } }
    }

    inner class Commands {
        /** 撮影（操作系）。[sendToPhone] なら保存せず aa15 で [images] に届く。 */
        fun photo(sendToPhone: Boolean = false) {
            if (sendToPhone) {
                // 転送が遅い接続間隔で始まるとグラスが通知を落とす。先に接続間隔を詰め、転送中は問い合わせを送らない
                G5BleTransport.prepareImageTransfer()
                G5BleTransport.send(G5Commands.photo(G5Commands.PHOTO_SEND))
                return
            }
            G5BleTransport.send(G5Commands.photo(G5Commands.PHOTO_SAVE))
            GlassRepository.onPhotoSent()
        }
        /** 録画の開始/停止（操作系）。 */
        fun video(start: Boolean) {
            G5BleTransport.send(if (start) G5Commands.videoStart() else G5Commands.videoStop())
            GlassRepository.onVideoSent(start)
        }
        /** 録音の開始/停止（操作系）。 */
        fun audioRecord(start: Boolean) {
            G5BleTransport.send(if (start) G5Commands.audioRecStart() else G5Commands.audioRecStop())
            GlassRepository.onAudioSent(start)
        }
        /** グラスの時計を合わせる（接続時にも自動で送る）。 */
        fun syncTime(now: LocalDateTime = LocalDateTime.now()) = G5BleTransport.send(G5Commands.timeSync(now))
        /** グラス本体の音量を設定する（0x70、操作系）。値は対象ごとの上限に丸める。 */
        fun volume(target: VolumeTarget, value: Int) = GlassRepository.setVolume(target, value)
        /** 電池・版・案件名などをまとめて読む（読取専用）。 */
        fun status() { G5Commands.statusFrames().forEach { G5BleTransport.send(it) }; G5BleTransport.readBattery() }
        /** 読取専用コマンドを 1 つ（[G5Commands.QUERY_SAFE] 以外は IllegalArgumentException）。 */
        fun query(cmd: Int) = G5BleTransport.send(G5Commands.query(cmd))
        /** 送れば戻せない・電源が落ちるなど影響の大きい操作。利用者の確認を取ってから呼ぶ。 */
        val dangerous = Dangerous()
    }

    inner class Dangerous {
        /** 再起動（0x60）。BT は約 5 秒で切れて張り直し、ISP は電源が落ちる。 */
        fun reboot() = G5BleTransport.send(G5Commands.reboot())
        /** グラス録画 1 本の長さ（0x02、秒）。 */
        fun recordLength(sec: Int) = GlassRepository.setRecordLength(sec)
        /** LED の明るさ（0x01）。0x30 低 / 0x31 中 / 0x32 高。 */
        fun ledBrightness(level: Int) = G5BleTransport.send(G5Commands.ledBrightness(level))
    }

    private fun toEvent(cmd: Int, data: ByteArray): G5Event {
        fun b(i: Int) = data.getOrNull(i)?.toInt()?.and(0xFF)
        return when (cmd) {
            G5Commands.PHOTO -> G5Event.PhotoTaken
            G5Commands.VIDEO_START -> G5Event.VideoStarted
            G5Commands.AUDIO_REC -> G5Event.AudioRecording(b(0) == 1)
            G5Commands.VOLUME -> if (data.size >= 3) G5Event.Volume(b(0)!!, b(1)!!, b(2)!!) else G5Event.Other(cmd, data)
            G5Commands.ACTION_SYNC -> ActionState.parse(data)?.let { G5Event.Action(it) } ?: G5Event.Other(cmd, data)
            G5Commands.BATTERY_STATUS -> parseBatteryStatus(data)?.let { G5Event.BatteryStatus(it) } ?: G5Event.Other(cmd, data)
            else -> G5Event.Other(cmd, data)
        }
    }
}
