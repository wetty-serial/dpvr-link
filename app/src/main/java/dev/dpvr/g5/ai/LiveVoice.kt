package dev.dpvr.g5.ai

import io.github.wettyserial.g5.G5Log

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaRecorder
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.audio.JavaAudioDeviceModule
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** GPT-Live の表示状態（設計 §4.2-4 / §7.5）。 */
sealed interface LiveVoiceState {
    data object Idle : LiveVoiceState

    data object Connecting : LiveVoiceState

    data object Listening : LiveVoiceState

    data object Responding : LiveVoiceState

    data object Delegating : LiveVoiceState

    data class Error(val message: String) : LiveVoiceState

    val active: Boolean get() = this !is Idle && this !is Error
}

/** 委任 1 件を Hermes ターンへ渡す口。[onInterim] は Hermes の中間発話（進捗）。 */
fun interface LiveDelegation {
    suspend fun submit(prompt: String, voiceContext: String, onInterim: (String) -> Unit): String?
}

/**
 * GPT-Live（WebRTC + SCO 両立、設計 §7.5）。
 *
 * 開始: SCO を communication device に指定して待機 → JavaAudioDeviceModule（VOICE_COMMUNICATION、
 * ハードウェア AEC/NS）→ `oai-events` DataChannel を offer より先に作成 → ローカル音声トラック追加 →
 * ICE gathering 完了（10 秒で打ち切り）→ SDP を **trim せず** `POST /api/audio/voice-live/session` →
 * answer を setRemoteDescription。
 *
 * 実行中: `session.delegation.created` で [delegation] を実行し、`session.thinking.append` で進捗、
 * 返答は [chunkForCommentary] で 1400 文字以下に切って `session.commentary.append` で戻す。
 *
 * 終了: `session.close` → `session.closed` 待ち（最大 5 秒）→ pc.close → adm.release →
 * clearCommunicationDevice → MODE_NORMAL。
 */
