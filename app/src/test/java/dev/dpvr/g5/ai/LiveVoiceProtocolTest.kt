package dev.dpvr.g5.ai

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 設計 §7.5 / §9 T8: LiveVoice の純粋ロジック（`apps/desktop/src/lib/voice-live.ts` の移植）。 */
class LiveVoiceProtocolTest {
    // ── parse ──────────────────────────────────────────────────────────────────────────────

    @Test
    fun `session started carries the vendor session id`() {
        val event = parseLiveVoiceEvent("""{"type":"session.started","session":{"id":"live_1"}}""")
        assertEquals(LiveVoiceEvent.Started("live_1"), event)
    }

    @Test
    fun `transcript deltas keep speaker and ms range`() {
        val input = parseLiveVoiceEvent(
            """{"type":"session.input_transcript.delta","delta":"hello","start_ms":100,"end_ms":900}""",
        )
        assertEquals(
            LiveVoiceEvent.Transcript(LiveTranscriptFragment(LiveSpeaker.USER, "hello", 100, 900)),
            input,
        )
        val output = parseLiveVoiceEvent(
            """{"type":"session.output_transcript.delta","delta":"hi","start_ms":1000,"end_ms":1800}""",
        )
        assertEquals(
            LiveVoiceEvent.Transcript(LiveTranscriptFragment(LiveSpeaker.ASSISTANT, "hi", 1000, 1800)),
            output,
        )
    }

    @Test
    fun `delegation without id is ignored`() {
        assertEquals(
            LiveVoiceEvent.Delegation("d1"),
            parseLiveVoiceEvent("""{"type":"session.delegation.created","delegation":{"id":"d1","type":"client","target":"hermes"}}"""),
        )
        assertNull(parseLiveVoiceEvent("""{"type":"session.delegation.created","delegation":{"type":"client"}}"""))
    }

    @Test
    fun `closed and error carry reason usage and message`() {
        assertEquals(
            LiveVoiceEvent.Closed("user_closed", 12.5),
            parseLiveVoiceEvent("""{"type":"session.closed","reason":"user_closed","usage":{"seconds":12.5}}"""),
        )
        assertEquals(
            LiveVoiceEvent.Closed("", null),
            parseLiveVoiceEvent("""{"type":"session.closed"}"""),
        )
        assertEquals(
            LiveVoiceEvent.Error("boom", "server_error"),
            parseLiveVoiceEvent("""{"type":"error","error":{"message":"boom","code":"server_error"}}"""),
        )
    }

    @Test
    fun `unknown and malformed frames do not throw`() {
        assertEquals(LiveVoiceEvent.Other("session.rate_limits"), parseLiveVoiceEvent("""{"type":"session.rate_limits"}"""))
        assertNull(parseLiveVoiceEvent("not json"))
        assertNull(parseLiveVoiceEvent("""{"event_id":"x"}"""))
        assertNull(parseLiveVoiceEvent("""[]"""))
    }

    // ── chunkForCommentary ─────────────────────────────────────────────────────────────────

    @Test
    fun `commentary chunk collapses whitespace and keeps short replies whole`() {
        assertEquals(listOf("one two"), chunkForCommentary("  one \n two  "))
        assertEquals(emptyList<String>(), chunkForCommentary("   \n "))
    }

    @Test
    fun `commentary chunk splits on sentence boundaries`() {
        val chunks = chunkForCommentary("First sentence. Second sentence! Third?", limit = 20)
        assertEquals(listOf("First sentence.", "Second sentence!", "Third?"), chunks)
        assertTrue(chunks.all { it.length <= 20 })
    }

    @Test
    fun `commentary chunk hard splits a sentence over the limit`() {
        val text = "a".repeat(30)
        assertEquals(listOf("a".repeat(20), "a".repeat(10)), chunkForCommentary(text, limit = 20))
    }

    @Test
    fun `commentary chunk handles japanese without spaces`() {
        val reply = "これは長い返答です。".repeat(200) // 2000 chars, no ASCII sentence spacing
        val chunks = chunkForCommentary(reply)
        assertTrue(chunks.size >= 2)
        assertTrue(chunks.all { it.length <= LIVE_APPEND_CHAR_LIMIT })
        assertEquals(reply, chunks.joinToString(""))
    }

    @Test
    fun `commentary chunk never exceeds the vendor limit by default`() {
        val reply = (1..600).joinToString(" ") { "This is sentence number $it." }
        val chunks = chunkForCommentary(reply)
        assertTrue(chunks.all { it.length <= LIVE_APPEND_CHAR_LIMIT })
        assertEquals(reply, chunks.joinToString(" "))
    }

    // ── toLiveHistory ──────────────────────────────────────────────────────────────────────

    @Test
    fun `history is newest last and typed per role`() {
        val history = toLiveHistory(
            listOf(LiveTurn(false, "q1"), LiveTurn(true, "a1"), LiveTurn(false, "q2")),
        )
        assertEquals(listOf("user", "assistant", "user"), history.map { it.role })
        assertEquals(listOf("q1", "a1", "q2"), history.map { it.content.single().text })
        assertEquals("input_text", history.first().content.single().type)
        assertEquals("output_text", history[1].content.single().type)
        assertEquals("message", history.first().type)
    }

