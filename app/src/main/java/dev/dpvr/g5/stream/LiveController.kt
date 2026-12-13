package dev.dpvr.g5.stream

import dev.dpvr.g5.g5

import io.github.wettyserial.g5.G5Log

import dev.dpvr.g5.wifi.text

import kotlinx.coroutines.flow.drop
import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import android.view.Surface
import dev.dpvr.g5.R
import dev.dpvr.g5.core.LiveRotation
import dev.dpvr.g5.core.SettingsRepository
import dev.dpvr.g5.core.StreamProfile
import io.github.wettyserial.g5.rtsp.G5RtspClient
import dev.dpvr.g5.media.LiveEnhance
import dev.dpvr.g5.media.GlassAudioMonitor
import io.github.wettyserial.g5.wifi.G5WifiClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicInteger

/**
 * ライブプレビューと配信の唯一の持ち主（画面に依存しない）。
 * LiveScreen はこれを購読するだけ、入力割当の TOGGLE_LIVE_VIEW / TOGGLE_STREAM は
 * [togglePreview] / [toggleStream] を呼ぶだけでよい。
 *
 * プレビュー開始は既存の実機で通っている流れのまま:
 * BLE 0x67 0x31 → 0x25 の SSID → Wi-Fi P2P → cmd=3001&par=1 → RTSP(Content-Base) を連続受信。
 * RTSP だけが切れたときは P2P を維持したまま [recoverRtsp] で繋ぎ直す。
 *
 * 停止・開始のうちブロッキングするもの（`RotatingTranscoder.stop()` の join、`MediaMuxer.stop()` の
 * fsync、`GlassAudioMonitor.release()`）は UI スレッドで呼ばず、[engine]（直列 IO）へ逃がす（ANR 対策）。
 */
class LiveController private constructor(private val context: Context) {

    private val settings = SettingsRepository.get(context)
    private val streamer = LiveStreamer(context)
    private val recorder = LiveRecorder(context)
    private val monitor = GlassAudioMonitor()
    /** 復帰処理やワーカーで想定外例外が出てもプロセスを落とさない（Android の既定では未捕捉 = クラッシュ）。 */
    private val exceptionHandler = CoroutineExceptionHandler { _, t ->
        G5Log.i("LIVE scope ERR ${t.javaClass.simpleName}: ${t.message}")
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + exceptionHandler)
    /** ブロッキングする開始・停止を 1 本に直列化する（順序を保つため並列度 1）。 */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val engine = Dispatchers.IO.limitedParallelism(1)
    private val ioScope = CoroutineScope(SupervisorJob() + engine)
    /** RTSP 復帰の方針（最大 3 回・2 秒間隔） */
    private val recovery = LiveRecoveryPolicy()
    private val previewLock = Any()

    private val _preview = MutableStateFlow<G5RtspClient.State>(G5RtspClient.State.Idle)
    val preview: StateFlow<G5RtspClient.State> = _preview.asStateFlow()

    val stream: StateFlow<LiveStreamer.State> get() = streamer.state

    val recording: StateFlow<LiveRecorder.State> get() = recorder.state

    private val _audioMonitor = MutableStateFlow(false)
    val audioMonitor: StateFlow<Boolean> = _audioMonitor.asStateFlow()

