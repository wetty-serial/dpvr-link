package dev.dpvr.g5.stream

import io.github.wettyserial.g5.G5Log

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.SystemClock
import dev.dpvr.g5.R
import dev.dpvr.g5.core.LiveRotation
import dev.dpvr.g5.core.LocationLog
import dev.dpvr.g5.wifi.MediaLibrary
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.nio.ByteBuffer

/**
 * ライブ映像（H.264 Annex-B）と音声（生 AAC）を、再エンコードせずに MP4 として端末へ録る。
 * 受信した AU をそのまま MediaMuxer へ渡すだけなので、RTSP 受信スレッドから [video] / [audio]、
 * UI スレッドから [start] / [stop] が来る。全体を 1 本のロックで直列化する。
 *
 * 書き込みは最初のキーフレームから（それ以前の AU と音声は捨てる）。pts はそのキーフレームを 0 とする。
 * 出力は `filesDir/media/LIVE_yyyyMMdd_HHmmss.mp4`（1 秒以内の録り直しは `-1` を付ける）。
 * ギャラリーは拡張子で動画と判定する。
 */
class LiveRecorder(context: Context) {

    sealed interface State {
        data object Idle : State
        data class Recording(val elapsedMs: Long, val bytes: Long) : State
        data class Failed(val reason: String) : State
    }

    private val app = context.applicationContext
    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state.asStateFlow()

    private val lock = Any()
    private val clock = RecorderClock()
    private var muxer: MediaMuxer? = null
    private var file: File? = null
    private var videoTrack = -1
    private var audioTrack = -1
    private var muxerStarted = false
    @Volatile private var active = false
    @Volatile private var startedAtMs = 0L
    @Volatile private var bytes = 0L
    private var ticker: Thread? = null

    /**
     * 録画を用意する。映像情報（サイズと SPS/PPS）が無ければ何も作らず Failed。
     * [rotation] は MP4 の orientation hint（再生側が時計回りに回す）。[audioConfig] が null なら映像だけ録る。
     */
    fun start(
        width: Int,
        height: Int,
        rotation: Int,
        sps: ByteArray?,
        pps: ByteArray?,
        audioConfig: ByteArray?,
        audioSampleRate: Int,
    ) {
        stop()
        if (sps == null || pps == null || width <= 0 || height <= 0) {
            G5Log.i("REC no video info ${width}x$height")
            _state.value = State.Failed(app.getString(R.string.live_reason_no_video))
            return
        }
        val dir = MediaLibrary.dir(app)
        val out = File(dir, uniqueLiveFileName(System.currentTimeMillis()) { File(dir, it).exists() })
        var created: MediaMuxer? = null
        try {
            val m = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            created = m
            m.setOrientationHint(LiveRotation.normalize(rotation))
            LocationLog.lastKnownLocation(app)?.let { loc ->
                runCatching { m.setLocation(loc.lat.toFloat(), loc.lon.toFloat()) }
            }
            LocationLog.recordAsync(app, "live_record")
            val v = m.addTrack(videoFormat(width, height, sps, pps))
            val a = if (audioConfig != null && audioConfig.isNotEmpty()) {
                m.addTrack(audioFormat(audioSampleRate, audioConfig))
            } else {
                -1
            }
            synchronized(lock) {
                muxer = m
                file = out
                videoTrack = v
                audioTrack = a
                muxerStarted = false
                clock.reset()
                bytes = 0
                startedAtMs = System.currentTimeMillis()
                active = true
            }
            _state.value = State.Recording(0, 0)
            startTicker()
            G5Log.i("REC start ${out.name} ${width}x$height rot=${LiveRotation.normalize(rotation)} audio=${a >= 0}")
        } catch (e: Exception) {
            G5Log.i("REC open ERR ${e.javaClass.simpleName}: ${e.message}")
            // addTrack 等の途中失敗で MediaMuxer を解放しないとネイティブリークになる
            runCatching { created?.release() }
            runCatching { out.delete() }
            _state.value = State.Failed(app.getString(R.string.live_rec_failed))
        }
    }

    /** 受信口に映像 AU が届いた（変換の前）。音ズレ補正の基準にする。 */
    fun noteVideoArrival(ptsUs: Long) {
        synchronized(lock) {
            if (muxer == null) return
            clock.noteVideoArrival(SystemClock.elapsedRealtimeNanos(), ptsUs)
        }
    }

