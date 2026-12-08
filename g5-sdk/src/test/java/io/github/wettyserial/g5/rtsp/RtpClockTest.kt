// SPDX-License-Identifier: Apache-2.0
package io.github.wettyserial.g5.rtsp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RtpClockTest {

    @Test
    fun firstPacketIsZeroAndRateConverts() {
        val c = RtpClock(90_000)
        assertEquals(0L, c.micros(1_000))
        assertEquals(1_000_000L, c.micros(91_000))
        assertEquals(2_000_000L, c.micros(181_000))
    }

    @Test
    fun audioClockUses16k() {
        val c = RtpClock(16_000)
        assertEquals(0L, c.micros(123_456))
        assertEquals(1_000_000L, c.micros(139_456))
        // 16kHz の 1 フレーム = 1024 サンプル = 64ms（基準 + 1 秒 + 64ms）
        assertEquals(2_064_000L, c.micros(156_480))
    }

    @Test
    fun monotonicAcross32BitWrap() {
        val c = RtpClock(90_000)
        // 基準を wrap 直前に置く
        val base = 0xFFFF_FF00L
        assertEquals(0L, c.micros(base))
        // 0x100 ticks で 1 周し、0x0000_0100 になる（差分 0x200 = 512 tick）
        assertEquals(5_688L, c.micros(0x0000_0100L)) // 512 * 1e6 / 90000 = 5688
        assertEquals(10_800L, c.micros(0x0000_02CCL)) // 972 * 1e6 / 90000 = 10800
        var prev = -1L
        for (d in 0 until 400 step 7) {
            val ts = (base + d) and RtpClock.MASK
            val us = c.micros(ts)
            assertTrue("pts must not go backwards at d=$d", us >= prev)
            prev = us
        }
    }

    @Test
    fun backwardsOrDuplicateTimestampKeepsLastValue() {
        val c = RtpClock(90_000)
        c.micros(1_000_000)
        val twoSec = c.micros(1_180_000)
        assertEquals(2_000_000L, twoSec)
        assertEquals(twoSec, c.micros(1_180_000)) // 重複
        assertEquals(twoSec, c.micros(1_100_000)) // 逆行
        assertEquals(3_000_000L, c.micros(1_270_000))
    }

    /**
     * 初回基準より小さいタイムスタンプが 1 件来ても 13.3 時間跳ねない（旧実装は `(ts - base) & 0xFFFFFFFF`
     * で約 4.7e10 µs になり、以後の単調ガードで永久凍結していた）。
     */
    @Test
    fun singleBackwardsTimestampNeitherJumpsNorFreezes() {
        val c = RtpClock(90_000)
        assertEquals(0L, c.micros(5_000_000))
        assertEquals(1_000_000L, c.micros(5_090_000))
        assertEquals(1_000_000L, c.micros(100_000)) // 逆行（古いパケット）は捨てる
        assertEquals(2_000_000L, c.micros(5_180_000)) // 凍結しない
    }

    @Test
    fun secondFullWrapKeepsCounting() {
        val c = RtpClock(90_000)
        assertEquals(0L, c.micros(0xFFFF_0000L))
        // 0x10000 tick 進んで 32bit が 0 に戻る（= 2 周目の始まり）
        assertEquals(65_536L * 1_000_000L / 90_000L, c.micros(0L))
        // さらに進んでも単調
        assertTrue(c.micros(0x1_0000L) > 65_536L * 1_000_000L / 90_000L)
    }

    @Test
    fun resetStartsFromNextTimestamp() {
        val c = RtpClock(16_000)
        c.micros(5_000)
        c.reset()
        assertEquals(0L, c.micros(100_000))
        assertEquals(1_000_000L, c.micros(116_000))
    }
}
