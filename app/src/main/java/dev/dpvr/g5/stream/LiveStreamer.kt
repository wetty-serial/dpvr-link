package dev.dpvr.g5.stream

import io.github.wettyserial.g5.G5Log

import android.content.Context
import android.media.MediaCodec
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.pedro.common.ConnectChecker
import com.pedro.rtmp.rtmp.RtmpClient
import com.pedro.rtsp.rtsp.RtspClient
import com.pedro.srt.srt.SrtClient
import dev.dpvr.g5.R
import dev.dpvr.g5.core.StreamProfile
import dev.dpvr.g5.core.StreamProtocol
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.nio.ByteBuffer

/**
 * グラスから受けた既エンコードの H.264 / AAC を、再エンコードせずに RTMP(S) / RTSP(S) / SRT へ送る。
 * 低レイヤーの RootEncoder クライアント（RtmpClient / RtspClient / SrtClient）を使う。
 *
 * preview（G5RtspClient）の AU をそのまま [sendVideo] / [sendAudio] へ渡す想定なので、
 * ここは受信スレッドから呼ばれるだけ。接続は非同期で、[state] が Live になったら送信が有効になる。
 */
class LiveStreamer(context: Context) {

    sealed interface State {
        data object Idle : State
        data object Connecting : State
        data class Reconnecting(val attempt: Int, val max: Int) : State
        data class Live(val kbps: Int, val elapsedSec: Long) : State
        data class Failed(val reason: String) : State

        val isActive: Boolean get() = this is Connecting || this is Reconnecting || this is Live
    }

    private class SessionConfig(
        val protocol: StreamProtocol,
        val url: String,
        val hasAudio: Boolean,
        val audioSampleRate: Int,
        @Volatile var sps: ByteArray?,
        @Volatile var pps: ByteArray?,
    )

    private val app = context.applicationContext
    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state.asStateFlow()

    private val lock = Any()
    @Volatile private var client: Client? = null
    private var ticker: Thread? = null
    private var reconnectThread: Thread? = null
    @Volatile private var active = false
    @Volatile private var startedAt = 0L
    @Volatile private var clientGen = 0L
    @Volatile private var reconnectAttempt = 0
    @Volatile private var sessionConfig: SessionConfig? = null
    /** 回転トランスコーダ経由: SPS/PPS が来るまで接続せず待つ URL。null なら接続済み。 */
    @Volatile private var pendingUrl: String? = null

    /**
     * SDP の SPS/PPS（と任意で音声レート）で接続を開始する。映像情報が無ければ Failed。
     * [deferVideo] のときは SPS/PPS を後から [setVideoInfo] で受け取り、それから接続する
     * （回転配信は再エンコード後の SPS/PPS しか使えないため）。
     */
    fun start(
        profile: StreamProfile,
        sps: ByteArray?,
        pps: ByteArray?,
        audioSampleRate: Int,
        deferVideo: Boolean = false,
    ) {
        stop()
        val plan = planStreamStart(deferVideo, sps, pps, audioSampleRate)
        if (!plan.video && !deferVideo) {
            G5Log.i("STREAM no sps/pps")
            _state.value = State.Failed(app.getString(R.string.live_reason_no_video))
            return
        }
        if (!hasInternet()) {
            G5Log.i("STREAM no internet network")
            _state.value = State.Failed(app.getString(R.string.live_reason_no_network))
            return
        }
        val cfg = SessionConfig(
            protocol = profile.protocol,
            url = profile.endpoint(),
            hasAudio = plan.audio,
            audioSampleRate = audioSampleRate,
            sps = sps?.copyOf(),
            pps = pps?.copyOf(),
        )
        val c: Client
        synchronized(lock) {
            val gen = ++clientGen
            c = createClient(profile.protocol, gen)
            configureClient(c, sps, pps, plan.audio, audioSampleRate)
            sessionConfig = cfg
            client = c
            reconnectAttempt = 0
            active = true
            _state.value = State.Connecting
            if (!plan.immediate) pendingUrl = cfg.url
        }
        if (plan.immediate) {
            c.connect(cfg.url)
            startTicker()
        } else {
            G5Log.i("STREAM waiting for encoder sps/pps")
        }
    }