class LiveVoice(
    private val context: Context,
    private val rest: HermesClient,
    private val history: () -> List<HermesLiveHistoryTurn>,
    private val delegation: LiveDelegation,
    private val scope: CoroutineScope,
    private val onMicActive: (Boolean) -> Unit,
    private val shouldRestoreAudio: () -> Boolean = { true },
) {
    private val _state = MutableStateFlow<LiveVoiceState>(LiveVoiceState.Idle)
    val state: StateFlow<LiveVoiceState> = _state.asStateFlow()

    private val _captions = MutableStateFlow<List<LiveTranscriptFragment>>(emptyList())
    val captions: StateFlow<List<LiveTranscriptFragment>> = _captions.asStateFlow()

    private val _muted = MutableStateFlow(false)
    val muted: StateFlow<Boolean> = _muted.asStateFlow()

    @Volatile private var running = false

    /** 解放は 1 回だけ（`close()`/ICE 断/`disposeRuntime()` が同時に来ても JNI 二重解放しない、P0-03）。 */
    private val finalized = AtomicBoolean(false)

    @Volatile private var closing = false
    @Volatile private var started = false
    @Volatile private var activeDelegation: String? = null
    @Volatile private var lastThinking: String? = null

    private var job: Job? = null
    private var delegationJob: Job? = null
    private var audioManager: AudioManager? = null
    private var adm: JavaAudioDeviceModule? = null
    private var factory: PeerConnectionFactory? = null
    private var peer: PeerConnection? = null
    private var events: DataChannel? = null
    private var audioSource: AudioSource? = null
    private var localTrack: AudioTrack? = null

    private val eventCounter = AtomicInteger(0)
    private val iceGathered = CompletableDeferred<Unit>()
    private val closed = CompletableDeferred<Unit>()

    val isActive: Boolean get() = running && !finalized.get()

    /** 開始。既に動作中なら何もしない。 */
    fun start() {
        if (running) return
        // バックグラウンド起動（0x97 / INVOKE_AI）でもマイク権限を確認する（P1-04）。
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            G5Log.i("LIVE no RECORD_AUDIO permission")
            _state.value = LiveVoiceState.Error("マイク権限がありません")
            return
        }
        running = true
        finalized.set(false)
        closing = false
        started = false
        _state.value = LiveVoiceState.Connecting
        onMicActive(true)
        // WebRTC の初期化は単一スレッドに閉じ込める（P0-03）。
        job = scope.launch(WEBRTC_DISPATCHER) { runSession() }
    }

    /** 正常終了。`session.close` を送り、`session.closed` か 5 秒で回線を閉じる。 */
    fun close() {
        if (!running || finalized.get() || closing) return
        closing = true
        // 起動途中（SCO 待機・ICE 収集・HTTP 応答待ち）でも破棄後の再開を防ぐ（P0-03）。
        if (job?.isActive == true) job?.cancel()
        delegationJob?.cancel()
        delegationJob = null
        scope.launch {
            val sent = send(sessionCloseEvent())
            if (sent) withTimeoutOrNull(CLOSE_TIMEOUT_MS) { closed.await() }
            finish()
        }
    }

    /** ミュート。ローカルトラックの有効/無効と DataChannel 通知の両方を行う。 */
    fun setMuted(muted: Boolean) {
        if (finalized.get()) return
        _muted.value = muted
        val payload = inputAudioMuteEvent(muted, nextEventId(if (muted) "mute" else "unmute"))
        // teardown の dispose と競合しないよう同一ディスパッチャ上で実行する
        scope.launch(WEBRTC_DISPATCHER) {
            if (finalized.get()) return@launch
            runCatching { localTrack?.setEnabled(!muted) }
            sendOnWebRtcThread(payload)
        }
    }

    // ── session ────────────────────────────────────────────────────────────────────────────

    private suspend fun runSession() {
        try {
            setUpSco()
            val device = JavaAudioDeviceModule.builder(context)
                .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                .setUseHardwareAcousticEchoCanceler(true)
                .setUseHardwareNoiseSuppressor(true)
                .createAudioDeviceModule()
            adm = device
            initializeOnce()
            val created = PeerConnectionFactory.builder()
                .setAudioDeviceModule(device)
                .createPeerConnectionFactory()
            factory = created
            val connection = created.createPeerConnection(
                PeerConnection.RTCConfiguration(emptyList<PeerConnection.IceServer>()),
                peerObserver,
            ) ?: throw IllegalStateException("PeerConnection を作成できません")
            peer = connection

            // offer より前に作る: m-line の交渉対象に入れてから createOffer する
            val channel = connection.createDataChannel("oai-events", DataChannel.Init().apply { ordered = true })
                ?: throw IllegalStateException("oai-events DataChannel を作成できません")
            channel.registerObserver(dataChannelObserver)
            events = channel

            val source = created.createAudioSource(MediaConstraints())
            audioSource = source
            val track = created.createAudioTrack("hermes-live-audio", source)
            localTrack = track
            connection.addTrack(track, listOf("hermes-live"))

            val offer = createOffer(connection)
            setLocalDescription(connection, offer)
            if (withTimeoutOrNull(ICE_GATHER_TIMEOUT_MS) { iceGathered.await() } == null) {
                G5Log.i("LIVE ice gathering timeout (${ICE_GATHER_TIMEOUT_MS}ms)")
            }
            // 末尾 CRLF を保つため trim しない（設計 §7.5）
            val sdp = connection.localDescription?.description
                ?: throw IllegalStateException("ローカル SDP がありません")
            val answer = when (val result = rest.voiceLiveSession(sdp, history())) {
                is HermesResult.Ok -> result.value
                is HermesResult.Err -> throw IllegalStateException(result.error.message)
            }
            val answerSdp = answer.transport?.sdp
            if (!answer.ok || answerSdp.isNullOrBlank()) {
                throw IllegalStateException("GPT-Live セッション作成に失敗")
            }
            setRemoteDescription(connection, SessionDescription(SessionDescription.Type.ANSWER, answerSdp))
            G5Log.i("LIVE connected sdp=${sdp.length} answer=${answerSdp.length}")
            if (!finalized.get() && !started) _state.value = LiveVoiceState.Listening
        } catch (e: CancellationException) {
            // キャンセルでも SCO・ADM・PeerConnection を必ず解放する（P0-03）。
            finish()
            throw e
        } catch (e: Exception) {
            G5Log.i("LIVE start failed ${e.javaClass.simpleName}: ${e.message}")
            finish(LiveVoiceState.Error(e.message ?: "GPT-Live を開始できません"))
        }
    }

    /** SCO を communication device に指定し、切り替わるまで最大 3 秒待つ（G5AudioCapture と同じ手順）。 */
    private suspend fun setUpSco() {
        val manager = context.getSystemService(AudioManager::class.java)
        // 待機中にキャンセルされても MODE_IN_COMMUNICATION を戻せるよう、代入を先に行う（P0-03）。
        audioManager = manager
        manager.mode = AudioManager.MODE_IN_COMMUNICATION
        val sco = manager.availableCommunicationDevices
            .firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
        if (sco == null) {
            G5Log.i("LIVE no SCO device: phone mic fallback")
            return
        }
        val set = runCatching { manager.setCommunicationDevice(sco) }.getOrDefault(false)
        val waited = withTimeoutOrNull(SCO_WAIT_MS) {
            while (manager.communicationDevice?.type != AudioDeviceInfo.TYPE_BLUETOOTH_SCO) delay(100)
            true
        }
        G5Log.i("LIVE sco=${sco.productName} set=$set waited=${waited == true}")
    }

    private fun initializeOnce() {
        if (initialized.compareAndSet(false, true)) {
            PeerConnectionFactory.initialize(
                PeerConnectionFactory.InitializationOptions.builder(context).createInitializationOptions(),
            )
        }
    }

    // ── DataChannel ────────────────────────────────────────────────────────────────────────

    private val dataChannelObserver = object : DataChannel.Observer {
        override fun onBufferedAmountChange(previousAmount: Long) = Unit

        override fun onStateChange() {
            if (events?.state() == DataChannel.State.CLOSED && !finalized.get()) {
                scope.launch { finish() }
            }
        }

        override fun onMessage(buffer: DataChannel.Buffer) {
            if (buffer.binary) return
            val bytes = ByteArray(buffer.data.remaining())
            buffer.data.get(bytes)
            val raw = String(bytes, Charsets.UTF_8)
            scope.launch { handleEvent(raw) }
        }
    }

    private suspend fun handleEvent(raw: String) {
        when (val event = parseLiveVoiceEvent(raw)) {
            null, is LiveVoiceEvent.Other -> Unit
            is LiveVoiceEvent.Started -> {
                started = true
                if (!finalized.get()) _state.value = LiveVoiceState.Listening
            }
            is LiveVoiceEvent.Transcript -> {
                appendFragment(event.fragment)
                if (!finalized.get() && activeDelegation == null) {
                    _state.value = if (event.fragment.speaker == LiveSpeaker.ASSISTANT) {
                        LiveVoiceState.Responding
                    } else {
                        LiveVoiceState.Listening
                    }
                }
            }
            is LiveVoiceEvent.Delegation -> delegate(event.id)
            is LiveVoiceEvent.Closed -> {
                G5Log.i("LIVE closed reason=${event.reason} usage=${event.usageSeconds}")
                closed.complete(Unit)
                if (!closing) finish()
            }
            is LiveVoiceEvent.Error -> {
                // 設計 §7.5: ベンダー error はセッション終了として扱う
                G5Log.i("LIVE error ${event.code}: ${event.message}")
                finish(LiveVoiceState.Error(event.message))
            }
        }
    }

    /** 委任 1 件: 会話窓から本文と文脈を作り、Hermes ターンの結果を commentary で戻す。 */
    private fun delegate(id: String) {
        if (finalized.get()) return
        // 前の委任が残っていれば中止して上書きを防ぐ
        delegationJob?.cancel()
        activeDelegation = id
        lastThinking = null
        _state.value = LiveVoiceState.Delegating
        val prompt = delegationPrompt(transcriptWindow(_captions.value))
        delegationJob = scope.launch {
            if (prompt.prompt.isBlank()) {
                send(thinkingAppend(id, nextEventId("think"), NO_SPEECH_NOTE))
                if (activeDelegation == id) {
                    activeDelegation = null
                    if (!finalized.get() && started) _state.value = LiveVoiceState.Listening
                }
                return@launch
            }
            if (send(thinkingAppend(id, nextEventId("think"), PROGRESS_NOTE))) lastThinking = PROGRESS_NOTE
            val reply = try {
                delegation.submit(prompt.prompt, prompt.context) { interim ->
                    if (interim != lastThinking && activeDelegation == id) {
                        val sent = thinkingAppend(id, nextEventId("think"), interim)
                        if (sent != null) {
                            scope.launch(WEBRTC_DISPATCHER) {
                                if (activeDelegation == id && sendOnWebRtcThread(sent)) lastThinking = interim
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                G5Log.i("LIVE delegation failed: ${e.message}")
                null
            }
            if (reply.isNullOrBlank()) {
                send(thinkingAppend(id, nextEventId("think"), FAILED_NOTE))
            } else {
                for (chunk in chunkForCommentary(reply)) {
                    send(commentaryAppend(id, nextEventId("say"), chunk))
                }
            }
            if (activeDelegation == id) {
                activeDelegation = null
                if (!finalized.get() && started) _state.value = LiveVoiceState.Listening
            }
        }
    }

    private fun appendFragment(fragment: LiveTranscriptFragment) {
        if (fragment.text.isEmpty()) return
        _captions.value = trimTranscript(_captions.value + fragment)
    }

    private suspend fun send(payload: String?): Boolean {
        if (payload == null || finalized.get()) return false
        return withContext(WEBRTC_DISPATCHER) { sendOnWebRtcThread(payload) }
    }

    /** [WEBRTC_DISPATCHER] 上でのみ呼ぶ（`teardown()` の dispose と直列化する）。 */
    private fun sendOnWebRtcThread(payload: String?): Boolean {
        if (payload == null || finalized.get()) return false
        val channel = events ?: return false
        if (channel.state() != DataChannel.State.OPEN) return false
        return runCatching {
            channel.send(DataChannel.Buffer(ByteBuffer.wrap(payload.toByteArray(Charsets.UTF_8)), false))
        }.getOrDefault(false)
    }

    private fun nextEventId(prefix: String): String = "${prefix}_${eventCounter.incrementAndGet()}"

    // ── SDP / ICE ──────────────────────────────────────────────────────────────────────────

    private val peerObserver = object : PeerConnection.Observer {
        override fun onSignalingChange(state: PeerConnection.SignalingState) = Unit

        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {
            if (state == PeerConnection.IceConnectionState.FAILED || state == PeerConnection.IceConnectionState.CLOSED) {
                G5Log.i("LIVE ice $state")
                scope.launch { finish() }
            }
        }

        override fun onConnectionChange(state: PeerConnection.PeerConnectionState) {
            if (state == PeerConnection.PeerConnectionState.FAILED) {
                G5Log.i("LIVE connection $state")
                scope.launch { finish() }
            }
        }

        override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit

        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {
            if (state == PeerConnection.IceGatheringState.COMPLETE) iceGathered.complete(Unit)
        }

        override fun onIceCandidate(candidate: IceCandidate) = Unit

        override fun onIceCandidatesRemoved(candidates: Array<IceCandidate>) = Unit

        override fun onAddStream(stream: MediaStream) = Unit

        override fun onRemoveStream(stream: MediaStream) = Unit

        override fun onDataChannel(channel: DataChannel) = Unit

        override fun onRenegotiationNeeded() = Unit

        override fun onAddTrack(receiver: RtpReceiver, mediaStreams: Array<MediaStream>) = Unit
    }

    private suspend fun createOffer(connection: PeerConnection): SessionDescription =
        suspendCancellableCoroutine { continuation ->
            connection.createOffer(
                object : SdpObserver {
                    override fun onCreateSuccess(description: SessionDescription) {
                        if (continuation.isActive) continuation.resume(description)
                    }

                    override fun onCreateFailure(error: String) {
                        if (continuation.isActive) {
                            continuation.resumeWithException(IllegalStateException("createOffer: $error"))
                        }
                    }

                    override fun onSetSuccess() = Unit

                    override fun onSetFailure(error: String) = Unit
                },
                MediaConstraints(),
            )
        }

    private suspend fun setLocalDescription(connection: PeerConnection, description: SessionDescription) {
        suspendCancellableCoroutine<Unit> { continuation ->
            connection.setLocalDescription(setObserver(continuation, "setLocalDescription"), description)
        }
    }

    private suspend fun setRemoteDescription(connection: PeerConnection, description: SessionDescription) {
        suspendCancellableCoroutine<Unit> { continuation ->
            connection.setRemoteDescription(setObserver(continuation, "setRemoteDescription"), description)
        }
    }

    private fun setObserver(
        continuation: CancellableContinuation<Unit>,
        what: String,
    ) = object : SdpObserver {
        override fun onCreateSuccess(description: SessionDescription) = Unit

        override fun onCreateFailure(error: String) = Unit

        override fun onSetSuccess() {
            if (continuation.isActive) continuation.resume(Unit)
        }

        override fun onSetFailure(error: String) {
            if (continuation.isActive) continuation.resumeWithException(IllegalStateException("$what: $error"))
        }
    }

    // ── teardown ───────────────────────────────────────────────────────────────────────────

    private fun finish(finalState: LiveVoiceState = LiveVoiceState.Idle) {
        // CAS で 1 回だけ実行する。二重 `dispose()` は JNI クラッシュになる（P0-03）。
        if (!finalized.compareAndSet(false, true)) return
        running = false
        activeDelegation = null
        delegationJob?.cancel()
        delegationJob = null
        // ネイティブ解放は生成と同じ単一スレッドで、生成が終わってから実行する（P0-03）。
        scope.launch(WEBRTC_DISPATCHER) { teardown() }
        onMicActive(false)
        _muted.value = false
        _state.value = finalState
        G5Log.i("LIVE finished")
    }

    /** `finish()` から単一スレッド上で 1 回だけ呼ばれる。 */
    private fun teardown() {
        runCatching { events?.unregisterObserver() }
        runCatching { events?.close() }
        runCatching { events?.dispose() }
        events = null
        runCatching { localTrack?.dispose() }
        localTrack = null
        runCatching { audioSource?.dispose() }
        audioSource = null
        runCatching { peer?.close() }
        runCatching { peer?.dispose() }
        peer = null
        runCatching { factory?.dispose() }
        factory = null
        runCatching { adm?.release() }
        adm = null
        audioManager?.let { manager ->
            // 新セッションが開始済みなら音声経路を戻さない
            if (shouldRestoreAudio()) {
                runCatching { manager.clearCommunicationDevice() }
                runCatching { manager.mode = AudioManager.MODE_NORMAL }
            }
        }
        audioManager = null
    }

    private companion object {
        /** WebRTC の生成/破棄を直列化する単一スレッド（P0-03）。 */
        val WEBRTC_DISPATCHER = Dispatchers.IO.limitedParallelism(1)
        const val ICE_GATHER_TIMEOUT_MS = 10_000L
        const val CLOSE_TIMEOUT_MS = 5_000L
        const val SCO_WAIT_MS = 3_000L
        const val PROGRESS_NOTE = "処理中"
        const val FAILED_NOTE = "この依頼は処理できませんでした"
        const val NO_SPEECH_NOTE = "発話を聞き取れませんでした"
        val initialized = AtomicBoolean(false)
    }
}
