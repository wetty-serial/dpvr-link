package dev.dpvr.g5.service

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import dev.dpvr.g5.core.AutoCaptureController
import dev.dpvr.g5.g5
import dev.dpvr.g5.stream.LiveController
import io.github.wettyserial.g5.G5Log
import io.github.wettyserial.g5.wifi.G5WifiClient

/**
 * アプリの終了。ライブ系を止めてグラスのカメラ電源を切り（0x44）、BLE を切って張り直しをやめ、常駐サービスを止める。
 * 次にアプリを開くまで、起動・ACL・CDM 存在通知による自動起動もしない（[isStopped]）。
 * グラスの電源断そのものはプロトコルに無いので行わない（docs/SPEC.md §5）。
 */
object AppShutdown {
    private const val PREFS = "app_state"
    private const val KEY_STOPPED = "stopped"
    /** 0x44 を送り終えるまで切断を待つ時間。 */
    private const val DISCONNECT_DELAY_MS = 1_500L
    private val handler = Handler(Looper.getMainLooper())
    private var pendingDisconnect: Runnable? = null

    fun isStopped(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_STOPPED, false)

    /** 利用者がアプリを開いたら終了状態を解く。 */
    fun resume(ctx: Context) {
        pendingDisconnect?.let { handler.removeCallbacks(it) }
        pendingDisconnect = null
        if (!isStopped(ctx)) return
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_STOPPED, false).apply()
        G5Log.i("SHUTDOWN cleared")
    }

    fun shutdown(ctx: Context) {
        val app = ctx.applicationContext
        G5Log.i("SHUTDOWN start")
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_STOPPED, true).apply()
        // 自動撮影が録画中なら 0x24 を送ってから止める（グラスが録りっぱなしになるのを防ぐ）
        runCatching { AutoCaptureController.stop() }
        runCatching {
            val live = LiveController.get(app)
            live.stopRecording()
            live.stopStream()
            live.stopPreview()
        }
        G5WifiClient.powerDownCamera()
        pendingDisconnect?.let { handler.removeCallbacks(it) }
        val task = Runnable {
            pendingDisconnect = null
            g5.disconnect()
            app.stopService(Intent(app, G5ConnectionService::class.java))
            G5Log.i("SHUTDOWN done")
        }
        pendingDisconnect = task
        handler.postDelayed(task, DISCONNECT_DELAY_MS)
    }
}
