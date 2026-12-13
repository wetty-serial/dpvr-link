// SPDX-License-Identifier: Apache-2.0
package io.github.wettyserial.g5.rtsp

import android.graphics.ImageFormat
import android.media.ImageReader
import android.media.MediaCodec
import android.media.MediaFormat
import android.util.Base64
import android.view.Surface
import io.github.wettyserial.g5.ble.G5BleTransport
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.FileOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * G5 のライブ RTSP クライアント（RTP over TCP interleaved）。
 * DESCRIBE → SETUP(track1=0-1, track2=2-3) → PLAY。映像は MediaCodec で Surface へ直デコードし、
 * 同時に Annex-B の Access Unit を [onVideoAccessUnit] へ、AAC フレーム（RFC 3640）を [onAudioFrame] へ流す。
 * 配信用（LiveStreamer）と画面表示（TextureView）はこの 1 本の受信から分岐する。
 *
 * 実機で確認済みの手順（docs/SPEC.md §9）をそのまま保つ:
 *  - DESCRIBE の応答にある `Content-Base` を基準に SETUP / PLAY / keepalive OPTIONS を送る
 *  - PLAY の応答より先に interleaved（`$`）フレームが届くので、応答待ちでは読み捨てる
 *  - 要求が 30 秒途切れるとグラスが配信を切るので、10 秒ごとに OPTIONS を送る
 *
 * [outDir] を渡すと [run] がデバッグ用に live.sdp / .h264 / timing.csv を保存する（adb 検証口向け）。
 */
class G5RtspClient(private val url: String, private val outDir: File? = null) {

    sealed interface State {
        data object Idle : State
        data object Connecting : State
        /** kbps = 直近 1 秒の受信量、stalls = 開始からの途切れ（映像の到着間隔が [STALL_MS] 超）の回数。 */
        data class Playing(val width: Int, val height: Int, val fps: Int, val kbps: Int = 0, val stalls: Int = 0) : State
        data class Failed(val reason: String) : State
    }

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state.asStateFlow()

    /** SDP の sprop-parameter-sets。配信側の setVideoInfo にそのまま渡す */
    @Volatile var sps: ByteArray? = null; private set
    @Volatile var pps: ByteArray? = null; private set
    /** SDP に track2(AAC) があったか。あるときは配信へも必ず流す */
    @Volatile var hasAudio = false; private set
    @Volatile var audioSampleRate = 16_000; private set
    /** SDP fmtp の config=...（AAC AudioSpecificConfig）。音声モニタの MediaCodec に渡す */
    @Volatile var audioConfig: ByteArray? = null; private set

    /** 配信用: Annex-B AU（開始コードを含む）、キーフレーム（NAL type 5 を含む）、pts(µs) */
    var onVideoAccessUnit: ((au: ByteArray, keyFrame: Boolean, ptsUs: Long) -> Unit)? = null
    /** 配信・モニタ用: 生の AAC フレーム、pts(µs) */
    var onAudioFrame: ((aac: ByteArray, ptsUs: Long) -> Unit)? = null

    private val lock = Any()
    /** UI(TextureView) の出力先。null ならデコードしない（デバッグの ImageReader があればそちら） */
    private var surface: Surface? = null
    private var imageReader: ImageReader? = null
    private var codec: MediaCodec? = null
    private var decoderSurface: Surface? = null
    /** デコーダを作り直した直後は IDR まで捨てる（P フレームだけ食わせると壊れる） */
    private var awaitKeyFrame = false
    private val outputInfo = MediaCodec.BufferInfo()
    @Volatile private var width = 0
    @Volatile private var height = 0
    @Volatile private var fps = 0
    @Volatile private var frames = 0
    @Volatile private var kbps = 0
    @Volatile private var stalls = 0

    @Volatile private var running = false
    @Volatile private var sock: Socket? = null
    @Volatile private var inp: DataInputStream? = null
    private var thread: Thread? = null
    @Volatile private var keepAlive: Thread? = null
    private val cseq = AtomicInteger(1)
    private var session: String? = null
    private var contentBase: String? = null
    private var es: FileOutputStream? = null
    private var videoClock = RtpClock(90_000)
    private var audioClock = RtpClock(16_000)
    /** SPS から求めた画像サイズ（Surface が無くても Playing を出せるようにする）。 */
    @Volatile private var spsSize: Pair<Int, Int>? = null
    /**
     * 低遅延（KEY_LOW_LATENCY=1 / KEY_PRIORITY=0）付きで作ったデコーダが **実行時に** 落ちたら、
     * 以後は素の format で作る。1.2.0 でライブ開始直後に落ちる端末があり、configure が通っても
     * dequeue/queue で CodecException になることがあるため（端末単位で 1 回だけ諦める）。
     */
    @Volatile private var lowLatencyAllowed = true
    private var codecLowLatency = false
    private var decodeFailures = 0

