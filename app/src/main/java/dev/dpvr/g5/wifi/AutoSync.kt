package dev.dpvr.g5.wifi

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import dev.dpvr.g5.R
import dev.dpvr.g5.core.AutoCaptureController
import dev.dpvr.g5.core.SettingsRepository
import dev.dpvr.g5.g5
import io.github.wettyserial.g5.G5Log
import io.github.wettyserial.g5.state.ConnectionState
import io.github.wettyserial.g5.state.WearState
import io.github.wettyserial.g5.wifi.G5WifiClient
import io.github.wettyserial.g5.wifi.GlassFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 自動同期。きっかけは 2 つ:
 *  - 充電が始まった（接続時に既に充電中も含む）
 *  - 未装着が [NOT_WORN_MS] 続いた
 * 写真（と録音）は設定 ON なら常に、動画は充電中のときだけ取る。
 * 装着状態は 0x45 を問い合わせないと分からないので、ON の間は [POLL_MS] ごとに問い合わせる。
 * ライブ中・転送中は Wi-Fi を奪わない（[G5WifiClient.fetchKinds] が断る）。失敗は通知で知らせる。
 */
object AutoSync {
    private const val NOT_WORN_MS = 5 * 60_000L
    private const val POLL_MS = 60_000L
    /** これ未満なら始めない（グラスは 13% 前後で Wi-Fi 起動を拒否する）。 */
    private const val MIN_BATTERY = 15
    /** 同じ日に何度も Wi-Fi を立てない間隔 */
    private const val COOLDOWN_MS = 10 * 60_000L
    private const val CHANNEL = "auto_sync"
    private const val NOTIFY_ID = 41
    private const val PREFS = "g5_auto_sync"
    /** 前回の自動同期を終えたときのグラスの件数と種別（同じなら取りに行かない） */
    private const val KEY_SYNCED_COUNT = "synced_count"
    private const val KEY_SYNCED_KINDS = "synced_kinds"
    /** 前回の自動同期を終えた時刻（ms）。同件数でも 24 時間以上たてば一覧を取り直す。 */
    private const val KEY_SYNCED_AT = "synced_at"
    internal const val FORCE_FETCH_AFTER_MS = 24 * 60 * 60_000L

    private val lock = Any()
    @Volatile private var lastRunAt = 0L
    private var attachedScope: CoroutineScope? = null

    private fun log(s: String) = G5Log.i("AUTO $s")

    /** 常駐サービスの scope で 1 回だけ呼ぶ（同一 scope に対して冪等、別 scope なら張り直す）。 */
    fun start(ctx: Context, scope: CoroutineScope) {
        synchronized(lock) {
            if (attachedScope === scope) return
            attachedScope = scope
        }
        val c = ctx.applicationContext
        val settings = SettingsRepository.get(c).settings
        val enabled = settings.map { it.autoSyncPhotos || it.autoSyncVideos }.distinctUntilChanged()

        // 充電開始（未接続 → 充電中で接続、も含む）
        scope.launch {
            var prev: Boolean? = null
            combine(g5.connection, g5.battery) { conn, b ->
                if (conn == ConnectionState.READY) b?.charging else null
            }.distinctUntilChanged().collect { charging ->
                if (charging == true && prev != true) {
                    // 0x53 は電池パーセントより先に来ることがあるので少し待ってから判断する
                    delay(3_000)
                    launchTrigger(scope, c, "charge")
                }
                prev = charging
            }
        }

        // 未装着が続いた
        scope.launch {
            var timer: Job? = null
            g5.wear.collect { w ->
                timer?.cancel()
                timer = if (w == WearState.NOT_WORN) {
                    launch {
                        delay(NOT_WORN_MS)
                        launchTrigger(scope, c, "not-worn")
                    }
                } else null
            }
        }

        // 装着状態の問い合わせ（ON かつ接続中・装着検出ありの間だけ）
        scope.launch {
            combine(enabled, g5.connection, g5.capabilities) { on, conn, caps ->
                on && conn == ConnectionState.READY && caps.hasWearDetect
            }.distinctUntilChanged().collectLatest { poll ->
                if (!poll) return@collectLatest
                // 次の値（OFF・切断）で取り消される
                while (true) {
                    g5.pollOnce()
                    delay(POLL_MS)
                }
            }
        }
    }

    /** 常駐サービスの破棄時に呼ぶ。古い scope を残すとサービス再生成時に張り直せない。 */
    fun detach(scope: CoroutineScope) {
        synchronized(lock) {
            if (attachedScope !== scope) return
            attachedScope = null
        }
        running?.cancel()
        running = null
    }

    @Volatile private var running: Job? = null

    private fun launchTrigger(scope: CoroutineScope, c: Context, reason: String) {
        if (running?.isActive == true) { log("skip $reason: running"); return }
        running = scope.launch { trigger(c, reason) }
    }

