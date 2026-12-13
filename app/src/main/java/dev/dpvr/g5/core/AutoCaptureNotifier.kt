package dev.dpvr.g5.core

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import dev.dpvr.g5.R
import dev.dpvr.g5.service.G5ConnectionService
import io.github.wettyserial.g5.G5Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 自動撮影の常駐通知（設計 §5.3）。
 * [AutoCaptureController.state] を購読し、実行中は経過・件数と停止アクションを出し、
 * 自動停止時は停止理由を通知し、手動停止・待機時は通知を消す。
 */
object AutoCaptureNotifier {
    private const val CHANNEL = "auto_capture"
    private const val NOTIFY_ID = 42
    private const val STOP_REQ_CODE = 4201
    private const val UPDATE_INTERVAL_MS = 5_000L

    private val lock = Any()
    private var attachedScope: CoroutineScope? = null

    /** 常駐サービスの scope で 1 回だけ呼ぶ（同一 scope に対して冪等）。 */
    fun start(ctx: Context, scope: CoroutineScope) {
        synchronized(lock) {
            if (attachedScope === scope) return
            attachedScope = scope
        }
        val c = ctx.applicationContext
        scope.launch {
            var wasActive = false
            AutoCaptureController.state.collectLatest { state ->
                if (state.isActive) {
                    wasActive = true
                    while (isActive) {
                        notifyRunning(c, state)
                        delay(UPDATE_INTERVAL_MS)
                    }
                } else {
                    val reason = state.stopReason
                    val shouldNotifyStop =
                        wasActive &&
                            state.phase == AutoCapturePhase.STOPPED &&
                            reason != null &&
                            reason != AutoCaptureStopReason.USER
                    wasActive = false
                    if (shouldNotifyStop && reason != null) {
                        notifyStopped(c, reason)
                    } else {
                        cancel(c)
                    }
                }
            }
        }
    }

