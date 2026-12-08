package dev.dpvr.g5.media

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Test

class OpusHeadTest {
    @Test
    fun headCarriesOpusIdFields() {
        val head = OpusHead.head(sampleRate = 16000, channels = 1)
        assertEquals(19, head.size)
        assertEquals("OpusHead", String(head, 0, 8, Charsets.US_ASCII))
        assertEquals(1, head[8].toInt())
        assertEquals(1, head[9].toInt())
        val b = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(OpusHead.PRE_SKIP, b.getShort(10).toInt() and 0xFFFF)
        assertEquals(16000, b.getInt(12))
        assertEquals(0, b.getShort(16).toInt())
        assertEquals(0, head[18].toInt())
    }

    /**
     * Android の `audio/opus` デコーダは csd-1 / csd-2 に **native byte order の 8 バイト整数（ナノ秒）** を
     * 要求する。旧実装は csd-1 に可変長の OpusTags を渡していた（構成失敗／巨大 pre-skip 誤認）。
     */
    @Test
    fun codecDelayIsEightBytesNativeOrderNanoseconds() {
        val csd1 = OpusHead.codecDelayNs()
        assertEquals(8, csd1.size)
        val ns = ByteBuffer.wrap(csd1).order(ByteOrder.nativeOrder()).long
        // pre-skip 3840 サンプル @48kHz = 80ms
        assertEquals(80_000_000L, ns)
        assertEquals(OpusHead.PRE_SKIP_NS, ns)
    }

    @Test
    fun seekPreRollIsEightBytesNativeOrderNanoseconds() {
        val csd2 = OpusHead.seekPreRollNs()
        assertEquals(8, csd2.size)
        assertEquals(80_000_000L, ByteBuffer.wrap(csd2).order(ByteOrder.nativeOrder()).long)
        // 長さが固定であること（可変長の OpusTags を渡していないこと）
        assertEquals(8, OpusHead.seekPreRollNs(1_000L).size)
        assertEquals(1_000L, ByteBuffer.wrap(OpusHead.seekPreRollNs(1_000L)).order(ByteOrder.nativeOrder()).long)
    }
}