    @Volatile private var rtsp: G5RtspClient? = null
    @Volatile private var surface: Surface? = null
    /**
     * GL 再エンコード（回転配信・鮮明化の録画/配信）。配信と録画で 1 本を共有し、
     * どちらも使わなくなったら止める（[releaseTranscoderIfUnusedOnEngine]）。
     */
    @Volatile private var transcoder: RotatingTranscoder? = null
    @Volatile private var transcoderConfig: RotatingTranscoder.Config? = null
    /** 配信・録画がトランスコーダ出力を使っているか（受信スレッドが読むので volatile）。 */
    @Volatile private var streamViaTranscoder = false
    @Volatile private var recordViaTranscoder = false
    /** トランスコーダの SPS/PPS と出力サイズ、それを待つ録画。[transLock] で一緒に読み書きする */
    private val transLock = Any()
    private var transcodedInfo: TranscodedInfo? = null
    private var pendingTranscodedRecord: ((TranscodedInfo) -> Unit)? = null
    private var previewJob: Job? = null
    private var recoverJob: Job? = null
    /** `G5WifiClient.transfer` の購読。開始のたびに作り直すので、必ず cancel する（リークと二重購読防止）。 */
    @Volatile private var wifiJob: Job? = null
    @Volatile private var pendingProfile: StreamProfile? = null
    @Volatile private var pendingRecord = false
    /** このコントローラが Wi-Fi（P2P）を開始したか。畳むときの二重停止・転送巻き込みを防ぐ。 */
    @Volatile private var wifiStarted = false
    /** 前面にある Activity 数（0 = アプリが裏に回った）。 */
    private val activityStarted = AtomicInteger(0)
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    /** 現在の配信先（未接続なら null）。 */
    var currentProfile: StreamProfile? = null
        private set

    init {
        watchAppBackground()
        // 配信側が失敗したら、GPU 再エンコード（トランスコーダ）を回し続けない
        scope.launch {
            streamer.state.collect { s ->
                if (s is LiveStreamer.State.Failed) stopTranscoderAsync()
            }
        }
        // 配信中の回転角変更を配信側へ反映する（プレビューだけ回って視聴者と食い違うのを防ぐ）
        scope.launch {
            settings.settings.map { it.liveRotation }.distinctUntilChanged().drop(1).collect {
                val profile = currentProfile ?: return@collect
                val st = streamer.state.value
                if (st is LiveStreamer.State.Live || st is LiveStreamer.State.Connecting || st is LiveStreamer.State.Reconnecting) {
                    G5Log.i("LIVE rotation changed: restart stream")
                    val client = rtsp ?: return@collect
                    val playing = _preview.value as? G5RtspClient.State.Playing ?: return@collect
                    onEngine { startStreamOnEngine(profile, client, playing) }
                }
            }
        }
    }

    // ------------------------------------------------------------ プレビュー

    fun startPreview() {
        val client: G5RtspClient
        synchronized(previewLock) {
            if (rtsp != null) return
            client = G5RtspClient(G5WifiClient.RTSP_URL)
            rtsp = client
        }
        // 前回のライブで音声を ON にしていたら、そのまま ON で始める
        if (settings.settings.value.liveAudio) {
            _audioMonitor.value = true
            monitor.enabled = true
        }
        client.attachSurface(surface)
        client.onVideoAccessUnit = { au, key, pts ->
            // 音ズレ補正の基準は変換前の到着時刻で取る
            recorder.noteVideoArrival(pts)
            // 回転・鮮明化はトランスコーダ経由。使わない側は従来どおり素通し（ゼロコピー）
            transcoder?.submit(au, key, pts)
            if (!streamViaTranscoder) streamer.sendVideo(au, pts, key)
            if (!recordViaTranscoder) recorder.video(au, key, pts)
        }
        client.onAudioFrame = { aac, pts ->
            streamer.sendAudio(aac, pts)
            recorder.audio(aac, pts)
            if (_audioMonitor.value) monitor.feed(aac, pts, client.audioSampleRate, client.audioConfig)
        }
        previewJob = scope.launch {
            client.state.collect { s ->
                try {
                    handlePreviewState(client, s)
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    // 受信側の異常（デコード失敗・復帰失敗など）でプロセスを落とさない
                    G5Log.i("LIVE state ERR ${t.javaClass.simpleName}: ${t.message}")
                }
            }
        }
        G5WifiClient.onReady = { mode ->
            if (mode == G5WifiClient.Mode.LIVE && rtsp === client) {
                runCatching {
                    // グラスに RTSP サーバを立てさせる（既存の実機確認済みの順序）
                    G5WifiClient.httpCommand("cmd=3001&par=1")
                    client.start()
                }.onFailure { G5Log.i("LIVE ready ERR ${it.javaClass.simpleName}: ${it.message}") }
            }
        }
        wifiStarted = true
        G5WifiClient.start(context, G5WifiClient.Mode.LIVE)
        // Wi-Fi 段階の失敗（0x67 拒否・P2P 不成立）は RTSP 側に現れないので、ここで失敗表示へ落とす
        wifiJob?.cancel()
        wifiJob = scope.launch {
            G5WifiClient.transfer.drop(1).collect { t ->
                if (t is G5WifiClient.TransferState.Failed && rtsp === client && !client.isRunning) {
                    failPreview(t.error.text(context))
                }
            }
        }
    }

