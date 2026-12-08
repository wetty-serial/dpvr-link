package dev.dpvr.g5.stream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveRecoveryPolicyTest {

    @Test
    fun threeAttemptsThenGiveUp() {
        val p = LiveRecoveryPolicy(maxAttempts = 3, delayMs = 2_000)
        assertFalse(p.active)
        assertFalse(p.exhausted)
        assertEquals(2_000L, p.nextDelay())
        assertTrue(p.active)
        assertEquals(2_000L, p.nextDelay())
        assertEquals(2_000L, p.nextDelay())
        assertTrue(p.exhausted)
        assertNull(p.nextDelay())
        assertEquals(3, p.attempts)
    }

    @Test
    fun resetMakesItUsableAgain() {
        val p = LiveRecoveryPolicy(maxAttempts = 3, delayMs = 2_000)
        repeat(3) { p.nextDelay() }
        assertTrue(p.exhausted)
        p.reset()
        assertFalse(p.exhausted)
        assertEquals(0, p.attempts)
        assertEquals(2_000L, p.nextDelay())
    }

    @Test
    fun defaultIsThreeAttemptsEveryTwoSeconds() {
        val p = LiveRecoveryPolicy()
        repeat(3) { assertEquals(2_000L, p.nextDelay()) }
        assertNull(p.nextDelay())
    }
}
