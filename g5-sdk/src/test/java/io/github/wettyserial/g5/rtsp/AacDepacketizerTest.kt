// SPDX-License-Identifier: Apache-2.0
package io.github.wettyserial.g5.rtsp

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AacDepacketizerTest {

    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    @Test
    fun singleAccessUnit() {
        // AU-headers-length=16bit, AU header: size=4 << 3 = 0x0020, payload 4B
        val payload = bytes(0x00, 0x10, 0x00, 0x20, 0xDE, 0xAD, 0xBE, 0xEF)
        val frames = AacDepacketizer.depacketize(payload)
        assertEquals(1, frames.size)
        assertArrayEquals(bytes(0xDE, 0xAD, 0xBE, 0xEF), frames[0])
    }

    @Test
    fun multipleAccessUnitsInOnePacket() {
        // headers-length=32bit, AU1 size=3 (0x0018), AU2 size=2 (0x0010)
        val payload = bytes(
            0x00, 0x20,
            0x00, 0x18, 0x00, 0x10,
            0x11, 0x22, 0x33, 0x44, 0x55,
        )
        val frames = AacDepacketizer.depacketize(payload)
        assertEquals(2, frames.size)
        assertArrayEquals(bytes(0x11, 0x22, 0x33), frames[0])
        assertArrayEquals(bytes(0x44, 0x55), frames[1])
    }

    @Test
    fun sizeLargerThanOneByteHeader() {
        // size=300 → 300 << 3 = 0x0960（13bit に収まる）
        val payload = ByteArray(2 + 2 + 300)
        payload[0] = 0x00; payload[1] = 0x10
        payload[2] = 0x09; payload[3] = 0x60
        for (i in 0 until 300) payload[4 + i] = (i and 0xFF).toByte()
        val frames = AacDepacketizer.depacketize(payload)
        assertEquals(1, frames.size)
        assertEquals(300, frames[0].size)
        assertEquals(0, frames[0][0].toInt())
        assertEquals(299 and 0xFF, frames[0][299].toInt() and 0xFF)
    }

    @Test
    fun truncatedPayloadKeepsOnlyCompleteUnits() {
        val payload = bytes(0x00, 0x20, 0x00, 0x18, 0x00, 0x10, 0x11, 0x22, 0x33, 0x44)
        val frames = AacDepacketizer.depacketize(payload)
        assertEquals(1, frames.size)
        assertArrayEquals(bytes(0x11, 0x22, 0x33), frames[0])
    }

    @Test
    fun invalidOrEmptyPayloadIsIgnored() {
        assertTrue(AacDepacketizer.depacketize(ByteArray(0)).isEmpty())
        assertTrue(AacDepacketizer.depacketize(bytes(0x00, 0x10)).isEmpty())
        // ヘッダ長がペイロードより長い
        assertTrue(AacDepacketizer.depacketize(bytes(0x00, 0x20, 0x00, 0x18)).isEmpty())
    }

    @Test
    fun zeroHeaderLengthTreatsPayloadAsSingleFrame() {
        val frames = AacDepacketizer.depacketize(bytes(0x00, 0x00, 0x01, 0x02))
        assertEquals(1, frames.size)
        assertArrayEquals(bytes(0x01, 0x02), frames[0])
    }
}
