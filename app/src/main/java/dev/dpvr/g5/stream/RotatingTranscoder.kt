package dev.dpvr.g5.stream

import io.github.wettyserial.g5.G5Log

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.EGLExt
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.graphics.SurfaceTexture
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import dev.dpvr.g5.core.LiveRotation
import io.github.wettyserial.g5.rtsp.AvcCsd
import dev.dpvr.g5.media.LiveEnhance
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * 配信用の回転トランスコーダ。
 *
 * G5 から届く横倒れの H.264 AU を、プレビューとは別の MediaCodec デコーダで
 * SurfaceTexture（GL_TEXTURE_EXTERNAL_OES）へデコードし、専用 GL スレッドで
 * liveRotation だけ回して MediaCodec の入力 Surface へ描き、AVC で再エンコードする。
 * 出力（Annex-B の AU と SPS/PPS）は [Listener] 経由で LiveStreamer へ流す。
 *
 * [submit] は RTSP 受信スレッドから呼ばれる。有界キュー（[AccessUnitQueue]）を介するので
 * 受信側を待たせない。デコーダ/GL/エンコーダはすべて自前のスレッドで動く。
 */
class RotatingTranscoder {

    interface Listener {
        /** 最初の出力フォーマット（SPS/PPS、開始コード無し）と出力サイズ。接続前に LiveStreamer へ渡す。 */
        fun onVideoInfo(sps: ByteArray, pps: ByteArray, width: Int, height: Int)

        /** エンコード済み AU（Annex-B）。 */
        fun onVideo(data: ByteArray, ptsUs: Long, keyFrame: Boolean)

        /** 開始失敗・動作中の異常。呼び出し側は配信を止めて表示を切り替える。 */
        fun onFailure(reason: String)
    }

    /**
     * [rotation] は時計回り（0/90/180/270）。[enhance] のときは [LiveEnhance.SCALE] 倍に拡大して
     * 鮮明化シェーダを掛ける（回転 0 でも使う）。
     */
    data class Config(
        val sourceWidth: Int,
        val sourceHeight: Int,
        val rotation: Int,
        val fps: Int = DEFAULT_FPS,
        val bitrate: Int = DEFAULT_BITRATE,
        val sps: ByteArray? = null,
        val pps: ByteArray? = null,
        val enhance: Boolean = false,
    )

    /** 出力サイズ（エンコーダの偶数アライン前）。 */
    private fun outputSize(cfg: Config): VideoSize {
        val r = RotationMath.rotatedSize(cfg.sourceWidth, cfg.sourceHeight, cfg.rotation)
        val k = if (cfg.enhance) LiveEnhance.SCALE else 1
        return VideoSize(r.width * k, r.height * k)
    }

    private val queue = AccessUnitQueue()
    /**
     * デコーダが次の 1 枚を SurfaceTexture へ出してよいか（GL が前の 1 枚を取り込んだら返す）。
     * 待たずに続けて出すと SurfaceTexture が新しい方だけを取り込み、間のコマが消える
     * （鮮明化つき録画が約 5fps になっていた原因: 2026-12-08）。
     */
    private val consumed = Semaphore(1)
    private val frameLock = ReentrantLock()
    private val frameReady = frameLock.newCondition()
    private var frameAvailable = false

    @Volatile private var running = false
    private var thread: Thread? = null
    @Volatile private var listener: Listener? = null
    @Volatile private var config: Config? = null
    /** デコーダ側で起きた異常（GL スレッドの finally から [Listener.onFailure] へ渡す）。 */
    @Volatile private var failureReason: String? = null

