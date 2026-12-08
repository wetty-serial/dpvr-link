// SPDX-License-Identifier: Apache-2.0
package io.github.wettyserial.g5.wifi

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 終了状態では WifiLock / WakeLock / P2P / 遅延再接続を保持しないこと。 */
class WifiSessionStateTest {

    @Test
    fun onlyRunningHoldsResources() {
        assertFalse(WifiSessionPhase.IDLE.holdsResources())
        assertTrue(WifiSessionPhase.RUNNING.holdsResources())
        assertFalse(WifiSessionPhase.FINISHED.holdsResources())
    }

    @Test
    fun everyPhaseFinishesWithoutHoldingResources() {
        // 成功・失敗・stop()・プレビュー停止のどれも FINISH に落ちる → 終了状態で lock 保持 false
        for (phase in WifiSessionPhase.entries) {
            val finished = phase.next(WifiSessionEvent.FINISH)
            assertFalse("$phase -> FINISH でリソースを残している", finished.holdsResources())
        }
    }

    @Test
    fun restartGoesBackToRunning() {
        assertTrue(WifiSessionPhase.FINISHED.next(WifiSessionEvent.START).holdsResources())
    }
}
