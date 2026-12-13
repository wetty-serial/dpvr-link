package dev.dpvr.g5.ai

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Dashboard REST / WS payloads, typed from the Hermes routers (design §7.2, §7.3, §7.5). */
internal val hermesJson: Json = Json {
    ignoreUnknownKeys = true
    isLenient = true
    encodeDefaults = true
    explicitNulls = false
}

// ── results ──────────────────────────────────────────────────────────────────────────────────

enum class HermesErrorKind { NETWORK, TIMEOUT, HTTP, AUTH, PARSE, PROTOCOL, RPC, CLOSED }

data class HermesError(
    val kind: HermesErrorKind,
    val message: String,
    val httpStatus: Int? = null,
    val rpcCode: Int? = null,
)

class HermesException(val error: HermesError) : Exception(error.message)

/** Every call either yields a typed value or a concrete [HermesError]; nothing is swallowed. */
sealed class HermesResult<out T> {
    data class Ok<out T>(val value: T) : HermesResult<T>()
    data class Err(val error: HermesError) : HermesResult<Nothing>()

    val isOk: Boolean get() = this is Ok

    fun valueOrNull(): T? = (this as? Ok)?.value

    fun errorOrNull(): HermesError? = (this as? Err)?.error

    fun getOrThrow(): T = when (this) {
        is Ok -> value
        is Err -> throw HermesException(error)
    }
}

// ── profiles / sessions ──────────────────────────────────────────────────────────────────────

@Serializable
data class HermesProfile(
    val name: String = "",
    val description: String = "",
    @SerialName("display_name") val displayName: String = "",
    val model: String? = null,
    val provider: String? = null,
    @SerialName("is_default") val isDefault: Boolean = false,
    @SerialName("gateway_running") val gatewayRunning: Boolean = false,
)

@Serializable
data class HermesProfileList(val profiles: List<HermesProfile> = emptyList())

@Serializable
data class HermesSession(
    val id: String = "",
    val title: String? = null,
    val preview: String? = null,
    @SerialName("started_at") val startedAt: Double? = null,
    @SerialName("last_active") val lastActive: Double? = null,
    @SerialName("message_count") val messageCount: Int = 0,
    val profile: String? = null,
    @SerialName("is_active") val isActive: Boolean = false,
    val archived: Boolean = false,
    val pinned: Boolean = false,
    val source: String? = null,
    val model: String? = null,
)

@Serializable
data class HermesSessionList(
    val sessions: List<HermesSession> = emptyList(),
    val total: Int = 0,
    val limit: Int = 0,
    val offset: Int = 0,
)

@Serializable
data class HermesMessage(
    val id: Long? = null,
    val role: String = "",
    val content: JsonElement? = null,
    @SerialName("display_content") val displayContent: JsonElement? = null,
    @SerialName("display_kind") val displayKind: String? = null,
    @SerialName("tool_name") val toolName: String? = null,
    val timestamp: Double? = null,
)

@Serializable
data class HermesPagination(
    val limit: Int = 0,
    val offset: Int = 0,
    val order: String? = null,
    val returned: Int = 0,
)

@Serializable
data class HermesMessageList(
    @SerialName("session_id") val sessionId: String = "",
    val profile: String? = null,
    val messages: List<HermesMessage> = emptyList(),
    val pagination: HermesPagination? = null,
)

// ── audio (chain mode) + GPT-Live ────────────────────────────────────────────────────────────

@Serializable
internal data class HermesTranscribeRequest(
    @SerialName("data_url") val dataUrl: String,
    @SerialName("mime_type") val mimeType: String = "audio/wav",
)

@Serializable
data class HermesTranscription(
    val ok: Boolean = false,
    val transcript: String = "",
    val provider: String? = null,
)

@Serializable
internal data class HermesSpeakRequest(val text: String)

