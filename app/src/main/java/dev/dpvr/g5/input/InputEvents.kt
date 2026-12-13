package dev.dpvr.g5.input

import io.github.wettyserial.g5.G5Notification

import dev.dpvr.g5.g5

import io.github.wettyserial.g5.G5Log

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.AudioTrack
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * メディアボタン（[MediaSession]）と G5 の aa14 通知を正規化した [InputEvent] に集約し、
 * [events] に流す。常駐サービスが [start]/[stop] を呼ぶ。
 *
 * MediaSession は「タップ割当 ON」「メディアボタンの割当が 1 件以上ある」「入力プローブ中」の
 * どれかのときだけ active にする（他アプリの再生を奪わない。設計書 §5.1）。
 * タップ割当 ON では AVRCP のキーを自分へ向けるため STATE_PLAYING にし、無音を一瞬鳴らして
 * 「最後に再生したアプリ」になる（長いオーディオフォーカスは取らない）。
 */
object InputEvents {
    private val handler = Handler(Looper.getMainLooper())
    private val _events = MutableSharedFlow<InputEvent>(extraBufferCapacity = 32)

    /** 正規化イベントの購読口（常駐サービスが ActionDispatcher に渡す） */
    val events: SharedFlow<InputEvent> = _events.asSharedFlow()

    private val _keys = MutableSharedFlow<String>(extraBufferCapacity = 32)

    /** 生キーの表示用（入力テスト画面）。形式は "TAP key=85 action=down"。 */
    val keys: SharedFlow<String> = _keys.asSharedFlow()

    private var ctx: Context? = null
    private var session: MediaSession? = null
    private var serviceStarted = false
    private var frameListening = false
    private val detectors = HashMap<MediaButton, TapDetector>()

    /** タップ割当（設定 tapCapture）。ON の間だけメディアボタンを占有する。 */
    @Volatile
    private var tapCapture = false
    private var audioManager: AudioManager? = null
    private var claimTrack: AudioTrack? = null
    private var focusRequest: AudioFocusRequest? = null
    private var playbackCallbackOn = false
    private var otherPlaying = false

    /** 無音の間だけ取るフォーカス。失っても何もしない（長く持たない）。 */
    private val noopFocusListener = AudioManager.OnAudioFocusChangeListener { }

    private var voiceActive = false
    private var lastVoiceAt = 0L
    private val glassInput = GlassInputTracker()
    /** 無音クリップの再占有制限（自己ループ・電池消費の防止） */
    private val reclaimGovernor = ReclaimGovernor()

    /** テストでは使わない実機用のスケジューラ（main looper の postDelayed） */
    private val scheduler = Scheduler { delayMs, task ->
        val r = Runnable { task() }
        handler.postDelayed(r, delayMs)
        Cancellable { handler.removeCallbacks(r) }
    }

    fun start(context: Context) {
        ctx = context.applicationContext
        serviceStarted = true
        ensureSession()
        refreshActive()
        if (tapCapture) claim()
    }

    fun stop() {
        serviceStarted = false
        InputProbe.stop()
        release()
    }

    /** 割当が変わったとき（設定画面）に MediaSession の有効／無効を合わせ直す。 */
    fun refreshActive() = ensureActive()

    /** 設定 tapCapture の反映。ON でメディアボタンを占有し、OFF で解放する。 */
    fun setTapCapture(on: Boolean) {
        if (tapCapture == on) return
        tapCapture = on
        G5Log.i("INPUT tapCapture=$on")
        if (on) {
            ensureSession()
            ensureActive()
            claim()
        } else {
            releaseClaim()
            ensureActive()
        }
    }

    fun startProbe(context: Context, seconds: Int) {
        ctx = context.applicationContext
        ensureSession()
        InputProbe.start(context, seconds) { if (serviceStarted) ensureActive() else release() }
        refreshActive()
    }

    fun stopProbe() {
        InputProbe.stop()
        refreshActive()
    }