    private fun ensureChannel(nm: NotificationManager, c: Context) {
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL,
                    c.getString(R.string.auto_capture_title),
                    NotificationManager.IMPORTANCE_LOW,
                ),
            )
        }
    }

    private fun launchPendingIntent(c: Context): PendingIntent? =
        c.packageManager.getLaunchIntentForPackage(c.packageName)?.let {
            PendingIntent.getActivity(
                c,
                NOTIFY_ID,
                it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        }

    private fun stopPendingIntent(c: Context): PendingIntent =
        PendingIntent.getService(
            c,
            STOP_REQ_CODE,
            Intent(c, G5ConnectionService::class.java).setAction(G5ConnectionService.ACTION_AUTO_CAPTURE_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    private fun notifyRunning(c: Context, state: AutoCaptureState) {
        val nm = c.getSystemService(NotificationManager::class.java) ?: return
        ensureChannel(nm, c)
        val mode = state.mode ?: return
        val modeText = c.getString(autoCaptureModeLabelRes(mode))
        val elapsedSec = autoCaptureElapsedSec(state.startedAtMs)
        val elapsedText = formatAutoCaptureElapsed(elapsedSec)
        val countText = formatAutoCaptureCount(c, mode, state.count)
        val body = c.getString(R.string.auto_capture_notification_running, modeText, elapsedText, countText)
        val stopAction = Notification.Action.Builder(
            null as Icon?,
            c.getString(R.string.auto_capture_stop),
            stopPendingIntent(c),
        ).build()
        val n = Notification.Builder(c, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_glasses)
            .setContentTitle(c.getString(R.string.auto_capture_title))
            .setContentText(body)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .addAction(stopAction)
            .apply { launchPendingIntent(c)?.let { setContentIntent(it) } }
            .build()
        runCatching { nm.notify(NOTIFY_ID, n) }
            .onFailure { G5Log.i("ERR AUTOCAP notify ${it.javaClass.simpleName}: ${it.message}") }
    }

    private fun notifyStopped(c: Context, reason: AutoCaptureStopReason) {
        val nm = c.getSystemService(NotificationManager::class.java) ?: return
        ensureChannel(nm, c)
        val bodyRes = autoCaptureStopNotificationBodyRes(reason) ?: return
        val n = Notification.Builder(c, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_glasses)
            .setContentTitle(c.getString(R.string.auto_capture_title))
            .setContentText(c.getString(bodyRes))
            .setOngoing(false)
            .setAutoCancel(true)
            .apply { launchPendingIntent(c)?.let { setContentIntent(it) } }
            .build()
        runCatching { nm.notify(NOTIFY_ID, n) }
            .onFailure { G5Log.i("ERR AUTOCAP notify stop ${it.javaClass.simpleName}: ${it.message}") }
    }

    private fun cancel(c: Context) {
        val nm = c.getSystemService(NotificationManager::class.java) ?: return
        runCatching { nm.cancel(NOTIFY_ID) }
    }
}

internal fun autoCaptureModeLabelRes(mode: AutoCaptureMode): Int = when (mode) {
    AutoCaptureMode.PHOTO_INTERVAL -> R.string.auto_capture_mode_photo
    AutoCaptureMode.VIDEO_INTERVAL -> R.string.auto_capture_mode_video
    AutoCaptureMode.CONTINUOUS_VIDEO -> R.string.auto_capture_mode_continuous
    AutoCaptureMode.INFINITE_VIDEO -> R.string.auto_capture_mode_infinite
    AutoCaptureMode.INFINITE_AUDIO -> R.string.auto_capture_mode_infinite_audio
}

internal fun autoCaptureStopReasonLabelRes(reason: AutoCaptureStopReason): Int? = when (reason) {
    AutoCaptureStopReason.USER -> null
    AutoCaptureStopReason.BATTERY_LOW -> R.string.auto_capture_stop_battery_low
    AutoCaptureStopReason.STORAGE_FULL -> R.string.auto_capture_stop_storage_full
    AutoCaptureStopReason.RECONNECT_TIMEOUT -> R.string.auto_capture_stop_reconnect_timeout
    AutoCaptureStopReason.VIDEO_START_FAILED -> R.string.auto_capture_stop_video_start_failed
    AutoCaptureStopReason.LIVE_ACTIVE -> R.string.auto_capture_stop_live_active
    AutoCaptureStopReason.TOTAL_DURATION_REACHED -> R.string.auto_capture_stop_total_duration
    AutoCaptureStopReason.UNSUPPORTED -> R.string.auto_capture_stop_unsupported
}

/** 自動停止通知の本文リソース。容量不足のみ専用文言を返す。 */
internal fun autoCaptureStopNotificationBodyRes(reason: AutoCaptureStopReason): Int? = when (reason) {
    AutoCaptureStopReason.STORAGE_FULL -> R.string.auto_capture_notification_storage_full
    else -> autoCaptureStopReasonLabelRes(reason)
}

internal fun autoCaptureElapsedSec(startedAtMs: Long, nowMs: Long = System.currentTimeMillis()): Int {
    if (startedAtMs <= 0L) return 0
    return ((nowMs - startedAtMs).coerceAtLeast(0L) / 1_000L).toInt()
}

internal fun formatAutoCaptureElapsed(elapsedSec: Int): String {
    val safe = elapsedSec.coerceAtLeast(0)
    val h = safe / 3600
    val m = (safe % 3600) / 60
    val s = safe % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
}

internal fun formatAutoCaptureCount(c: Context, mode: AutoCaptureMode, count: Int): String =
    when (mode) {
        AutoCaptureMode.PHOTO_INTERVAL -> c.getString(R.string.auto_capture_count_photos, count)
        AutoCaptureMode.VIDEO_INTERVAL,
        AutoCaptureMode.CONTINUOUS_VIDEO,
        AutoCaptureMode.INFINITE_VIDEO,
        -> c.getString(R.string.auto_capture_count_clips, count)
        AutoCaptureMode.INFINITE_AUDIO -> c.getString(R.string.auto_capture_count_segments, count)
    }
