package dev.dpvr.g5.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import dev.dpvr.g5.R
import dev.dpvr.g5.ai.AiRuntime
import dev.dpvr.g5.ai.GlassImageBus
import io.github.wettyserial.g5.ble.G5BleTransport
import io.github.wettyserial.g5.ble.G5Pairing
import io.github.wettyserial.g5.ble.hasBluetoothConnect
import dev.dpvr.g5.core.AppActionSink
import io.github.wettyserial.g5.state.ConnectionState
import io.github.wettyserial.g5.state.GlassRepository
import dev.dpvr.g5.core.SettingsRepository
import dev.dpvr.g5.input.ActionDispatcher
import dev.dpvr.g5.input.ActionNames
import dev.dpvr.g5.input.InputEvents
import dev.dpvr.g5.input.InputMapping
import dev.dpvr.g5.media.WakeAudio
import dev.dpvr.g5.input.syncInputMapping
import dev.dpvr.g5.ui.MainActivity
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/** G5 との GATT を保つ常駐サービス(FGS connectedDevice)。切断されたら autoConnect で待ち受け直す。 */
class G5ConnectionService : Service() {
    companion object {
        private const val CH = "g5"
        private const val FGS_ID = 1
        const val ACTION_MIC = "dev.dpvr.g5.MIC"

        @Volatile private var instance: G5ConnectionService? = null

        fun mic(ctx: Context, sec: Int) {
            if (!hasRecordAudio(ctx)) { G5BleTransport.log("ERR mic: RECORD_AUDIO 未付与"); return }
            try {
                ctx.startForegroundService(
                    Intent(ctx, G5ConnectionService::class.java).setAction(ACTION_MIC).putExtra("sec", sec.coerceIn(1, 300)),
                )
            } catch (e: Exception) { G5BleTransport.log("ERR mic start ${e.javaClass.simpleName}: ${e.message}") }
        }

        /**
         * 常駐サービスの起動。バックグラウンドからの FGS は BLUETOOTH_CONNECT と G5 の関連付けが
         * 無いと OS に拒否され、5 秒後に ForegroundServiceDidNotStartInTimeException で強制終了する。
         * 起動前に確認し、満たさなければ起動しない。
         */
        fun start(ctx: Context, why: String) {
            if (!hasBluetoothConnect(ctx)) {
                G5BleTransport.log("SERVICE skip why=$why: BLUETOOTH_CONNECT 未付与")
                return
            }
            if (G5Pairing.bonded(ctx) == null && G5Pairing.association(ctx) == null) {
                G5BleTransport.log("SERVICE skip why=$why: G5 未関連付け")
                return
            }
            G5BleTransport.log("SERVICE start why=$why")
            try { ctx.startForegroundService(Intent(ctx, G5ConnectionService::class.java)) }
            catch (e: Exception) { G5BleTransport.log("ERR service start ${e.javaClass.simpleName}: ${e.message}") }
        }

        /** 録音中（連鎖ターン・GPT-Live）だけ FGS の type に microphone を足す（設計 §7.5-1）。 */
        fun setMicActive(active: Boolean) {
            val service = instance ?: run {
                G5BleTransport.log("SERVICE mic=$active skipped: service not running")
                return
            }
            service.h.post { service.setAiMicActive(active) }
        }

    }

