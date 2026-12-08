package dev.dpvr.g5.ai

import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class HermesWsClientTest {
    private lateinit var server: MockWebServer
    private lateinit var httpClient: okhttp3.OkHttpClient
    private val clients = mutableListOf<HermesWsClient>()
    private val serverListeners = mutableListOf<ClosingSocketListener>()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        httpClient = defaultHermesHttpClient()
    }

    @After
    fun tearDown() {
        clients.forEach { it.close() }
        clients.clear()
        // MockWebServer.shutdown() waits for its per-connection queues to go idle, and a WebSocket
        // upgrade only ends once the close handshake completes: let the server see it, then drop the
        // client's pooled sockets and threads before the server socket is closed.
        serverListeners.forEach { it.closed.await(2, TimeUnit.SECONDS) }
        serverListeners.clear()
        httpClient.connectionPool.evictAll()
        httpClient.dispatcher.executorService.shutdown()
        server.shutdown()
    }

    /** Server-side WebSocket that also tells the test when its connection ended. */
    private class ClosingSocketListener(
        private val onText: (WebSocket, String) -> Unit,
    ) : WebSocketListener() {
        val closed = CountDownLatch(1)

        override fun onMessage(webSocket: WebSocket, text: String) = onText(webSocket, text)

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            // MockWebServer does not answer the peer's close frame on its own; without the reply
            // neither side completes the handshake and shutdown() waits out its 5 s ceiling.
            webSocket.close(1000, null)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            closed.countDown()
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            closed.countDown()
        }
    }

    private fun upgrade(onText: (WebSocket, String) -> Unit): MockResponse {
        val listener = ClosingSocketListener(onText)
        serverListeners += listener
        return MockResponse().withWebSocketUpgrade(listener)
    }

    private fun wsClient(profile: String? = null): HermesWsClient {
        val config = HermesConfig(server.url("/").toString(), "tok-123", HermesAuthMode.SESSION_TOKEN, profile)
        return HermesWsClient(
            config,
            httpClient = httpClient,
            pingIntervalMs = 60_000,
            silenceTimeoutMs = 120_000,
        ).also { clients += it }
    }

    private fun frameOf(text: String) = Json.parseToJsonElement(text).jsonObject

    private fun event(type: String, payload: String) =
        """{"jsonrpc":"2.0","method":"event","params":{"type":"$type","session_id":"rt-1","payload":$payload}}"""

    private fun result(webSocket: WebSocket, frame: kotlinx.serialization.json.JsonObject, body: String) {
        val id = frame["id"]!!.jsonPrimitive.content
        webSocket.send("""{"jsonrpc":"2.0","id":"$id","result":$body}""")
    }

    @Test
    fun `connects with a ws ticket and sends documented helper params`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"ticket":"tk-1","ttl_seconds":30}"""))
        val frames = CopyOnWriteArrayList<kotlinx.serialization.json.JsonObject>()
        server.enqueue(upgrade { webSocket, text ->
            val frame = frameOf(text)
            frames += frame
            when (frame["method"]!!.jsonPrimitive.content) {
                "session.create" -> result(webSocket, frame, """{"session_id":"rt-1","stored_session_id":"st-1","message_count":0,"messages":[]}""")
                "session.resume" -> result(webSocket, frame, """{"session_id":"rt-2","stored_session_id":"st-1","message_count":2,"messages":[]}""")
                "image.attach_bytes" -> result(webSocket, frame, """{"attached":true,"filename":"glass.jpg"}""")
                else -> result(webSocket, frame, """{"status":"streaming"}""")
            }
        })

        val client = wsClient(profile = "school-manager")
        assertEquals("rt-1", client.sessionCreate().getOrThrow().sessionId)
        assertEquals("rt-2", client.sessionResume("st-1").getOrThrow().sessionId)
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2)
        assertTrue(client.imageAttachBytes("rt-1", jpeg).getOrThrow().attached)
        assertEquals("streaming", client.promptSubmit("rt-1", "hello").getOrThrow().status)
        assertEquals("streaming", client.promptSubmit("rt-1", "live", "voice-live", "recent").getOrThrow().status)

        val ticketRequest = server.takeRequest()
        assertEquals("POST", ticketRequest.method)
        assertEquals("/api/auth/ws-ticket", ticketRequest.requestUrl?.encodedPath)
        assertEquals("tok-123", ticketRequest.getHeader("X-Hermes-Session-Token"))
        val upgrade = server.takeRequest()
        assertEquals("/api/ws", upgrade.requestUrl?.encodedPath)
        assertEquals("tk-1", upgrade.requestUrl?.queryParameter("ticket"))

        val byMethod = frames.associateBy { it["method"]!!.jsonPrimitive.content }
        val create = byMethod.getValue("session.create")["params"]!!.jsonObject
        assertEquals("school-manager", create["profile"]!!.jsonPrimitive.content)
        assertEquals("dpvr-glass", create["source"]!!.jsonPrimitive.content)
        val resume = byMethod.getValue("session.resume")["params"]!!.jsonObject
        assertEquals("st-1", resume["session_id"]!!.jsonPrimitive.content)
        assertEquals("false", resume["inline_images"]!!.jsonPrimitive.content)
        val image = byMethod.getValue("image.attach_bytes")["params"]!!.jsonObject
        assertEquals("rt-1", image["session_id"]!!.jsonPrimitive.content)
        assertEquals("glass.jpg", image["filename"]!!.jsonPrimitive.content)
        assertArrayEquals(jpeg, Base64.getDecoder().decode(image["content_base64"]!!.jsonPrimitive.content))

        val prompts = frames.filter { it["method"]!!.jsonPrimitive.content == "prompt.submit" }
        val chained = prompts[0]["params"]!!.jsonObject
        assertEquals("true", chained["voice_turn"]!!.jsonPrimitive.content)
        assertTrue(chained["surface"] == null)
        val live = prompts[1]["params"]!!.jsonObject
        assertEquals("voice-live", live["surface"]!!.jsonPrimitive.content)
        assertEquals("recent", live["voice_context"]!!.jsonPrimitive.content)
        assertTrue(live["voice_turn"] == null)
    }

    @Test
    fun `falls back to the token query when the ticket endpoint is refused`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(404).setBody("""{"detail":"Not Found"}"""))
        server.enqueue(upgrade { webSocket, text ->
            val frame = frameOf(text)
            result(webSocket, frame, """{"session_id":"rt-1","stored_session_id":"st-1"}""")
        })

        val client = wsClient()
        assertEquals("rt-1", client.sessionCreate().getOrThrow().sessionId)

        val ticketRequest = server.takeRequest()
        assertEquals("/api/auth/ws-ticket", ticketRequest.requestUrl?.encodedPath)
        val upgrade = server.takeRequest()
        assertEquals("/api/ws", upgrade.requestUrl?.encodedPath)
        assertEquals("tok-123", upgrade.requestUrl?.queryParameter("token"))
        assertTrue(upgrade.requestUrl?.queryParameter("ticket") == null)
    }

    @Test
    fun `token with a newline is a protocol error before dialing`() = runBlocking {
        // OkHttp の header() が IllegalArgumentException を投げる経路（P0-02）。
        val config = HermesConfig(server.url("/").toString(), "tok\n日本語")
        val client = HermesWsClient(
            config,
            httpClient = httpClient,
            pingIntervalMs = 60_000,
            silenceTimeoutMs = 120_000,
        ).also { clients += it }

        val result = client.connect()

        assertEquals(HermesErrorKind.PROTOCOL, result.errorOrNull()!!.kind)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `correlates out of order responses by id`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"ticket":"tk","ttl_seconds":30}"""))
        val received = CopyOnWriteArrayList<kotlinx.serialization.json.JsonObject>()
        server.enqueue(upgrade { webSocket, text ->
            val frame = frameOf(text)
            if (frame["id"] == null) return@upgrade
            received += frame
            if (received.size < 2) return@upgrade
            received.reversed().forEach { answered ->
                val sessionId = if (answered["method"]!!.jsonPrimitive.content == "session.create") {
                    "rt-create"
                } else {
                    "rt-resume"
                }
                result(webSocket, answered, """{"session_id":"$sessionId"}""")
            }
        })

        val client = wsClient()
        val created = async(Dispatchers.IO) { client.sessionCreate() }
        val resumed = async(Dispatchers.IO) { client.sessionResume("st-1") }

        assertEquals("rt-create", created.await().getOrThrow().sessionId)
        assertEquals("rt-resume", resumed.await().getOrThrow().sessionId)
    }

    @Test
    fun `emits typed events from the socket`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"ticket":"tk","ttl_seconds":30}"""))
        server.enqueue(upgrade { webSocket, text ->
            val frame = frameOf(text)
            if (frame["method"]!!.jsonPrimitive.content != "prompt.submit") return@upgrade
            webSocket.send(event("message.delta", """{"text":"Hel"}"""))
            webSocket.send(event("message.delta", """{"text":"lo"}"""))
            webSocket.send(event("message.interim", """{"text":"(thinking)","already_streamed":false}"""))
            webSocket.send(event("message.complete", """{"text":"Hello","status":"complete"}"""))
            webSocket.send(event("error", """{"message":"boom"}"""))
            result(webSocket, frame, """{"status":"streaming"}""")
        })

        val client = wsClient()
        val collected = CopyOnWriteArrayList<HermesEvent>()
        val subscribed = CompletableDeferred<Unit>()
        val collector = launch(Dispatchers.IO) {
            client.events.onSubscription { subscribed.complete(Unit) }.collect { collected += it }
        }
        try {
            withTimeout(5_000) { subscribed.await() }
            assertEquals("streaming", client.promptSubmit("rt-1", "hi").getOrThrow().status)
            withTimeout(5_000) {
                while (collected.none { it is HermesEvent.SessionError }) delay(20)
            }
            assertEquals(listOf("Hel", "lo"), collected.filterIsInstance<HermesEvent.Delta>().map { it.text })
            assertEquals("(thinking)", collected.filterIsInstance<HermesEvent.Interim>().single().text)
            val complete = collected.filterIsInstance<HermesEvent.Complete>().single()
            assertEquals("Hello", complete.text)
            assertEquals("complete", complete.status)
            assertEquals("rt-1", complete.sessionId)
            assertEquals("boom", collected.filterIsInstance<HermesEvent.SessionError>().single().message)
        } finally {
            collector.cancel()
        }
    }

    @Test
    fun `event parser maps delta through complete`() = runTest {
        val events = listOf(
            """{"jsonrpc":"2.0","method":"event","params":{"type":"message.delta","session_id":"s","payload":{"text":"Hi"}}}""",
            """{"jsonrpc":"2.0","method":"event","params":{"type":"message.interim","session_id":"s","payload":{"text":"mid","already_streamed":true}}}""",
            """{"jsonrpc":"2.0","method":"event","params":{"type":"message.complete","session_id":"s","payload":{"text":"Hi there","status":"complete"}}}""",
            "not-json",
            """{"jsonrpc":"2.0","id":"r1","result":{}}""",
        ).mapNotNull(::parseHermesEvent)

        assertEquals(3, events.size)
        assertEquals(HermesEvent.Delta("s", "Hi"), events[0])
        assertEquals(HermesEvent.Interim("s", "mid"), events[1])
        assertEquals(HermesEvent.Complete("s", "Hi there", "complete", null), events[2])
    }

    @Test
    fun `rpc error becomes a typed RPC failure`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"ticket":"tk","ttl_seconds":30}"""))
        server.enqueue(upgrade { webSocket, text ->
            val frame = frameOf(text)
            val id = frame["id"]!!.jsonPrimitive.content
            webSocket.send("""{"jsonrpc":"2.0","id":"$id","error":{"code":-32601,"message":"unknown method"}}""")
        })

        val error = wsClient().sessionCreate().errorOrNull()!!

        assertEquals(HermesErrorKind.RPC, error.kind)
        assertEquals(-32601, error.rpcCode)
        assertEquals("unknown method", error.message)
    }
}
