package dev.dpvr.g5.ai

import android.content.Context
import dev.dpvr.g5.core.AiMode
import dev.dpvr.g5.core.AiProvider
import dev.dpvr.g5.core.AuthMode
import dev.dpvr.g5.core.CaptureController
import dev.dpvr.g5.core.Settings
import dev.dpvr.g5.core.SettingsRepository
import dev.dpvr.g5.media.MediaAudioPlayer
import dev.dpvr.g5.media.ScoVoiceCapture
import dev.dpvr.g5.service.G5ConnectionService
import dev.dpvr.g5.wifi.LocalMedia
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * AI 実行時の中身（Hermes クライアント・[ConversationStore]・[VoiceTurn]・[LiveVoice]）の単一所有者。
 *
 * 常駐の [G5ConnectionService] が [start] し、画面の ViewModel は同じ StateFlow を購読するだけ。
 * これで画面が無い（アプリが背景の）状態でもウェイクワード 0x97 と INVOKE_AI が動く。
 * 設定（接続先 URL・トークン・認証方式・プロファイル）が変わったら一式を作り直す。
 * 音声モード（[AiMode]）は CHAINED → [VoiceTurn]、LIVE → [LiveVoice] の開始/終了へ振り分ける。
 */
object AiRuntime {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var appContext: Context? = null
    private var settingsRepository: SettingsRepository? = null
    private var settingsJob: Job? = null
    private var queuedLocalImages: List<ByteArray> = emptyList()
    private var started = false
    private var lastConfigKey: String? = null

    // BLE Binder スレッド（0x97 / INVOKE_AI）と Main から触るので可視性を保証する（P1-01）。
    @Volatile private var runtime: Runtime? = null
    @Volatile private var liveVoice: LiveVoice? = null
    /** ライブセッションの世代番号。旧 teardown が新セッションの音声経路を戻すのを防ぐ。 */
    private val liveGeneration = AtomicLong(0)
    private var chatJob: Job? = null
    private var voiceJob: Job? = null
    private var liveJob: Job? = null
    private var captionsJob: Job? = null
    private var mutedJob: Job? = null

    private val _configured = MutableStateFlow(false)
    val configured: StateFlow<Boolean> = _configured.asStateFlow()

    private val _aiMode = MutableStateFlow(AiMode.CHAINED)
    val aiMode: StateFlow<AiMode> = _aiMode.asStateFlow()

    private val _chat = MutableStateFlow(ChatSessionState())
    val chat: StateFlow<ChatSessionState> = _chat.asStateFlow()

    private val _voice = MutableStateFlow<VoiceTurnState>(VoiceTurnState.Idle)
    val voice: StateFlow<VoiceTurnState> = _voice.asStateFlow()

    private val _live = MutableStateFlow<LiveVoiceState>(LiveVoiceState.Idle)
    val live: StateFlow<LiveVoiceState> = _live.asStateFlow()

    private val _captions = MutableStateFlow<List<LiveTranscriptFragment>>(emptyList())
    val captions: StateFlow<List<LiveTranscriptFragment>> = _captions.asStateFlow()

    private val _muted = MutableStateFlow(false)
    val muted: StateFlow<Boolean> = _muted.asStateFlow()

    /** Hermes のときだけある部品（ライブ・プロファイル・ギャラリー一括送信が使う）。 */
    private class HermesParts(
        val config: HermesConfig,
        val rest: HermesClient,
        val ws: HermesWsClient,
        val store: ConversationStore,
    )

    private class Runtime(
        /** 会話の相手（Hermes または OpenAI 互換）。 */
        val store: ChatBackend,
        val hermes: HermesParts?,
        val voice: VoiceTurn,
        val player: MediaAudioPlayer,
        val release: () -> Unit = {},
    )

    /** 常駐サービス起動時（および AI 画面の初期化時）。2 回目以降は何もしない。 */
    @Synchronized
    fun start(context: Context) {
        if (started) return
        started = true
        val app = context.applicationContext
        appContext = app
        val repository = SettingsRepository.get(app)
        settingsRepository = repository
        settingsJob = scope.launch { repository.settings.collect(::onSettings) }
    }

    /** 常駐サービス終了時。画面が残っていても次の [start] で作り直す。 */
    @Synchronized
    fun stop() {
        if (!started) return
        started = false
        settingsJob?.cancel()
        settingsJob = null
        disposeRuntime()
        settingsRepository = null
        appContext = null
        lastConfigKey = null
        _configured.value = false
    }