    /**
     * 実効 fps の計測（表示の fps は受信 AU 数で、画面が実際に動いた回数ではない）。
     * 5 秒ごとに「受けた AU・描いた数・デコーダ入力落ち・到着間隔の最大と 150ms 超の回数・
     * 10ms 未満で続けて届いた数（まとめ届き）・RTP 時刻の刻み」をログへ出す。[csv] があれば AU ごとに書く。
     */
    private class LiveStats(private val log: (String) -> Unit) {
        var csv: java.io.PrintWriter? = null
        @Volatile var inputDrops = 0
        @Volatile var rendered = 0
        private var start = 0L
        private var au = 0
        private var last = 0L
        private var maxGap = 0L
        private var longGaps = 0
        private var bursts = 0
        private var lastTs = -1L
        private var minStep = Long.MAX_VALUE
        private var maxStep = 0L

        fun onAu(ts: Long, size: Int, key: Boolean) {
            val now = System.currentTimeMillis()
            if (start == 0L) start = now
            if (last != 0L) {
                val gap = now - last
                if (gap > maxGap) maxGap = gap
                if (gap > 150) longGaps++
                if (gap < 10) bursts++
            }
            if (lastTs >= 0) {
                val step = (ts - lastTs) and 0xFFFFFFFFL
                if (step < minStep) minStep = step
                if (step > maxStep) maxStep = step
            }
            last = now
            lastTs = ts
            au++
            csv?.println("$now,$ts,$size,${if (key) 1 else 0}")
            if (now - start >= 5_000) {
                log("stat ${now - start}ms au=$au rendered=$rendered inDrop=$inputDrops maxGap=${maxGap}ms gap>150=$longGaps burst<10=$bursts rtpStep=$minStep..$maxStep")
                start = now; au = 0; rendered = 0; inputDrops = 0; maxGap = 0; longGaps = 0; bursts = 0
                minStep = Long.MAX_VALUE; maxStep = 0
            }
        }

        fun close() {
            runCatching { csv?.close() }
            csv = null
            start = 0L; last = 0L; lastTs = -1L
        }
    }

    private val stats = LiveStats(::log)

    private val videoDepack = RtpVideoDepacketizer { nal ->
        // ストリーム中に SPS/PPS が来たら SDP の値より優先する（配信側の初期化に使う）
        when (nal[0].toInt() and 0x1F) {
            7 -> { sps = nal; spsSize = H264Sps.widthHeight(nal) }
            8 -> pps = nal
        }
    }

    /** RTSP のポート。URL に :port が無ければ 554（実機の既定）。 */
    private val port: Int = run {
        val authority = url.removePrefix("rtsp://").substringBefore('/')
        PORT_SUFFIX.find(authority)?.groupValues?.get(1)?.toIntOrNull() ?: DEFAULT_RTSP_PORT
    }

    private fun log(s: String) = G5BleTransport.log("RTSP $s")

    // ---------------------------------------------------------------- 制御

    /** 連続受信を開始する（[state] が Playing/Failed になるまで非同期）。 */
    fun start() {
        // 前のセッションのスレッドが後始末中なら終わるのを待つ（復帰で同じクライアントを start し直せるように）
        runCatching { thread?.join(1_000) }
        if (thread?.isAlive == true) return
        running = true
        frames = 0
        width = 0
        height = 0
        fps = 0
        videoDepack.reset()
        videoClock = RtpClock(90_000)
        audioClock = RtpClock(16_000)
        _state.value = State.Connecting
        thread = Thread({ runSession() }, "g5-live").apply {
            isDaemon = true
            // 受信スレッドの想定外例外でプロセスごと落とさない（必ず Failedに落とす）
            setUncaughtExceptionHandler { _, t ->
                log("uncaught ${t.javaClass.simpleName}: ${t.message}")
                if (running) _state.value = State.Failed(t.message ?: t.javaClass.simpleName)
            }
            start()
        }
    }

    /** 受信を止める。ソケットを閉じるだけで、後始末は受信スレッドが行う（UI を待たせない）。 */
    fun stop() {
        running = false
        runCatching { sock?.close() }
        keepAlive?.interrupt()
    }

