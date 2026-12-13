package dev.dpvr.g5.ai

import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

enum class ChatRole { USER, ASSISTANT }

/** 会話 1 通。画像はグラスまたはギャラリーから添付した JPEG（ローカル表示用）。 */
data class ChatMessage(
    val id: Long,
    val role: ChatRole,
    val text: String = "",
    val image: ByteArray? = null,
    val streaming: Boolean = false,
    val extraImages: List<ByteArray> = emptyList(),
) {
    /** 添付された全画像（先頭 [image] ＋ [extraImages]）。 */
    val allImages: List<ByteArray>
        get() = buildList {
            image?.let(::add)
            addAll(extraImages)
        }

    // ByteArray を持つので equals は data class 生成のままだと参照比較になる（P2-08）。
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ChatMessage) return false
        return id == other.id &&
            role == other.role &&
            text == other.text &&
            streaming == other.streaming &&
            image.contentEquals(other.image) &&
            extraImages.contentListEquals(other.extraImages)
    }

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + role.hashCode()
        result = 31 * result + text.hashCode()
        result = 31 * result + (image?.contentHashCode() ?: 0)
        result = 31 * result + streaming.hashCode()
        result = 31 * result + extraImages.contentListHashCode()
        return result
    }
}

/** AI 画面が描く会話状態。runtimeId = WS のランタイム ID、storedId = コピーする永続 ID。 */
data class ChatSessionState(
    val runtimeId: String? = null,
    val storedId: String? = null,
    val title: String = "",
    val messages: List<ChatMessage> = emptyList(),
    val pendingImage: ByteArray? = null,
    val streaming: Boolean = false,
    val error: String? = null,
    val extraPendingImages: List<ByteArray> = emptyList(),
) {
    /** 添付待ちの全画像（先頭 [pendingImage] ＋ [extraPendingImages]）。 */
    val allPendingImages: List<ByteArray>
        get() = buildList {
            pendingImage?.let(::add)
            addAll(extraPendingImages)
        }

    // pendingImage の内容比較（P2-08）。
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ChatSessionState) return false
        return runtimeId == other.runtimeId &&
            storedId == other.storedId &&
            title == other.title &&
            messages == other.messages &&
            streaming == other.streaming &&
            error == other.error &&
            pendingImage.contentEquals(other.pendingImage) &&
            extraPendingImages.contentListEquals(other.extraPendingImages)
    }

    override fun hashCode(): Int {
        var result = runtimeId.hashCode()
        result = 31 * result + storedId.hashCode()
        result = 31 * result + title.hashCode()
        result = 31 * result + messages.hashCode()
        result = 31 * result + (pendingImage?.contentHashCode() ?: 0)
        result = 31 * result + streaming.hashCode()
        result = 31 * result + error.hashCode()
        result = 31 * result + extraPendingImages.contentListHashCode()
        return result
    }
}

private fun ByteArray?.contentEquals(other: ByteArray?): Boolean = when {
    this === other -> true
    this == null || other == null -> false
    else -> java.util.Arrays.equals(this, other)
}

private fun List<ByteArray>.contentListEquals(other: List<ByteArray>): Boolean {
    if (size != other.size) return false
    for (i in indices) {
        if (!java.util.Arrays.equals(this[i], other[i])) return false
    }
    return true
}

private fun List<ByteArray>.contentListHashCode(): Int {
    var result = 1
    for (item in this) {
        result = 31 * result + item.contentHashCode()
    }
    return result
}

/**
 * 会話の単一ストア（設計 §7.3–§7.4）。WS イベントを常時購読して message.delta を逐次反映し、
 * message.complete で 1 ターンを閉じる。REST は履歴一覧にだけ使う。
 *
 * @param glassImage 0x22 0x31 で撮らせた aa15 JPEG を待つ口（[GlassImageBus]）。
 */
