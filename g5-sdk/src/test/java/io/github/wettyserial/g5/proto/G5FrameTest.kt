// SPDX-License-Identifier: Apache-2.0
package io.github.wettyserial.g5.proto

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class G5FrameTest {

    @Test
    fun encodeWritesHeaderLengthCmdAndCrc() {
        assertArrayEquals(
            byteArrayOf(0xAB.toByte(), 0x55, 0x00, 0x02, 0x17, 0x17),
            G5Frame.encode(0x17),
        )
        assertArrayEquals(
            byteArrayOf(0xAB.toByte(), 0x55, 0x00, 0x03, 0x22, 0x30, 0x52),
            G5Frame.encode(0x22, byteArrayOf(0x30)),
        )
    }

    @Test
    fun encodeDecodeRoundTrip() {
        val cases = listOf(
            0x17 to ByteArray(0),
            0x22 to byteArrayOf(0x30),
            0x45 to byteArrayOf(1, 2, 3),
            0x55 to ByteArray(32) { (it * 7).toByte() },
            0xFF to ByteArray(255) { 0xFF.toByte() },
        )
        for ((cmd, data) in cases) {
            val encoded = G5Frame.encode(cmd, data)
            val decoded = G5Frame.decode(encoded)
            assertEquals("cmd for $cmd", cmd, decoded?.first)
            assertArrayEquals("data for $cmd", data, decoded?.second)
        }
    }

    @Test
    fun decodeAcceptsResponseHeader() {
        val bytes = G5Frame.encode(0x40, byteArrayOf(0x55, 0x00))
        bytes[0] = 0xAC.toByte()
        val decoded = G5Frame.decode(bytes)
        assertEquals(0x40, decoded?.first)
        assertArrayEquals(byteArrayOf(0x55, 0x00), decoded?.second)
    }

    @Test
    fun decodeRejectsMalformedFrames() {
        assertNull(G5Frame.decode(null))
        assertNull(G5Frame.decode(ByteArray(0)))
        assertNull(G5Frame.decode(byteArrayOf(0xAB.toByte(), 0x55, 0x00, 0x02, 0x17)))
        assertNull(G5Frame.decode(byteArrayOf(0x00, 0x55, 0x00, 0x02, 0x17, 0x17)))

        val wrongCrc = G5Frame.encode(0x17, byteArrayOf(0x01))
        wrongCrc[wrongCrc.lastIndex] = (wrongCrc.last().toInt() xor 0xFF).toByte()
        assertNull(G5Frame.decode(wrongCrc))
    }

    @Test
    fun decodeAllSplitsConcatenatedFrames() {
        val a = G5Frame.encode(0x45, byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9))
        val b = G5Frame.encode(0x42, byteArrayOf(0x00, 0x0A))
        val c = G5Frame.encode(0x55, byteArrayOf(1, 3, 6, 1, 3, 5, 2))

        val frames = G5Frame.decodeAll(a + b + c)

        assertEquals(3, frames.size)
        assertEquals(0x45, frames[0].cmd)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9), frames[0].data)
        assertEquals(0x42, frames[1].cmd)
        assertArrayEquals(byteArrayOf(0x00, 0x0A), frames[1].data)
        assertEquals(0x55, frames[2].cmd)
        assertArrayEquals(byteArrayOf(1, 3, 6, 1, 3, 5, 2), frames[2].data)
    }

    @Test
    fun decodeAllSkipsGarbageAndDropsTruncatedTail() {
        val frame = G5Frame.encode(0x17, byteArrayOf(0x33, 0x33, 0x00))
        val withGarbage = byteArrayOf(0x00, 0x11) + frame + byteArrayOf(0xAC.toByte(), 0x55, 0x00)
        val frames = G5Frame.decodeAll(withGarbage)
        assertEquals(1, frames.size)
        assertEquals(0x17, frames[0].cmd)
        assertArrayEquals(byteArrayOf(0x33, 0x33, 0x00), frames[0].data)
    }

    @Test
    fun decodeAllRejectsSingleBadFrame() {
        assertTrue(G5Frame.decodeAll(null).isEmpty())
        assertTrue(G5Frame.decodeAll(ByteArray(0)).isEmpty())
        assertTrue(G5Frame.decodeAll(byteArrayOf(0xAB.toByte(), 0x55, 0x00, 0x02, 0x17)).isEmpty())
    }

    @Test
    fun crcIsSumOfCmdAndData() {
        val data = byteArrayOf(0x01, 0x7F, 0xFF.toByte())
        val encoded = G5Frame.encode(0x12, data)
        val expected = (0x12 + 0x01 + 0x7F + 0xFF) and 0xFF
        assertEquals(expected, encoded.last().toInt() and 0xFF)
    }


    @Test
    fun framesCompareByContent() {
        assertEquals(Frame(0x45, byteArrayOf(1, 2, 3)), Frame(0x45, byteArrayOf(1, 2, 3)))
        assertEquals(Frame(0x45, byteArrayOf(1, 2, 3)).hashCode(), Frame(0x45, byteArrayOf(1, 2, 3)).hashCode())
        assertNotEquals(Frame(0x45, byteArrayOf(1, 2, 3)), Frame(0x45, byteArrayOf(1, 2, 4)))
        assertNotEquals(Frame(0x45, byteArrayOf(1)), Frame(0x46, byteArrayOf(1)))
    }

    @Test
    fun namesCoverObservedNotifications() {
        assertEquals("VIDEO_START", G5Commands.name(0x23))
        assertEquals("VIDEO_STOP", G5Commands.name(0x24))
        assertEquals("WIFI", G5Commands.name(0x39))
        assertEquals("DOWNLOAD_DONE", G5Commands.name(0x44))
        assertEquals("LIVE", G5Commands.name(0x67))
        assertEquals("VOICE_START", G5Commands.name(0x97))
        assertEquals("VOICE_END", G5Commands.name(0x99))
        assertEquals("AUDIO_REC", G5Commands.name(0x34))
        assertEquals("UNKNOWN", G5Commands.name(0x7F))
    }
}