    /**
     * 受信スレッドと keepalive スレッドが終わるまで待つ（上限つき）。止めた後に残るスレッド・
     * MediaCodec・ImageReader を残さないため、停止処理（IO スレッド）から呼ぶ。
     * UI スレッドからは呼ばない（最大 [timeoutMs] 止まる）。
     */
    fun stopAndJoin(timeoutMs: Long = STOP_JOIN_MS) {
        stop()
        val recv = thread
        if (recv != null && recv !== Thread.currentThread()) {
            runCatching { recv.join(timeoutMs) }
            if (recv.isAlive) log("recv thread alive after ${timeoutMs}ms") else thread = null
        }
        val keep = keepAlive
        if (keep != null && keep !== Thread.currentThread()) {
            runCatching { keep.join(KEEPALIVE_JOIN_MS) }
            if (keep.isAlive) log("keepalive thread alive after ${KEEPALIVE_JOIN_MS}ms") else keepAlive = null
        }
    }

    val isRunning: Boolean get() = running

    /** UI の TextureView と接続/切断する。null で切断。 */
    fun attachSurface(s: Surface?) {
        synchronized(lock) {
            surface = s
            val target = targetSurface()
            val c = codec
            if (c != null && target != null) {
                runCatching { c.setOutputSurface(target) }.onFailure { releaseCodec() }
                decoderSurface = target
            } else if (target == null) {
                releaseCodec()
            }
        }
    }

    /** デバッグ（adb op=live）用: sec 秒受けて .h264 / timing.csv を保存し、受けた AU 数を返す。 */
    fun run(seconds: Int): Int {
        if (outDir != null) {
            // PRIVATE で受けて捨てる。YUV_420_888 で読むと Qualcomm のデコーダが UBWC で出し、
            // acquireLatestImage が JNI abort でプロセスごと落ちる（実機 2026-12-07, c2.qti.avc.decoder）
            imageReader = ImageReader.newInstance(640, 480, ImageFormat.PRIVATE, 3)
            val t = System.currentTimeMillis()
            es = FileOutputStream(File(outDir, "live-$t.h264"))
            stats.csv = File(outDir, "live-$t-timing.csv").printWriter().apply { println("arrival_ms,rtp_ts,size,key") }
        }
        start()
        val end = System.currentTimeMillis() + seconds * 1000L
        while (running && System.currentTimeMillis() < end) Thread.sleep(200)
        stop()
        return frames
    }

    // ---------------------------------------------------------------- 受信

    private fun runSession() {
        try {
            handshake()
            startKeepAlive()
            startDecodeThread()
            readPackets()
            if (running) _state.value = State.Idle
        } catch (t: Throwable) {
            // 受信・ハンドシェイク・デコードのどの経路でも、プロセスを落とさず Failed にする
            if (running) {
                log("ERR ${t.javaClass.simpleName}: ${t.message}")
                _state.value = State.Failed(t.message ?: t.javaClass.simpleName)
            }
        } finally {
            cleanup()
        }
    }

    private fun handshake() {
        val host = url.removePrefix("rtsp://").substringBefore('/').substringBefore(':')
        val s = Socket()
        s.connect(InetSocketAddress(host, port), 5000)
        s.soTimeout = 10_000
        sock = s
        inp = DataInputStream(s.getInputStream().buffered(64 * 1024))
        // 新しい TCP 接続 = 新しいセッション。前の Session / Content-Base を引きずると 454 になる
        session = null
        contentBase = null
        request("OPTIONS", url)
        val sdp = request("DESCRIBE", url, "Accept: application/sdp")
        outDir?.let { File(it, "live.sdp").writeText(sdp) }
        val (video, audio) = parseSdp(sdp)
            ?: throw IllegalStateException("SDP に映像トラックなし")
        log("sdp len=${sdp.length} video=${video.encoding} audio=${audio?.encoding}")

        val sprop = video.sprop?.let(Sprop::parse)
        sps = sprop?.first
        pps = sprop?.second
        spsSize = sps?.let { H264Sps.widthHeight(it) }
        hasAudio = audio != null
        if (audio != null) {
            audioSampleRate = audio.clockRate
            audioClock = RtpClock(audio.clockRate)
            audioConfig = audio.config
        }
        log("sps=${sps?.size} pps=${pps?.size} audio=$hasAudio rate=$audioSampleRate")

        val base = contentBase ?: url
        fun absolute(control: String, fallback: String): String =
            if (control.startsWith("rtsp://")) control else base.trimEnd('/') + "/" + control.ifBlank { fallback }

        request("SETUP", absolute(video.control, "track1"), "Transport: RTP/AVP/TCP;unicast;interleaved=0-1")
        if (audio != null) {
            request("SETUP", absolute(audio.control, "track2"), "Transport: RTP/AVP/TCP;unicast;interleaved=2-3")
        }
        // LIVE555 は PLAY を Content-Base 基準の URL でしか受け付けない（xxx.mov 宛ては 404）
        request("PLAY", base.trimEnd('/') + "/", "Range: npt=0.000-")
        log("playing base=$base")

        es?.let { out ->
            sps?.let { out.write(START_CODE); out.write(it) }
            pps?.let { out.write(START_CODE); out.write(it) }
        }
    }