class ConversationStore(
    private val rest: HermesClient,
    private val ws: HermesWsClient,
    private val scope: CoroutineScope,
    events: SharedFlow<HermesEvent> = ws.events,
    private val glassImage: suspend () -> ByteArray?,
) : ChatBackend {
    private val _state = MutableStateFlow(ChatSessionState())
    override val state: StateFlow<ChatSessionState> = _state.asStateFlow()

    private val lock = Any()
    private val nextId = AtomicLong(0)
    private var turn: CompletableDeferred<String>? = null
    private var turnText = StringBuilder()
    private var assistantId: Long? = null
    private var turnDelta: ((String) -> Unit)? = null
    private var turnInterim: ((String) -> Unit)? = null

    /** WS イベント購読。close() で必ず止める（P1-01）。 */
    private var eventsJob: Job? = null
    private var connectionJob: Job? = null

    @Volatile private var closed = false

    init {
        eventsJob = scope.launch { events.collect(::onEvent) }
        connectionJob = scope.launch {
            var wasConnected = false
            ws.isConnected.collect { connected ->
                // 送信後の WS 切断で 120 秒ハングしないよう進行中ターンを即失敗させる
                if (wasConnected && !connected && !closed) {
                    val hasTurn = synchronized(lock) { turn != null }
                    if (hasTurn) failTurn("WebSocket disconnected")
                }
                wasConnected = connected
            }
        }
    }

    // ── セッション ──────────────────────────────────────────────────────────────────────────

    /** 新規セッションをサーバーに作る。 */
    override suspend fun newSession() {
        cancelTurn()
        _state.value = ChatSessionState()
        when (val result = ws.sessionCreate()) {
            is HermesResult.Ok -> applySnapshot(result.value, title = "")
            is HermesResult.Err -> setError(result.error.message)
        }
    }

    /** 永続 ID（履歴の行）から会話を再開する。 */
    override suspend fun resume(storedId: String, title: String) {
        if (storedId.isBlank()) return
        cancelTurn()
        when (val result = ws.sessionResume(storedId)) {
            is HermesResult.Ok -> applySnapshot(result.value, title = title)
            is HermesResult.Err -> setError(result.error.message)
        }
    }

    /** プロファイル指定で永続 ID から会話を再開する。 */
    suspend fun resumeWithProfile(storedId: String, title: String = "", profile: String?) {
        if (storedId.isBlank()) return
        cancelTurn()
        when (val result = ws.sessionResume(storedId, profile = profile)) {
            is HermesResult.Ok -> applySnapshot(result.value, title = title)
            is HermesResult.Err -> setError(result.error.message)
        }
    }

    /**
     * ギャラリー一括送信で作成したセッションへ切り替え、指定本文でターンを開始する。
     * 応答イベント（delta / complete）は既存の WS 購読で AI 画面へ逐次反映する。
     */
    suspend fun submitToSession(
        snapshot: HermesSessionSnapshot,
        userText: String,
        title: String = "",
        profile: String? = null,
    ): HermesResult<HermesPromptReceipt> {
        val body = userText.trim()
        if (body.isEmpty()) {
            return HermesResult.Err(HermesError(HermesErrorKind.PROTOCOL, "prompt text is empty"))
        }
        cancelTurn()
        val storedId = snapshot.storedSessionId.ifBlank { snapshot.sessionId }
        _state.value = ChatSessionState(
            runtimeId = snapshot.sessionId,
            storedId = storedId,
            title = title,
            messages = listOf(
                ChatMessage(
                    id = nextId.incrementAndGet(),
                    role = ChatRole.USER,
                    text = body,
                ),
            ),
        )
        val pending = CompletableDeferred<String>()
        synchronized(lock) {
            turn?.cancel()
            turn = pending
            turnText = StringBuilder()
            assistantId = null
            turnDelta = null
            turnInterim = null
        }
        val submitted = ws.promptSubmit(snapshot.sessionId, body, profile = profile)
        if (submitted is HermesResult.Err) {
            failTurn(submitted.error.message)
            return submitted
        }
        // 応答待ちのタイムアウト監視は裏で走らせ、送信シートはすぐ閉じられるようにする
        scope.launch {
            try {
                withTimeoutOrNull(TURN_TIMEOUT_MS) { pending.await() } ?: run {
                    synchronized(lock) {
                        if (turn === pending) {
                            turn = null
                            turnText = StringBuilder()
                            assistantId = null
                            turnDelta = null
                            turnInterim = null
                        }
                    }
                    setError("turn timeout")
                }
            } catch (_: Exception) {
                // キャンセル・失敗は既存の failTurn / cancelTurn で反映済み
            }
        }
        return submitted
    }

    /** ランタイムセッションが無ければ作る。既に画面に出ているメッセージは消さない。 */
    suspend fun ensureRuntime(): String? {
        _state.value.runtimeId?.let { return it }
        return when (val result = ws.sessionCreate()) {
            is HermesResult.Ok -> {
                val snapshot = result.value
                _state.update {
                    it.copy(
                        runtimeId = snapshot.sessionId,
                        storedId = snapshot.storedSessionId.ifBlank { snapshot.sessionId },
                    )
                }
                snapshot.sessionId
            }
            is HermesResult.Err -> {
                setError(result.error.message)
                null
            }
        }
    }

    // ── 送信 ────────────────────────────────────────────────────────────────────────────────

    /** テキスト送信。応答は [state] のメッセージ列へ逐次入る。 */
    override suspend fun sendText(text: String) {
        val body = text.trim()
        if (body.isEmpty()) return
        val images = appendUser(body)
        runTurn(body, onDelta = null, images = images)
    }

    /** 連鎖音声ターンの本文送信（[VoiceChat] 用）。戻り値は最終本文、失敗時は null。 */
    override suspend fun submitVoice(text: String, onDelta: (String) -> Unit): String? {
        val body = text.trim()
        if (body.isEmpty()) return null
        val images = appendUser(body)
        return runTurn(body, onDelta, images = images)
    }

    /**
     * GPT-Live の委任ターン（設計 §7.5）。`surface="voice-live"` と会話窓 [voiceContext] を付け、
     * Hermes の中間発話は [onInterim]、逐次本文は捨てる（返答は最後に 1 回だけ読み上げる）。
     */
    suspend fun liveTurn(text: String, voiceContext: String, onInterim: (String) -> Unit): String? {
        val body = text.trim()
        if (body.isEmpty()) return null
        val images = appendUser(body)
        return runTurn(
            body,
            onDelta = null,
            surface = "voice-live",
            voiceContext = voiceContext,
            onInterim = onInterim,
            images = images,
        )
    }

    /**
     * 0x22 0x31 でグラスに撮らせ、aa15 JPEG を次ターンへの添付として保持する。
     *
     * 取消（[clearPendingImage]）を効かせるため、ここではサーバーへ送らない（P1-03）。
     * `image.attach_bytes` は送信直前の [runTurn] でだけ送る。
     */
    override suspend fun attachGlassImage(): Boolean {
        ensureRuntime() ?: return false
        val jpeg = glassImage() ?: run {
            setError("glass image unavailable")
            return false
        }
        attachLocalImages(listOf(jpeg))
        return true
    }

    /** ギャラリー等で選択したローカル JPEG 列を次ターンへの添付待ちへ追加する。 */
    override fun attachLocalImages(images: List<ByteArray>) {
        val valid = images.filter { it.isNotEmpty() }
        if (valid.isEmpty()) return
        _state.update { s ->
            val merged = s.allPendingImages + valid
            s.copy(
                pendingImage = merged.firstOrNull(),
                extraPendingImages = merged.drop(1),
            )
        }
    }

    /** 添付待ち画像の指定位置を 1 枚取り除く。 */
    override fun removePendingImageAt(index: Int) {
        _state.update { s ->
            val current = s.allPendingImages
            if (index !in current.indices) return@update s
            val remaining = current.filterIndexed { i, _ -> i != index }
            s.copy(
                pendingImage = remaining.firstOrNull(),
                extraPendingImages = remaining.drop(1),
            )
        }
    }

    /** 添付待ち画像をすべて破棄する（AI 画面の添付取消）。 */
    override fun clearPendingImage() {
        _state.update { it.copy(pendingImage = null, extraPendingImages = emptyList()) }
    }

    /** `GET /api/sessions`（履歴シート用）。失敗は null。 */
    override suspend fun loadHistory(): List<HermesSession>? = when (val result = rest.listSessions()) {
        is HermesResult.Ok -> result.value.sessions
        is HermesResult.Err -> {
            setError(result.error.message)
            null
        }
    }

    /** 表示済みのエラーを消す（Snackbar を出した後）。 */
    override fun clearError() {
        _state.update { it.copy(error = null) }
    }

    override fun cancelTurn() {
        var pending: CompletableDeferred<String>? = null
        synchronized(lock) {
            pending = turn
            turn = null
            turnText = StringBuilder()
            assistantId = null
            turnDelta = null
            turnInterim = null
        }
        pending?.cancel()
        _state.update { it.copy(messages = it.messages.stopStreaming(), streaming = false) }
    }

    override fun close() {
        closed = true
        eventsJob?.cancel()
        eventsJob = null
        connectionJob?.cancel()
        connectionJob = null
        cancelTurn()
        ws.close()
    }

    // ── ターン ──────────────────────────────────────────────────────────────────────────────

    private suspend fun runTurn(
        text: String,
        onDelta: ((String) -> Unit)?,
        surface: String? = null,
        voiceContext: String? = null,
        onInterim: ((String) -> Unit)? = null,
        images: List<ByteArray> = emptyList(),
    ): String? {
        val runtime = ensureRuntime() ?: return null
        // 添付は取消を効かせるため送信直前だけ送る（P1-03）。
        for ((index, image) in images.withIndex()) {
            val filename = if (images.size == 1) "glass.jpg" else "image_${index + 1}.jpg"
            when (val attached = ws.imageAttachBytes(runtime, image, filename = filename)) {
                is HermesResult.Err -> {
                    failTurn(attached.error.message)
                    return null
                }
                is HermesResult.Ok -> Unit
            }
        }
        val pending = CompletableDeferred<String>()
        synchronized(lock) {
            turn?.cancel()
            turn = pending
            turnText = StringBuilder()
            assistantId = null
            turnDelta = onDelta
            turnInterim = onInterim
        }
        when (val submitted = ws.promptSubmit(runtime, text, surface = surface, voiceContext = voiceContext)) {
            is HermesResult.Err -> {
                failTurn(submitted.error.message)
                return null
            }
            is HermesResult.Ok -> Unit
        }
        return try {
            withTimeoutOrNull(TURN_TIMEOUT_MS) { pending.await() } ?: run {
                synchronized(lock) {
                    if (turn === pending) {
                        turn = null
                        turnText = StringBuilder()
                        assistantId = null
                        turnDelta = null
                        turnInterim = null
                    }
                }
                setError("turn timeout")
                null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    /** ユーザー発話を積み、その発話に添付した画像列を返す。 */
    private fun appendUser(text: String): List<ByteArray> {
        var images: List<ByteArray> = emptyList()
        _state.update { s ->
            images = s.allPendingImages
            s.copy(
                messages = s.messages + ChatMessage(
                    id = nextId.incrementAndGet(),
                    role = ChatRole.USER,
                    text = text,
                    image = images.firstOrNull(),
                    extraImages = images.drop(1),
                ),
                pendingImage = null,
                extraPendingImages = emptyList(),
                error = null,
            )
        }
        return images
    }

    private fun onEvent(event: HermesEvent) {
        if (closed) return
        val runtime = _state.value.runtimeId
        if (runtime != null && event.sessionId != null && event.sessionId != runtime) return
        when (event) {
            is HermesEvent.Delta -> appendDelta(event.text)
            is HermesEvent.Interim -> forwardInterim(event.text)
            is HermesEvent.Complete -> completeTurn(event.text, event.status, event.error)
            is HermesEvent.SessionError -> failTurn(event.message)
            else -> Unit
        }
    }

    private fun appendDelta(delta: String) {
        if (delta.isEmpty()) return
        var callback: ((String) -> Unit)? = null
        synchronized(lock) {
            if (turn == null) return
            turnText.append(delta)
            callback = turnDelta
            val id = assistantId ?: nextId.incrementAndGet().also { assistantId = it }
            val message = ChatMessage(id, ChatRole.ASSISTANT, turnText.toString(), streaming = true)
            _state.update { s -> s.copy(messages = s.messages.replaceOrAppend(id, message), streaming = true) }
        }
        callback?.invoke(delta)
    }

    private fun forwardInterim(text: String) {
        if (text.isEmpty()) return
        val callback = synchronized(lock) { if (turn == null) null else turnInterim }
        callback?.invoke(text)
    }

    private fun completeTurn(finalText: String, status: String?, error: String?) {
        var pending: CompletableDeferred<String>? = null
        var text = ""
        var failed = false
        synchronized(lock) {
            pending = turn ?: return
            text = finalText.takeIf { it.isNotBlank() } ?: turnText.toString()
            failed = error != null || status == "error"
            val id = assistantId
            turn = null
            turnText = StringBuilder()
            assistantId = null
            turnDelta = null
            turnInterim = null
            _state.update { s ->
                val messages = when {
                    id != null -> s.messages.map { if (it.id == id) it.copy(text = text, streaming = false) else it }
                    text.isNotBlank() -> s.messages + ChatMessage(nextId.incrementAndGet(), ChatRole.ASSISTANT, text)
                    else -> s.messages
                }
                s.copy(messages = messages, streaming = false, error = if (failed) error ?: "turn failed" else null)
            }
        }
        if (failed) io.github.wettyserial.g5.G5Log.i("AI turn failed: status=$status error=$error")
        if (failed) pending?.completeExceptionally(IllegalStateException(error ?: "turn failed"))
        else pending?.complete(text)
    }

    private fun failTurn(message: String) {
        var pending: CompletableDeferred<String>? = null
        synchronized(lock) {
            pending = turn
            turn = null
            turnText = StringBuilder()
            assistantId = null
            turnDelta = null
            turnInterim = null
        }
        setError(message)
        pending?.completeExceptionally(IllegalStateException(message))
    }

    private fun applySnapshot(snapshot: HermesSessionSnapshot, title: String) {
        val messages = snapshot.messages
            .filter { it.role == "user" || it.role == "assistant" }
            .map { message ->
                ChatMessage(
                    id = nextId.incrementAndGet(),
                    role = if (message.role == "user") ChatRole.USER else ChatRole.ASSISTANT,
                    text = message.plainText(),
                )
            }
        _state.update {
            it.copy(
                runtimeId = snapshot.sessionId,
                storedId = snapshot.storedSessionId.ifBlank { snapshot.sessionId },
                title = title,
                messages = messages,
                pendingImage = null,
                streaming = false,
            )
        }
    }

    private fun setError(message: String) {
        // 送信・受信の失敗を診断ログにも残す（画面のエラー表示だけだと原因が追えない）
        io.github.wettyserial.g5.G5Log.i("AI error: $message")
        _state.update { it.copy(messages = it.messages.stopStreaming(), error = message, streaming = false) }
    }

    private fun List<ChatMessage>.stopStreaming(): List<ChatMessage> =
        if (any { it.streaming }) map { if (it.streaming) it.copy(streaming = false) else it } else this

    private fun List<ChatMessage>.replaceOrAppend(id: Long, message: ChatMessage): List<ChatMessage> =
        if (any { it.id == id }) map { if (it.id == id) message else it } else this + message

    private companion object {
        const val TURN_TIMEOUT_MS = 120_000L
    }
}

/** REST の STT を [VoiceTranscriber] に合わせる。 */
class HermesTranscriber(private val rest: HermesClient) : VoiceTranscriber {
    override suspend fun transcribe(wav: ByteArray): String = when (val result = rest.transcribe(wav)) {
        is HermesResult.Ok -> result.value.transcript
        is HermesResult.Err -> throw IllegalStateException(result.error.message)
    }
}

/** REST の TTS を [VoiceSynthesizer] に合わせる。 */
class HermesSynthesizer(private val rest: HermesClient) : VoiceSynthesizer {
    override suspend fun speak(text: String): VoiceAudio? = when (val result = rest.speak(text)) {
        is HermesResult.Ok -> VoiceAudio(result.value.bytes, result.value.mimeType)
        is HermesResult.Err -> throw IllegalStateException(result.error.message)
    }
}

/** WS の 1 ターンを [VoiceChat] に合わせる。失敗は例外にして [VoiceTurnState.Error] へ渡す。 */
class HermesVoiceChat(private val store: ConversationStore) : VoiceChat {
    override suspend fun submit(text: String, onDelta: (String) -> Unit): String =
        store.submitVoice(text, onDelta)
            ?: throw IllegalStateException(store.state.value.error ?: "turn failed")
}