    @Volatile private var encoder: MediaCodec? = null
    /** エンコーダの入力 Surface。EGLSurface を壊した後に必ず release する（毎回リークしていた）。 */
    private var encoderSurface: Surface? = null
    private var decoder: MediaCodec? = null
    private var surfaceTexture: SurfaceTexture? = null
    private var decoderSurface: Surface? = null
    /** SurfaceTexture のコールバック専用 Looper（GL スレッドには Looper が無い）。 */
    private var callbackThread: HandlerThread? = null

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    private var textureId = 0
    private var program = 0
    private var aPosition = 0
    private var aTexCoord = 0
    private var uRotation = 0
    private var uTexMatrix = 0
    private var uTexture = 0
    private var uTexel = -1
    private val texMatrix = FloatArray(16)
    private val rotationMatrix = FloatArray(16)
    private val encoderInfo = MediaCodec.BufferInfo()
    private var videoInfoSent = false
    /** CODEC_CONFIG 出力（`csd-0` 連結 SPS+PPS のフォールバック）。 */
    private var codecConfig: ByteArray? = null
    /** エンコーダへ渡す表示時刻。HAL が 0 や逆行を嫌うため、こちらで単調増加を保証する。 */
    private var lastDrawPtsNs = 0L
    private var lastOutPtsUs = -1L
    /** 5 秒ごとの計数（入力 AU・キュー落ち・デコード出力・描画・エンコード出力）。カクつきの切り分け用 */
    @Volatile private var statIn = 0
    @Volatile private var statDrop = 0
    @Volatile private var statDecoded = 0
    private var statDrawn = 0
    private var statEncoded = 0
    private var statAt = 0L

    /** 受信 AU を非同期に渡す。キューが満杯ならフレームによっては捨てられる。 */
    fun submit(data: ByteArray, keyFrame: Boolean, ptsUs: Long) {
        if (!running) return
        statIn++
        if (!queue.offer(AccessUnit(data, keyFrame, ptsUs))) {
            statDrop++
            log("drop ${if (keyFrame) "key" else "p"} frame (queue full)")
        }
    }

    fun start(config: Config, listener: Listener) {
        stop()
        val normalized = config.copy(rotation = LiveRotation.normalize(config.rotation))
        this.listener = listener
        this.config = normalized
        queue.clear()
        consumed.drainPermits()
        consumed.release()
        videoInfoSent = false
        codecConfig = null
        failureReason = null
        lastDrawPtsNs = 0
        lastOutPtsUs = -1
        running = true
        thread = Thread({ runGl() }, "g5-rot-gl").apply {
            isDaemon = true
            setUncaughtExceptionHandler { _, t ->
                log("gl uncaught ${t.javaClass.simpleName}: ${t.message}")
                running = false
                runCatching { listener.onFailure(t.message ?: t.javaClass.simpleName) }
            }
            start()
        }
        log("start ${normalized.sourceWidth}x${normalized.sourceHeight} rot=${normalized.rotation} fps=${normalized.fps}")
    }

    /** 次の出力をキーフレームにする（録画・配信を途中から開くとき、最初のキーフレームまで待たせない）。 */
    fun requestKeyFrame() {
        val enc = encoder ?: return
        runCatching {
            enc.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
        }
    }

    /** 受信スレッドからは呼ばない（GL/コーデックの後始末を待つので最大 [STOP_JOIN_MS] 止まる）。 */
    fun stop() {
        val t = thread ?: return
        thread = null
        running = false
        signalFrame()
        runCatching { t.join(STOP_JOIN_MS) }
        if (t.isAlive) log("stop join timeout")
    }

    // ---------------------------------------------------------------- GL スレッド