    private class Track(
        val control: String,
        val encoding: String,
        val clockRate: Int,
        val sprop: String?,
        val config: ByteArray?,
    )

    private fun parseSdp(sdp: String): Pair<Track, Track?>? {
        var video: Track? = null
        var audio: Track? = null
        for (body in SDP_MEDIA.split(sdp).drop(1)) {
            val kind = body.substringBefore(' ').trim()
            val control = SDP_CONTROL.find(body)?.groupValues?.get(1).orEmpty()
            // チャンネル付き rtpmap（例 MPEG4-GENERIC/16000/1）でもレートだけ拾えるようにする
            val rtpmap = SDP_RTPMAP.find(body)?.groupValues?.get(1).orEmpty()
            val fmtp = SDP_FMTP.find(body)?.value.orEmpty()
            val encoding = rtpmap.substringBefore('/').trim()
            val rateText = rtpmap.substringAfter('/', "").substringBefore('/').trim()
            val clockRate = rateText.toIntOrNull() ?: 90_000
            when (kind) {
                "video" -> if (encoding.equals("H264", true)) {
                    video = Track(control, encoding, clockRate, SPROP.find(fmtp)?.groupValues?.get(1), null)
                }
                "audio" -> if (encoding.equals("MPEG4-GENERIC", true)) {
                    audio = Track(control, encoding, clockRate, null, AacConfig.fromHex(CONFIG.find(fmtp)?.groupValues?.get(1)))
                }
            }
        }
        return video?.let { it to audio }
    }

    private fun readPackets() {
        val input = inp ?: return
        var bytes = 0L
        var fpsStart = System.currentTimeMillis()
        var fpsCount = 0
        var bytesAtFpsStart = 0L
        var lastAuAt = 0L
        stalls = 0
        kbps = 0

        fun deliver(au: RtpVideoDepacketizer.Frame) {
            val pts = videoClock.micros(au.timestamp)
            frames++
            stats.onAu(au.timestamp, au.data.size, au.keyFrame)
            // デコード・配信・録画のどこで例外が出ても受信ループは止めない。デコードは別スレッド（受信を待たせない）
            enqueueDecode(au.data, pts, au.keyFrame)
            runCatching { onVideoAccessUnit?.invoke(au.data, au.keyFrame, pts) }
                .onFailure { log("onVideo ERR ${it.javaClass.simpleName}: ${it.message}") }
            es?.let { runCatching { it.write(au.data) } }
            fpsCount++
            val now = System.currentTimeMillis()
            if (lastAuAt != 0L && now - lastAuAt > STALL_MS) stalls++
            lastAuAt = now
            if (now - fpsStart >= 1000) {
                // 画面があるときは「実際に描いた枚数」を出す（受信数だと描画が詰まっても 15 と出てしまう）
                val drawn = renderedTotal
                val count = if (targetSurface() != null) drawn - renderedAtFpsStart else fpsCount
                renderedAtFpsStart = drawn
                fps = (count * 1000L / (now - fpsStart)).toInt().coerceAtLeast(0)
                kbps = ((bytes - bytesAtFpsStart) * 8 / (now - fpsStart)).toInt().coerceAtLeast(0)
                bytesAtFpsStart = bytes
                fpsCount = 0
                fpsStart = now
                emitPlaying()
            }
        }

        while (running) {
            val b = input.readUnsignedByte()
            if (b != '$'.code) { skipText(input, b); continue }
            val chn = input.readUnsignedByte()
            val len = input.readUnsignedShort()
            // RTP ヘッダ 12 バイトに満たない interleaved フレームは捨てる（読み捨ては必ず行う）
            if (len < 12) { skipFully(input, len); continue }
            val pkt = ByteArray(len)
            input.readFully(pkt)
            bytes += len
            if (chn == 0) {
                for (au in videoDepack.feed(pkt, len)) deliver(au)
                emitPlayingIfNoSurface()
            } else if (chn == 2 && hasAudio) {
                val basePts = audioClock.micros(RtpVideoDepacketizer.timestamp(pkt))
                val off = RtpVideoDepacketizer.payloadOffset(pkt, len)
                val end = RtpVideoDepacketizer.payloadEnd(pkt, len)
                if (off < 0 || end <= off) continue
                val frames = AacDepacketizer.depacketize(pkt.copyOfRange(off, end))
                frames.forEachIndexed { i, frame ->
                    // 1 RTP パケットに複数 AU が入る。1024 サンプルずつ PTS をずらす（全部同じ PTS にしない）
                    val step = i * AAC_FRAME_SAMPLES * 1_000_000L / audioSampleRate.coerceAtLeast(1)
                    runCatching { onAudioFrame?.invoke(frame, basePts + step) }
                        .onFailure { log("onAudio ERR ${it.javaClass.simpleName}: ${it.message}") }
                }
            }
        }
        log("loop end frames=$frames bytes=$bytes")
    }