    private val h = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Main.immediate + CoroutineExceptionHandler { _, e ->
            G5BleTransport.log("ERR service ${e.javaClass.simpleName}: ${e.message}")
        },
    )

    @Volatile private var aiMicActive = false
    @Volatile private var recordMicActive = false
    @Volatile private var foreground = false
    /** 現在の FGS が microphone 種別を含むか（含まないのに録音を始めない） */
    @Volatile private var micTypeActive = false
    private var micEndTask: Runnable? = null

    /** 録音中の要求（AI ターン/ライブ or 検証用 record）のどちらかが立っていれば microphone 種別。 */
    private val micActive: Boolean get() = aiMicActive || recordMicActive

    override fun onBind(i: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CH, getString(R.string.notification_channel_connected), NotificationManager.IMPORTANCE_LOW),
        )
        // AI の実体（VoiceTurn / ConversationStore / LiveVoice）はこの常駐サービスが所有する。
        // 画面の ViewModel が無くてもウェイクワード 0x97 と INVOKE_AI が動く（設定変更で作り直し）。
        AiRuntime.start(this)
        // 前回の Wi-Fi セッションが 0x44 を送れずに残っていたら、BLE が戻った時点で畳む（発熱・電池減対策）
        io.github.wettyserial.g5.wifi.G5WifiClient.attach(this)
        // 入力の正規化 → 割当 → 動作。撮影/録画/録音は AppActionSink が CaptureController へ渡す
        val d = ActionDispatcher(InputMapping, AppActionSink)
        // ライブ切替/配信切替は画面を開いていなくても効くよう LiveController を直接叩く
        AppActionSink.register(dev.dpvr.g5.input.ActionNames.TOGGLE_LIVE_VIEW) { dev.dpvr.g5.stream.LiveController.get(this).togglePreview() }
        AppActionSink.register(dev.dpvr.g5.input.ActionNames.TOGGLE_STREAM) { dev.dpvr.g5.stream.LiveController.get(this).toggleStream() }
        AppActionSink.register(dev.dpvr.g5.input.ActionNames.TOGGLE_LIVE_RECORD) { dev.dpvr.g5.stream.LiveController.get(this).toggleRecording() }
        AppActionSink.register(ActionNames.INVOKE_AI) { AiRuntime.invoke() }
        InputEvents.start(this)
        // 設定（唯一の正本）の割当表を InputMapping（実行側の写し）へ起動時と変更時に流す。
        // タップ割当は同じ場所で反映する（画面を開いていなくても FGS の MediaSession が受ける）。
        scope.launch {
            SettingsRepository.get(this@G5ConnectionService).settings.collect {
                syncInputMapping(it.actionMap)
                InputEvents.setTapCapture(it.tapCapture)
            }
        }
        scope.launch { InputEvents.events.collect { d.dispatch(it) } }
        // 通知本文を接続状態・電池残量に追従させる（§1.1-2 / §3 U2）
        scope.launch {
            combine(GlassRepository.connection, GlassRepository.battery) { c, b -> c to b }
                .collect { (connection, _) ->
                    // つながったら再接続の待ち時間を最短へ戻す
                    if (connection == ConnectionState.READY) reconnectAttempt = 0
                    updateNotification()
                }
        }
        WakeAudio.attach()
        // 自動同期（充電開始・未装着継続）と、保存先フォルダへの未複製分の複製
        dev.dpvr.g5.wifi.AutoSync.start(this, scope)
        scope.launch {
            val tree = SettingsRepository.get(this@G5ConnectionService).current().exportTreeUri
            if (tree.isNotEmpty()) dev.dpvr.g5.wifi.MediaExport.copyLibraryAsync(this@G5ConnectionService, tree)
        }
    }

    override fun onStartCommand(i: Intent?, flags: Int, id: Int): Int {
        val wantMic = i?.action == ACTION_MIC && hasRecordAudio(this)
        if (wantMic) recordMicActive = true
        // FGS を開始できなければ 5 秒後に OS が強制終了するので、ここで降りる
        if (!startForegroundWithTypes()) {
            recordMicActive = false
            return START_NOT_STICKY
        }
        if (wantMic && micTypeActive) {
            val sec = i?.getIntExtra("sec", 5)?.coerceIn(1, 300) ?: 5
            dev.dpvr.g5.media.G5AudioCapture.record(this, sec)
            micEndTask?.let { h.removeCallbacks(it) }
            val end = Runnable {
                micEndTask = null
                recordMicActive = false
                refreshForegroundTypes()
            }
            micEndTask = end
            h.postDelayed(end, (sec + 1) * 1000L)
        } else if (wantMic) {
            // RECORD_AUDIO はあるが microphone 種別を取れない（バックグラウンド起動など）: 録音しない
            G5BleTransport.log("ERR mic skipped: FGS microphone 不可")
            recordMicActive = false
            refreshForegroundTypes()
        }
        if (sync == null) sync = io.github.wettyserial.g5.proto.G5FileSync(G5BleTransport::log) { type, data ->
            val ext = if (data.size > 2 && data[0] == 0xFF.toByte() && data[1] == 0xD8.toByte()) "jpg" else "bin"
            val dir = getExternalFilesDir(null) ?: filesDir
            val f = java.io.File(dir, "aa15-t$type-${System.currentTimeMillis()}.$ext")
            // Binder スレッドで同期書込しない（BLE 受信を止めない）
            scope.launch(Dispatchers.IO) {
                runCatching { f.writeBytes(data) }
                    .onSuccess {
                        G5BleTransport.log("SYNC saved ${f.absolutePath} bytes=${data.size}")
                        GlassImageBus.publish(type, data)
                    }
                    .onFailure { G5BleTransport.log("ERR SYNC save ${it.javaClass.simpleName}") }
            }
        }
        G5BleTransport.onImage = { sync?.feed(it) }
        G5BleTransport.onDisconnected = { d -> scheduleReconnect(d) }
        if (!btRegistered) {
            registerReceiver(btRx, android.content.IntentFilter(android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED), RECEIVER_NOT_EXPORTED)
            btRegistered = true
        }
        ensureConnected()
        return START_STICKY
    }

    private var btRegistered = false
    private var sync: io.github.wettyserial.g5.proto.G5FileSync? = null

    private var reconnectAttempt = 0
    private var reconnectTask: Runnable? = null

    /**
     * connectedDevice + 録音中だけ microphone を付けて startForeground し直す。
     * microphone 種別を取れないときは connectedDevice だけで継続し、録音は開始しない。
     * どちらも失敗したら stopSelf()（5 秒後の ForegroundServiceDidNotStartInTimeException を避ける）。
     */
    private fun startForegroundWithTypes(): Boolean {
        val notification = buildNotification()
        val wantMic = micActive && hasRecordAudio(this)
        fun startWith(type: Int): Boolean = try {
            startForeground(FGS_ID, notification, type)
            foreground = true
            micTypeActive = type and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE != 0
            true
        } catch (e: Exception) {
            G5BleTransport.log("ERR startForeground type=$type ${e.javaClass.simpleName}: ${e.message}")
            false
        }
        if (wantMic && startWith(ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)) return true
        if (startWith(ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)) return true
        foreground = false
        micTypeActive = false
        G5BleTransport.log("ERR startForeground failed: stopSelf")
        stopSelf()
        return false
    }

    private fun setAiMicActive(active: Boolean) {
        if (aiMicActive == active) return
        aiMicActive = active
        G5BleTransport.log("SERVICE ai mic=$active (record=$recordMicActive)")
        refreshForegroundTypes()
    }

    private fun refreshForegroundTypes() {
        if (foreground) startForegroundWithTypes()
    }

    /** 常駐通知。タイトルはアプリ正式名、本文は接続状態・電池・録音状態に連動する。 */
    private fun buildNotification(): Notification {
        val connection = GlassRepository.connection.value
        val separator = getString(R.string.notification_separator)
        val text = formatNotificationText(
            status = getString(statusLabel(connection)),
            battery = if (connection == ConnectionState.READY) {
                GlassRepository.battery.value?.let { getString(R.string.notification_battery, it.percent) }
            } else {
                null
            },
            mic = if (micActive) getString(R.string.notification_mic) else null,
            separator = separator,
        )
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(this, CH)
            .setSmallIcon(R.drawable.ic_stat_glasses)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setShowWhen(false)
            .build()
    }

    /** 状態が変わったら同じ ID の通知を差し替える（startForeground は type 変更時だけ）。 */
    private fun updateNotification() {
        if (!foreground) return
        try {
            getSystemService(NotificationManager::class.java).notify(FGS_ID, buildNotification())
        } catch (e: Exception) {
            G5BleTransport.log("ERR notify ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    /**
     * 切断後の再接続。2→5→15→30→60 秒のバックオフ（READY で 0 に戻る）。
     * BT OFF・ボンド解除済みなら張り直さない。
     */
    private fun scheduleReconnect(d: BluetoothDevice) {
        if (!hasBluetoothConnect(this)) return
        val adapter = (getSystemService(BluetoothManager::class.java))?.adapter
        if (adapter?.isEnabled != true) { G5BleTransport.log("SERVICE reconnect skipped: BT off"); return }
        if (G5Pairing.bonded(this)?.address != d.address) { G5BleTransport.log("SERVICE reconnect skipped: not bonded"); return }
        val delay = reconnectDelayMs(reconnectAttempt)
        reconnectAttempt++
        G5BleTransport.log("SERVICE reconnect in ${delay}ms")
        val task = Runnable {
            reconnectTask = null
            G5BleTransport.connect(this, d, auto = true)
        }
        reconnectTask?.let { h.removeCallbacks(it) }
        reconnectTask = task
        h.postDelayed(task, delay)
    }

    private fun ensureConnected() {
        if (G5BleTransport.connected) return
        G5Pairing.bonded(this)?.let { G5BleTransport.connect(this, it, auto = true) } ?: G5BleTransport.log("SERVICE no bonded G5")
    }

    /** BT OFF では GATT の切断コールバックが来ないので、ここで捨てて ON で張り直す */
    private val btRx = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.getIntExtra(android.bluetooth.BluetoothAdapter.EXTRA_STATE, -1)) {
                android.bluetooth.BluetoothAdapter.STATE_TURNING_OFF, android.bluetooth.BluetoothAdapter.STATE_OFF -> G5BleTransport.reset("bt off")
                android.bluetooth.BluetoothAdapter.STATE_ON -> {
                    reconnectAttempt = 0
                    h.postDelayed({ G5BleTransport.log("BT on"); ensureConnected() }, 1500)
                }
            }
        }
    }

    override fun onDestroy() {
        instance = null
        scope.cancel()
        AiRuntime.stop()
        InputEvents.stop()
        WakeAudio.detach()
        // 通知/入力/受信のフックを残すと Service が強参照でリークする
        h.removeCallbacksAndMessages(null)
        micEndTask = null
        AppActionSink.unregister(ActionNames.TOGGLE_LIVE_VIEW)
        AppActionSink.unregister(ActionNames.TOGGLE_STREAM)
        AppActionSink.unregister(ActionNames.TOGGLE_LIVE_RECORD)
        AppActionSink.unregister(ActionNames.INVOKE_AI)
        G5BleTransport.onImage = null
        G5BleTransport.onDisconnected = null
        sync = null
        if (btRegistered) {
            runCatching { unregisterReceiver(btRx) }
            btRegistered = false
        }
        G5BleTransport.log("SERVICE destroy"); super.onDestroy()
    }
}