    private fun onSettings(settings: Settings) {
        // ライブは Hermes だけ。OpenAI 互換では常に音声入力（連鎖）
        _aiMode.value = if (settings.effectiveAiProvider == AiProvider.HERMES) settings.aiMode else AiMode.CHAINED
        val key = listOf(
            settings.hermesBaseUrl,
            settings.hermesToken,
            settings.authMode.name,
            settings.hermesProfile,
            settings.effectiveAiProvider.name,
            settings.openAiBaseUrl,
            settings.openAiKey,
            settings.openAiModel,
            settings.openAiSttModel,
        ).joinToString("|")
        if (key == lastConfigKey) return
        lastConfigKey = key
        rebuild(settings)
    }

    private fun rebuild(settings: Settings) {
        disposeRuntime()
        val context = appContext ?: return
        val player = MediaAudioPlayer(context)
        val built: Runtime = when (settings.effectiveAiProvider) {
            AiProvider.HERMES -> {
                if (settings.hermesBaseUrl.isBlank()) {
                    _configured.value = false
                    return
                }
                val config = HermesConfig(
                    baseUrl = settings.hermesBaseUrl,
                    token = settings.hermesToken,
                    authMode = if (settings.authMode == AuthMode.BEARER) HermesAuthMode.BEARER else HermesAuthMode.SESSION_TOKEN,
                    profile = settings.hermesProfile.takeIf { it.isNotBlank() },
                )
                val rest = HermesClient(config)
                val ws = HermesWsClient(config)
                val store = ConversationStore(rest, ws, scope) { captureGlassJpeg() }
                val voice = VoiceTurn(
                    scope = scope,
                    capture = ScoVoiceCapture(context),
                    transcriber = HermesTranscriber(rest),
                    chat = HermesVoiceChat(store),
                    synthesizer = HermesSynthesizer(rest),
                    player = player,
                )
                Runtime(store, HermesParts(config, rest, ws, store), voice, player)
            }
            AiProvider.OPENAI -> {
                if (settings.openAiBaseUrl.isBlank() || settings.openAiModel.isBlank()) {
                    _configured.value = false
                    return
                }
                val client = OpenAiClient(
                    OpenAiConfig(
                        baseUrl = settings.openAiBaseUrl,
                        apiKey = settings.openAiKey,
                        model = settings.openAiModel,
                        sttModel = settings.openAiSttModel,
                    ),
                )
                val store = OpenAiChatStore(client, java.io.File(context.filesDir, "ai-chats"), scope) { captureGlassJpeg() }
                // 音声認識は API の文字起こし → 失敗したら端末の音声認識。読み上げは端末の TTS
                val synthesizer = AndroidSynthesizer(context)
                val voice = VoiceTurn(
                    scope = scope,
                    capture = ScoVoiceCapture(context),
                    transcriber = OpenAiTranscriber(client, AndroidTranscriber(context)),
                    chat = BackendVoiceChat(store),
                    synthesizer = synthesizer,
                    player = player,
                )
                Runtime(store, null, voice, player, release = { synthesizer.shutdown() })
            }
        }
        val store = built.store
        val voice = built.voice
        runtime = built
        if (queuedLocalImages.isNotEmpty()) {
            store.attachLocalImages(queuedLocalImages)
            queuedLocalImages = emptyList()
        }
        _configured.value = true
        VoiceTurnHost.bind(voice)
        chatJob = scope.launch { store.state.collect { _chat.value = it } }
        voiceJob = scope.launch {
            voice.state.collect { state ->
                _voice.value = state
                if (liveVoice?.isActive != true) setMicActive(state is VoiceTurnState.Listening)
            }
        }
    }

    private fun disposeRuntime() {
        stopLive()
        VoiceTurnHost.bind(null)
        chatJob?.cancel()
        chatJob = null
        voiceJob?.cancel()
        voiceJob = null
        runtime?.voice?.cancel()
        runtime?.player?.stop()
        runtime?.store?.close()
        runtime?.release?.invoke()
        runtime = null
        _chat.value = ChatSessionState()
        _voice.value = VoiceTurnState.Idle
        setMicActive(false)
    }

    // ── 画面外の入口（ウェイクワード・操作割当） ─────────────────────────────────────────────