    @Suppress("DEPRECATION") // MediaSession2 系へは移行しない（android.media.session のまま）
    private fun ensureSession() {
        val c = ctx ?: return
        if (session == null) {
            @Suppress("DEPRECATION") // android.media.session に Builder は無い（MediaSession2 系の API は使わない）
            val s = MediaSession(c, "G5Input")
            s.setCallback(object : MediaSession.Callback() {
                override fun onMediaButtonEvent(intent: Intent): Boolean {
                    val ke = keyOf(intent) ?: return super.onMediaButtonEvent(intent)
                    return onKey(ke)
                }
            })
            // setFlags(FLAG_HANDLES_MEDIA_BUTTONS) は API 26 で非推奨かつ無視される（minSdk 33）
            s.setPlaybackState(PAUSED_STATE)
            session = s
        }
        if (!frameListening) {
            g5.addNotificationListener(onFrame)
            frameListening = true
        }
    }

    private fun release() {
        if (frameListening) {
            g5.removeNotificationListener(onFrame)
            frameListening = false
        }
        detectors.values.forEach { it.reset() }
        detectors.clear()
        releaseClaim()
        session?.let {
            it.isActive = false
            it.release()
        }
        session = null
        glassInput.reset()
        voiceActive = false
    }

    private fun ensureActive() {
        val s = session ?: return
        val on = tapCapture || mediaMapped() || InputProbe.enabled
        s.setPlaybackState(when {
            tapCapture -> CLAIM_STATE
            on -> PAUSED_STATE
            else -> NONE_STATE
        })
        if (s.isActive != on) {
            s.isActive = on
            G5Log.i("INPUT session active=$on")
        }
    }

    /** 非表示のメディアボタンに割当が残っているか（旧設定との互換） */
    private fun mediaMapped(): Boolean = InputEvent.mediaButtons.any { e ->
        val action = InputMapping.current()[e.id]
        action != null && action != ActionNames.NONE
    }

    /**
     * メディアボタンの受け口になる。STATE_PLAYING にしたうえで 300ms の無音を 1 回鳴らす
     * （AVRCP は「最後に音を鳴らしたアプリ」へキーを送る）。フォーカスはこの無音の間だけ取る。
     */
    private fun claim() {
        if (!tapCapture) return
        session?.setPlaybackState(CLAIM_STATE)
        G5Log.i("INPUT claim start")
        playClaimClip()
        registerPlaybackCallback()
    }

    /** 他のアプリが鳴り終えたので、もう一度「最後に鳴らしたアプリ」になる。 */
    private fun reclaim() {
        if (!tapCapture) return
        val now = SystemClock.uptimeMillis()
        if (!reclaimGovernor.canReclaim(now)) {
            G5Log.i("INPUT reclaim skipped")
            return
        }
        reclaimGovernor.noteReclaimed(now)
        G5Log.i("INPUT reclaim")
        session?.setPlaybackState(CLAIM_STATE)
        playClaimClip()
    }

    private fun releaseClaim() {
        reclaimGovernor.reset()
        unregisterPlaybackCallback()
        handler.removeCallbacks(playbackCheck)
        abandonFocus()
        releaseTrack()
        otherPlaying = false
        G5Log.i("INPUT claim released")
    }

