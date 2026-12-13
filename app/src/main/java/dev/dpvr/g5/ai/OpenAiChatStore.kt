package dev.dpvr.g5.ai

import io.github.wettyserial.g5.G5Log
import java.io.File
import java.util.Base64
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

/** 端末に保存する会話 1 件。画像は base64。 */
@Serializable
internal data class StoredChat(
    val id: String,
    val title: String = "",
    val createdAt: Long = 0,
    val updatedAt: Long = 0,
    val messages: List<StoredMessage> = emptyList(),
)

@Serializable
internal data class StoredMessage(val role: String, val text: String = "", val images: List<String> = emptyList())

/**
 * OpenAI 互換 API との会話。履歴は端末（[historyDir]/<id>.json）に保存する。
 * 1 度に 1 ターンだけ送る（送信中の送信は無視）。
 */
class OpenAiChatStore(
    private val client: OpenAiClient,
    private val historyDir: File,
    private val scope: CoroutineScope,
    private val glassImage: suspend () -> ByteArray?,
) : ChatBackend {
    private val _state = MutableStateFlow(ChatSessionState())
    override val state: StateFlow<ChatSessionState> = _state.asStateFlow()

    private val nextId = AtomicLong(0)
    private var createdAt = 0L
    private var turnJob: Job? = null

    override suspend fun newSession() {
        cancelTurn()
        createdAt = 0
        _state.value = ChatSessionState()
    }

    override suspend fun resume(storedId: String, title: String) {
        cancelTurn()
        val chat = withContext(Dispatchers.IO) { read(File(historyDir, "$storedId.json")) } ?: run {
            _state.update { it.copy(error = "会話を読めません") }
            return
        }
        createdAt = chat.createdAt
        _state.value = ChatSessionState(
            storedId = chat.id,
            title = chat.title.ifBlank { title },
            messages = chat.messages.map { m ->
                val images = m.images.map { Base64.getDecoder().decode(it) }
                ChatMessage(
                    id = nextId.incrementAndGet(),
                    role = if (m.role == "user") ChatRole.USER else ChatRole.ASSISTANT,
                    text = m.text,
                    image = images.firstOrNull(),
                    extraImages = images.drop(1),
                )
            },
        )
    }

    override suspend fun sendText(text: String) {
        runTurn(text, onDelta = null)
    }

    override suspend fun submitVoice(text: String, onDelta: (String) -> Unit): String? = runTurn(text, onDelta)

    /** 1 ターン送って応答全文を返す。失敗・中止・送信中は null。 */
    private suspend fun runTurn(text: String, onDelta: ((String) -> Unit)?): String? {
        val body = text.trim()
        if (body.isEmpty() || _state.value.streaming) return null
        val images = _state.value.allPendingImages
        val user = ChatMessage(
            id = nextId.incrementAndGet(),
            role = ChatRole.USER,
            text = body,
            image = images.firstOrNull(),
            extraImages = images.drop(1),
        )
        val assistantId = nextId.incrementAndGet()
        val history = _state.value.messages + user
        _state.update { s ->
            s.copy(
                storedId = s.storedId ?: UUID.randomUUID().toString(),
                title = s.title.ifBlank { body.take(30) },
                messages = history + ChatMessage(assistantId, ChatRole.ASSISTANT, streaming = true),
                pendingImage = null,
                extraPendingImages = emptyList(),
                streaming = true,
                error = null,
            )
        }
        val done = CompletableDeferred<String?>()
        turnJob = scope.launch {
            val result = try {
                client.streamChat(history) { delta ->
                    onDelta?.invoke(delta)
                    _state.update { s ->
                        s.copy(messages = s.messages.map { if (it.id == assistantId) it.copy(text = it.text + delta) else it })
                    }
                }
            } catch (e: CancellationException) {
                finishTurn(assistantId, error = null)
                done.complete(null)
                throw e
            }
            result.fold(
                onSuccess = { full ->
                    finishTurn(assistantId, error = null)
                    save()
                    done.complete(full)
                },
                onFailure = { e ->
                    val msg = e.message ?: "送信に失敗"
                    G5Log.i("AI error: $msg")
                    finishTurn(assistantId, error = msg)
                    done.complete(null)
                },
            )
        }
        return try {
            done.await()
        } catch (e: CancellationException) {
            turnJob?.cancel()
            throw e
        }
    }

    /** 応答中表示を閉じる。本文が空の応答（失敗・中止）は消す。 */
    private fun finishTurn(assistantId: Long, error: String?) {
        _state.update { s ->
            s.copy(
                messages = s.messages.mapNotNull { m ->
                    when {
                        m.id != assistantId -> m
                        m.text.isBlank() -> null
                        // 応答の先頭に空行が付く接続先がある（Hermes の API サーバー、実機 2026-12-13）
                        else -> m.copy(text = m.text.trim(), streaming = false)
                    }
                },
                streaming = false,
                error = error,
            )
        }
    }

    private suspend fun save() {
        val s = _state.value
        val id = s.storedId ?: return
        val now = System.currentTimeMillis()
        if (createdAt == 0L) createdAt = now
        val chat = StoredChat(
            id = id,
            title = s.title,
            createdAt = createdAt,
            updatedAt = now,
            messages = s.messages.filter { !it.streaming }.map { m ->
                StoredMessage(
                    role = if (m.role == ChatRole.USER) "user" else "assistant",
                    text = m.text,
                    images = m.allImages.map { Base64.getEncoder().encodeToString(it) },
                )
            },
        )
        withContext(Dispatchers.IO) {
            runCatching {
                historyDir.mkdirs()
                File(historyDir, "$id.json").writeText(hermesJson.encodeToString(chat))
            }.onFailure { G5Log.i("AI error: 履歴を保存できません ${it.message}") }
        }
    }

    override suspend fun attachGlassImage(): Boolean {
        val jpeg = glassImage() ?: return false
        attachLocalImages(listOf(jpeg))
        return true
    }

    override fun attachLocalImages(images: List<ByteArray>) {
        val valid = images.filter { it.isNotEmpty() }
        if (valid.isEmpty()) return
        _state.update { s ->
            val merged = s.allPendingImages + valid
            s.copy(pendingImage = merged.firstOrNull(), extraPendingImages = merged.drop(1))
        }
    }

    override fun removePendingImageAt(index: Int) {
        _state.update { s ->
            val current = s.allPendingImages
            if (index !in current.indices) return@update s
            val remaining = current.filterIndexed { i, _ -> i != index }
            s.copy(pendingImage = remaining.firstOrNull(), extraPendingImages = remaining.drop(1))
        }
    }

    override fun clearPendingImage() {
        _state.update { it.copy(pendingImage = null, extraPendingImages = emptyList()) }
    }

    override suspend fun loadHistory(): List<HermesSession>? = withContext(Dispatchers.IO) {
        val files = historyDir.listFiles { f -> f.name.endsWith(".json") }.orEmpty()
        files.mapNotNull(::read)
            .sortedByDescending { it.updatedAt }
            .map { c ->
                HermesSession(
                    id = c.id,
                    title = c.title,
                    preview = c.messages.lastOrNull { it.role == "assistant" }?.text?.take(60),
                    startedAt = c.createdAt / 1000.0,
                    lastActive = c.updatedAt / 1000.0,
                    messageCount = c.messages.size,
                )
            }
    }

    override fun clearError() {
        _state.update { it.copy(error = null) }
    }

    override fun cancelTurn() {
        turnJob?.cancel()
        turnJob = null
    }

    override fun close() {
        cancelTurn()
    }

    private fun read(file: File): StoredChat? =
        runCatching { hermesJson.decodeFromString<StoredChat>(file.readText()) }.getOrNull()
}