    private fun runGl() {
        if (!running) return
        val cfg = config ?: return
        var decoderThread: Thread? = null
        var failure: String? = null
        try {
            val size = outputSize(cfg)
            RotationMath.matrix(cfg.rotation).copyInto(rotationMatrix)
            val (enc, input) = createEncoder(size.width, size.height)
            encoder = enc
            encoderSurface = input
            setupEgl(input)
            setupGl(size)
            val st = SurfaceTexture(textureId)
            surfaceTexture = st
            st.setDefaultBufferSize(cfg.sourceWidth.coerceAtLeast(1), cfg.sourceHeight.coerceAtLeast(1))
            // 単一引数版は Looper の無いスレッドだと "No looper found" になる端末があるため、
            // 専用の HandlerThread で受けてフラグを立てるだけにする
            val callback = HandlerThread("g5-rot-cb").apply { start() }
            callbackThread = callback
            st.setOnFrameAvailableListener({ signalFrame() }, Handler(callback.looper))
            val surface = Surface(st)
            decoderSurface = surface
            val dec = createDecoder(surface, cfg)
                ?: throw IllegalStateException("decoder unavailable")
            decoder = dec
            dec.start()
            decoderThread = Thread({ runDecoder(dec) }, "g5-rot-dec").apply {
                isDaemon = true
                setUncaughtExceptionHandler { _, t ->
                    log("decoder uncaught ${t.javaClass.simpleName}: ${t.message}")
                    failureReason = "decoder ${t.javaClass.simpleName}: ${t.message}"
                    running = false
                    signalFrame()
                }
                start()
            }
            log("gl ready out=${size.width}x${size.height} rot=${cfg.rotation} enc=${enc.name}")
            drawLoop(st)
        } catch (t: Throwable) {
            failure = "${t.javaClass.simpleName}: ${t.message}"
        } finally {
            running = false
            signalFrame()
            // デコーダが releaseOutputBuffer で詰まっていると join が返らない。先に 1 枚消費して起こす
            runCatching { surfaceTexture?.updateTexImage() }
            decoderThread?.let { runCatching { it.join(DECODER_JOIN_MS) } }
            release()
            val reason = failure ?: failureReason
            if (reason != null) {
                log("ERR $reason")
                // 通知先の例外で GL スレッドを落とさない（未捕捉例外は Android ではプロセスのクラッシュになる）
                runCatching { listener?.onFailure(reason) }
            }
        }
    }