    /** 受信クライアントの状態遷移。例外は [startPreview] の collect 側で握る。 */
    private fun handlePreviewState(client: G5RtspClient, s: G5RtspClient.State) {
        when (s) {
            is G5RtspClient.State.Playing -> {
                // 復帰できた（または初回）。録画・配信の待ちをここで処理する
                recovery.reset()
                _preview.value = s
                pendingProfile?.let { p ->
                    pendingProfile = null
                    startStreamInternal(p)
                }
                if (pendingRecord) {
                    pendingRecord = false
                    startRecordingInternal(client)
                }
            }
            // セッションが切れた（EOF）。P2P が生きていれば RTSP だけ繋ぎ直す
            is G5RtspClient.State.Idle ->
                if (client.isRunning && !recovery.exhausted) recoverRtsp(client, null)
                // 未開始（P2P 接続中）は「接続中」。復帰しきれなかった Failed は上書きしない
                else if (_preview.value !is G5RtspClient.State.Failed) _preview.value = G5RtspClient.State.Connecting
            is G5RtspClient.State.Failed ->
                if (recoverJob?.isActive == true) Unit // 復帰中は Failed を出さない
                else if (client.isRunning && !recovery.exhausted) recoverRtsp(client, s.reason)
                else failPreview(s.reason)
            // P2P 接続中（RTSP 未開始）も画面には「接続中」として見せる
            is G5RtspClient.State.Connecting -> _preview.value = s
        }
    }

    fun stopPreview() {
        val client = synchronized(previewLock) { rtsp.also { rtsp = null } }
        if (client == null && !wifiStarted) return
        pendingProfile = null
        previewJob?.cancel()
        previewJob = null
        recoverJob?.cancel()
        recoverJob = null
        wifiJob?.cancel()
        wifiJob = null
        recovery.reset()
        G5WifiClient.onReady = null
        pendingRecord = false
        currentProfile = null
        // UI のトグルは即座に戻す（AudioTrack の解放は engine 上で行う）
        _audioMonitor.value = false
        monitor.enabled = false
        // ソケットは即閉じ、スレッド・コーデックの解放は IO スレッドで待ちきる
        runCatching { client?.stop() }
        stopEverythingAsync(client)
        // 0x44（DL 完了通知）と P2P 切断まで必ず行う。残すとグラスの ISP が電源 ON のまま発熱する
        stopWifi()
        _preview.value = G5RtspClient.State.Idle
    }