    @Test
    fun `history drops the oldest turns over the char budget and message cap`() {
        val long = toLiveHistory(
            listOf(LiveTurn(false, "a".repeat(1_000)), LiveTurn(true, "b".repeat(1_000)), LiveTurn(false, "c".repeat(1_000))),
            maxChars = 2_500,
        )
        assertEquals(listOf("b".repeat(1_000), "c".repeat(1_000)), long.map { it.content.single().text })

        val capped = toLiveHistory((1..30).map { LiveTurn(false, "turn $it") }, maxMessages = 24)
        assertEquals(24, capped.size)
        assertEquals("turn 30", capped.last().content.single().text)
        assertEquals("turn 7", capped.first().content.single().text)
    }

    @Test
    fun `history collapses whitespace, trims each turn and skips blanks`() {
        val history = toLiveHistory(listOf(LiveTurn(false, "  "), LiveTurn(false, " hello \n world ")))
        assertEquals(listOf("hello world"), history.map { it.content.single().text })
        assertEquals(1_200, toLiveHistory(listOf(LiveTurn(true, "x".repeat(2_000)))).single().content.single().text.length)
    }

    // ── window / delegation ────────────────────────────────────────────────────────────────

    @Test
    fun `transcript window keeps the last five minutes and caps fragments`() {
        val fragments = (0 until 100).map {
            LiveTranscriptFragment(LiveSpeaker.USER, "f$it", endMs = it * 10_000L)
        }
        val window = transcriptWindow(fragments)
        // last endMs = 990_000, floor = 690_000 → fragments 69..99
        assertEquals(31, window.size)
        assertEquals("f69", window.first().text)
        assertEquals("f99", window.last().text)
        assertEquals(emptyList<LiveTranscriptFragment>(), transcriptWindow(emptyList()))

        val capped = transcriptWindow((0 until 200).map { LiveTranscriptFragment(LiveSpeaker.USER, "c$it", endMs = it.toLong()) })
        assertEquals(80, capped.size)
    }

    @Test
    fun `delegation prompt merges speakers and uses the last user utterance`() {
        val prompt = delegationPrompt(
            listOf(
                LiveTranscriptFragment(LiveSpeaker.USER, "turn on ", endMs = 1),
                LiveTranscriptFragment(LiveSpeaker.USER, "the light", endMs = 2),
                LiveTranscriptFragment(LiveSpeaker.ASSISTANT, "OK", endMs = 3),
                LiveTranscriptFragment(LiveSpeaker.USER, "also the fan ", endMs = 4),
                LiveTranscriptFragment(LiveSpeaker.USER, "please", endMs = 5),
            ),
        )
        assertEquals("also the fan please", prompt.prompt)
        assertEquals("User: turn on the light\nVoice assistant: OK\nUser: also the fan please", prompt.context)
    }

    @Test
    fun `delegation prompt falls back to the transcript tail`() {
        val prompt = delegationPrompt(listOf(LiveTranscriptFragment(LiveSpeaker.ASSISTANT, "only assistant")))
        assertEquals("Voice assistant: only assistant", prompt.prompt)
        assertEquals(DelegationPrompt("", ""), delegationPrompt(emptyList()))
    }

    @Test
    fun `captions are trimmed to the tail when they grow`() {
        val fragments = (0 until 2_001).map { LiveTranscriptFragment(LiveSpeaker.USER, "f$it") }
        val trimmed = trimTranscript(fragments)
        assertEquals(1_500, trimmed.size)
        assertEquals("f2000", trimmed.last().text)
    }

    // ── sent events ────────────────────────────────────────────────────────────────────────

    @Test
    fun `thinking append is one line and capped at the vendor limit`() {
        val raw = thinkingAppend("d1", "think_1", "  working \n on it  ")
        val json = hermesJson.parseToJsonElement(raw!!).jsonObject
        assertEquals("session.thinking.append", json["type"]?.jsonPrimitive?.content)
        assertEquals("d1", json["delegation_id"]?.jsonPrimitive?.content)
        assertEquals("think_1", json["event_id"]?.jsonPrimitive?.content)
        assertEquals("working on it", json["content"]?.jsonPrimitive?.content)

        val long = hermesJson.parseToJsonElement(thinkingAppend(null, "think_2", "x".repeat(2_000))!!).jsonObject
        assertEquals(LIVE_APPEND_CHAR_LIMIT, long["content"]?.jsonPrimitive?.content?.length)
        assertTrue(long["delegation_id"] == null)
        assertNull(thinkingAppend(null, "think_3", "   "))
    }

    @Test
    fun `commentary append and mute events match the vendor contract`() {
        val commentary = hermesJson.parseToJsonElement(commentaryAppend("d2", "say_1", "hello")).jsonObject
        assertEquals("session.commentary.append", commentary["type"]?.jsonPrimitive?.content)
        assertEquals("hello", commentary["content"]?.jsonPrimitive?.content)

        val mute = parseObject(inputAudioMuteEvent(true, "mute_1"))
        assertEquals("session.input_audio.mute", mute["type"]?.jsonPrimitive?.content)
        assertEquals("mute_1", mute["event_id"]?.jsonPrimitive?.content)
        val unmute = parseObject(inputAudioMuteEvent(false, "unmute_1"))
        assertEquals("session.input_audio.unmute", unmute["type"]?.jsonPrimitive?.content)

        val close = parseObject(sessionCloseEvent())
        assertEquals("session.close", close["type"]?.jsonPrimitive?.content)
    }

    private fun parseObject(raw: String): JsonObject = hermesJson.parseToJsonElement(raw).jsonObject
}