    /** 再エンコード後の SPS/PPS（開始コード無し）。接続待ちならここで接続する。 */
    fun setVideoInfo(sps: ByteArray, pps: ByteArray) {
        if (!active) return
        val c = client ?: return
        sessionConfig?.let {
            it.sps = sps.copyOf()
            it.pps = pps.copyOf()
        }
        val failure = runCatching { c.videoInfo(sps, pps) }.exceptionOrNull()
        if (failure != null) {
            G5Log.i("STREAM videoInfo ERR ${failure.javaClass.simpleName}")
            fail(app.getString(R.string.live_reason_no_video))
            return
        }
        val url = pendingUrl ?: return
        pendingUrl = null
        G5Log.i("STREAM video info -> connect")
        c.connect(url)
        startTicker()
    }

    /** 接続前に諦める（トランスコーダの初期化失敗など）。 */
    fun fail(reason: String) {
        G5Log.i("STREAM fail $reason")
        closeSession(State.Failed(reason))
    }

    fun stop() {
        closeSession(State.Idle)
    }

    private fun closeSession(nextState: State) {
        val oldClient = resetSession()
        runCatching { oldClient?.disconnect() }
        _state.value = nextState
    }

    private fun configureClient(
        c: Client,
        sps: ByteArray?,
        pps: ByteArray?,
        hasAudio: Boolean,
        audioSampleRate: Int,
    ) {
        if (sps != null && pps != null) c.videoInfo(sps, pps)
        if (hasAudio) {
            c.audioInfo(audioSampleRate)
        } else {
            // 音声が無い配信で RootEncoder に偽の音声トラックを宣言させない
            c.onlyVideo()
        }
    }

    private fun resetSession(): Client? = synchronized(lock) {
        active = false
        clientGen++
        reconnectAttempt = 0
        pendingUrl = null
        sessionConfig = null
        reconnectThread?.interrupt()
        reconnectThread = null
        ticker?.interrupt()
        ticker = null
        val old = client
        client = null
        old
    }

    private fun createClient(protocol: StreamProtocol, gen: Long): Client {
        val checker = object : ConnectChecker {
            override fun onConnectionStarted(url: String) {
                synchronized(lock) {
                    if (!active || gen != clientGen) return
                    // 再接続中は「再接続中 n/5」を維持する
                    if (reconnectAttempt == 0) _state.value = State.Connecting
                }
            }

            override fun onConnectionSuccess() {
                synchronized(lock) {
                    if (!active || gen != clientGen) return
                    reconnectAttempt = 0
                    startedAt = System.currentTimeMillis()
                    _state.value = State.Live(0, 0)
                }
                G5Log.i("STREAM live")
            }

            override fun onConnectionFailed(reason: String) {
                handleDisconnect(gen, "failed: $reason")
            }

            override fun onDisconnect() {
                G5Log.i("STREAM disconnect")
                handleDisconnect(gen, "disconnect")
            }

            override fun onAuthError() {
                synchronized(lock) {
                    if (!active || gen != clientGen) return
                }
                fail(app.getString(R.string.live_reason_auth_failed))
            }

            override fun onAuthSuccess() {}
        }
        return when (protocol) {
            StreamProtocol.RTMP -> Rtmp(RtmpClient(checker))
            StreamProtocol.RTSP -> Rtsp(RtspClient(checker))
            StreamProtocol.SRT -> Srt(SrtClient(checker))
        }
    }

    private sealed interface DisconnectAction {
        data object Ignore : DisconnectAction
        data object Exhausted : DisconnectAction
        class Retry(val oldClient: Client?, val attempt: Int, val delayMs: Long, val waitGen: Long) : DisconnectAction
    }

