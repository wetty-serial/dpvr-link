package dev.dpvr.g5.ai

import kotlinx.coroutines.flow.StateFlow

/**
 * AI 会話の相手（Hermes ダッシュボード / OpenAI 互換 API）に共通する口。
 * AI 画面・音声入力はこれだけを使う。Hermes だけの機能（ライブ・ギャラリー一括送信）は [ConversationStore] を直接使う。
 */
interface ChatBackend {
    val state: StateFlow<ChatSessionState>

    /** 新しい会話を始める。 */
    suspend fun newSession()

    /** 履歴の会話を開く。[storedId] は [loadHistory] の [HermesSession.id]。 */
    suspend fun resume(storedId: String, title: String = "")

    /** テキスト送信。応答は [state] のメッセージ列へ逐次入る。 */
    suspend fun sendText(text: String)

    /** 音声入力の 1 ターン。戻り値は応答の全文、失敗時は null。 */
    suspend fun submitVoice(text: String, onDelta: (String) -> Unit): String?

    /** グラスで撮った写真を次の送信に添付する。 */
    suspend fun attachGlassImage(): Boolean

    fun attachLocalImages(images: List<ByteArray>)

    fun removePendingImageAt(index: Int)

    fun clearPendingImage()

    /** 会話の一覧（新しい順）。失敗は null。 */
    suspend fun loadHistory(): List<HermesSession>?

    fun clearError()

    fun close()
}

/** 音声入力の 1 ターンを会話の相手（[ChatBackend]）へ送る。 */
class BackendVoiceChat(private val backend: ChatBackend) : VoiceChat {
    override suspend fun submit(text: String, onDelta: (String) -> Unit): String =
        backend.submitVoice(text, onDelta)
            ?: throw IllegalStateException(backend.state.value.error ?: "turn failed")
}

internal fun ChatSessionState.appendPendingImages(images: List<ByteArray>): ChatSessionState {
    val merged = allPendingImages + images
    return copy(pendingImage = merged.firstOrNull(), extraPendingImages = merged.drop(1))
}

internal fun ChatSessionState.removePendingImage(index: Int): ChatSessionState {
    val current = allPendingImages
    if (index !in current.indices) return this
    val remaining = current.filterIndexed { i, _ -> i != index }
    return copy(pendingImage = remaining.firstOrNull(), extraPendingImages = remaining.drop(1))
}

internal fun ChatSessionState.clearPendingImages(): ChatSessionState =
    copy(pendingImage = null, extraPendingImages = emptyList())
