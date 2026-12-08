// SPDX-License-Identifier: Apache-2.0
package io.github.wettyserial.g5.wifi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class P2pRetryPolicyTest {

    @Test
    fun firstAttemptIsNotDelayed() {
        // 最初の connect は方針に通していない（実機で通っている経路を変えない）
        assertEquals(0, P2pRetryPolicy().streak)
    }

    @Test
    fun errorAndBusyAreRetryable() {
        val p = P2pRetryPolicy()
        assertTrue(p.isRetryable(0))
        assertTrue(p.isRetryable(2))
        assertFalse(p.isRetryable(1))
    }

    @Test
    fun otherReasonsKeepTheOldTimeout() {
        val p = P2pRetryPolicy()
        assertNull(p.onFailure(1)) // P2P_UNSUPPORTED などは従来の 25 秒タイムアウトに任せる
        assertEquals(0, p.streak)
    }

    @Test
    fun backsOffTwiceThenResetsTheLink() {
        val p = P2pRetryPolicy(fullResetAfter = 3)
        assertEquals(P2pRetryPolicy.Step.BACKOFF, p.onFailure(0))
        assertEquals(P2pRetryPolicy.Step.BACKOFF, p.onFailure(2))
        assertEquals(P2pRetryPolicy.Step.FULL_RESET, p.onFailure(0))
        assertEquals(3, p.streak)
    }

    @Test
    fun successClearsTheStreak() {
        val p = P2pRetryPolicy(fullResetAfter = 2)
        p.onFailure(0)
        p.onConnected()
        assertEquals(0, p.streak)
        assertEquals(P2pRetryPolicy.Step.BACKOFF, p.onFailure(0))
    }

    @Test(expected = IllegalArgumentException::class)
    fun zeroFullResetIsRejected() {
        // 0 だと streak % 0 で ArithmeticException になるので、生成時に落とす
        P2pRetryPolicy(fullResetAfter = 0)
    }

    @Test
    fun backoffIsThreeSeconds() {
        assertEquals(3_000L, P2pRetryPolicy.BACKOFF_MS)
    }
}
