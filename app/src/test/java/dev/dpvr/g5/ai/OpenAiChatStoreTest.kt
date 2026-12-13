package dev.dpvr.g5.ai

import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenAiChatStoreTest {
    @Test
    fun parseSseLine_readsDeltaAndDone() {
        assertEquals(SseEvent.Delta("こん"), parseSseLine("""data: {"choices":[{"delta":{"content":"こん"}}]}"""))
        assertEquals(SseEvent.Done, parseSseLine("data: [DONE]"))
        assertNull(parseSseLine(": keep-alive"))
        assertNull(parseSseLine("""data: {"choices":[{"delta":{"role":"assistant"}}]}"""))
    }

    @Test
    fun buildChatRequest_putsImagesAsDataUrl() {
        val json = buildChatRequest(
            OpenAiConfig("https://x/v1", "", "m"),
            listOf(ChatMessage(1, ChatRole.USER, "見て", image = byteArrayOf(1, 2))),
        )
        assertTrue(json.contains("\"model\":\"m\""))
        assertTrue(json.contains("data:image/jpeg;base64,AQI="))
        assertTrue(json.contains("\"role\":\"system\""))
    }

    @Test
    fun turn_isSavedAndResumable() = runBlocking {
        val dir = Files.createTempDirectory("chats").toFile()
        val client = OpenAiClient(OpenAiConfig("https://x/v1", "", "m")) { msgs, onDelta ->
            onDelta("やあ")
            Result.success("やあ（${msgs.size}）")
        }
        val scope = CoroutineScope(SupervisorJob())
        val store = OpenAiChatStore(client, dir, scope) { null }
        assertEquals("やあ（1）", store.submitVoice("こんにちは") {})
        val id = store.state.value.storedId!!
        val history = store.loadHistory()!!
        assertEquals(1, history.size)
        assertEquals(id, history[0].id)
        assertEquals("こんにちは", history[0].title)

        val again = OpenAiChatStore(client, dir, scope) { null }
        again.resume(id, "")
        assertEquals(listOf("こんにちは", "やあ"), again.state.value.messages.map { it.text })
    }

    @Test
    fun failure_setsErrorAndDropsEmptyReply() = runBlocking {
        val client = OpenAiClient(OpenAiConfig("https://x/v1", "", "m")) { _, _ ->
            Result.failure(IllegalStateException("HTTP 401: bad key"))
        }
        val store = OpenAiChatStore(client, Files.createTempDirectory("c").toFile(), CoroutineScope(SupervisorJob())) { null }
        assertNull(store.submitVoice("a") {})
        assertEquals("HTTP 401: bad key", store.state.value.error)
        assertEquals(1, store.state.value.messages.size)
    }
}