    /**
     * 指定バイト数を必ず読み捨てる。`skip` 系は短読みで返ることがあり、TCP の interleaved 境界がずれる。
     * `readFully` は EOF で例外を投げるので、ループが無限に回ることもない。
     */
    private fun skipFully(input: DataInputStream, count: Int) {
        val scratch = ByteArray(SKIP_CHUNK_BYTES)
        var left = count
        while (left > 0) {
            val n = minOf(left, scratch.size)
            input.readFully(scratch, 0, n)
            left -= n
        }
    }

    private fun skipText(input: DataInputStream, first: Int) {
        // RTSP 応答（keepalive 等）のテキストが混ざったら行末まで読み捨てる
        var c = first
        var guard = 0
        while (c != '\n'.code && guard++ < MAX_TEXT_SKIP) c = input.readUnsignedByte()
    }

    // ---------------------------------------------------------------- RTSP 要求

    private fun request(method: String, u: String, vararg headers: String): String {
        val input = inp ?: throw IllegalStateException("not connected")
        val socket = sock ?: throw IllegalStateException("not connected")
        val sb = StringBuilder("$method $u RTSP/1.0\r\nCSeq: ${cseq.getAndIncrement()}\r\nUser-Agent: G5\r\n")
        session?.let { sb.append("Session: $it\r\n") }
        headers.forEach { sb.append(it).append("\r\n") }
        sb.append("\r\n")
        socket.getOutputStream().write(sb.toString().toByteArray())
        socket.getOutputStream().flush()
        val head = StringBuilder()
        // PLAY の応答より先に RTP（$ 始まりの interleaved）が届くことがある。応答行の前の $ フレームは読み捨てる
        while (true) {
            input.mark(4)
            if (input.readUnsignedByte() != '$'.code) { input.reset(); break }
            input.readUnsignedByte()
            skipFully(input, input.readUnsignedShort())
        }
        while (true) {
            val line = readLine(input)
            if (line.isEmpty()) break
            head.append(line).append('\n')
        }
        val status = head.lineSequence().first()
        val len = HDR_CONTENT_LENGTH.find(head)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        HDR_SESSION.find(head)?.let { session = it.groupValues[1].trim() }
        HDR_CONTENT_BASE.find(head)?.let { contentBase = it.groupValues[1].trim() }
        val body = if (len > 0) ByteArray(len).also { input.readFully(it) }.toString(Charsets.UTF_8) else ""
        log("$method -> $status")
        if (!status.contains(" 200")) throw IllegalStateException("$method failed: $status")
        return body
    }

    private fun readLine(input: DataInputStream): String {
        val b = ByteArrayOutputStream()
        while (true) {
            val c = input.readUnsignedByte()
            if (c == '\n'.code) break
            if (c != '\r'.code) b.write(c)
        }
        return b.toString("UTF-8")
    }

    /** グラスの LIVE555 は約 30 秒で配信を切る（実機）。10 秒ごとに OPTIONS を出す（応答は受信側で読み捨てる）。 */
    private fun startKeepAlive() {
        keepAlive = Thread({
            try {
                while (running) {
                    Thread.sleep(OPTIONS_INTERVAL_MS)
                    if (!running) break
                    val keepUrl = (contentBase ?: url).trimEnd('/') + "/"
                    val sb = StringBuilder("OPTIONS $keepUrl RTSP/1.0\r\nCSeq: ${cseq.getAndIncrement()}\r\n")
                    session?.let { sb.append("Session: $it\r\n") }
                    sb.append("\r\n")
                    val s = sock ?: break
                    s.getOutputStream().write(sb.toString().toByteArray())
                    s.getOutputStream().flush()
                }
            } catch (_: Throwable) { }
        }, "g5-live-keep").apply { isDaemon = true; start() }
    }

