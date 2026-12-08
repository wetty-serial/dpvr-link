package dev.dpvr.g5.ai

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceTurnTest {
    private val wav = byteArrayOf(1, 2, 3, 4)

    private class FakePlayer(private val autoComplete: Boolean = true) : VoicePlayer {
        val played = mutableListOf<VoiceAudio>()
        var stopCalls = 0
        override var isPlaying: Boolean = false
            private set

        override fun play(audio: VoiceAudio, onDone: () -> Unit) {
            played += audio
            isPlaying = true
            if (autoComplete) {
                isPlaying = false
                onDone()
            }
        }

        override fun stop() {
            stopCalls++
            isPlaying = false
        }
    }

    private class DeferredCapture(private val audio: ByteArray) : VoiceCapture {
        var stopCalls = 0
        private val ready = CompletableDeferred<ByteArray?>()

        override suspend fun capture(): ByteArray? = ready.await()

        override fun stop() {
            stopCalls++
            ready.complete(audio)
        }
    }

    private class RecordingChat : VoiceChat {
        val prompts = mutableListOf<String>()
        val deltas = mutableListOf<String>()

        override suspend fun submit(text: String, onDelta: (String) -> Unit): String {
            prompts += text
            onDelta("や")
            onDelta("あ")
            deltas += "やあ"
            return "やあ"
        }
    }

    private fun CoroutineScope.turn(
        capture: VoiceCapture = VoiceCapture { wav },
        transcriber: VoiceTranscriber = VoiceTranscriber { "こんにちは" },
        chat: VoiceChat = RecordingChat(),
        synthesizer: VoiceSynthesizer = VoiceSynthesizer { VoiceAudio(byteArrayOf(9), "audio/mpeg") },
        player: FakePlayer = FakePlayer(),
    ) = VoiceTurn(this, capture, transcriber, chat, synthesizer, player)

    @Test
    fun turnWithSpeechRunsTranscribeThinkSpeakThenIdle() = runTest {
        val states = mutableListOf<VoiceTurnState>()
        val player = FakePlayer()
        val chat = RecordingChat()
        val turn = backgroundScope.turn(chat = chat, player = player)
        val collector = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            turn.state.collect { states += it }
        }

        turn.invoke()
        runCurrent()

        assertEquals(VoiceTurnState.Listening, states[1])
        assertTrue(states.contains(VoiceTurnState.Transcribing))
        assertTrue(states.contains(VoiceTurnState.Thinking("や")))
        assertTrue(states.contains(VoiceTurnState.Thinking("やあ")))
        assertTrue(states.contains(VoiceTurnState.Speaking))
        assertEquals(VoiceTurnState.Idle, states.last())
        assertEquals(listOf("こんにちは"), chat.prompts)
        assertEquals(1, player.played.size)
        collector.cancel()
    }

    @Test
    fun emptyTranscriptEndsTurnWithoutChat() = runTest {
        val chat = RecordingChat()
        var transcribed = 0
        val turn = backgroundScope.turn(
            transcriber = { transcribed++; "   " },
            chat = chat,
        )

        turn.invoke()
        runCurrent()

        assertEquals(1, transcribed)
        assertTrue(chat.prompts.isEmpty())
        assertEquals(VoiceTurnState.Idle, turn.state.value)
    }

    @Test
    fun wakeWordAudioStartsTurnWithoutCapture() = runTest {
        val chat = RecordingChat()
        var captures = 0
        val turn = backgroundScope.turn(
            capture = { captures++; wav },
            chat = chat,
        )

        turn.onWakeStarted()
        assertEquals(VoiceTurnState.Listening, turn.state.value)
        turn.onWakeAudio(wav)
        runCurrent()

        assertEquals(0, captures)
        assertEquals(listOf("こんにちは"), chat.prompts)
        assertEquals(VoiceTurnState.Idle, turn.state.value)
    }

    @Test
    fun `wake word without audio gives up after the timeout`() = runTest {
        var captures = 0
        val turn = backgroundScope.turn(capture = { captures++; wav })

        turn.onWakeStarted()
        assertEquals(VoiceTurnState.Listening, turn.state.value)

        advanceTimeBy(VoiceTurn.WAKE_TIMEOUT_MS + 1_000)
        runCurrent()

        assertEquals(VoiceTurnState.Idle, turn.state.value)
        // 遅れて届いた 0x99 ではターンを始めない（マイクも開かない）。
        turn.onWakeAudio(wav)
        runCurrent()
        assertEquals(0, captures)
        assertEquals(VoiceTurnState.Idle, turn.state.value)
    }

    @Test
    fun `cancel stops an in-flight capture`() = runTest {
        val capture = DeferredCapture(wav)
        val turn = backgroundScope.turn(capture = capture)

        turn.invoke()
        runCurrent()
        assertEquals(VoiceTurnState.Listening, turn.state.value)

        turn.cancel()
        runCurrent()

        assertEquals(1, capture.stopCalls)
        assertEquals(VoiceTurnState.Idle, turn.state.value)
    }

    @Test
    fun wakeDiscardStopsWithoutTranscribing() = runTest {
        var transcribed = 0
        val turn = backgroundScope.turn(transcriber = { transcribed++; "x" })

        turn.onWakeStarted()
        turn.cancel()
        turn.onWakeAudio(wav)
        runCurrent()

        assertEquals(0, transcribed)
        assertEquals(VoiceTurnState.Idle, turn.state.value)
    }

    @Test
    fun manualStopFinishesCaptureAndSends() = runTest {
        val capture = DeferredCapture(wav)
        val chat = RecordingChat()
        val turn = backgroundScope.turn(capture = capture, chat = chat)

        turn.invoke()
        runCurrent()
        assertEquals(VoiceTurnState.Listening, turn.state.value)

        turn.stop()
        runCurrent()

        assertEquals(1, capture.stopCalls)
        assertEquals(listOf("こんにちは"), chat.prompts)
    }

    @Test
    fun stopPlaybackWhileSpeakingReturnsToIdle() = runTest {
        val player = FakePlayer(autoComplete = false)
        val turn = backgroundScope.turn(player = player)

        turn.invoke()
        runCurrent()
        assertEquals(VoiceTurnState.Speaking, turn.state.value)

        turn.stopPlayback()
        assertEquals(1, player.stopCalls)
        assertEquals(VoiceTurnState.Idle, turn.state.value)
    }

    @Test
    fun transcriberFailureShowsError() = runTest {
        val turn = backgroundScope.turn(transcriber = { throw IllegalStateException("boom") })

        turn.invoke()
        runCurrent()

        assertTrue(turn.state.value is VoiceTurnState.Error)
    }

    @Test
    fun toggleWhileSpeakingStopsPlayback() = runTest {
        val player = FakePlayer(autoComplete = false)
        val turn = backgroundScope.turn(player = player)

        turn.invoke()
        runCurrent()
        turn.toggle()

        assertEquals(1, player.stopCalls)
        assertEquals(VoiceTurnState.Idle, turn.state.value)
    }

    @Test
    fun invokeWhileActiveIsIgnored() = runTest {
        val player = FakePlayer(autoComplete = false)
        val turn = backgroundScope.turn(player = player)

        turn.invoke()
        runCurrent()
        assertEquals(VoiceTurnState.Speaking, turn.state.value)
        turn.invoke()

        assertEquals(0, player.stopCalls)
        assertEquals(VoiceTurnState.Speaking, turn.state.value)
    }
}