    // BLE Binder スレッドから来る入口も Main（[scope]）へ寄せ、rebuild()/stop() と直列化する（P1-01）。

    /** INVOKE_AI: 音声モードに応じて連鎖ターン開始／ライブ開始終了。 */
    fun invoke() {
        scope.launch {
            when (_aiMode.value) {
                AiMode.CHAINED -> VoiceTurnHost.invoke()
                AiMode.LIVE -> liveToggle()
            }
        }
    }

    /** 0x97 音声送信開始。 */
    fun wakeStarted() {
        scope.launch {
            when (_aiMode.value) {
                AiMode.CHAINED -> VoiceTurnHost.wakeStarted()
                AiMode.LIVE -> liveToggle()
            }
        }
    }

    /** 0x99 終了。ライブモードは WebRTC が音声を持つので何もしない。 */
    fun wakeAudio(wav: ByteArray) {
        scope.launch {
            if (_aiMode.value == AiMode.CHAINED) VoiceTurnHost.wakeAudio(wav)
        }
    }

    /** 0x49 破棄。ライブモードはセッションを止める。 */
    fun wakeDiscarded() {
        scope.launch {
            when (_aiMode.value) {
                AiMode.CHAINED -> VoiceTurnHost.wakeDiscarded()
                AiMode.LIVE -> liveStop()
            }
        }
    }

    /** 0x51 読み上げ中止。ライブモードはベンダー側発話なので対象外。 */
    fun stopPlayback() {
        scope.launch {
            if (_aiMode.value == AiMode.CHAINED) VoiceTurnHost.stopPlayback()
        }
    }

    // ── 会話（連鎖） ────────────────────────────────────────────────────────────────────────

    fun newSession() = withStore { it.newSession() }

    fun resume(storedId: String, title: String) = withStore { it.resume(storedId, title) }

    fun send(text: String) = withStore { it.sendText(text) }

    /** 画像添付（連鎖は次ターン、ライブは次委任へ `image.attach_bytes`）。 */
    fun attachImage() = withStore { it.attachGlassImage() }

    /** ギャラリー等で選択したローカル画像列を次ターンの添付待ちへ積む。 */
    fun attachLocalImages(context: Context, images: List<ByteArray>) {
        val valid = images.filter { it.isNotEmpty() }
        if (valid.isEmpty()) return
        start(context)
        scope.launch {
            val store = runtime?.store
            if (store != null) {
                store.attachLocalImages(valid)
            } else {
                queuedLocalImages = queuedLocalImages + valid
            }
        }
    }

    /** 添付待ち画像の指定位置を 1 枚取り除く。 */
    fun removePendingImageAt(index: Int) {
        scope.launch { runtime?.store?.removePendingImageAt(index) }
    }

    /** 添付待ち画像の取消（AI 画面の × ボタン）。 */
    fun clearPendingImage() {
        scope.launch { runtime?.store?.clearPendingImage() }
    }

    fun clearError() = withStore { it.clearError() }

    fun voiceToggle() {
        scope.launch { runtime?.voice?.toggle() }
    }

    fun storedId(): String? = _chat.value.storedId

    /** 履歴シート用。失敗は null。 */
    suspend fun history(): List<HermesSession>? = runtime?.store?.loadHistory()

    /** 会話相手に選べるプロファイル一覧（`GET /api/profiles`）。未設定・失敗は null。 */
    suspend fun profiles(): List<HermesProfile>? = runtime?.hermes?.rest?.testConnection()?.valueOrNull()