    private fun playClaimClip() {
        val c = ctx ?: return
        val am = audioManager ?: c.getSystemService(AudioManager::class.java).also { audioManager = it }
        releaseTrack()
        abandonFocus()
        reclaimGovernor.noteSelfClip(SystemClock.uptimeMillis(), CLAIM_MS + 50L)
        var track: AudioTrack? = null
        try {
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()
            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(CLAIM_SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build()
            val zeros = ByteArray(CLAIM_SAMPLE_RATE * CLAIM_MS.toInt() / 1000 * 2)
            val t = AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(format)
                .setBufferSizeInBytes(zeros.size)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()
            track = t
            val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(attrs)
                .setOnAudioFocusChangeListener(noopFocusListener)
                .build()
            focusRequest = request
            am.requestAudioFocus(request)
            t.write(zeros, 0, zeros.size)
            t.play()
            claimTrack = t
            handler.postDelayed(claimEnd, CLAIM_MS + 50L)
            G5Log.i("INPUT claim clip ${CLAIM_MS}ms")
        } catch (e: Exception) {
            // 失敗した AudioTrack / フォーカスを残すと永久リークする
            runCatching { track?.stop() }
            runCatching { track?.release() }
            abandonFocus()
            G5Log.i("ERR claim ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private val claimEnd = Runnable {
        releaseTrack()
        abandonFocus()
    }

    private fun releaseTrack() {
        handler.removeCallbacks(claimEnd)
        val track = claimTrack ?: return
        claimTrack = null
        runCatching { track.stop() }
        runCatching { track.release() }
    }

    private fun abandonFocus() {
        val request = focusRequest ?: return
        focusRequest = null
        val am = audioManager ?: return
        runCatching { am.abandonAudioFocusRequest(request) }
    }

    /**
     * 他のアプリの再生の開始/終了を見る。自アプリの無音も一覧に載るため、少し待ってから
     * 公開 API（isMusicActive）で「他アプリが鳴っているか」を判定する。
     */
    private val playbackCallback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>) {
            if (!tapCapture) return
            // 自分の無音クリップの開始/終了や直後の通知で再占有を誘発しない（自己ループ防止）
            if (!shouldCheckPlayback(SystemClock.uptimeMillis(), reclaimGovernor)) return
            handler.removeCallbacks(playbackCheck)
            handler.postDelayed(playbackCheck, PLAYBACK_CHECK_MS)
        }
    }

    private val playbackCheck = Runnable {
        if (!tapCapture) return@Runnable
        val am = audioManager ?: return@Runnable
        val playing = runCatching { am.isMusicActive }.getOrDefault(false)
        if (otherPlaying && !playing) reclaim()
        otherPlaying = playing
    }

    private fun registerPlaybackCallback() {
        if (playbackCallbackOn) return
        val c = ctx ?: return
        val am = audioManager ?: c.getSystemService(AudioManager::class.java).also { audioManager = it }
        runCatching { am.registerAudioPlaybackCallback(playbackCallback, handler) }
            .onSuccess { playbackCallbackOn = true }
            .onFailure { G5Log.i("ERR playback callback ${it.javaClass.simpleName}") }
    }

    private fun unregisterPlaybackCallback() {
        if (!playbackCallbackOn) return
        playbackCallbackOn = false
        val am = audioManager ?: return
        runCatching { am.unregisterAudioPlaybackCallback(playbackCallback) }
    }

    /** MediaSession の callback は main thread */
    private fun onKey(ke: KeyEvent): Boolean {
        InputProbe.rawKey(ke)
        val button = MediaKeyMap.buttonOf(ke.keyCode) ?: return false
        val action = when (ke.action) {
            KeyEvent.ACTION_DOWN -> "down"
            KeyEvent.ACTION_UP -> "up"
            else -> return false
        }
        if (ke.repeatCount == 0) {
            val line = "TAP key=${ke.keyCode} action=$action"
            G5Log.i(line)
            _keys.tryEmit(line)
        }
        if (ke.repeatCount > 0) return true
        when (ke.action) {
            KeyEvent.ACTION_DOWN -> detector(button).down()
            KeyEvent.ACTION_UP -> detector(button).up()
        }
        return true
    }

    private fun detector(button: MediaButton): TapDetector = detectors.getOrPut(button) {
        TapDetector({ SystemClock.uptimeMillis() }, scheduler, { p -> emit(button.event(p)) })
    }

    private fun emit(e: InputEvent?) {
        if (e == null) return
        if (e.isMediaButton) G5Log.i("TAP event=${e.id}")
        InputProbe.normalized(e)
        _events.tryEmit(e)
    }

    // 0x22 / 0x34 / 0x70 はアプリ自身の送信への応答でも届く。直後の応答で同じ動作やスワイプを再帰実行しない。
    @Volatile private var suppressPhotoUntil = 0L
    @Volatile private var suppressAudioUntil = 0L
    @Volatile private var suppressVideoUntil = 0L
    @Volatile private var suppressVolumeUntil = 0L

    /** [CaptureController] / [VolumeGuard] がコマンドを送った直後に呼ぶ。この窓の中の応答・0x69 変化は無視する。 */
    fun noteAppCommand(cmd: Int) {
        val until = SystemClock.uptimeMillis() + SELF_CMD_SUPPRESS_MS
        when (cmd) {
            0x22 -> suppressPhotoUntil = until
            0x23, 0x24 -> suppressVideoUntil = until
            0x34 -> suppressAudioUntil = until
            0x70 -> suppressVolumeUntil = until
        }
    }

    // aa14 の通知は BLE の Binder スレッドで来る。状態（GlassInputTracker の HashMap 等）は Main に閉じ込める。
    private val onFrame: (G5Notification) -> Unit = { n ->
        val cmd = n.cmd
        val data = n.data
        handler.post { if (frameListening) handleFrame(cmd, data) }
    }

    private fun handleFrame(cmd: Int, data: ByteArray) {
        val now = SystemClock.uptimeMillis()
        // アプリが送った録画コマンドへの応答（0x23）は自己トリガにしない
        if (cmd == 0x23 && now < suppressVideoUntil) return
        // アプリが送った 0x70 直後の 0x69 は基準だけ更新してスワイプ誤発火を抑止する
        if (cmd == 0x69 && now < suppressVolumeUntil) {
            glassInput.syncVolumeBaseline(data)
            return
        }
        // 0x23 / 0x45 / 0x69 の差分（スワイプ・装着・録画開始）は GlassInputTracker が解釈する
        glassInput.onFrame(cmd, data, now).forEach(::emit)
        when (cmd) {
            // 撮影応答 01 / 録音開始 01 のみ。アプリ送信直後の応答は抑止する
            0x22 -> if (data.isNotEmpty() && data[0].toInt() == 1 && now >= suppressPhotoUntil) emit(InputEvent.GLASS_PHOTO)
            0x34 -> if (data.isNotEmpty() && data[0].toInt() == 1 && now >= suppressAudioUntil) emit(InputEvent.GLASS_AUDIO_REC)
            0x46 -> {
                val now = SystemClock.uptimeMillis()
                if (!voiceActive || now - lastVoiceAt > VOICE_IDLE_MS) emit(InputEvent.WAKE_WORD)
                voiceActive = true
                lastVoiceAt = now
            }
            0x97 -> {
                voiceActive = true
                lastVoiceAt = SystemClock.uptimeMillis()
                emit(InputEvent.WAKE_WORD)
            }
            0x99 -> voiceActive = false
        }
    }

    private fun keyOf(intent: Intent): KeyEvent? =
        intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)