/** 録音権限。無いまま FGS の microphone 種別や AudioRecord を触ると落ちる。 */
private fun hasRecordAudio(ctx: Context): Boolean =
    ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

/** 通知本文の状態語（strings.xml）。接続試行は「接続中」と区別するため必ず専用の語を使う。 */
private fun statusLabel(connection: ConnectionState): Int = when (connection) {
    ConnectionState.READY -> R.string.status_connected
    ConnectionState.CONNECTING -> R.string.status_connecting
    ConnectionState.DISCONNECTED -> R.string.status_disconnected
}

/**
 * 通知本文の組み立て（純粋関数・単体テスト対象）。各部分は strings.xml で解決した文字列を渡す。
 * 例: status=接続済 / battery=電池 85% / mic=null → 「接続済・電池 85%」。録音中は電池より音声入力を優先する。
 */
internal fun formatNotificationText(
    status: String,
    battery: String?,
    mic: String?,
    separator: String,
): String = buildList {
    add(status)
    val detail = mic ?: battery
    if (detail != null) add(detail)
}.joinToString(separator)

/**
 * 切断→再接続の待ち時間（2→5→15→30→60 秒、以降は 60 秒）。弱電界で 2 秒周期の接続嵐を起こさない。
 * グラスを起こし続けると BT SoC のスリープが阻害され発熱・放電の原因になる。
 */
internal val RECONNECT_DELAYS_MS = longArrayOf(2_000L, 5_000L, 15_000L, 30_000L, 60_000L)

internal fun reconnectDelayMs(attempt: Int): Long =
    RECONNECT_DELAYS_MS[attempt.coerceIn(0, RECONNECT_DELAYS_MS.lastIndex)]