    private suspend fun trigger(c: Context, reason: String) {
        val s = SettingsRepository.get(c).settings.value
        val battery = g5.battery.value
        val charging = battery?.charging == true
        val kinds = buildSet {
            if (s.autoSyncPhotos) { add(GlassFile.Kind.PHOTO); add(GlassFile.Kind.AUDIO) }
            if (s.autoSyncVideos && charging) add(GlassFile.Kind.VIDEO)
        }
        if (kinds.isEmpty()) return
        if (g5.connection.value != ConnectionState.READY) return
        // 自動撮影・録画の最中に Wi-Fi を立てると、転送が終わるまで自動撮影が止まる（実機 2026-12-12）。
        if (AutoCaptureController.state.value.isActive) {
            log("skip $reason: auto capture active")
            return
        }
        if (g5.capture.value.video || g5.capture.value.audio) {
            log("skip $reason: recording")
            return
        }
        val now = System.currentTimeMillis()
        if (now - lastRunAt < COOLDOWN_MS) { log("skip $reason: cooldown"); return }
        if (battery != null && battery.percent < MIN_BATTERY) {
            log("skip $reason: battery ${battery.percent}%")
            notify(c, c.getString(R.string.auto_sync_skipped_battery, battery.percent))
            lastRunAt = now
            return
        }
        // グラスの件数（0x40）が 0、または前回完了と同件数・同種別で 24 時間未満なら Wi-Fi を立てない。
        // 手元の件数とは比べない（グラス再起動で番号が振り直され、名前で比べないと判断できない）
        g5.pollOnce()
        delay(2_500)
        val remote = g5.fileCount.value
        val prefs = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val synced = prefs.getInt(KEY_SYNCED_COUNT, -1)
        val syncedKinds = prefs.getString(KEY_SYNCED_KINDS, "") ?: ""
        val syncedAt = prefs.getLong(KEY_SYNCED_AT, 0L)
        val kindsKey = kinds.joinToString(",") { it.name }
        if (!shouldFetchAutoSync(remote, synced, kindsKey, syncedKinds, now, syncedAt)) {
            log("skip $reason: nothing new remote=$remote synced=$synced")
            return
        }
        if (!G5WifiClient.fetchKinds(c, kinds)) { log("skip $reason: wifi busy"); return }
        lastRunAt = now
        log("start $reason kinds=$kinds remote=$remote synced=$synced")
        // 結果を見届ける（失敗だけ通知する。成功は静かに）
        // 転送が固まったまま 1 時間 wifiTransferActive を立てない（自動撮影が止まる）。15 分で見切る
        val end = withTimeoutOrNull(15 * 60_000L) {
            G5WifiClient.transfer.drop(1).first {
                it is G5WifiClient.TransferState.Done || it is G5WifiClient.TransferState.Failed ||
                    it is G5WifiClient.TransferState.Idle
            }
        }
        log("end $reason $end")
        when (end) {
            null -> {
                // 15 分タイムアウト: 転送を止めてロックと wifiTransferActive を解放する
                G5WifiClient.stop()
                notify(c, c.getString(R.string.auto_sync_timeout))
            }
            is G5WifiClient.TransferState.Done -> {
                prefs.edit()
                    .putInt(KEY_SYNCED_COUNT, remote)
                    .putString(KEY_SYNCED_KINDS, kindsKey)
                    .putLong(KEY_SYNCED_AT, System.currentTimeMillis())
                    .apply()
            }
            is G5WifiClient.TransferState.Failed ->
                notify(c, c.getString(R.string.auto_sync_failed, end.error.text(c)))
            else -> Unit
        }
    }

    private fun notify(c: Context, text: String) {
        val nm = c.getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, c.getString(R.string.auto_sync_channel), NotificationManager.IMPORTANCE_DEFAULT),
            )
        }
        val open = c.packageManager.getLaunchIntentForPackage(c.packageName)?.let {
            PendingIntent.getActivity(c, NOTIFY_ID, it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE)
        }
        val n = Notification.Builder(c, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_glasses)
            .setContentTitle(c.getString(R.string.auto_sync_title))
            .setContentText(text)
            .setAutoCancel(true)
            .apply { open?.let { setContentIntent(it) } }
            .build()
        runCatching { nm.notify(NOTIFY_ID, n) }
    }
}

/** 自動同期で一覧を取りに行く（Wi-Fi を立てる）べきか判定する。 */
internal fun shouldFetchAutoSync(
    remoteCount: Int,
    syncedCount: Int,
    kindsKey: String,
    syncedKinds: String,
    nowMs: Long,
    syncedAtMs: Long,
    staleAfterMs: Long = AutoSync.FORCE_FETCH_AFTER_MS,
): Boolean {
    if (remoteCount == 0) return false
    if (remoteCount == syncedCount && kindsKey == syncedKinds) {
        return nowMs - syncedAtMs >= staleAfterMs
    }
    return true
}
