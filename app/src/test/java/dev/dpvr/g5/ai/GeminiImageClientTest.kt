package dev.dpvr.g5.ai

import java.util.Base64
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class GeminiImageClientTest {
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
        apiKey: String = "secret-test-key-999",
        model: String = "gemini-nano-banana-2.1",
    ) = GeminiImageClient(
        apiKey = apiKey,
        model = model,
        baseUrl = server.url("/").toString(),
    )

    @Test
    fun `request includes model path, api key header, inline_data, and responseModalities`() = runBlocking {
        val inputBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 1, 2, 3)
        val outputBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 9, 8, 7)
        val encodedOut = Base64.getEncoder().encodeToString(outputBytes)

        server.enqueue(
            MockResponse().setBody(
                """
                {
                  "candidates": [
                    {
                      "content": {
                        "parts": [
                          { "text": "Here is the anime version." },
                          { "inlineData": { "mimeType": "image/png", "data": "$encodedOut" } }
                        ]
                      },
                      "finishReason": "STOP"
                    }
                  ]
                }
                """.trimIndent(),
            ),
        )

        val result = client(model = "gemini-3.1-flash-image").transformImage(
            imageBytes = inputBytes,
            mimeType = "image/jpeg",
            prompt = "Transform to anime",
        )

        assertTrue(result is GeminiImageResult.Success)
        val ok = result as GeminiImageResult.Success
        assertEquals("image/png", ok.mimeType)
        assertArrayEquals(outputBytes, ok.imageBytes)

        val req = server.takeRequest()
        assertEquals("POST", req.method)
        assertEquals("/v1beta/models/gemini-3.1-flash-image:generateContent", req.requestUrl?.encodedPath)
        assertEquals("secret-test-key-999", req.getHeader("x-goog-api-key"))

        val body = Json.parseToJsonElement(req.body.readUtf8()).jsonObject
        val modalities = body["generationConfig"]!!.jsonObject["responseModalities"]!!.jsonArray
            .map { it.jsonPrimitive.content }
        assertEquals(listOf("TEXT", "IMAGE"), modalities)

        val parts = body["contents"]!!.jsonArray[0].jsonObject["parts"]!!.jsonArray
        assertEquals(2, parts.size)
        assertEquals("Transform to anime", parts[0].jsonObject["text"]!!.jsonPrimitive.content)
        val inlineData = parts[1].jsonObject["inline_data"]!!.jsonObject
        assertEquals("image/jpeg", inlineData["mime_type"]!!.jsonPrimitive.content)
        assertEquals(Base64.getEncoder().encodeToString(inputBytes), inlineData["data"]!!.jsonPrimitive.content)
    }

    @Test
    fun `parses snake_case inline_data response as fallback`() = runBlocking {
        val outputBytes = byteArrayOf(1, 2, 3, 4)
        val encodedOut = Base64.getEncoder().encodeToString(outputBytes)
        server.enqueue(
            MockResponse().setBody(
                """{"candidates":[{"content":{"parts":[{"inline_data":{"mime_type":"image/jpeg","data":"$encodedOut"}}]}}]}""",
            ),
        )

        val result = client().transformImage(byteArrayOf(5, 6), "image/jpeg", "sketch")

        assertTrue(result is GeminiImageResult.Success)
        val ok = result as GeminiImageResult.Success
        assertEquals("image/jpeg", ok.mimeType)
        assertArrayEquals(outputBytes, ok.imageBytes)
    }

    @Test
    fun `blank api key returns ApiKeyMissing without making HTTP request`() = runBlocking {
        val result = client(apiKey = "   ").transformImage(byteArrayOf(1, 2, 3), "image/jpeg", "anime")

        assertEquals(GeminiImageResult.Error.ApiKeyMissing, result)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `text only response returns NoImageReturned`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"candidates":[{"content":{"parts":[{"text":"Unable to generate image."}]},"finishReason":"STOP"}]}""",
            ),
        )

        val result = client().transformImage(byteArrayOf(1, 2, 3), "image/jpeg", "anime")

        assertEquals(GeminiImageResult.Error.NoImageReturned, result)
    }

    @Test
    fun `http 429 returns QuotaExceeded`() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(429)
                .setBody("""{"error":{"code":429,"message":"Quota exceeded","status":"RESOURCE_EXHAUSTED"}}"""),
        )

        val result = client().transformImage(byteArrayOf(1, 2, 3), "image/jpeg", "anime")

        assertTrue(result is GeminiImageResult.Error.QuotaExceeded)
        val err = result as GeminiImageResult.Error.QuotaExceeded
        assertEquals(429, err.httpStatus)
        assertEquals("Quota exceeded", err.message)
    }

    @Test
    fun `http 403 returns HttpError and redacts leaked api key`() = runBlocking {
        val secret = "AIzaSy-secret-should-never-leak"
        server.enqueue(
            MockResponse()
                .setResponseCode(403)
                .setBody("""{"error":{"code":403,"message":"Invalid key: $secret","status":"PERMISSION_DENIED"}}"""),
        )

        val result = client(apiKey = secret).transformImage(byteArrayOf(1, 2, 3), "image/jpeg", "anime")

        assertTrue(result is GeminiImageResult.Error.HttpError)
        val err = result as GeminiImageResult.Error.HttpError
        assertEquals(403, err.httpStatus)
        assertFalse(err.message.contains(secret))
    }

    @Test
    fun `malformed json returns ParseError`() = runBlocking {
        server.enqueue(MockResponse().setBody("not-json"))

        val result = client().transformImage(byteArrayOf(1, 2, 3), "image/jpeg", "anime")

        assertTrue(result is GeminiImageResult.Error.ParseError)
    }

    @Test
    fun `client toString and invalid header error never expose api key`() = runBlocking {
        val secret = "AIzaSy-secret-日本語-key"
        val c = client(apiKey = secret)

        assertFalse(c.toString().contains(secret))

        val result = c.transformImage(byteArrayOf(1, 2, 3), "image/jpeg", "anime")
        assertTrue(result is GeminiImageResult.Error.InvalidInput)
        assertFalse((result as GeminiImageResult.Error.InvalidInput).message.contains(secret))
        assertEquals(0, server.requestCount)
    }
}