@Serializable
data class HermesSpeakResponse(
    val ok: Boolean = false,
    @SerialName("data_url") val dataUrl: String = "",
    @SerialName("mime_type") val mimeType: String = "audio/mpeg",
    val provider: String? = null,
)

/** Decoded TTS audio: [mimeType] comes from the data URL header. */
class HermesAudio(val bytes: ByteArray, val mimeType: String)

@Serializable
data class HermesVoiceLiveStatus(
    val ok: Boolean = false,
    val mode: String = "",
    val available: Boolean = false,
    val reason: String? = null,
    val model: String? = null,
    val voice: String? = null,
)

@Serializable
data class HermesLiveHistoryPart(val type: String, val text: String)

@Serializable
data class HermesLiveHistoryTurn(
    val type: String = "message",
    val role: String,
    val content: List<HermesLiveHistoryPart> = emptyList(),
)

@Serializable
internal data class HermesVoiceLiveSessionRequest(
    val sdp: String,
    val history: List<HermesLiveHistoryTurn>? = null,
)

@Serializable
data class HermesLiveSessionInfo(val id: String = "")

@Serializable
data class HermesLiveTransport(val type: String = "", val sdp: String = "")

@Serializable
data class HermesVoiceLiveSession(
    val ok: Boolean = false,
    val session: HermesLiveSessionInfo? = null,
    val transport: HermesLiveTransport? = null,
)

// ── WS ticket ────────────────────────────────────────────────────────────────────────────────

@Serializable
data class HermesWsTicket(
    val ticket: String = "",
    @SerialName("ttl_seconds") val ttlSeconds: Int = 30,
)

// ── JSON-RPC 2.0 envelopes (WS /api/ws) ──────────────────────────────────────────────────────

@Serializable
data class JsonRpcRequest(
    val jsonrpc: String = "2.0",
    val id: String,
    val method: String,
    val params: JsonObject = JsonObject(emptyMap()),
)

@Serializable
data class JsonRpcError(val code: Int = 0, val message: String = "")

@Serializable
data class JsonRpcResponse(
    val jsonrpc: String = "2.0",
    val id: String? = null,
    val result: JsonElement? = null,
    val error: JsonRpcError? = null,
)

@Serializable
data class JsonRpcEventParams(
    val type: String = "",
    @SerialName("session_id") val sessionId: String? = null,
    val payload: JsonElement? = null,
)

@Serializable
data class JsonRpcEventFrame(
    val jsonrpc: String = "2.0",
    val method: String = "",
    val params: JsonRpcEventParams? = null,
)

// ── event payloads ───────────────────────────────────────────────────────────────────────────

@Serializable
data class MessageDeltaEvent(val text: String? = null, val rendered: String? = null)

@Serializable
data class MessageInterimEvent(
    val text: String = "",
    @SerialName("already_streamed") val alreadyStreamed: Boolean = false,
)

@Serializable
data class MessageCompleteEvent(
    val text: JsonElement? = null,
    val status: String? = null,
    val error: String? = null,
)

@Serializable
data class ErrorEvent(val message: String = "")

@Serializable
data class GatewayReadyEvent(
    @SerialName("replay_epoch") val replayEpoch: String? = null,
    val heartbeat: Boolean? = null,
)

// ── typed RPC results ────────────────────────────────────────────────────────────────────────

@Serializable
data class HermesSessionSnapshot(
    @SerialName("session_id") val sessionId: String = "",
    @SerialName("stored_session_id") val storedSessionId: String = "",
    @SerialName("message_count") val messageCount: Int = 0,
    val messages: List<HermesMessage> = emptyList(),
)

@Serializable
data class HermesAttachedImage(
    val attached: Boolean = false,
    val path: String? = null,
    val filename: String? = null,
    val count: Int? = null,
    val bytes: Long? = null,
    val text: String? = null,
    val message: String? = null,
)

/** `POST /api/files/upload-stream` の応答。 */
@Serializable
data class HermesUploadedFile(
    val ok: Boolean = false,
    val path: String = "",
)