    private fun handleDisconnect(gen: Long, cause: String) {
        val action: DisconnectAction = synchronized(lock) {
            // stop() 後や古いクライアントからの重複コールバックは無視する
            if (!active || gen != clientGen) {
                DisconnectAction.Ignore
            } else {
                val nextAttempt = reconnectAttempt + 1
                val d = streamReconnectDelayMs(nextAttempt)
                if (d == null) {
                    DisconnectAction.Exhausted
                } else {
                    reconnectAttempt = nextAttempt
                    val waitGen = ++clientGen
                    val oldClient = client
                    client = null
                    _state.value = State.Reconnecting(nextAttempt, STREAM_RECONNECT_MAX)
                    DisconnectAction.Retry(oldClient, nextAttempt, d, waitGen)
                }
            }
        }
        val retry = when (action) {
            DisconnectAction.Ignore -> return
            DisconnectAction.Exhausted -> {
                fail(app.getString(R.string.live_reason_connection_failed))
                return
            }
            is DisconnectAction.Retry -> action
        }
        G5Log.i("STREAM reconnect ${retry.attempt}/$STREAM_RECONNECT_MAX in ${retry.delayMs}ms ($cause)")
        runCatching { retry.oldClient?.disconnect() }
        val t = Thread({
            try {
                Thread.sleep(retry.delayMs)
            } catch (_: InterruptedException) {
                return@Thread
            }
            reconnect(retry.waitGen)
        }, "g5-stream-reconnect").apply {
            isDaemon = true
            setUncaughtExceptionHandler { _, e ->
                G5Log.i("STREAM reconnect uncaught ${e.javaClass.simpleName}: ${e.message}")
            }
        }
        val shouldStart = synchronized(lock) {
            if (active && clientGen == retry.waitGen) {
                reconnectThread = t
                true
            } else {
                false
            }
        }
        if (shouldStart) t.start()
    }

    private fun reconnect(waitGen: Long) {
        val cfg: SessionConfig
        val newClient: Client
        val newGen: Long
        synchronized(lock) {
            if (!active || clientGen != waitGen) return
            cfg = sessionConfig ?: return
            newGen = ++clientGen
            newClient = createClient(cfg.protocol, newGen)
            configureClient(newClient, cfg.sps, cfg.pps, cfg.hasAudio, cfg.audioSampleRate)
            client = newClient
            reconnectThread = null
        }
        G5Log.i("STREAM reconnecting $reconnectAttempt/$STREAM_RECONNECT_MAX")
        runCatching { newClient.connect(cfg.url) }
            .onFailure {
                G5Log.i("STREAM reconnect ERR ${it.javaClass.simpleName}")
                handleDisconnect(newGen, "connect-ex")
            }
    }