    /**
     * RTSP セッションだけが切れたときの復帰。P2P は張ったまま、`cmd=3001` を投げ直して
     * RTSP を最大 3 回・2 秒間隔で繋ぎ直す。表示は「接続中」のままで、尽きたときだけ Failed。
     *
     * RTSP が切れると RTP のタイムスタンプ原点も戻るので、配信中・録画中はここで止め、
     * 復帰後の [G5RtspClient.State.Playing] で張り直す（PTS の大幅な逆行を作らない）。
     */
    private fun recoverRtsp(client: G5RtspClient, reason: String?) {
        if (recoverJob?.isActive == true) return
        if (!G5WifiClient.connected) {
            failPreview(reason)
            return
        }
        // 録画は MediaMuxer を閉じる（復帰後に新しいファイルで続ける）
        if (recorder.state.value is LiveRecorder.State.Recording) {
            pendingRecord = true
            onEngine { stopRecorderOnEngine() }
        }
        currentProfile?.let { p ->
            pendingProfile = p
            stopStreamAsync()
        }
        _preview.value = G5RtspClient.State.Connecting
        recoverJob = scope.launch {
            try {
                while (true) {
                    val wait = recovery.nextDelay() ?: break
                    delay(wait)
                    if (rtsp !== client) return@launch
                    G5Log.i("LIVE RTSP 復帰 #${recovery.attempts}")
                    // cmd=3001 はブロッキング HTTP、client.start() は前スレッドの join を含む
                    withContext(Dispatchers.IO) {
                        G5WifiClient.httpCommand("cmd=3001&par=1")
                        client.start()
                    }
                    val s = withTimeoutOrNull(RECOVER_WAIT_MS) {
                        client.state.first { it !is G5RtspClient.State.Connecting }
                    }
                    if (s is G5RtspClient.State.Playing) {
                        recovery.reset()
                        return@launch
                    }
                    if (rtsp !== client) return@launch
                    if (!G5WifiClient.connected) break
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                // P2P 切断・HTTP 失敗などで復帰処理が落ちても、プロセスを落とさず Failed に落とす
                G5Log.i("LIVE 復帰 ERR ${t.javaClass.simpleName}: ${t.message}")
            }
            if (rtsp === client) failPreview(reason)
        }
    }

    /**
     * 復帰しきれなかった。表示を Failed にし、RTSP・Wi-Fi・配信・録画・音声モニタを全部畳む
     * （中途半端に残すと「再試行」が `rtsp != null` で空振りし、WifiLock も残留する）。
     */
    private fun failPreview(reason: String?) {
        val client = synchronized(previewLock) { rtsp.also { rtsp = null } }
        pendingProfile = null
        pendingRecord = false
        currentProfile = null
        previewJob?.cancel()
        previewJob = null
        recoverJob?.cancel()
        recoverJob = null
        wifiJob?.cancel()
        wifiJob = null
        recovery.reset()
        G5WifiClient.onReady = null
        _audioMonitor.value = false
        monitor.enabled = false
        runCatching { client?.stop() }
        stopEverythingAsync(client)
        stopWifi()
        _preview.value = G5RtspClient.State.Failed(
            reason ?: context.getString(R.string.live_reason_connection_failed),
        )
    }

    fun togglePreview() {
        if (rtsp != null) stopPreview() else startPreview()
    }

    /** 映像の Surface（TextureView 由来）を繋ぐ/外す。プレビュー未開始でも覚えておく。 */
    fun attachSurface(s: Surface?) {
        surface = s
        rtsp?.attachSurface(s)
    }

    /** 破棄された Surface が今の出力先のときだけ外す（全画面と通常表示の入れ替えで競合しないように）。 */
    fun detachSurface(s: Surface) {
        if (surface === s) attachSurface(null)
    }

    // ------------------------------------------------------------ 音声モニタ

    /** 利用者の切替。次回のライブにも引き継ぐため保存する（停止時の自動 OFF は保存しない）。 */
    fun setAudioMonitor(on: Boolean) {
        scope.launch { settings.setLiveAudio(on) }
        _audioMonitor.value = on
        monitor.enabled = on
        if (!on) onEngine { monitor.release() }
    }

    // ------------------------------------------------------------ 録画

    /** プレビューが止まっていれば開始してから録画を始める（配信の toggleStream と同じ流れ）。 */
    fun toggleRecording() {
        if (recorder.state.value is LiveRecorder.State.Recording) stopRecording() else startRecording()
    }

    fun startRecording() {
        if (recorder.state.value is LiveRecorder.State.Recording) return
        val client = rtsp
        if (client != null && _preview.value is G5RtspClient.State.Playing) {
            startRecordingInternal(client)
            return
        }
        pendingRecord = true
        startPreview()
    }

    fun stopRecording() {
        pendingRecord = false
        onEngine { stopRecorderOnEngine() }
    }

    /** [engine] 上でのみ呼ぶ。録画を閉じ、トランスコーダを誰も使っていなければ止める。 */
    private fun stopRecorderOnEngine() {
        recordViaTranscoder = false
        synchronized(transLock) { pendingTranscodedRecord = null }
        recorder.stop()
        releaseTranscoderIfUnusedOnEngine()
    }

    /** 幅・高さはデコーダの出力フォーマット（Playing）から、SPS/PPS と AAC config は SDP から。 */
    private fun startRecordingInternal(client: G5RtspClient) {
        val playing = _preview.value as? G5RtspClient.State.Playing ?: return
        val width = playing.width
        val height = playing.height
        val rotation = liveRotation()
        val sps = client.sps
        val pps = client.pps
        val asc = client.audioConfig
        val rate = client.audioSampleRate
        if (!enhance()) {
            onEngine { recorder.start(width, height, rotation, sps, pps, asc, rate) }
            return
        }
        // 鮮明化: トランスコーダ出力（回転・拡大済み）を録る。回転は焼き込み済みなので 0
        onEngine {
            recordViaTranscoder = true
            ensureTranscoderOnEngine(client, playing)
            val open: (TranscodedInfo) -> Unit = { info ->
                onEngine {
                    if (recordViaTranscoder) recorder.start(info.width, info.height, 0, info.sps, info.pps, asc, rate)
                    transcoder?.requestKeyFrame()
                }
            }
            val ready = synchronized(transLock) {
                transcodedInfo ?: run { pendingTranscodedRecord = open; null }
            }
            ready?.let(open)
        }
    }

    private fun enhance(): Boolean = settings.settings.value.liveEnhance

    // ------------------------------------------------------------ 配信

    fun toggleStream() {
        val state = streamer.state.value
        if (state is LiveStreamer.State.Live || state is LiveStreamer.State.Connecting || state is LiveStreamer.State.Reconnecting) {
            stopStream()
        } else {
            settings.settings.value.streamProfiles.firstOrNull()?.let { startStream(it) }
        }
    }

    fun startStream(profile: StreamProfile) {
        currentProfile = profile
        if (rtsp == null) {
            // プレビューが無ければ開始し、Playing になった時点で配信を繋ぐ
            pendingProfile = profile
            startPreview()
            return
        }
        if (_preview.value is G5RtspClient.State.Playing) startStreamInternal(profile) else pendingProfile = profile
    }

    fun stopStream() {
        pendingProfile = null
        currentProfile = null
        stopStreamAsync()
    }

    private fun stopStreamAsync() = onEngine {
        streamViaTranscoder = false
        streamer.stop()
        releaseTranscoderIfUnusedOnEngine()
    }

    /** 配信が失敗したとき。録画がトランスコーダを使っていれば止めない。 */
    private fun stopTranscoderAsync() = onEngine {
        streamViaTranscoder = false
        releaseTranscoderIfUnusedOnEngine()
    }

    /** RTSP スレッドの終了（[G5RtspClient.stopAndJoin]）から順に、残るものを全部畳む。 */
    private fun stopEverythingAsync(client: G5RtspClient? = null) = onEngine {
        // 受信スレッドが止まってからコーデックを触る（逆順だと別スレッドから release して落ちる）
        client?.stopAndJoin()
        streamViaTranscoder = false
        recordViaTranscoder = false
        synchronized(transLock) { pendingTranscodedRecord = null }
        stopTranscoderOnEngine()
        streamer.stop()
        recorder.stop()
        monitor.enabled = false
        monitor.release()
        _audioMonitor.value = false
    }

    private fun onEngine(block: () -> Unit) {
        ioScope.launch {
            runCatching(block).onFailure {
                G5Log.i("LIVE engine ERR ${it.javaClass.simpleName}: ${it.message}")
            }
        }
    }

    /**
     * liveRotation != 0 なら、SPS/PPS は素通しせず RotatingTranscoder の出力を待って接続する。
     * 0 のときは従来どおり受信 AU をそのまま送る（ゼロコピー）。
     *
     * 回転配信では未回転（640x480）の SPS/PPS で先に繋いではいけない（後から別解像度が流れて破綻する）ので、
     * 回転時は sps/pps = null を渡して `deferVideo = true` にする。
     */
    private fun startStreamInternal(profile: StreamProfile) {
        val client = rtsp ?: return
        val playing = _preview.value as? G5RtspClient.State.Playing ?: return
        onEngine { startStreamOnEngine(profile, client, playing) }
    }

    /** [engine] 上でのみ呼ぶ（順序: LiveStreamer を先に用意してからトランスコーダを回す）。 */
    private fun startStreamOnEngine(
        profile: StreamProfile,
        client: G5RtspClient,
        playing: G5RtspClient.State.Playing,
    ) {
        val rotation = liveRotation()
        val audioRate = if (client.hasAudio) client.audioSampleRate else 0
        val via = LiveRotation.normalize(rotation) != 0 || enhance()
        // 再エンコード経由のときは再エンコード後の SPS/PPS しか使えない。受信側の SPS/PPS は渡さない
        streamViaTranscoder = via
        streamer.start(
            profile,
            sps = if (via) null else client.sps,
            pps = if (via) null else client.pps,
            audioSampleRate = audioRate,
            deferVideo = via,
        )
        if (!via) {
            releaseTranscoderIfUnusedOnEngine()
            return
        }
        ensureTranscoderOnEngine(client, playing)
        // 録画用に既に動いていたトランスコーダなら、SPS/PPS は出た後なのでここで渡す
        synchronized(transLock) { transcodedInfo }?.let { info ->
            streamer.setVideoInfo(info.sps, info.pps)
            transcoder?.requestKeyFrame()
        }
    }

    /** 保存値・機種設定からライブ映像の回転（時計回り）を決める。録画と配信で同じ値を使う。 */
    private fun liveRotation(): Int =
        settings.settings.value.liveRotation
            ?: LiveRotation.fromPortrait(g5.capabilities.value.isPortraitShot)

    /**
     * [engine] 上でのみ呼ぶ。今の回転・鮮明化の設定で動くトランスコーダを用意する（同じ設定なら使い回す）。
     * 作り直すときに録画が使っていれば、そのファイルは閉じて新しいファイルで続ける（途中で SPS が変わるため）。
     */
    private fun ensureTranscoderOnEngine(client: G5RtspClient, playing: G5RtspClient.State.Playing) {
        val enhance = enhance()
        val base = RotatingTranscoder.Config(
            sourceWidth = playing.width,
            sourceHeight = playing.height,
            rotation = liveRotation(),
            fps = playing.fps.takeIf { it in 1..120 } ?: 15,
            sps = client.sps,
            pps = client.pps,
            enhance = enhance,
        )
        val config = if (enhance) base.copy(bitrate = LiveEnhance.BITRATE) else base
        val current = transcoderConfig
        if (transcoder != null && current != null &&
            current.rotation == config.rotation && current.enhance == config.enhance &&
            current.sourceWidth == config.sourceWidth && current.sourceHeight == config.sourceHeight
        ) return
        val reopenRecord = recordViaTranscoder && recorder.state.value is LiveRecorder.State.Recording
        if (reopenRecord) recorder.stop()
        stopTranscoderOnEngine()
        val t = RotatingTranscoder()
        // GL スレッドが即失敗して onFailure を呼んでも取り違えないよう、先に差し替える
        transcoder = t
        transcoderConfig = config
        if (reopenRecord) {
            val asc = client.audioConfig
            val rate = client.audioSampleRate
            synchronized(transLock) {
                pendingTranscodedRecord = { info ->
                    onEngine {
                        if (recordViaTranscoder) recorder.start(info.width, info.height, 0, info.sps, info.pps, asc, rate)
                        transcoder?.requestKeyFrame()
                    }
                }
            }
        }
        t.start(
            config,
            object : RotatingTranscoder.Listener {
                override fun onVideoInfo(sps: ByteArray, pps: ByteArray, width: Int, height: Int) {
                    if (transcoder !== t) return
                    val info = TranscodedInfo(sps, pps, width, height)
                    val waiting = synchronized(transLock) {
                        transcodedInfo = info
                        pendingTranscodedRecord.also { pendingTranscodedRecord = null }
                    }
                    if (streamViaTranscoder) streamer.setVideoInfo(sps, pps)
                    waiting?.invoke(info)
                }

                override fun onVideo(data: ByteArray, ptsUs: Long, keyFrame: Boolean) {
                    if (streamViaTranscoder) streamer.sendVideo(data, ptsUs, keyFrame)
                    if (recordViaTranscoder) recorder.video(data, keyFrame, ptsUs)
                }

                override fun onFailure(reason: String) {
                    if (transcoder !== t) return
                    transcoder = null
                    transcoderConfig = null
                    if (streamViaTranscoder) streamer.fail(context.getString(R.string.live_reason_rotate_failed))
                    if (recordViaTranscoder) onEngine { stopRecorderOnEngine() }
                }
            },
        )
    }

    /** [engine] 上でのみ呼ぶ。配信も録画も使っていなければトランスコーダを止める。 */
    private fun releaseTranscoderIfUnusedOnEngine() {
        if (!streamViaTranscoder && !recordViaTranscoder) stopTranscoderOnEngine()
    }

    /** [engine] 上でのみ呼ぶ。 */
    private fun stopTranscoderOnEngine() {
        synchronized(transLock) { transcodedInfo = null }
        transcoderConfig = null
        val t = transcoder ?: return
        transcoder = null
        t.stop()
    }

    /** Wi-Fi（P2P・0x44）を必ず畳む。開始していなければ何もしない（ファイル転送を巻き込まない）。 */
    private fun stopWifi() {
        if (!wifiStarted) return
        wifiStarted = false
        runCatching { G5WifiClient.stop() }
            .onFailure { G5Log.i("LIVE wifi stop ERR ${it.javaClass.simpleName}: ${it.message}") }
    }

    /**
     * アプリが裏に回った（全 Activity が停止）ときに、録画・配信中でなければプレビューを止める。
     * プレビューを開いたまま裏に置くと、RTSP 受信 + デコード + OPTIONS keepalive でグラスと端末が
     * 発熱し続けるため。録画・配信中は止めない（裏でも続けるのが仕様）。
     */
    private fun watchAppBackground() {
        val app = context.applicationContext as? Application ?: return
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
            override fun onActivityStarted(activity: Activity) {
                activityStarted.incrementAndGet()
            }

            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {
                if (activityStarted.decrementAndGet() > 0) return
                // 回転などの config 変更による再生成では止めない
                if (activity.isChangingConfigurations) return
                // 再生成直後に次の Activity が start することがあるので、少し待ってから確認する
                mainHandler.postDelayed({
                    if (activityStarted.get() > 0) return@postDelayed
                    if (recordingOrStreaming()) return@postDelayed
                    if (rtsp == null && !wifiStarted) return@postDelayed
                    G5Log.i("LIVE app backgrounded: stop preview")
                    stopPreview()
                }, BACKGROUND_GRACE_MS)
            }

            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
    }

    private fun recordingOrStreaming(): Boolean {
        if (recorder.state.value is LiveRecorder.State.Recording) return true
        val s = streamer.state.value
        return s is LiveStreamer.State.Live || s is LiveStreamer.State.Connecting || s is LiveStreamer.State.Reconnecting
    }

    companion object {
        /** 裏に回った判定の猶予（回転・Activity 再生成で誤爆しないため）。 */
        private const val BACKGROUND_GRACE_MS = 800L

        /** 復帰 1 回あたりの待ち上限（これを過ぎたら次の試行へ） */
        private const val RECOVER_WAIT_MS = 15_000L

        @Volatile private var instance: LiveController? = null

        fun get(context: Context): LiveController = instance ?: synchronized(LiveController::class.java) {
            instance ?: LiveController(context.applicationContext).also { instance = it }
        }
    }
}

/** トランスコーダの出力（SPS/PPS は開始コード無し）。 */
private class TranscodedInfo(val sps: ByteArray, val pps: ByteArray, val width: Int, val height: Int)
