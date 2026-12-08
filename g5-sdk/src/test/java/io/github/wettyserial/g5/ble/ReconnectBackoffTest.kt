// SPDX-License-Identifier: Apache-2.0
package io.github.wettyserial.g5.ble

import org.junit.Assert.assertEquals
import org.junit.Test

/** 切断後の再接続は指数バックオフ（2→5→15→30→60 秒）。弱電界で接続嵐にしない。 */
class ReconnectBackoffTest {
    @Test
    fun backoffStepsUpAndCapsAtSixtySeconds() {
        assertEquals(2_000L, reconnectDelayMs(0))
        assertEquals(5_000L, reconnectDelayMs(1))
        assertEquals(15_000L, reconnectDelayMs(2))
        assertEquals(30_000L, reconnectDelayMs(3))
        assertEquals(60_000L, reconnectDelayMs(4))
        assertEquals(60_000L, reconnectDelayMs(5))
        assertEquals(60_000L, reconnectDelayMs(99))
    }

    @Test
    fun negativeAttemptUsesFirstStep() {
        assertEquals(2_000L, reconnectDelayMs(-1))
    }
}
