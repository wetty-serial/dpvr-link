package dev.dpvr.g5.ai

import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import okio.BufferedSource
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class HermesClientTest {
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun client(
        profile: String? = null,
        mode: HermesAuthMode = HermesAuthMode.SESSION_TOKEN,
        token: String = "tok-123",
    ) = HermesClient(HermesConfig(server.url("/").toString(), token, mode, profile))

    @Test
    fun `session token mode sends X-Hermes-Session-Token`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"profiles":[{"name":"default"}]}"""))

        val result = client().listProfiles()

        assertEquals("default", result.getOrThrow().single().name)
        val request = server.takeRequest()
        assertEquals("tok-123", request.getHeader("X-Hermes-Session-Token"))
        assertNull(request.getHeader("Authorization"))
        assertEquals("/api/profiles", request.path)
    }

    @Test
    fun `bearer mode sends Authorization Bearer`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"profiles":[]}"""))

        client(mode = HermesAuthMode.BEARER).testConnection()

        val request = server.takeRequest()
        assertEquals("Bearer tok-123", request.getHeader("Authorization"))
        assertNull(request.getHeader("X-Hermes-Session-Token"))
    }

    @Test
    fun `profile is sent as query parameter only when configured`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"profiles":[]}"""))
        server.enqueue(MockResponse().setBody("""{"profiles":[]}"""))

        client(profile = "school-manager").listProfiles()
        client(profile = null).listProfiles()

        assertEquals("school-manager", server.takeRequest().requestUrl?.queryParameter("profile"))
        assertNull(server.takeRequest().requestUrl?.queryParameter("profile"))
    }

    @Test
    fun `listSessions sends documented query and parses rows`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"sessions":[{"id":"s1","title":"T","preview":"P","started_at":1700000000.5,""" +
                    """"message_count":3,"profile":"default","is_active":true,"archived":false,"pinned":false}],""" +
                    """"total":1,"limit":50,"offset":0}""",
            ),
        )

        val page = client(profile = "default").listSessions(limit = 50, offset = 0).getOrThrow()

        val session = page.sessions.single()
        assertEquals("s1", session.id)
        assertEquals("T", session.title)
        assertEquals(3, session.messageCount)
        assertTrue(session.isActive)
        val request = server.takeRequest()
        assertEquals("/api/sessions", request.requestUrl?.encodedPath)
        val url = request.requestUrl!!
        assertEquals("50", url.queryParameter("limit"))
        assertEquals("0", url.queryParameter("offset"))
        assertEquals("recent", url.queryParameter("order"))
        assertEquals("exclude", url.queryParameter("archived"))
        assertEquals("default", url.queryParameter("profile"))
    }

    @Test
    fun `getMessages parses the transcript page`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"session_id":"s1","profile":"default","messages":[{"id":7,"role":"user",""" +
                    """"content":"hello","timestamp":1700000000.0}],"pagination":{"limit":100,"offset":0,""" +
                    """"order":"latest","returned":1}}""",
            ),
        )

        val page = client().getMessages("s1").getOrThrow()

        assertEquals("s1", page.sessionId)
        assertEquals("user", page.messages.single().role)
        assertEquals("hello", page.messages.single().plainText())
        val url = server.takeRequest().requestUrl!!
        assertEquals("/api/sessions/s1/messages", url.encodedPath)
        assertEquals("latest", url.queryParameter("order"))
        assertEquals("false", url.queryParameter("inline_images"))
    }

    @Test
    fun `transcribe posts a wav data url and reads the transcript`() = runBlocking {
        val wav = byteArrayOf(0x52, 0x49, 0x46, 0x46, 1, 2, 3, 4)
        server.enqueue(MockResponse().setBody("""{"ok":true,"transcript":"hello glass","provider":"whisper"}"""))

        val transcript = client().transcribe(wav).getOrThrow()

        assertEquals("hello glass", transcript.transcript)
        val request = server.takeRequest()
        assertEquals("/api/audio/transcribe", request.requestUrl?.encodedPath)
        val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
        assertEquals("audio/wav", body["mime_type"]!!.jsonPrimitive.content)
        val dataUrl = body["data_url"]!!.jsonPrimitive.content
        assertEquals("data:audio/wav;base64," + Base64.getEncoder().encodeToString(wav), dataUrl)
    }

    @Test
    fun `speak decodes the data url to bytes and mime`() = runBlocking {
        val audio = byteArrayOf(9, 8, 7)
        server.enqueue(
            MockResponse().setBody(
                """{"ok":true,"data_url":"data:audio/ogg;base64,""" +
                    Base64.getEncoder().encodeToString(audio) + """","mime_type":"audio/ogg"}""",
            ),
        )

        val result = client().speak("read this").getOrThrow()

        assertArrayEquals(audio, result.bytes)
        assertEquals("audio/ogg", result.mimeType)
        assertEquals(
            "read this",
            Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject["text"]!!.jsonPrimitive.content,
        )
    }

    @Test
    fun `voiceLiveSession preserves the trailing CRLF byte-exactly`() = runBlocking {
        val sdp = "v=0\r\no=- 1 1 IN IP4 127.0.0.1\r\ns=-\r\nt=0 0\r\na=mid:0\r\n"
        server.enqueue(
            MockResponse().setBody(
                """{"ok":true,"session":{"id":"live-1"},"transport":{"type":"webrtc","sdp":"v=0\r\n"}}""",
            ),
        )

        val result = client().voiceLiveSession(
            sdp,
            listOf(HermesLiveHistoryTurn("message", "user", listOf(HermesLiveHistoryPart("input_text", "hi")))),
        ).getOrThrow()

        assertEquals("live-1", result.session?.id)
        assertEquals("v=0\r\n", result.transport?.sdp)
        val request = server.takeRequest()
        assertEquals("/api/audio/voice-live/session", request.requestUrl?.encodedPath)
        val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
        val sentSdp = body["sdp"]!!.jsonPrimitive.content
        assertEquals(sdp, sentSdp)
        assertTrue(sentSdp.endsWith("\r\n"))
        val history = (body["history"] as JsonArray)[0].jsonObject
        assertEquals("input_text", (history["content"] as JsonArray)[0].jsonObject["type"]!!.jsonPrimitive.content)
    }

    @Test
    fun `voiceLiveStatus parses mode and availability`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"ok":true,"mode":"gpt-live","available":false,"reason":"no key","model":"gpt-live-1","voice":"marin"}""",
            ),
        )

        val status = client(profile = "p1").voiceLiveStatus().getOrThrow()

        assertEquals("gpt-live", status.mode)
        assertEquals("no key", status.reason)
        assertEquals("marin", status.voice)
        assertEquals("p1", server.takeRequest().requestUrl?.queryParameter("profile"))
    }

    @Test
    fun `http failure is surfaced as an auth error, not swallowed`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"detail":"Unauthorized"}"""))

        val result = client().testConnection()

        val error = result.errorOrNull()!!
        assertEquals(HermesErrorKind.AUTH, error.kind)
        assertEquals(401, error.httpStatus)
        assertTrue(error.message.contains("Unauthorized"))
    }

    @Test
    fun `malformed json is surfaced as a parse error`() = runBlocking {
        server.enqueue(MockResponse().setBody("not json"))

        val result = client().listSessions()

        assertEquals(HermesErrorKind.PARSE, result.errorOrNull()!!.kind)
    }

    @Test
    fun `token with non ascii or a newline is a protocol error, not a crash`() = runBlocking {
        // OkHttp の header() は制御文字・非 ASCII で IllegalArgumentException を投げる（P0-02）。
        for (token in listOf("tok\nこんにちは", "t\nok", "トークン")) {
            val result = HermesClient(HermesConfig(server.url("/").toString(), token)).testConnection()

            assertEquals(token, HermesErrorKind.PROTOCOL, result.errorOrNull()!!.kind)
        }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `response body is read on an IO worker, not on the caller thread`() = runBlocking {
        // P0-01: execute() だけでなく本文読込まで IO へ逃げているかを、ソースを読んだスレッドで見る。
        val payload = """{"profiles":[{"name":"io"}]}"""
        val readThread = AtomicReference<String>()
        val interceptor = Interceptor { chain ->
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(
                    object : ResponseBody() {
                        override fun contentType() = "application/json".toMediaType()

                        override fun contentLength(): Long = payload.toByteArray().size.toLong()

                        override fun source(): BufferedSource {
                            readThread.set(Thread.currentThread().name)
                            return Buffer().writeUtf8(payload)
                        }
                    },
                )
                .build()
        }
        val http = OkHttpClient.Builder().addInterceptor(interceptor).build()
        val client = HermesClient(HermesConfig("http://hermes.test/", "tok-123"), http)
        val caller = Executors
            .newSingleThreadExecutor { runnable -> Thread(runnable, "main-test-caller") }
            .asCoroutineDispatcher()

        try {
            val profiles = withContext(caller) { client.listProfiles().getOrThrow() }
            assertEquals("io", profiles.single().name)
        } finally {
            caller.close()
        }

        assertNotEquals("main-test-caller", readThread.get())
        assertTrue(
            "body was read on ${readThread.get()}",
            readThread.get().orEmpty().startsWith("DefaultDispatcher-worker"),
        )
    }

    @Test
    fun `blank arguments fail before any request`() = runBlocking {
        server.enqueue(MockResponse().setBody("{}"))

        assertEquals(HermesErrorKind.PROTOCOL, client().transcribe(ByteArray(0)).errorOrNull()!!.kind)
        assertEquals(HermesErrorKind.PROTOCOL, client().speak(" ").errorOrNull()!!.kind)
        assertEquals(HermesErrorKind.PROTOCOL, client().voiceLiveSession(" ").errorOrNull()!!.kind)
    }
}
