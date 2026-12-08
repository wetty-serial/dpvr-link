// SPDX-License-Identifier: Apache-2.0
package io.github.wettyserial.g5.state

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** ポーリングは「画面が 1 つ以上」かつ「アプリ全体が前面」のときだけ（裏に回したら止まる）。 */
class PollingGateTest {
    @Test
    fun pollsOnlyWhileAppIsForeground() {
        assertTrue(shouldPoll(activeScreens = 1, appForeground = true))
        assertTrue(shouldPoll(activeScreens = 2, appForeground = true))
        assertFalse("画面を開いたまま裏に回したら止める", shouldPoll(activeScreens = 1, appForeground = false))
        assertFalse(shouldPoll(activeScreens = 0, appForeground = true))
        assertFalse(shouldPoll(activeScreens = 0, appForeground = false))
    }
}