    /**
     * ギャラリーの選択ファイルを新規セッションへ一括送信し、成功時は AI 画面の現在会話へ切り替える。
     */
    suspend fun sendMediaBatch(
        context: Context,
        config: HermesConfig,
        files: List<LocalMedia>,
        instruction: String,
        profile: String?,
        onProgress: (BatchSendProgress) -> Unit = {},
    ): BatchSendOutcome {
        start(context)
        val normalizedProfile = profile?.takeIf { it.isNotBlank() }
        val title = instruction.trim().take(40)
        val current = runtime?.hermes
        val sameEndpoint = current != null &&
            current.config.baseUrl == config.baseUrl &&
            current.config.token == config.token &&
            current.config.authMode == config.authMode
        if (sameEndpoint && current != null) {
            return HermesBatchSend.sendFilesToNewSession(
                rest = current.rest,
                ws = current.ws,
                files = files,
                instruction = instruction,
                profile = normalizedProfile,
                onProgress = onProgress,
            ) { snapshot, promptText, selectedProfile ->
                current.store.submitToSession(
                    snapshot = snapshot,
                    userText = promptText,
                    title = title,
                    profile = selectedProfile,
                )
            }
        }
        val tempConfig = config.copy(profile = normalizedProfile)
        val tempRest = HermesClient(tempConfig)
        val tempWs = HermesWsClient(tempConfig)
        return try {
            val outcome = HermesBatchSend.sendFilesToNewSession(
                rest = tempRest,
                ws = tempWs,
                files = files,
                instruction = instruction,
                profile = normalizedProfile,
                onProgress = onProgress,
            ) { snapshot, promptText, selectedProfile ->
                tempWs.promptSubmit(snapshot.sessionId, promptText, profile = selectedProfile)
            }
            if (outcome is BatchSendOutcome.Success) {
                val storedId = outcome.snapshot.storedSessionId.ifBlank { outcome.snapshot.sessionId }
                if (storedId.isNotBlank()) {
                    runtime?.hermes?.store?.let { hermesStore ->
                        scope.launch { runCatching { hermesStore.resumeWithProfile(storedId, title = title, profile = normalizedProfile) } }
                    }
                }
            }
            outcome
        } finally {
            tempWs.close()
        }
    }

    // ── ライブ ──────────────────────────────────────────────────────────────────────────────

    fun liveStart() {
        scope.launch { startLive() }
    }

    fun liveStop() {
        scope.launch { stopLive() }
    }

    fun liveToggle() {
        scope.launch { if (liveVoice?.isActive == true) stopLive() else startLive() }
    }

    fun liveMute(muted: Boolean) {
        scope.launch { liveVoice?.setMuted(muted) }
    }

    /** ライブ開始の実体。すべて Main（[scope]）上で直列に走る（P1-01）。 */
    private fun startLive() {
        // ライブ（リアルタイム音声）は Hermes の GPT-Live だけ
        val current = runtime?.hermes ?: return
        val context = appContext ?: return
        if (liveVoice?.isActive == true) return
        stopLiveCollectors()
        _captions.value = emptyList()
        _muted.value = false
        val generation = liveGeneration.incrementAndGet()
        val live = LiveVoice(
            context = context,
            rest = current.rest,
            history = { toLiveHistory(chatTurns(current.store.state.value)) },
            delegation = { prompt, voiceContext, onInterim ->
                current.store.liveTurn(prompt, voiceContext, onInterim)
            },
            scope = scope,
            onMicActive = { active -> if (liveGeneration.get() == generation) setMicActive(active) },
            shouldRestoreAudio = { liveGeneration.get() == generation },
        )
        liveVoice = live
        liveJob = scope.launch { live.state.collect { _live.value = it } }
        captionsJob = scope.launch { live.captions.collect { _captions.value = it } }
        mutedJob = scope.launch { live.muted.collect { _muted.value = it } }
        live.start()
    }

    private fun stopLive() {
        val live = liveVoice
        liveVoice = null
        live?.close()
        stopLiveCollectors()
        _live.value = LiveVoiceState.Idle
        _captions.value = emptyList()
        _muted.value = false
    }

    private fun stopLiveCollectors() {
        liveJob?.cancel()
        liveJob = null
        captionsJob?.cancel()
        captionsJob = null
        mutedJob?.cancel()
        mutedJob = null
    }

    private fun chatTurns(state: ChatSessionState): List<LiveTurn> =
        state.messages.map { LiveTurn(assistant = it.role == ChatRole.ASSISTANT, text = it.text) }

    /** 録音中だけ常駐サービスをマイク種別の FGS にする（設計 §7.5-1）。 */
    private fun setMicActive(active: Boolean) {
        if (appContext == null) return
        G5ConnectionService.setMicActive(active)
    }

    /** 0x22 0x31 → aa15 JPEG を待つ。 */
    private suspend fun captureGlassJpeg(): ByteArray? {
        GlassImageBus.clearBuffered()
        if (!CaptureController.photoForAi()) return null
        return GlassImageBus.awaitJpeg()
    }

    private fun withStore(block: suspend (ChatBackend) -> Unit) {
        val store = runtime?.store ?: return
        scope.launch {
            try {
                block(store)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // 失敗は store.state.error に載っている
            }
        }
    }
}