    /** Annex-B の Access Unit。最初のキーフレームまでは捨てる。 */
    fun video(data: ByteArray, keyFrame: Boolean, ptsUs: Long) {
        synchronized(lock) {
            val m = muxer ?: return
            val pts = clock.videoPts(ptsUs, keyFrame) ?: return
            if (!muxerStarted) {
                runCatching { m.start() }.onFailure { fail(it); return }
                muxerStarted = true
            }
            if (videoTrack < 0) return
            runCatching {
                m.writeSampleData(videoTrack, ByteBuffer.wrap(data), info(data.size, pts, keyFrame))
                bytes += data.size
            }.onFailure { fail(it) }
        }
    }

    /** 生の AAC フレーム（ADTS 無し）。映像が始まる前の音声は捨てる。 */
    fun audio(data: ByteArray, ptsUs: Long) {
        synchronized(lock) {
            val m = muxer ?: return
            clock.noteAudioArrival(SystemClock.elapsedRealtimeNanos(), ptsUs)
            if (!muxerStarted || audioTrack < 0) return
            val pts = clock.audioPts(ptsUs) ?: return
            runCatching {
                m.writeSampleData(audioTrack, ByteBuffer.wrap(data), info(data.size, pts, false))
                bytes += data.size
            }.onFailure { fail(it) }
        }
    }

    /** 書き込みが始まる前に止めたら空ファイルを残さない。二重停止・未開始でも安全。 */
    fun stop() {
        ticker?.interrupt()
        ticker = null
        synchronized(lock) {
            active = false
            val m = muxer
            val out = file
            val started = muxerStarted
            muxer = null
            file = null
            videoTrack = -1
            audioTrack = -1
            muxerStarted = false
            clock.reset()
            var stoppedOk = false
            if (m != null) {
                if (started) {
                    stoppedOk = runCatching { m.stop() }
                        .onFailure { G5Log.i("REC stop ERR ${it.javaClass.simpleName}") }
                        .isSuccess
                }
                runCatching { m.release() }
            }
            // muxer.stop() 失敗時は壊れた MP4 を残さず後処理へ渡さない
            if (!stoppedOk || bytes <= 0) runCatching { out?.delete() }
            else out?.let { LiveStabilizer.processAsync(app, it) }
            G5Log.i("REC stop ${out?.name} bytes=$bytes started=$started ok=$stoppedOk")
            bytes = 0
            _state.value = State.Idle
        }
    }

    private fun fail(e: Throwable) {
        G5Log.i("REC ERR ${e.javaClass.simpleName}: ${e.message}")
        stop()
        _state.value = State.Failed(app.getString(R.string.live_rec_failed))
    }

    private fun startTicker() {
        ticker = Thread({
            try {
                while (active) {
                    Thread.sleep(500)
                    if (!active) break
                    // stop() が Idle にした後で Recording を書き戻さないよう原子的に更新する
                    _state.update { cur ->
                        if (cur is State.Recording) State.Recording(System.currentTimeMillis() - startedAtMs, bytes) else cur
                    }
                }
            } catch (_: InterruptedException) {
            } catch (t: Throwable) {
                G5Log.i("REC ticker ERR ${t.javaClass.simpleName}: ${t.message}")
            }
        }, "g5-rec").apply {
            isDaemon = true
            setUncaughtExceptionHandler { _, t ->
                G5Log.i("REC uncaught ${t.javaClass.simpleName}: ${t.message}")
            }
            start()
        }
    }

    private fun info(size: Int, ptsUs: Long, keyFrame: Boolean) = MediaCodec.BufferInfo().apply {
        set(0, size, ptsUs, if (keyFrame) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
    }

    /** MediaMuxer の AVC トラックは csd に開始コード付き SPS/PPS を要求する（デコーダと同じ形）。 */
    private fun videoFormat(width: Int, height: Int, sps: ByteArray, pps: ByteArray): MediaFormat =
        MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setByteBuffer("csd-0", ByteBuffer.wrap(START_CODE + sps))
            setByteBuffer("csd-1", ByteBuffer.wrap(START_CODE + pps))
        }

    /** SDP の config=（AudioSpecificConfig）をそのまま csd-0 にする。G5 は 1408 = AAC-LC 16 kHz mono。 */
    private fun audioFormat(sampleRate: Int, asc: ByteArray): MediaFormat =
        MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate.coerceAtLeast(1), 1).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setByteBuffer("csd-0", ByteBuffer.wrap(asc))
        }

    private companion object {
        val START_CODE = byteArrayOf(0, 0, 0, 1)
    }
}