    // ---------------------------------------------------------------- デコード

    private fun targetSurface(): Surface? = surface ?: imageReader?.surface

    /**
     * 1 AU をデコードする。Surface の差し替え・デコーダの再構成・`BufferOverflowException` などで
     * RTSP 受信ループごと落とさない（落とすと動作中の配信・録画まで止まる）。失敗時はデコーダだけ捨てる。
     */
    private fun decode(data: ByteArray, ptsUs: Long, keyFrame: Boolean) {
        synchronized(lock) {
            val target = targetSurface() ?: return
            try {
                var c = codec
                if (c == null || decoderSurface !== target) {
                    releaseCodec()
                    c = createDecoder(target) ?: return
                    codec = c
                    decoderSurface = target
                    awaitKeyFrame = true
                }
                if (awaitKeyFrame) {
                    if (!keyFrame) return
                    awaitKeyFrame = false
                }
                // 入力枠が空くまで出力を描きながら待つ。P フレームを黙って捨てると参照が壊れ、
                // 次の I フレーム（約 1 秒後）まで画が止まる（実効 1〜3fps の原因）
                var i = c.dequeueInputBuffer(INPUT_TIMEOUT_US)
                var tries = 0
                while (i < 0 && tries++ < INPUT_WAIT_TRIES && running && codec === c) {
                    drain(c)
                    i = c.dequeueInputBuffer(INPUT_TIMEOUT_US)
                }
                if (i < 0) { stats.inputDrops++; awaitKeyFrame = true; return }
                val buffer = c.getInputBuffer(i)
                if (buffer == null || buffer.capacity() < data.size) {
                    // 入らない AU は空で返してバッファリークを防ぎ、次のキーフレームから再開する
                    log("decoder input too small ${data.size} > ${buffer?.capacity() ?: 0}")
                    if (buffer != null) c.queueInputBuffer(i, 0, 0, ptsUs, 0)
                    awaitKeyFrame = true
                    return
                }
                buffer.clear()
                buffer.put(data)
                c.queueInputBuffer(i, 0, data.size, ptsUs, 0)
                drain(c)
                decodeFailures = 0
            } catch (e: Exception) {
                // CodecException / IllegalStateException / BufferOverflowException（Surface 破棄・回転直後など）
                log("decode ERR ${e.javaClass.simpleName}: ${e.message}")
                if (codecLowLatency) {
                    // configure は通ったが実行時に落ちる端末。以後は素の format で作り直す
                    lowLatencyAllowed = false
                    codecLowLatency = false
                    log("decoder low latency disabled")
                }
                releaseCodec()
                decodeFailures++
                if (decodeFailures >= MAX_DECODE_FAILURES && running) {
                    decodeFailures = 0
                    _state.value = State.Failed("decoder ${e.javaClass.simpleName}")
                }
            }
        }
    }

