package dev.dpvr.g5.input

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.KeyEvent
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import io.github.wettyserial.g5.ble.G5BleTransport
import io.github.wettyserial.g5.ble.TAG
import io.github.wettyserial.g5.proto.G5Commands
import io.github.wettyserial.g5.proto.G5Frame

/**
 * 実機入力の事前実験（設計書 §5.4）。`op inputprobe` から N 秒間だけ有効になり、
 * logcat tag G5App に "PROBE " で始まる行を出す（KeyEvent・STREAM_MUSIC 音量変化・
 * aa14 全通知・0x45 の 1 秒ポーリング差分・正規化 InputEvent）。
 * 通常時は受信も登録もせず何もしない。
 */
object InputProbe {
    // AudioManager の同名定数は @hide。値は AOSP の文字列をそのまま使う。
    private const val ACTION_VOLUME_CHANGED = "android.media.VOLUME_CHANGED_ACTION"
    private const val EXTRA_VOLUME_STREAM_TYPE = "android.media.EXTRA_VOLUME_STREAM_TYPE"
    private const val EXTRA_VOLUME_STREAM_VALUE = "android.media.EXTRA_VOLUME_STREAM_VALUE"
    private const val EXTRA_PREV_VOLUME_STREAM_VALUE = "android.media.EXTRA_PREV_VOLUME_STREAM_VALUE"
    private const val POLL_MS = 1000L
    private val h = Handler(Looper.getMainLooper())

    @Volatile
    var enabled = false
        private set

    private var onEnd: (() -> Unit)? = null
    private var ctx: Context? = null
    private var receiverOn = false
    private var listenerOn = false
    private var last45: ByteArray? = null
    /** 前面/背面の購読。画面を開いたまま裏に回したら 1 秒ポーリングを止める */
    private var lifecycle: Lifecycle? = null

    private val stopOnBackground = object : DefaultLifecycleObserver {
        override fun onStop(owner: LifecycleOwner) {
            if (enabled) h.post { stop() }
        }
    }

    fun start(context: Context, seconds: Int, onEnd: () -> Unit) {
        stopTimers()
        val c = context.applicationContext
        ctx = c
        this.onEnd = onEnd
        enabled = true
        last45 = null
        if (!receiverOn) {
            // 音量ブロードキャストはシステム送信なので NOT_EXPORTED で受ける
            c.registerReceiver(volumeRx, IntentFilter(ACTION_VOLUME_CHANGED), Context.RECEIVER_NOT_EXPORTED)
            receiverOn = true
        }
        if (!listenerOn) {
            G5BleTransport.addFrameListener(frameListener)
            listenerOn = true
        }
        // アプリが背面（ON_STOP）になったら計測を止める（1 秒ポーリングを残さない）
        if (lifecycle == null) {
            runCatching {
                ProcessLifecycleOwner.get().lifecycle.also {
                    it.addObserver(stopOnBackground)
                    lifecycle = it
                }
            }.onFailure { log("ERR lifecycle ${it.javaClass.simpleName}") }
        }
        val sec = seconds.coerceIn(1, 600)
        log("start sec=$sec")
        h.post(poll)
        h.postDelayed(timeout, sec * 1000L)
    }

    fun stop() {
        lifecycle?.let { lc -> runCatching { lc.removeObserver(stopOnBackground) } }
        lifecycle = null
        if (!enabled) {
            stopTimers()
            return
        }
        enabled = false
        stopTimers()
        ctx?.let { unregister(it) }
        ctx = null
        last45 = null
        log("stop")
        val cb = onEnd
        onEnd = null
        cb?.invoke()
    }

    /** MediaSession の生 KeyEvent（InputEvents から） */
    fun rawKey(ke: KeyEvent) {
        if (!enabled) return
        log("KEY code=${ke.keyCode} action=${ke.action} downTime=${ke.downTime} eventTime=${ke.eventTime} repeat=${ke.repeatCount}")
    }

    /** 正規化した入力（InputEvents から） */
    fun normalized(e: InputEvent) {
        if (enabled) log("INPUT ${e.id}")
    }

    private fun stopTimers() {
        h.removeCallbacks(timeout)
        h.removeCallbacks(poll)
    }

    private fun unregister(context: Context) {
        if (receiverOn) {
            try {
                context.unregisterReceiver(volumeRx)
            } catch (e: IllegalArgumentException) {
                log("ERR unregister ${e.javaClass.simpleName}")
            }
            receiverOn = false
        }
        if (listenerOn) {
            G5BleTransport.removeFrameListener(frameListener)
            listenerOn = false
        }
    }

    private val timeout = Runnable { stop() }

    private val poll = object : Runnable {
        override fun run() {
            if (!enabled) return
            G5BleTransport.send(G5Commands.query(0x45))
            h.postDelayed(this, POLL_MS)
        }
    }

    // Binder スレッドから last45 を触らないよう Main に寄せる
    private val frameListener: (Int, ByteArray) -> Unit = { cmd, data -> h.post { onFrame(cmd, data) } }

    private fun onFrame(cmd: Int, data: ByteArray) {
        if (!enabled) return
        log("FRAME cmd=0x%02X %s len=%d data=%s".format(cmd, G5Commands.name(cmd), data.size, G5Frame.hex(data)))
        if (cmd != 0x45 || data.size < 7) return
        val prev = last45
        last45 = data.copyOf()
        if (prev == null || prev.size < 7) {
            log("0x45 diff=baseline")
            return
        }
        val diff = (0 until minOf(prev.size, data.size))
            .filter { prev[it] != data[it] }
            .joinToString(",") { "b$it ${prev[it].toInt() and 0xFF}->${data[it].toInt() and 0xFF}" }
            .ifEmpty { "none" }
        log("0x45 diff=$diff")
    }

    private val volumeRx = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (!enabled || intent == null) return
            if (intent.getIntExtra(EXTRA_VOLUME_STREAM_TYPE, -1) != AudioManager.STREAM_MUSIC) return
            log(
                "VOLUME index=${intent.getIntExtra(EXTRA_VOLUME_STREAM_VALUE, -1)}" +
                    " prev=${intent.getIntExtra(EXTRA_PREV_VOLUME_STREAM_VALUE, -1)}"
            )
        }
    }

    private fun log(s: String) {
        Log.i(TAG, "PROBE $s")
    }
}
