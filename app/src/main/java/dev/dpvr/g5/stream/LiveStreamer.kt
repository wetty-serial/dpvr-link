package dev.dpvr.g5.stream

import android.content.Context
import android.media.MediaCodec
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.pedro.common.ConnectChecker
import com.pedro.rtmp.rtmp.RtmpClient
import com.pedro.rtsp.rtsp.RtspClient
import com.pedro.srt.srt.SrtClient
import dev.dpvr.g5.R
import io.github.wettyserial.g5.ble.G5BleTransport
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
        data class Live(val kbps: Int, val elapsedSec: Long) : State
        data class Failed(val reason: String) : State
    }

    private val app = context.applicationContext
    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state.asStateFlow()

    @Volatile private var client: Client? = null
    private var ticker: Thread? = null
    @Volatile private var active = false
    @Volatile private var startedAt = 0L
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
            G5BleTransport.log("STREAM no sps/pps")
            _state.value = State.Failed(app.getString(R.string.live_reason_no_video))
            return
        }
        if (!hasInternet()) {
            G5BleTransport.log("STREAM no internet network")
            _state.value = State.Failed(app.getString(R.string.live_reason_no_network))
            return
        }
        val checker = object : ConnectChecker {
            override fun onConnectionStarted(url: String) {
                if (active) _state.value = State.Connecting
            }

            override fun onConnectionSuccess() {
                if (!active) return
                startedAt = System.currentTimeMillis()
                _state.value = State.Live(0, 0)
                G5BleTransport.log("STREAM live")
            }

            override fun onConnectionFailed(reason: String) {
                if (!active) return
                // ticker を止めずに Failed だけ立てると、失敗したまま「配信中」の帯域表示が回り続ける
                fail(app.getString(R.string.live_reason_connection_failed))
            }

            override fun onDisconnect() {
                G5BleTransport.log("STREAM disconnect")
                // stop() 経由（active=false）以外の切断は失敗として扱う
                if (active) fail(app.getString(R.string.live_reason_connection_failed))
            }

            override fun onAuthError() {
                if (active) fail(app.getString(R.string.live_reason_auth_failed))
            }

            override fun onAuthSuccess() {}
        }

        val c: Client = when (profile.protocol) {
            StreamProtocol.RTMP -> Rtmp(RtmpClient(checker))
            StreamProtocol.RTSP -> Rtsp(RtspClient(checker))
            StreamProtocol.SRT -> Srt(SrtClient(checker))
        }
        if (sps != null && pps != null) c.videoInfo(sps, pps)
        if (plan.audio) {
            c.audioInfo(audioSampleRate)
        } else {
            // 音声が無い配信で RootEncoder に偽の音声トラックを宣言させない
            c.onlyVideo()
        }
        client = c
        active = true
        _state.value = State.Connecting
        if (plan.immediate) {
            c.connect(profile.endpoint())
            startTicker()
        } else {
            pendingUrl = profile.endpoint()
            G5BleTransport.log("STREAM waiting for encoder sps/pps")
        }
    }

    /** 再エンコード後の SPS/PPS（開始コード無し）。接続待ちならここで接続する。 */
    fun setVideoInfo(sps: ByteArray, pps: ByteArray) {
        if (!active) return
        val c = client ?: return
        val failure = runCatching { c.videoInfo(sps, pps) }.exceptionOrNull()
        if (failure != null) {
            G5BleTransport.log("STREAM videoInfo ERR ${failure.javaClass.simpleName}")
            fail(app.getString(R.string.live_reason_no_video))
            return
        }
        val url = pendingUrl ?: return
        pendingUrl = null
        G5BleTransport.log("STREAM video info -> connect")
        c.connect(url)
        startTicker()
    }

    /** 接続前に諦める（トランスコーダの初期化失敗など）。 */
    fun fail(reason: String) {
        G5BleTransport.log("STREAM fail $reason")
        active = false
        pendingUrl = null
        ticker?.interrupt()
        ticker = null
        val c = client
        client = null
        runCatching { c?.disconnect() }
        _state.value = State.Failed(reason)
    }

    fun stop() {
        active = false
        pendingUrl = null
        ticker?.interrupt()
        ticker = null
        val c = client
        client = null
        runCatching { c?.disconnect() }
        _state.value = State.Idle
    }

    /** Annex-B の Access Unit。キーフレームは RTMP/RTSP/SRT のどれでも先頭に必要。 */
    fun sendVideo(data: ByteArray, ptsUs: Long, keyFrame: Boolean) {
        if (!active || pendingUrl != null) return
        val c = client ?: return
        val info = MediaCodec.BufferInfo().apply {
            set(0, data.size, ptsUs, if (keyFrame) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
        }
        runCatching { c.sendVideo(data, info) }
            .onFailure { G5BleTransport.log("STREAM video ERR ${it.javaClass.simpleName}") }
    }

    /** 生の AAC フレーム（ADTS 無し）。接続前（SPS/PPS 待ち）は送らない。 */
    fun sendAudio(data: ByteArray, ptsUs: Long) {
        if (!active || pendingUrl != null) return
        val c = client ?: return
        val info = MediaCodec.BufferInfo().apply { set(0, data.size, ptsUs, 0) }
        runCatching { c.sendAudio(data, info) }
            .onFailure { G5BleTransport.log("STREAM audio ERR ${it.javaClass.simpleName}") }
    }

    private fun startTicker() {
        ticker = Thread({
            var last = 0L
            try {
                while (active) {
                    Thread.sleep(1000)
                    if (!active) break
                    val c = client ?: break
                    val sent = c.bytes()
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
                G5BleTransport.log("STREAM ticker ERR ${t.javaClass.simpleName}: ${t.message}")
            }
        }, "g5-stream").apply {
            isDaemon = true
            setUncaughtExceptionHandler { _, t ->
                G5BleTransport.log("STREAM uncaught ${t.javaClass.simpleName}: ${t.message}")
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
