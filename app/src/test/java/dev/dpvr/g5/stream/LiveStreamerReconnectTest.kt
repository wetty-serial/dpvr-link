package dev.dpvr.g5.stream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [LiveStreamer] の自動再接続待ち時間と継続可否。 */
class LiveStreamerReconnectTest {

    @Test
    fun backoffDelaysUpToFiveAttempts() {
        assertEquals(2_000L, streamReconnectDelayMs(1))
        assertEquals(4_000L, streamReconnectDelayMs(2))
        assertEquals(8_000L, streamReconnectDelayMs(3))
        assertEquals(16_000L, streamReconnectDelayMs(4))
        assertEquals(30_000L, streamReconnectDelayMs(5))
    }

    @Test
    fun stopsAfterMaxAttempts() {
        assertTrue(shouldReconnectStream(1))
        assertTrue(shouldReconnectStream(5))
        assertFalse(shouldReconnectStream(6))
        assertFalse(shouldReconnectStream(0))
        assertNull(streamReconnectDelayMs(6))
        assertNull(streamReconnectDelayMs(0))
    }
}