    private fun drawLoop(st: SurfaceTexture) {
        while (running) {
            drainEncoder()
            if (!awaitFrame(FRAME_WAIT_MS)) continue
            st.updateTexImage()
            if (consumed.availablePermits() == 0) consumed.release()
            // 一部 HAL は eglPresentationTimeANDROID(0) を無視して pts を壊す。単調増加を自分で保証する
            val ts = st.timestamp
            val ptsNs = if (ts <= lastDrawPtsNs) lastDrawPtsNs + FRAME_STEP_NS else ts
            lastDrawPtsNs = ptsNs
            st.getTransformMatrix(texMatrix)
            drawFrame()
            statDrawn++
            logStats()
            EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, ptsNs)
            if (!EGL14.eglSwapBuffers(eglDisplay, eglSurface)) {
                throw IllegalStateException("eglSwapBuffers ${EGL14.eglGetError()}")
            }
            drainEncoder()
        }
    }

    private fun logStats() {
        val now = System.currentTimeMillis()
        if (statAt == 0L) { statAt = now; return }
        if (now - statAt < 5_000) return
        log("stat ${now - statAt}ms in=$statIn drop=$statDrop decoded=$statDecoded drawn=$statDrawn encoded=$statEncoded")
        statAt = now; statIn = 0; statDrop = 0; statDecoded = 0; statDrawn = 0; statEncoded = 0
    }

    private fun signalFrame() {
        frameLock.withLock {
            frameAvailable = true
            frameReady.signalAll()
        }
    }

    private fun awaitFrame(timeoutMs: Long): Boolean = frameLock.withLock {
        if (!frameAvailable && running) frameReady.await(timeoutMs, TimeUnit.MILLISECONDS)
        val ready = frameAvailable
        frameAvailable = false
        ready && running
    }

    private fun drawFrame() {
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glUniform1i(uTexture, 0)
        GLES20.glUniformMatrix4fv(uTexMatrix, 1, false, texMatrix, 0)
        GLES20.glUniformMatrix4fv(uRotation, 1, false, rotationMatrix, 0)
        config?.let { if (uTexel >= 0) GLES20.glUniform2f(uTexel, 1f / it.sourceWidth.coerceAtLeast(1), 1f / it.sourceHeight.coerceAtLeast(1)) }
        GLES20.glEnableVertexAttribArray(aPosition)
        GLES20.glVertexAttribPointer(aPosition, 4, GLES20.GL_FLOAT, false, 0, QUAD_POSITIONS)
        GLES20.glEnableVertexAttribArray(aTexCoord)
        GLES20.glVertexAttribPointer(aTexCoord, 2, GLES20.GL_FLOAT, false, 0, QUAD_TEX_COORDS)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(aPosition)
        GLES20.glDisableVertexAttribArray(aTexCoord)
    }

    // ---------------------------------------------------------------- デコーダ

    private fun createDecoder(surface: Surface, cfg: Config): MediaCodec? {
        var created: MediaCodec? = null
        return try {
            val format = MediaFormat.createVideoFormat(
                MediaFormat.MIMETYPE_VIDEO_AVC,
                cfg.sourceWidth.coerceAtLeast(1),
                cfg.sourceHeight.coerceAtLeast(1),
            )
            val sps = cfg.sps
            val pps = cfg.pps
            if (sps != null && pps != null) {
                format.setByteBuffer("csd-0", ByteBuffer.wrap(AvcCsd.withStartCode(sps)))
                format.setByteBuffer("csd-1", ByteBuffer.wrap(AvcCsd.withStartCode(pps)))
            }
            val c = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            created = c
            c.configure(format, surface, null, 0)
            c
        } catch (e: Exception) {
            log("decoder ERR ${e.javaClass.simpleName}: ${e.message}")
            // configure 失敗時に MediaCodec を解放しないとネイティブリークになる
            runCatching { created?.release() }
            null
        }
    }

    private fun runDecoder(dec: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        var awaitKeyFrame = true
        var pending: AccessUnit? = null
        try {
            while (running) {
                // 入力が無い間も出力を吐かせる（次の入力まで出力を溜めるとまとめて出てコマが落ちる）
                val au = pending ?: queue.poll(QUEUE_POLL_MS) ?: run { drainDecoder(dec, info); null } ?: continue
                pending = null
                if (awaitKeyFrame) {
                    if (!au.keyFrame) continue
                    awaitKeyFrame = false
                }
                val index = dec.dequeueInputBuffer(INPUT_TIMEOUT_US)
                if (index < 0) {
                    // 入力が空くまで待ちながら出力を吐かせる。ここで continue だけすると
                    // 出力詰まり→入力詰まりの相互デッドロックになる
                    drainDecoder(dec, info)
                    pending = au
                    continue
                }
                val input = dec.getInputBuffer(index)
                if (input == null) {
                    log("decoder input null")
                    continue
                }
                if (au.data.size > input.capacity()) {
                    // 入りきらない AU は捨てる（BufferOverflowException にしない）。次のキーフレームから再開
                    log("drop au ${au.data.size} > ${input.capacity()}")
                    dec.queueInputBuffer(index, 0, 0, au.ptsUs, 0)
                    awaitKeyFrame = true
                    continue
                }
                input.clear()
                input.put(au.data)
                dec.queueInputBuffer(index, 0, au.data.size, au.ptsUs, 0)
                drainDecoder(dec, info)
            }
        } catch (e: Exception) {
            // stop() 中の release と競合したときは静かに畳む。動作中の異常は配信を止める側へ伝える
            if (running) {
                failureReason = "decoder ${e.javaClass.simpleName}: ${e.message}"
                running = false
                signalFrame()
            }
            log("decoder thread end ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun drainDecoder(dec: MediaCodec, info: MediaCodec.BufferInfo) {
        while (running) {
            val index = dec.dequeueOutputBuffer(info, 0)
            when {
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val f = dec.outputFormat
                    log("decoder out ${f.getIntegerOrZero(MediaFormat.KEY_WIDTH)}x${f.getIntegerOrZero(MediaFormat.KEY_HEIGHT)}")
                }
                index >= 0 -> {
                    statDecoded++
                    // GL が前の 1 枚を取り込むまで待つ。来なければ（停止中など）待ちきらずに出す
                    consumed.tryAcquire(CONSUME_WAIT_MS, TimeUnit.MILLISECONDS)
                    dec.releaseOutputBuffer(index, true)
                }
                else -> return
            }
        }
    }

    // ---------------------------------------------------------------- エンコーダ

    private fun createEncoder(width: Int, height: Int): Pair<MediaCodec, Surface> {
        val cfg = config ?: throw IllegalStateException("no config")
        // 偶数アライン（AVC のマクロブロック境界、および一部エンコーダの要求）
        val w = (width and 1.inv()).coerceAtLeast(MIN_SIZE)
        val h = (height and 1.inv()).coerceAtLeast(MIN_SIZE)
        var lastError: Throwable? = null
        for (profile in PROFILES) {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, cfg.bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, cfg.fps.coerceAtLeast(1))
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, I_FRAME_SECONDS)
                // 0 はプロファイル指定なし（端末の既定）。両方拒否されたときの最後の逃げ道
                if (profile != 0) {
                    setInteger(MediaFormat.KEY_PROFILE, profile)
                    runCatching { setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel41) }
                }
                runCatching { setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0) }
            }
            var codec: MediaCodec? = null
            var input: Surface? = null
            try {
                val c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                codec = c
                c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                val s = c.createInputSurface()
                input = s
                c.start()
                log("encoder ${c.name} profile=$profile ${w}x$h")
                return c to s
            } catch (e: Exception) {
                lastError = e
                runCatching { input?.release() }
                runCatching { codec?.release() }
            }
        }
        throw IllegalStateException("encoder configure failed", lastError)
    }

    private fun drainEncoder() {
        val enc = encoder ?: return
        while (running) {
            val index = enc.dequeueOutputBuffer(encoderInfo, 0)
            when {
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> emitVideoInfo(enc.outputFormat)
                index >= 0 -> {
                    val info = encoderInfo
                    val codecConfigOutput = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                    if (info.size > 0) {
                        val data = ByteArray(info.size)
                        val buffer = enc.getOutputBuffer(index)
                        if (buffer != null) {
                            buffer.position(info.offset)
                            buffer.limit(info.offset + info.size)
                            buffer.get(data)
                        }
                        if (codecConfigOutput) {
                            // csd-0 に SPS+PPS を連結して返すエンコーダ向けのフォールバック
                            if (!videoInfoSent) codecConfig = data
                        } else {
                            // 非単調 PTS をそのまま流すと受信側のタイムラインが壊れる。単調を保証する
                            var pts = info.presentationTimeUs
                            if (pts <= lastOutPtsUs) pts = lastOutPtsUs + 1
                            lastOutPtsUs = pts
                            statEncoded++
                            listener?.onVideo(
                                data,
                                pts,
                                (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0,
                            )
                        }
                    }
                    enc.releaseOutputBuffer(index, false)
                }
                else -> return
            }
        }
    }

    private fun emitVideoInfo(format: MediaFormat) {
        if (videoInfoSent) return
        val csd0 = format.csd("csd-0")
        val csd1 = format.csd("csd-1")
        // Qualcomm 等は csd-0 に SPS+PPS を連結し csd-1 を持たない。分割して取り出す
        val sets = AvcCsd.parameterSets(csd0, csd1)
            ?: AvcCsd.parameterSets(codecConfig, null)
            ?: throw IllegalStateException("encoder csd missing")
        videoInfoSent = true
        log("encoder csd sps=${sets.sps.size} pps=${sets.pps.size} (csd0=${csd0?.size} csd1=${csd1?.size})")
        val w = format.getIntegerOrZero(MediaFormat.KEY_WIDTH)
        val h = format.getIntegerOrZero(MediaFormat.KEY_HEIGHT)
        listener?.onVideoInfo(sets.sps, sets.pps, w, h)
    }

    // ---------------------------------------------------------------- EGL / GL

    private fun setupEgl(input: Surface) {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) throw IllegalStateException("no EGL display")
        val version = IntArray(2)
        if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
            // 失敗時に eglDisplay を残すと release() が初期化前のディスプレイを触る
            eglDisplay = EGL14.EGL_NO_DISPLAY
            throw IllegalStateException("eglInitialize ${EGL14.eglGetError()}")
        }
        val attribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGLExt.EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        if (!EGL14.eglChooseConfig(eglDisplay, attribs, 0, configs, 0, 1, count, 0) || count[0] == 0) {
            throw IllegalStateException("eglChooseConfig ${EGL14.eglGetError()}")
        }
        val config = configs[0] ?: throw IllegalStateException("no EGL config")
        val contextAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        eglContext = EGL14.eglCreateContext(eglDisplay, config, EGL14.EGL_NO_CONTEXT, contextAttribs, 0)
        if (eglContext == EGL14.EGL_NO_CONTEXT) throw IllegalStateException("eglCreateContext ${EGL14.eglGetError()}")
        eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, config, input, intArrayOf(EGL14.EGL_NONE), 0)
        if (eglSurface == EGL14.EGL_NO_SURFACE) throw IllegalStateException("eglCreateWindowSurface ${EGL14.eglGetError()}")
        if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
            throw IllegalStateException("eglMakeCurrent ${EGL14.eglGetError()}")
        }
    }

    private fun setupGl(size: VideoSize) {
        GLES20.glViewport(0, 0, size.width, size.height)
        val enhance = config?.enhance == true
        program = createProgram(VERTEX_SHADER, if (enhance) LiveEnhance.GLSL_FRAGMENT else FRAGMENT_SHADER)
        aPosition = GLES20.glGetAttribLocation(program, "aPosition")
        aTexCoord = GLES20.glGetAttribLocation(program, "aTexCoord")
        uRotation = GLES20.glGetUniformLocation(program, "uRotation")
        uTexMatrix = GLES20.glGetUniformLocation(program, "uTexMatrix")
        uTexture = GLES20.glGetUniformLocation(program, "sTexture")
        uTexel = GLES20.glGetUniformLocation(program, "uTexel")
        textureId = createExternalTexture()
    }

    private fun createProgram(vertexSrc: String, fragmentSrc: String): Int {
        val vertex = compileShader(GLES20.GL_VERTEX_SHADER, vertexSrc)
        val fragment = try {
            compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentSrc)
        } catch (t: Throwable) {
            GLES20.glDeleteShader(vertex)
            throw t
        }
        val p = GLES20.glCreateProgram()
        try {
            GLES20.glAttachShader(p, vertex)
            GLES20.glAttachShader(p, fragment)
            GLES20.glLinkProgram(p)
            val status = IntArray(1)
            GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, status, 0)
            if (status[0] != GLES20.GL_TRUE) {
                val log = GLES20.glGetProgramInfoLog(p)
                GLES20.glDeleteProgram(p)
                throw IllegalStateException("link failed: $log")
            }
            return p
        } finally {
            GLES20.glDeleteShader(vertex)
            GLES20.glDeleteShader(fragment)
        }
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, src)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] != GLES20.GL_TRUE) {
            val log = GLES20.glGetShaderInfoLog(shader)
            GLES20.glDeleteShader(shader)
            throw IllegalStateException("compile failed: $log")
        }
        return shader
    }

    private fun createExternalTexture(): Int {
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, ids[0])
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
        return ids[0]
    }

    // ---------------------------------------------------------------- 後始末

    private fun release() {
        // デコーダは GL スレッドの finally で join 済み（updateTexImage → join → stop/release の順）
        runCatching { decoder?.stop() }
        runCatching { decoder?.release() }
        decoder = null
        if (textureId != 0) {
            runCatching { GLES20.glDeleteTextures(1, intArrayOf(textureId), 0) }
            textureId = 0
        }
        if (program != 0) {
            runCatching { GLES20.glDeleteProgram(program) }
            program = 0
        }
        runCatching { decoderSurface?.release() }
        decoderSurface = null
        runCatching { surfaceTexture?.release() }
        surfaceTexture = null
        callbackThread?.let {
            it.quitSafely()
            runCatching { it.join(500) }
        }
        callbackThread = null
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface)
            if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
            EGL14.eglTerminate(eglDisplay)
        }
        eglDisplay = EGL14.EGL_NO_DISPLAY
        eglContext = EGL14.EGL_NO_CONTEXT
        eglSurface = EGL14.EGL_NO_SURFACE
        runCatching { encoder?.stop() }
        runCatching { encoder?.release() }
        encoder = null
        // EGLSurface を壊した後にエンコーダの入力 Surface を解放する（毎回リークしていた）
        runCatching { encoderSurface?.release() }
        encoderSurface = null
        queue.clear()
        log("released")
    }

    private fun log(s: String) = G5Log.i("ROT $s")

    private fun MediaFormat.csd(key: String): ByteArray? {
        val buffer = getByteBuffer(key)?.duplicate() ?: return null
        val bytes = ByteArray(buffer.remaining())
        buffer.get(bytes)
        return bytes
    }

    private fun MediaFormat.getIntegerOrZero(key: String): Int =
        runCatching { if (containsKey(key)) getInteger(key) else 0 }.getOrDefault(0)

    private companion object {
        const val DEFAULT_FPS = 15
        const val DEFAULT_BITRATE = 1_200_000
        const val I_FRAME_SECONDS = 2
        const val MIN_SIZE = 16
        const val STOP_JOIN_MS = 2_000L
        const val DECODER_JOIN_MS = 1_000L
        const val FRAME_WAIT_MS = 10L
        const val QUEUE_POLL_MS = 10L
        const val CONSUME_WAIT_MS = 200L
        const val INPUT_TIMEOUT_US = 10_000L
        const val FRAME_STEP_NS = 16_666_667L
        /** High → Baseline → 指定なし（端末既定）。使える最初のものを使う。 */
        val PROFILES = intArrayOf(
            MediaCodecInfo.CodecProfileLevel.AVCProfileHigh,
            MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline,
            0,
        )

        /** 頂点とテクスチャ座標。SurfaceTexture の変換行列が向き・クロップを吸収する。 */
        val QUAD_POSITIONS: FloatBuffer = floatBuffer(
            -1f, -1f, 0f, 1f,
            1f, -1f, 0f, 1f,
            -1f, 1f, 0f, 1f,
            1f, 1f, 0f, 1f,
        )
        /** テクスチャ座標は単位正方形（0..1）。SurfaceTexture の行列がこの範囲を前提にしている。 */
        val QUAD_TEX_COORDS: FloatBuffer = floatBuffer(
            0f, 0f,
            1f, 0f,
            0f, 1f,
            1f, 1f,
        )

        fun floatBuffer(vararg values: Float): FloatBuffer =
            ByteBuffer.allocateDirect(values.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
                put(values)
                position(0)
            }

        const val VERTEX_SHADER = """
            uniform mat4 uRotation;
            uniform mat4 uTexMatrix;
            attribute vec4 aPosition;
            attribute vec4 aTexCoord;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = uRotation * aPosition;
                vTexCoord = (uTexMatrix * aTexCoord).xy;
            }
        """

        const val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES sTexture;
            varying vec2 vTexCoord;
            void main() {
                gl_FragColor = texture2D(sTexture, vTexCoord);
            }
        """
    }
}
