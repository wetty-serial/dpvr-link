package dev.dpvr.g5.service

import dev.dpvr.g5.g5

import io.github.wettyserial.g5.G5
import io.github.wettyserial.g5.G5Log
import io.github.wettyserial.g5.G5Notification
import io.github.wettyserial.g5.proto.G5Commands

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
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
import io.github.wettyserial.g5.hasBluetoothConnect
import dev.dpvr.g5.core.AppActionSink
import dev.dpvr.g5.core.LocationLog
import io.github.wettyserial.g5.state.ConnectionState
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
        const val ACTION_AUTO_CAPTURE_STOP = "dev.dpvr.g5.AUTO_CAPTURE_STOP"

        @Volatile private var instance: G5ConnectionService? = null

        fun mic(ctx: Context, sec: Int) {
            if (!hasRecordAudio(ctx)) { G5Log.i("ERR mic: RECORD_AUDIO 未付与"); return }
            try {
                ctx.startForegroundService(
                    Intent(ctx, G5ConnectionService::class.java).setAction(ACTION_MIC).putExtra("sec", sec.coerceIn(1, 300)),
                )
            } catch (e: Exception) { G5Log.i("ERR mic start ${e.javaClass.simpleName}: ${e.message}") }
        }

        /**
         * 常駐サービスの起動。バックグラウンドからの FGS は BLUETOOTH_CONNECT と G5 の関連付けが
         * 無いと OS に拒否され、5 秒後に ForegroundServiceDidNotStartInTimeException で強制終了する。
         * 起動前に確認し、満たさなければ起動しない。
         */
        fun start(ctx: Context, why: String) {
            if (AppShutdown.isStopped(ctx)) {
                G5Log.i("SERVICE skip why=$why: アプリ終了中（次に開くまで起動しない）")
                return
            }
            if (!hasBluetoothConnect(ctx)) {
                G5Log.i("SERVICE skip why=$why: BLUETOOTH_CONNECT 未付与")
                return
            }
            if (!G5.get(ctx).pairing.isPaired) {
                G5Log.i("SERVICE skip why=$why: G5 未関連付け")
                return
            }
            G5Log.i("SERVICE start why=$why")
            try { ctx.startForegroundService(Intent(ctx, G5ConnectionService::class.java)) }
            catch (e: Exception) { G5Log.i("ERR service start ${e.javaClass.simpleName}: ${e.message}") }
        }

        /** 録音中（連鎖ターン・GPT-Live）だけ FGS の type に microphone を足す（設計 §7.5-1）。 */
        fun setMicActive(active: Boolean) {
            val service = instance ?: run {
                G5Log.i("SERVICE mic=$active skipped: service not running")
                return
            }
            service.h.post { service.setAiMicActive(active) }
        }

    }

    private val h = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Main.immediate + CoroutineExceptionHandler { _, e ->
            G5Log.i("ERR service ${e.javaClass.simpleName}: ${e.message}")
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

    /** グラス側の撮影・録画開始/停止・録音開始通知（0x22/0x23/0x24/0x34）で位置を記録する。 */
    private val locationNotifyListener: (G5Notification) -> Unit = { n ->
        when (n.cmd) {
            G5Commands.PHOTO -> LocationLog.recordAsync(this, "glass_photo")
            G5Commands.VIDEO_START -> LocationLog.recordAsync(this, "glass_video_start")
            G5Commands.VIDEO_STOP -> LocationLog.recordAsync(this, "glass_video_stop")
            G5Commands.AUDIO_REC -> if (n.data.isEmpty() || n.data[0].toInt() == 1) {
                LocationLog.recordAsync(this, "glass_audio_start")
            }
        }
    }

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
        g5.addNotificationListener(locationNotifyListener)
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
            combine(g5.connection, g5.battery) { c, b -> c to b }
                .collect { updateNotification() }
        }
        WakeAudio.attach()
        // 撮影 0x22 0x31 で aa15 に届いた画像を保存し、AI へ渡す（Binder スレッドで書き込まない）
        scope.launch {
            G5.get(this@G5ConnectionService).images.collect { img ->
                val data = img.bytes
                val ext = if (data.size > 2 && data[0] == 0xFF.toByte() && data[1] == 0xD8.toByte()) "jpg" else "bin"
                val f = java.io.File(getExternalFilesDir(null) ?: filesDir, "aa15-t${img.type}-${System.currentTimeMillis()}.$ext")
                launch(Dispatchers.IO) {
                    runCatching { f.writeBytes(data) }
                        .onSuccess {
                            G5Log.i("SYNC saved ${f.absolutePath} bytes=${data.size}")
                            GlassImageBus.publish(img.type, data)
                        }
                        .onFailure { G5Log.i("ERR SYNC save ${it.javaClass.simpleName}") }
                }
            }
        }
        // 自動同期（充電開始・未装着継続）と、保存先フォルダへの未複製分の複製
        dev.dpvr.g5.wifi.AutoSync.start(this, scope)
        dev.dpvr.g5.wifi.ClipMerger.observe(this, scope)
        // 自動撮影スケジューラ（間隔写真・間隔動画・無限録画）と常駐通知
        dev.dpvr.g5.core.AutoCaptureController.start(this, scope)
        dev.dpvr.g5.core.AutoCaptureNotifier.start(this, scope)
        // 消音チェック中の音量上書き（グラスのスワイプで戻されてもメディア音量 0 を維持する）
        dev.dpvr.g5.core.VolumeGuard.start(this, scope)
        // MCP 連携サーバー（設定が ON の間だけポート 8765 で待受ける）
        dev.dpvr.g5.mcp.McpRuntime.start(this, scope)
        scope.launch {
            val tree = SettingsRepository.get(this@G5ConnectionService).current().exportTreeUri
            if (tree.isNotEmpty()) dev.dpvr.g5.wifi.MediaExport.copyLibraryAsync(this@G5ConnectionService, tree)
        }
    }

    override fun onStartCommand(i: Intent?, flags: Int, id: Int): Int {
        if (i?.action == ACTION_AUTO_CAPTURE_STOP) {
            dev.dpvr.g5.core.AutoCaptureController.stop()
            if (foreground) return START_STICKY
        }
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
            G5Log.i("ERR mic skipped: FGS microphone 不可")
            recordMicActive = false
            refreshForegroundTypes()
        }
        G5.get(this).connect()
        return START_STICKY
    }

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
            G5Log.i("ERR startForeground type=$type ${e.javaClass.simpleName}: ${e.message}")
            false
        }
        if (wantMic && startWith(ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)) return true
        if (startWith(ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)) return true
        foreground = false
        micTypeActive = false
        G5Log.i("ERR startForeground failed: stopSelf")
        stopSelf()
        return false
    }

    private fun setAiMicActive(active: Boolean) {
        if (aiMicActive == active) return
        aiMicActive = active
        G5Log.i("SERVICE ai mic=$active (record=$recordMicActive)")
        refreshForegroundTypes()
    }

    private fun refreshForegroundTypes() {
        if (foreground) startForegroundWithTypes()
    }

    /** 常駐通知。タイトルはアプリ正式名、本文は接続状態・電池・録音状態に連動する。 */
    private fun buildNotification(): Notification {
        val connection = g5.connection.value
        val separator = getString(R.string.notification_separator)
        val text = formatNotificationText(
            status = getString(statusLabel(connection)),
            battery = if (connection == ConnectionState.READY) {
                g5.battery.value?.let { getString(R.string.notification_battery, it.percent) }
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
            G5Log.i("ERR notify ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    override fun onDestroy() {
        instance = null
        // 破棄する scope を controller / AutoSync に掴ませたままにしない（古い scope だと再生成時に動かない）
        dev.dpvr.g5.wifi.AutoSync.detach(scope)
        dev.dpvr.g5.core.AutoCaptureController.detach(scope)
        dev.dpvr.g5.mcp.McpRuntime.detach(scope)
        scope.cancel()
        AiRuntime.stop()
        InputEvents.stop()
        g5.removeNotificationListener(locationNotifyListener)
        WakeAudio.detach()
        // 通知/入力/受信のフックを残すと Service が強参照でリークする
        h.removeCallbacksAndMessages(null)
        micEndTask = null
        AppActionSink.unregister(ActionNames.TOGGLE_LIVE_VIEW)
        AppActionSink.unregister(ActionNames.TOGGLE_STREAM)
        AppActionSink.unregister(ActionNames.TOGGLE_LIVE_RECORD)
        AppActionSink.unregister(ActionNames.INVOKE_AI)
        G5Log.i("SERVICE destroy"); super.onDestroy()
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