/** WS `file.attach` の応答。 */
@Serializable
data class HermesAttachedFile(
    val attached: Boolean = false,
    @SerialName("ref_text") val refText: String = "",
    val path: String? = null,
    val name: String? = null,
    val message: String? = null,
)

@Serializable
data class HermesPromptReceipt(
    val status: String? = null,
    @SerialName("voice_stopped") val voiceStopped: Boolean? = null,
)

// ── domain events ────────────────────────────────────────────────────────────────────────────

/** One decoded `event` notification from `/api/ws`; unknown types stay inspectable as [Other]. */
sealed interface HermesEvent {
    val sessionId: String?

    data class Delta(override val sessionId: String?, val text: String) : HermesEvent

    data class Interim(override val sessionId: String?, val text: String) : HermesEvent

    data class Complete(
        override val sessionId: String?,
        val text: String,
        val status: String?,
        val error: String?,
    ) : HermesEvent

    data class SessionError(override val sessionId: String?, val message: String) : HermesEvent

    data class Ready(override val sessionId: String? = null, val replayEpoch: String? = null) : HermesEvent

    data class Other(
        override val sessionId: String?,
        val type: String,
        val payload: JsonElement?,
    ) : HermesEvent
}

/** Flattens a stored message body (string, or a parts array) into display text. */
fun HermesMessage.plainText(): String = (displayContent ?: content).plainText()

internal fun JsonElement?.plainText(): String = when (val element = this) {
    null, JsonNull -> ""
    is JsonPrimitive -> element.content
    is JsonArray -> element.joinToString("") { part -> (part as? JsonObject)?.partText() ?: part.plainText() }
    is JsonObject -> element.partText() ?: ""
}

private fun JsonObject.partText(): String? = when (this["type"].asString()) {
    "text", "input_text", "output_text" -> this["text"].plainText()
    "image", "input_image" -> "[image]"
    else -> this["text"].let { if (it == null) null else it.plainText() }
}

internal fun JsonElement?.asString(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content

/**
 * Decodes one WS notification frame into a [HermesEvent]; `null` for anything that is not an
 * `event` frame (a JSON-RPC response, a malformed line).
 */
internal fun parseHermesEvent(text: String): HermesEvent? {
    val frame = runCatching { hermesJson.decodeFromString<JsonRpcEventFrame>(text) }.getOrNull() ?: return null
    if (frame.method != "event") return null
    val params = frame.params ?: return null
    val type = params.type
    val sessionId = params.sessionId
    val payload = params.payload as? JsonObject
    return runCatching {
        when (type) {
            "message.delta" -> HermesEvent.Delta(
                sessionId,
                hermesJson.decodeFromJsonElement<MessageDeltaEvent>(payload ?: JsonObject(emptyMap())).text.orEmpty(),
            )
            "message.interim" -> HermesEvent.Interim(
                sessionId,
                hermesJson.decodeFromJsonElement<MessageInterimEvent>(payload ?: JsonObject(emptyMap())).text,
            )
            "message.complete" -> {
                val complete = hermesJson.decodeFromJsonElement<MessageCompleteEvent>(payload ?: JsonObject(emptyMap()))
                HermesEvent.Complete(sessionId, complete.text.plainText(), complete.status, complete.error)
            }
            "error" -> HermesEvent.SessionError(
                sessionId,
                hermesJson.decodeFromJsonElement<ErrorEvent>(payload ?: JsonObject(emptyMap())).message,
            )
            "gateway.ready" -> HermesEvent.Ready(
                sessionId,
                hermesJson.decodeFromJsonElement<GatewayReadyEvent>(payload ?: JsonObject(emptyMap())).replayEpoch,
            )
            else -> HermesEvent.Other(sessionId, type, params.payload)
        }
    }.getOrElse { HermesEvent.Other(sessionId, type, params.payload) }
}
