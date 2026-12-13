package dev.dpvr.g5.ai

import java.io.IOException
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.SerializationException
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.MediaType.Companion.toMediaType

/**
 * `/api/ws` JSON-RPC 2.0 client (design §7.3).
 *
 * Connection: mint a one-shot ticket with `POST /api/auth/ws-ticket`, dial
 * `ws(s)://…/api/ws?ticket=…`; when the ticket endpoint refuses (401/403/404 — loopback mode) fall
 * back to `?token=`. Requests correlate by id; events are exposed as [events]. `gateway.ping` goes
 * out every 15 s and 45 s of silence forces a reconnect.
 */
class HermesWsClient(
    private val config: HermesConfig,
    private val httpClient: OkHttpClient = sharedHermesHttpClient,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val pingIntervalMs: Long = DEFAULT_PING_INTERVAL_MS,
    private val silenceTimeoutMs: Long = DEFAULT_SILENCE_TIMEOUT_MS,
    private val callTimeoutMs: Long = DEFAULT_CALL_TIMEOUT_MS,
) {
    private val pending = ConcurrentHashMap<String, CompletableDeferred<JsonElement>>()
    private val connectMutex = Mutex()
    private val _events = MutableSharedFlow<HermesEvent>(
        extraBufferCapacity = 256,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    private val _isConnected = MutableStateFlow(false)

    /** Every `event` notification from the socket (including unknown types as [HermesEvent.Other]). */
    val events: SharedFlow<HermesEvent> = _events.asSharedFlow()

    val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

    @Volatile private var socket: WebSocket? = null
    @Volatile private var lastInboundAt: Long = 0
    @Volatile private var closed = false
    private var keepaliveJob: Job? = null

    /** 呼び出しスレッド（Caller）と keepaliveJob から同時に進むため原子的に数える（P1-02）。 */
    private val idCounter = AtomicInteger(0)

    /** Opens the socket if needed. Reconnect after a drop is automatic. */
    suspend fun connect(): HermesResult<Unit> = connectMutex.withLock {
        if (closed) return@withLock closedResult()
        if (_isConnected.value && socket != null) return@withLock HermesResult.Ok(Unit)
        connectLocked()
    }

    private suspend fun connectLocked(): HermesResult<Unit> {
        val ticket = when (val minted = mintTicket()) {
            is HermesResult.Err -> return minted
            is HermesResult.Ok -> minted.value
        }
        val credential = if (ticket != null) "ticket" to ticket else "token" to config.token
        val url = try {
            config.webSocketUrl(credential)
        } catch (e: IllegalArgumentException) {
            return HermesResult.Err(
                HermesError(HermesErrorKind.PROTOCOL, "Invalid Hermes base URL: ${config.baseUrl}"),
            )
        }
        val opened = CompletableDeferred<Unit>()
        val connection = ConnectionListener(opened)
        val webSocket = httpClient.newWebSocket(Request.Builder().url(url).build(), connection)
        socket = webSocket
        return try {
            withTimeout(CONNECT_TIMEOUT_MS) { opened.await() }
            startKeepalive()
            HermesResult.Ok(Unit)
        } catch (e: TimeoutCancellationException) {
            dropSocket(webSocket)
            HermesResult.Err(HermesError(HermesErrorKind.TIMEOUT, "WebSocket open timed out"))
        } catch (e: HermesException) {
            dropSocket(webSocket)
            HermesResult.Err(e.error)
        } catch (e: kotlinx.coroutines.CancellationException) {
            // 待機中のキャンセルでも WebSocket と socket フィールドを残さない（P1-02）。
            dropSocket(webSocket)
            throw e
        }
    }

    private fun dropSocket(webSocket: WebSocket) {
        runCatching { webSocket.cancel() }
        if (socket === webSocket) socket = null
        _isConnected.value = false
    }

    /** `null` value = no ticket available, dial with `?token=` instead (design §7.1 step 3). */
    private suspend fun mintTicket(): HermesResult<String?> {
        val url = try {
            config.httpUrl(listOf("api", "auth", "ws-ticket"))
        } catch (e: IllegalArgumentException) {
            return HermesResult.Err(
                HermesError(HermesErrorKind.PROTOCOL, "Invalid Hermes base URL: ${config.baseUrl}"),
            )
        }
        val request = try {
            Request.Builder()
                .url(url)
                .post(EMPTY_JSON.toRequestBody(JSON_MEDIA_TYPE))
                .apply {
                    when (config.authMode) {
                        HermesAuthMode.SESSION_TOKEN -> header("X-Hermes-Session-Token", config.token)
                        HermesAuthMode.BEARER -> header("Authorization", "Bearer ${config.token}")
                    }
                }
                .build()
        } catch (e: IllegalArgumentException) {
            // 非 ASCII・改行入りトークンで OkHttp が投げる（P0-02）。
            return HermesResult.Err(
                HermesError(
                    HermesErrorKind.PROTOCOL,
                    "トークン/認証ヘッダに使えない文字が含まれています（全角・改行など）",
                ),
            )
        }
        return try {
            // P0-01: 本文の読込まで IO ディスパッチャで完結させる。
            withContext(Dispatchers.IO) {
                httpClient.newCall(request).execute().use { reply ->
                    when {
                        reply.isSuccessful -> {
                            val body = reply.body?.string().orEmpty()
                            val ticket = runCatching {
                                hermesJson.decodeFromString<HermesWsTicket>(body).ticket
                            }.getOrNull()
                            if (ticket.isNullOrBlank()) {
                                HermesResult.Err(
                                    HermesError(HermesErrorKind.PARSE, "ws-ticket response has no ticket"),
                                )
                            } else {
                                HermesResult.Ok(ticket)
                            }
                        }
                        reply.code == 404 -> HermesResult.Ok(null)
                        reply.code == 401 || reply.code == 403 -> HermesResult.Err(
                            HermesError(
                                HermesErrorKind.AUTH,
                                "ws-ticket unauthorized: HTTP ${reply.code}",
                                httpStatus = reply.code,
                            ),
                        )
                        else -> HermesResult.Err(
                            HermesError(
                                HermesErrorKind.HTTP,
                                "ws-ticket refused: HTTP ${reply.code}",
                                httpStatus = reply.code,
                            ),
                        )
                    }
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: IOException) {
            HermesResult.Err(HermesError(HermesErrorKind.NETWORK, e.message ?: "network error"))
        }
    }

    /**
     * Sends one JSON-RPC request and suspends until the response with the same id arrives. The
     * socket is connected on demand.
     */
    suspend fun call(method: String, params: JsonObject = JsonObject(emptyMap())): HermesResult<JsonElement> {
        val webSocket = when (val ready = ensureConnected()) {
            is HermesResult.Err -> return ready
            is HermesResult.Ok -> ready.value
        }
        val id = "r${idCounter.incrementAndGet()}"
        val response = CompletableDeferred<JsonElement>()
        pending[id] = response
        val frame = hermesJson.encodeToString(JsonRpcRequest(id = id, method = method, params = params))
        if (!webSocket.send(frame)) {
            pending.remove(id)
            return closedResult()
        }
        return try {
            HermesResult.Ok(withTimeout(callTimeoutMs) { response.await() })
        } catch (e: TimeoutCancellationException) {
            HermesResult.Err(
                HermesError(HermesErrorKind.TIMEOUT, "No response to $method within ${callTimeoutMs}ms"),
            )
        } catch (e: HermesException) {
            HermesResult.Err(e.error)
        } finally {
            pending.remove(id)
        }
    }

    suspend fun sessionCreate(profile: String? = config.takeProfile()): HermesResult<HermesSessionSnapshot> =
        decodeRpc(call("session.create", buildJsonObject {
            profile?.takeIf { it.isNotBlank() }?.let { put("profile", it) }
            // source は Hermes 側の固定値（cli/tui/gui/acp/tool/oneshot）しか受け付けない。
            // 以前の "dpvr-glass" は 2026-12 の Hermes で invalid params になっていた。名乗りは client で行う
            put("source", "gui")
            put("client", buildJsonObject { put("name", "DPVR Link") })
        }))

    /** [storedId] is the persistent session id (the one the AI screen copies); the reply names the runtime id. */
    suspend fun sessionResume(
        storedId: String,
        profile: String? = config.takeProfile(),
    ): HermesResult<HermesSessionSnapshot> {
        if (storedId.isBlank()) return emptyArgument("stored session id")
        return decodeRpc(call("session.resume", buildJsonObject {
            profile?.takeIf { it.isNotBlank() }?.let { put("profile", it) }
            put("session_id", storedId)
            // inline_images は Hermes 側の契約から消えた（送ると invalid params）
        }))
    }

    /** アップロード済みファイルをセッションへ添付し、`@file:...` 参照を得る。 */
    suspend fun fileAttach(
        runtimeId: String,
        path: String,
        name: String,
        profile: String? = config.takeProfile(),
    ): HermesResult<HermesAttachedFile> {
        if (runtimeId.isBlank()) return emptyArgument("runtime session id")
        if (path.isBlank()) return emptyArgument("file path")
        if (name.isBlank()) return emptyArgument("file name")
        return decodeRpc(call("file.attach", buildJsonObject {
            profile?.takeIf { it.isNotBlank() }?.let { put("profile", it) }
            put("session_id", runtimeId)
            put("path", path)
            put("name", name)
        }))
    }

    /** Queues a JPEG (from `0x22 0x31` or gallery) for the session's next turn. */
    suspend fun imageAttachBytes(
        runtimeId: String,
        jpeg: ByteArray,
        filename: String = "glass.jpg",
    ): HermesResult<HermesAttachedImage> {
        if (runtimeId.isBlank()) return emptyArgument("runtime session id")
        if (jpeg.isEmpty()) return emptyArgument("image payload")
        return decodeRpc(call("image.attach_bytes", buildJsonObject {
            config.takeProfile()?.let { put("profile", it) }
            put("session_id", runtimeId)
            put("content_base64", Base64.getEncoder().encodeToString(jpeg))
            put("filename", filename.ifBlank { "glass.jpg" })
        }))
    }

    /**
     * Sends a turn. Without [surface] this is the chained voice turn (`voice_turn: true`); with
     * `surface = "voice-live"` it is a GPT-Live delegation and carries [voiceContext] instead.
     */
    suspend fun promptSubmit(
        runtimeId: String,
        text: String,
        surface: String? = null,
        voiceContext: String? = null,
        profile: String? = config.takeProfile(),
    ): HermesResult<HermesPromptReceipt> {
        if (runtimeId.isBlank()) return emptyArgument("runtime session id")
        if (text.isBlank()) return emptyArgument("prompt text")
        return decodeRpc(call("prompt.submit", buildJsonObject {
            profile?.takeIf { it.isNotBlank() }?.let { put("profile", it) }
            put("session_id", runtimeId)
            put("text", text)
            if (surface == null) {
                put("voice_turn", true)
            } else {
                put("surface", surface)
                if (voiceContext != null) put("voice_context", voiceContext)
            }
        }))
    }

    /** Stops keepalive and pending calls; a later [connect] is refused. */
    fun close() {
        closed = true
        keepaliveJob?.cancel()
        keepaliveJob = null
        val webSocket = socket
        socket = null
        _isConnected.value = false
        webSocket?.close(NORMAL_CLOSURE, null)
        failPending(HermesError(HermesErrorKind.CLOSED, "client closed"))
    }

    // ── connection lifecycle ────────────────────────────────────────────────────────────────

    private suspend fun ensureConnected(): HermesResult<WebSocket> {
        if (_isConnected.value) socket?.let { return HermesResult.Ok(it) }
        return when (val connected = connect()) {
            is HermesResult.Err -> connected
            is HermesResult.Ok -> socket?.let { HermesResult.Ok(it) } ?: closedResult()
        }
    }

    private fun startKeepalive() {
        if (keepaliveJob?.isActive == true) return
        keepaliveJob = scope.launch {
            while (!closed) {
                delay(pingIntervalMs)
                val result = when {
                    closed -> return@launch
                    !_isConnected.value -> connect()
                    System.currentTimeMillis() - lastInboundAt >= silenceTimeoutMs ->
                        reconnect("WebSocket silent for ${silenceTimeoutMs}ms")
                    !sendPing() -> reconnect("WebSocket ping failed")
                    else -> null
                }
                // 認証エラー時は再接続ループを止める
                if (result is HermesResult.Err && result.error.kind == HermesErrorKind.AUTH) {
                    return@launch
                }
            }
        }
    }

    private suspend fun reconnect(reason: String): HermesResult<Unit> = connectMutex.withLock {
        if (closed) return@withLock closedResult()
        val stale = socket
        socket = null
        _isConnected.value = false
        stale?.cancel()
        failPending(HermesError(HermesErrorKind.TIMEOUT, reason))
        connectLocked()
    }

    private fun sendPing(): Boolean {
        val webSocket = socket ?: return false
        val id = "ping-${idCounter.incrementAndGet()}"
        return webSocket.send(hermesJson.encodeToString(JsonRpcRequest(id = id, method = "gateway.ping")))
    }

    private fun handleFrame(text: String) {
        val frame = runCatching { hermesJson.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return
        if (frame["method"].asString() == "event") {
            parseHermesEvent(text)?.let { event -> _events.tryEmit(event) }
            return
        }
        val response = runCatching { hermesJson.decodeFromString<JsonRpcResponse>(text) }.getOrNull() ?: return
        val id = response.id ?: return
        val waiter = pending.remove(id) ?: return
        val error = response.error
        if (error != null) {
            waiter.completeExceptionally(
                HermesException(
                    HermesError(HermesErrorKind.RPC, error.message, rpcCode = error.code),
                ),
            )
        } else {
            waiter.complete(response.result ?: JsonNull)
        }
    }

    private inner class ConnectionListener(private val opened: CompletableDeferred<Unit>) : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            lastInboundAt = System.currentTimeMillis()
            socket = webSocket
            _isConnected.value = true
            opened.complete(Unit)
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            lastInboundAt = System.currentTimeMillis()
            handleFrame(text)
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(NORMAL_CLOSURE, null)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            onSocketGone(webSocket, HermesError(HermesErrorKind.CLOSED, "WebSocket closed: $code $reason"))
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            val code = response?.code
            val error = if (code == 401 || code == 403) {
                HermesError(HermesErrorKind.AUTH, "WebSocket unauthorized: HTTP $code", httpStatus = code)
            } else {
                HermesError(HermesErrorKind.NETWORK, t.message ?: "WebSocket failure", httpStatus = code)
            }
            if (!opened.isCompleted) opened.completeExceptionally(HermesException(error))
            onSocketGone(webSocket, error)
        }
    }

    private fun onSocketGone(webSocket: WebSocket, error: HermesError) {
        if (socket !== webSocket) return
        socket = null
        _isConnected.value = false
        failPending(error)
    }

    private fun failPending(error: HermesError) {
        if (pending.isEmpty()) return
        val waiters = pending.values.toList()
        pending.clear()
        waiters.forEach { it.completeExceptionally(HermesException(error)) }
    }

    // ── helpers ─────────────────────────────────────────────────────────────────────────────

    private inline fun <reified T> decodeRpc(result: HermesResult<JsonElement>): HermesResult<T> = when (result) {
        is HermesResult.Err -> result
        is HermesResult.Ok -> try {
            HermesResult.Ok(hermesJson.decodeFromJsonElement<T>(result.value))
        } catch (e: SerializationException) {
            HermesResult.Err(HermesError(HermesErrorKind.PARSE, e.message ?: "malformed JSON-RPC result"))
        }
    }

    private fun closedResult(): HermesResult<Nothing> =
        HermesResult.Err(HermesError(HermesErrorKind.CLOSED, "WebSocket client is closed"))

    private fun emptyArgument(what: String): HermesResult<Nothing> =
        HermesResult.Err(HermesError(HermesErrorKind.PROTOCOL, "$what is empty"))

    companion object {
        const val DEFAULT_PING_INTERVAL_MS: Long = 15_000
        const val DEFAULT_SILENCE_TIMEOUT_MS: Long = 45_000
        private const val DEFAULT_CALL_TIMEOUT_MS: Long = 60_000
        private const val CONNECT_TIMEOUT_MS: Long = 15_000
        private const val NORMAL_CLOSURE = 1000
        private const val EMPTY_JSON = "{}"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