    /** Annex-B の Access Unit。キーフレームは RTMP/RTSP/SRT のどれでも先頭に必要。 */
    fun sendVideo(data: ByteArray, ptsUs: Long, keyFrame: Boolean) {
        if (!active || pendingUrl != null) return
        val c = client ?: return
        val info = MediaCodec.BufferInfo().apply {
            set(0, data.size, ptsUs, if (keyFrame) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
        }
        runCatching { c.sendVideo(data, info) }
            .onFailure { G5Log.i("STREAM video ERR ${it.javaClass.simpleName}") }
    }

    /** 生の AAC フレーム（ADTS 無し）。接続前（SPS/PPS 待ち）は送らない。 */
    fun sendAudio(data: ByteArray, ptsUs: Long) {
        if (!active || pendingUrl != null) return
        val c = client ?: return
        val info = MediaCodec.BufferInfo().apply { set(0, data.size, ptsUs, 0) }
        runCatching { c.sendAudio(data, info) }
            .onFailure { G5Log.i("STREAM audio ERR ${it.javaClass.simpleName}") }
    }

    private fun startTicker() {
        ticker = Thread({
            var last = 0L
            try {
                while (active) {
                    Thread.sleep(1000)
                    if (!active) break
                    val c = client ?: continue
                    val sent = c.bytes()
                    if (sent < last) last = 0L
                    val kbps = (((sent - last) * 8) / 1000).toInt().coerceAtLeast(0)
                    last = sent
                    // stop()/fail() が入れた値を上書きしないよう原子的に更新する
                    _state.update { cur ->
                        if (cur is State.Live) State.Live(kbps, (System.currentTimeMillis() - startedAt) / 1000) else cur
                    }
                }
            } catch (_: InterruptedException) {
            } catch (t: Throwable) {
                // c.bytes() などで例外が出ても ticker スレッドを落とさない
                G5Log.i("STREAM ticker ERR ${t.javaClass.simpleName}: ${t.message}")
            }
        }, "g5-stream").apply {
            isDaemon = true
            setUncaughtExceptionHandler { _, t ->
                G5Log.i("STREAM uncaught ${t.javaClass.simpleName}: ${t.message}")
            }
            start()
        }
    }

    private fun hasInternet(): Boolean {
        val cm = app.getSystemService(ConnectivityManager::class.java) ?: return false
        val network = cm.activeNetwork ?: return false
        return cm.getNetworkCapabilities(network)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    }

    private interface Client {
        fun videoInfo(sps: ByteArray, pps: ByteArray)
        fun audioInfo(sampleRate: Int)
        fun onlyVideo()
        fun connect(url: String)
        fun sendVideo(data: ByteArray, info: MediaCodec.BufferInfo)
        fun sendAudio(data: ByteArray, info: MediaCodec.BufferInfo)
        fun bytes(): Long
        fun disconnect()
    }

    private class Rtmp(private val c: RtmpClient) : Client {
        override fun videoInfo(sps: ByteArray, pps: ByteArray) =
            c.setVideoInfo(ByteBuffer.wrap(sps), ByteBuffer.wrap(pps), null)

        override fun audioInfo(sampleRate: Int) = c.setAudioInfo(sampleRate, false)
        override fun onlyVideo() = c.setOnlyVideo(true)
        override fun connect(url: String) = c.connect(url)
        override fun sendVideo(data: ByteArray, info: MediaCodec.BufferInfo) =
            c.sendVideo(ByteBuffer.wrap(data), info)

        override fun sendAudio(data: ByteArray, info: MediaCodec.BufferInfo) =
            c.sendAudio(ByteBuffer.wrap(data), info)

        override fun bytes(): Long = c.bytesSend
        override fun disconnect() = c.disconnect()
    }

    private class Rtsp(private val c: RtspClient) : Client {
        override fun videoInfo(sps: ByteArray, pps: ByteArray) =
            c.setVideoInfo(ByteBuffer.wrap(sps), ByteBuffer.wrap(pps), null)

        override fun audioInfo(sampleRate: Int) = c.setAudioInfo(sampleRate, false)
        override fun onlyVideo() = c.setOnlyVideo(true)
        override fun connect(url: String) = c.connect(url)
        override fun sendVideo(data: ByteArray, info: MediaCodec.BufferInfo) =
            c.sendVideo(ByteBuffer.wrap(data), info)

        override fun sendAudio(data: ByteArray, info: MediaCodec.BufferInfo) =
            c.sendAudio(ByteBuffer.wrap(data), info)

        override fun bytes(): Long = c.bytesSend
        override fun disconnect() = c.disconnect()
    }

    private class Srt(private val c: SrtClient) : Client {
        override fun videoInfo(sps: ByteArray, pps: ByteArray) =
            c.setVideoInfo(ByteBuffer.wrap(sps), ByteBuffer.wrap(pps), null)

        override fun audioInfo(sampleRate: Int) = c.setAudioInfo(sampleRate, false)
        override fun onlyVideo() = c.setOnlyVideo(true)
        override fun connect(url: String) = c.connect(url)
        override fun sendVideo(data: ByteArray, info: MediaCodec.BufferInfo) =
            c.sendVideo(ByteBuffer.wrap(data), info)

        override fun sendAudio(data: ByteArray, info: MediaCodec.BufferInfo) =
            c.sendAudio(ByteBuffer.wrap(data), info)

        override fun bytes(): Long = c.bytesSend
        override fun disconnect() = c.disconnect()
    }
}

internal const val STREAM_RECONNECT_MAX = 5
private val STREAM_RECONNECT_DELAYS_MS = longArrayOf(2_000L, 4_000L, 8_000L, 16_000L, 30_000L)

/** 配信の自動再接続を継続できるか（1..max なら true）。 */
internal fun shouldReconnectStream(
    nextAttempt: Int,
    maxAttempts: Int = STREAM_RECONNECT_MAX,
): Boolean = nextAttempt in 1..maxAttempts

/** 配信の自動再接続までの待ち時間（ms）。2→4→8→16→30 秒、上限超過は null。 */
internal fun streamReconnectDelayMs(
    nextAttempt: Int,
    maxAttempts: Int = STREAM_RECONNECT_MAX,
): Long? {
    if (!shouldReconnectStream(nextAttempt, maxAttempts)) return null
    val idx = (nextAttempt - 1).coerceAtMost(STREAM_RECONNECT_DELAYS_MS.lastIndex)
    return STREAM_RECONNECT_DELAYS_MS[idx]
}
