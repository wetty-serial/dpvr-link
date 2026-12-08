// SPDX-License-Identifier: Apache-2.0
package io.github.wettyserial.g5.wifi

import org.junit.Assert.assertEquals
import org.junit.Test

class TransferProgressTest {

    @Test
    fun fractionForKnownSize() {
        assertEquals(0f, progressFraction(0, 1000), 0.0001f)
        assertEquals(0.25f, progressFraction(250, 1000), 0.0001f)
        assertEquals(1f, progressFraction(1000, 1000), 0.0001f)
    }

    @Test
    fun fractionClampsAndHandlesUnknownSize() {
        assertEquals(0f, progressFraction(10, 0), 0.0001f)
        assertEquals(0f, progressFraction(10, -1), 0.0001f)
        assertEquals(1f, progressFraction(2000, 1000), 0.0001f)
    }

    @Test
    fun speedFromInterval() {
        assertEquals(0L, bytesPerSecond(100, 100, 0))
        assertEquals(1024L, bytesPerSecond(2048, 1024, 1000))
        assertEquals(500L, bytesPerSecond(500, 0, 1000))
    }

    @Test
    fun speedIgnoresBackwardsBytes() {
        assertEquals(0L, bytesPerSecond(10, 20, 1000))
    }
}