    private fun createDecoder(target: Surface): MediaCodec? {
        val s = sps ?: return null
        val p = pps ?: return null
        // 低遅延（KEY_LOW_LATENCY=1）と優先度（KEY_PRIORITY=0=realtime）に対応していない端末がある。
        // 先に付きで作り、configure が通らなければ素の format で作り直す。実行時に落ちた端末では
        // lowLatencyAllowed=false になっているので、最初から素の format で作る。
        val attempts = if (lowLatencyAllowed) listOf(true, false) else listOf(false)
        for (lowLatency in attempts) {
            var broken: MediaCodec? = null
            val c = try {
                val f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 1920, 1080)
                f.setByteBuffer("csd-0", ByteBuffer.wrap(START_CODE + s))
                f.setByteBuffer("csd-1", ByteBuffer.wrap(START_CODE + p))
                if (lowLatency) {
                    runCatching { f.setInteger(MediaFormat.KEY_LOW_LATENCY, 1) }
                    runCatching { f.setInteger(MediaFormat.KEY_PRIORITY, 0) }
                }
                val created = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                broken = created
                created.configure(f, target, null, 0)
                created.start()
                created
            } catch (e: Exception) {
                runCatching { broken?.release() }
                log("decoder ERR lowLatency=$lowLatency ${e.javaClass.simpleName}: ${e.message}")
                null
            }
            if (c != null) {
                codecLowLatency = lowLatency
                log("decoder ${c.name} lowLatency=$lowLatency")
                return c
            }
        }
        return null
    }

    private fun drain(c: MediaCodec) {
        while (true) {
            try {
                val o = c.dequeueOutputBuffer(outputInfo, 0)
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val f = c.outputFormat
                    width = f.getIntegerOrZero(MediaFormat.KEY_WIDTH)
                    height = f.getIntegerOrZero(MediaFormat.KEY_HEIGHT)
                    emitPlaying()
                } else if (o >= 0) {
                    // 届いた瞬間ではなく pts どおりの間隔で描く（Wi-Fi Direct のまとめ届きを均す）
                    val waitMs = paceMs(outputInfo.presentationTimeUs)
                    if (waitMs > 0) Thread.sleep(waitMs)
                    c.releaseOutputBuffer(o, true)
                    stats.rendered++
                    renderedTotal++
                    if (surface == null) snapshot()
                } else {
                    return // INFO_TRY_AGAIN_LATER / INFO_OUTPUT_BUFFERS_CHANGED
                }
            } catch (e: Exception) {
                log("drain ERR ${e.javaClass.simpleName}: ${e.message}")
                return
            }
        }
    }

    /** Surface が無いとき: 最初の映像 AU が来たら SPS のサイズで Playing を出す（配信・録画を開始できる）。 */
    private fun emitPlayingIfNoSurface() {
        if (surface != null) return
        if (_state.value is State.Playing) return
        val size = spsSize ?: return
        if (width <= 0) {
            width = size.first
            height = size.second
        }
        emitPlaying()
    }

    private fun emitPlaying() {
        val w = width
        val h = height
        if (w <= 0 && h <= 0) return
        _state.value = State.Playing(w, h, fps, kbps, stalls)
    }

    private fun releaseCodec() {
        val c = codec ?: run { awaitKeyFrame = true; return }
        codec = null
        decoderSurface = null
        runCatching { c.stop() }
        runCatching { c.release() }
        awaitKeyFrame = true
    }

    /** デバッグ（op live）: 出力を受けて捨てるだけ。静止画は保存した .h264 から ffmpeg で取り出す。 */
    private fun snapshot() {
        imageReader?.acquireLatestImage()?.close()
    }

    // ---------------------------------------------------------------- デコードスレッド

    private class DecodeJob(val data: ByteArray, val ptsUs: Long, val keyFrame: Boolean)

    private val decodeQueue = ArrayBlockingQueue<DecodeJob>(DECODE_QUEUE)
    @Volatile private var decodeThread: Thread? = null
    /** キューがあふれたら次のキーフレームまで捨てる（途中の P だけ食わせると壊れる） */
    @Volatile private var dropUntilKey = false
    @Volatile private var renderedTotal = 0
    private var renderedAtFpsStart = 0
    /** pts(µs) → 描画時刻(µs, nanoTime 基準) のずれ。MIN_VALUE は未確定 */
    private var paceOffsetUs = Long.MIN_VALUE

    /** 受信スレッドから呼ぶ。待たずにキューへ積むだけ（受信・配信・録画をデコードで止めない）。 */
    private fun enqueueDecode(data: ByteArray, ptsUs: Long, keyFrame: Boolean) {
        if (targetSurface() == null) return
        if (!decodeQueue.offer(DecodeJob(data, ptsUs, keyFrame))) {
            dropUntilKey = true
            decodeQueue.clear()
            stats.inputDrops++
            log("decode queue full; skip to next key frame")
        }
    }

    private fun startDecodeThread() {
        decodeQueue.clear()
        dropUntilKey = false
        paceOffsetUs = Long.MIN_VALUE
        decodeThread = Thread({
            while (running && Thread.currentThread() === decodeThread) {
                val job = try {
                    decodeQueue.poll(DECODE_POLL_MS, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) { break } ?: continue
                if (dropUntilKey) {
                    if (!job.keyFrame) continue
                    dropUntilKey = false
                }
                try {
                    decode(job.data, job.ptsUs, job.keyFrame)
                } catch (_: InterruptedException) {
                    break
                } catch (t: Throwable) {
                    log("decode call ERR ${t.javaClass.simpleName}: ${t.message}")
                }
            }
        }, "g5-live-decode").apply { isDaemon = true; start() }
    }

    private fun stopDecodeThread() {
        val t = decodeThread ?: return
        decodeThread = null
        t.interrupt()
        if (t !== Thread.currentThread()) runCatching { t.join(KEEPALIVE_JOIN_MS) }
        decodeQueue.clear()
    }

    /**
     * 出力 1 枚を描くまで待つ時間(ms)。最初の 1 枚を [PLAYOUT_US] 後に置き、以後は pts の差どおりに並べる。
     * 遅れすぎ・先に行きすぎたら基準を取り直す（大きな途切れの後に早送りしない）。
     */
    private fun paceMs(ptsUs: Long): Long {
        val now = System.nanoTime() / 1000
        var target = if (paceOffsetUs == Long.MIN_VALUE) Long.MIN_VALUE else ptsUs + paceOffsetUs
        if (target == Long.MIN_VALUE || target < now - PACE_LATE_US || target > now + 2 * PLAYOUT_US) {
            paceOffsetUs = now + PLAYOUT_US - ptsUs
            target = now + PLAYOUT_US
        }
        return ((target - now) / 1000).coerceIn(0, 2 * PLAYOUT_US / 1000)
    }

    private fun cleanup() {
        stopDecodeThread()
        keepAlive?.interrupt()
        keepAlive = null
        synchronized(lock) { releaseCodec() }
        imageReader?.close()
        imageReader = null
        runCatching { es?.close() }
        es = null
        stats.close()
        runCatching { sock?.close() }
        sock = null
        inp = null
        videoDepack.reset()
        log("done frames=$frames")
    }

    /** `sprop-parameter-sets= <SPS base64>,<PPS base64>` の分解。壊れた値でも例外にしない。 */
    private object Sprop {
        fun parse(value: String): Pair<ByteArray, ByteArray>? {
            val parts = value.split(',')
            if (parts.size < 2) return null
            val s = decode(parts[0]) ?: return null
            val p = decode(parts[1]) ?: return null
            return s to p
        }

        private fun decode(part: String): ByteArray? =
            part.trim().takeIf { it.isNotEmpty() }?.let { runCatching { Base64.decode(it, Base64.DEFAULT) }.getOrNull() }
    }

    private fun MediaFormat.getIntegerOrZero(key: String): Int =
        runCatching { if (containsKey(key)) getInteger(key) else 0 }.getOrDefault(0)

    private companion object {
        val PORT_SUFFIX = Regex(":(\\d+)$")
        val SDP_MEDIA = Regex("(?m)^m=")
        val SDP_CONTROL = Regex("(?m)^a=control:(\\S+)")
        val SDP_RTPMAP = Regex("(?m)^a=rtpmap:\\d+ (\\S+)")
        val SDP_FMTP = Regex("(?m)^a=fmtp:[^\\r\\n]*")
        val HDR_CONTENT_LENGTH = Regex("(?im)^Content-Length:\\s*(\\d+)")
        val HDR_SESSION = Regex("(?im)^Session:\\s*([^;\\r\\n]+)")
        val HDR_CONTENT_BASE = Regex("(?im)^Content-Base:\\s*(\\S+)")
        val SPROP = Regex("sprop-parameter-sets=([^;\\s]+)")
        val CONFIG = Regex("config=([0-9A-Fa-f]+)")
        val START_CODE = byteArrayOf(0, 0, 0, 1)
        const val DEFAULT_RTSP_PORT = 554
        /** これより長く映像が届かなければ「途切れ」1 回と数える。 */
        const val STALL_MS = 500L
        const val INPUT_TIMEOUT_US = 10_000L
        /** 入力枠待ちの上限（10ms × 30 = 0.3 秒）。超えたら次のキーフレームから */
        const val INPUT_WAIT_TRIES = 30
        /** デコード待ちキュー（15fps で約 2 秒分） */
        const val DECODE_QUEUE = 30
        const val DECODE_POLL_MS = 200L
        /** 描画の遅延バッファ。届き方のムラをこの幅まで吸収する */
        const val PLAYOUT_US = 120_000L
        const val PACE_LATE_US = 40_000L
        const val OPTIONS_INTERVAL_MS = 10_000L
        const val MAX_TEXT_SKIP = 8 * 1024
        const val AAC_FRAME_SAMPLES = 1024
        const val SKIP_CHUNK_BYTES = 8 * 1024
        const val MAX_DECODE_FAILURES = 5
        /** [stopAndJoin] の待ち上限（受信スレッド / keepalive スレッド）。 */
        const val STOP_JOIN_MS = 1_500L
        const val KEEPALIVE_JOIN_MS = 500L
    }
}
