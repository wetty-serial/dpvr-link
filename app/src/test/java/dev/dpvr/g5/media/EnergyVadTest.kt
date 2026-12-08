package dev.dpvr.g5.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EnergyVadTest {
    private val rate = 16000
    private val frame = ShortArray(rate / 50) // 20 ms
    private val silence = ShortArray(rate / 50)
    private val speech = ShortArray(rate / 50) { 2_000 }

    @Test
    fun silenceNeverStarts() {
        val vad = EnergyVad()
        repeat(100) { assertEquals(EnergyVad.Signal.SILENCE, vad.feed(silence)) }
        assertFalse(vad.started)
    }

    @Test
    fun speechStartsAndOnePointTwoSecondsSilenceStops() {
        val vad = EnergyVad()
        assertEquals(EnergyVad.Signal.START, vad.feed(speech))
        assertTrue(vad.started)
        // 20 ms × 59 = 1180 ms: まだ継続
        repeat(59) { assertEquals(EnergyVad.Signal.SPEECH, vad.feed(silence)) }
        // 60 個目で 1200 ms に達して停止
        assertEquals(EnergyVad.Signal.STOP, vad.feed(silence))
    }

    @Test
    fun voiceDuringSilenceKeepsSessionAlive() {
        val vad = EnergyVad()
        assertEquals(EnergyVad.Signal.START, vad.feed(speech))
        repeat(30) { assertEquals(EnergyVad.Signal.SPEECH, vad.feed(silence)) } // 600 ms 無音
        assertEquals(EnergyVad.Signal.SPEECH, vad.feed(speech))                    // 発話で延命
        repeat(59) { assertEquals(EnergyVad.Signal.SPEECH, vad.feed(silence)) } // 1180 ms
        assertEquals(EnergyVad.Signal.STOP, vad.feed(silence))
    }

    @Test
    fun maxDurationStopsLongMonologue() {
        val vad = EnergyVad()
        assertEquals(EnergyVad.Signal.START, vad.feed(speech))
        var last = EnergyVad.Signal.SPEECH
        repeat(1_498) { last = vad.feed(speech) }
        assertEquals(EnergyVad.Signal.SPEECH, last)
        assertEquals(EnergyVad.Signal.STOP, vad.feed(speech)) // 30 s
    }

    @Test
    fun silenceTimesOutAfterMaxDuration() {
        val vad = EnergyVad()
        var last = EnergyVad.Signal.SILENCE
        repeat(1_499) { last = vad.feed(silence) }
        assertEquals(EnergyVad.Signal.SILENCE, last)
        assertEquals(EnergyVad.Signal.STOP, vad.feed(silence))
        assertFalse(vad.started)
    }

    @Test
    fun thresholdIgnoresQuietAudio() {
        val vad = EnergyVad(rmsThreshold = 1_000.0)
        repeat(10) { assertEquals(EnergyVad.Signal.SILENCE, vad.feed(frame)) }
        assertFalse(vad.started)
    }

    @Test
    fun resetForgetsSpeech() {
        val vad = EnergyVad()
        vad.feed(speech)
        vad.reset()
        assertFalse(vad.started)
        assertEquals(EnergyVad.Signal.SILENCE, vad.feed(silence))
        assertEquals(EnergyVad.Signal.START, vad.feed(speech))
    }
}