    private const val VOICE_IDLE_MS = 3000L
    /** アプリ送信直後の応答（0x22 / 0x34）を自己トリガにしないための抑止窓 */
    private const val SELF_CMD_SUPPRESS_MS = 2_000L

    /** 占有用の無音の長さとサンプルレート */
    private const val CLAIM_MS = 300L
    private const val CLAIM_SAMPLE_RATE = 44100

    /** 再生構成の変化から「他アプリが鳴っているか」を見るまでの待ち（自アプリの無音 300ms より長く） */
    private const val PLAYBACK_CHECK_MS = 500L

    private val PAUSED_STATE: PlaybackState = PlaybackState.Builder()
        .setActions(
            PlaybackState.ACTION_PLAY_PAUSE or
                PlaybackState.ACTION_PLAY or
                PlaybackState.ACTION_PAUSE or
                PlaybackState.ACTION_SKIP_TO_NEXT or
                PlaybackState.ACTION_SKIP_TO_PREVIOUS
        )
        .setState(PlaybackState.STATE_PAUSED, 0L, 1f)
        .build()

    /** タップ割当 ON: メディアボタンの受け口として PLAYING を名乗る。 */
    private val CLAIM_STATE: PlaybackState = PlaybackState.Builder()
        .setActions(
            PlaybackState.ACTION_PLAY_PAUSE or
                PlaybackState.ACTION_PLAY or
                PlaybackState.ACTION_PAUSE or
                PlaybackState.ACTION_SKIP_TO_NEXT or
                PlaybackState.ACTION_SKIP_TO_PREVIOUS or
                PlaybackState.ACTION_STOP
        )
        .setState(PlaybackState.STATE_PLAYING, 0L, 1f)
        .build()

    private val NONE_STATE: PlaybackState = PlaybackState.Builder()
        .setActions(PlaybackState.ACTION_STOP)
        .setState(PlaybackState.STATE_NONE, 0L, 0f)
        .build()
}
