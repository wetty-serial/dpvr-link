// SPDX-License-Identifier: Apache-2.0
package io.github.wettyserial.g5.rtsp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * RTP の H.264 デパケット（FU-A の境界・S 欠損・STAP-A・RTP 拡張/パディング）の検証。
 * 実機では FU-A のペイロード 1 バイトや、S=1 を落とした断片で ArrayIndexOutOfBoundsException が出ていた。
 */
class RtpVideoDepacketizerTest {

    private fun rtp(
        payload: ByteArray,
        ts: Long,
        marker: Boolean = true,
        extension: Boolean = false,
        padding: Int = 0,
    ): ByteArray {
        val extWords = 1 // 拡張は 1 ワード（4 バイト）固定で試す
        val size = 12 + (if (extension) 4 + extWords * 4 else 0) + payload.size + padding
        val p = ByteArray(size)
        p[0] = (0x80 or (if (extension) 0x10 else 0) or (if (padding > 0) 0x20 else 0)).toByte()
        p[1] = ((if (marker) 0x80 else 0) or 96).toByte()
        p[2] = 0
        p[3] = 1
        p[4] = (ts ushr 24).toByte()
        p[5] = (ts ushr 16).toByte()
        p[6] = (ts ushr 8).toByte()
        p[7] = ts.toByte()
        var off = 12
        if (extension) {
            p[off] = 0xBE.toByte()
            p[off + 1] = 0xDE.toByte()
            p[off + 2] = 0
            p[off + 3] = extWords.toByte()
            off += 4 + extWords * 4
        }
        payload.copyInto(p, off)
        if (padding > 0) {
            for (i in 0 until padding) p[size - padding + i] = 0
            p[size - 1] = padding.toByte()
        }
        return p
    }

    /** [nalHeader] は元の NAL ヘッダ（IDR なら 0x65）。FU indicator は F/NRI を引き継ぐ。 */
    private fun fuA(data: ByteArray, start: Boolean, end: Boolean, nalHeader: Int = 0x65): ByteArray {
        val indicator = ((nalHeader and 0xE0) or 28).toByte()
        val header = ((if (start) 0x80 else 0) or (if (end) 0x40 else 0) or (nalHeader and 0x1F)).toByte()
        return byteArrayOf(indicator, header) + data
    }

    @Test
    fun oneByteFuAPayloadIsDroppedWithoutThrowing() {
        val d = RtpVideoDepacketizer()
        val pkt = rtp(byteArrayOf(0x7C), ts = 1000)
        assertEquals(13, pkt.size) // RTP 12 + ペイロード 1 バイト（FU ヘッダすら無い）
        assertTrue(d.feed(pkt, pkt.size).isEmpty())
        // 続けて正常なフレームが来ても壊れない
        assertEquals(1, d.feed(rtp(fuA(byteArrayOf(1, 2, 3), start = true, end = true), ts = 1000)).size)
    }

    @Test
    fun endFragmentWithoutStartIsNotFed() {
        val d = RtpVideoDepacketizer()
        // S=1 を落とした断片だけが届く（E=1）
        assertTrue(d.feed(rtp(fuA(byteArrayOf(9, 9), start = false, end = true), ts = 500)).isEmpty())
        // そのあと S=1/E=1 の完全な断片は通る
        val frames = d.feed(rtp(fuA(byteArrayOf(7, 7), start = true, end = true), ts = 500))
        assertEquals(1, frames.size)
        assertTrue(frames[0].data.contentEquals(byteArrayOf(0, 0, 0, 1, 0x65, 7, 7)))
        assertTrue(frames[0].keyFrame)
    }

    @Test
    fun reassemblesMultiFragmentFrame() {
        val d = RtpVideoDepacketizer()
        assertTrue(d.feed(rtp(fuA(byteArrayOf(1, 2), start = true, end = false), ts = 10, marker = false)).isEmpty())
        assertTrue(d.feed(rtp(fuA(byteArrayOf(3, 4), start = false, end = false), ts = 10, marker = false)).isEmpty())
        val frames = d.feed(rtp(fuA(byteArrayOf(5, 6), start = false, end = true), ts = 10))
        assertEquals(1, frames.size)
        assertTrue(
            frames[0].data.contentEquals(byteArrayOf(0, 0, 0, 1, 0x65, 1, 2, 3, 4, 5, 6)),
        )
    }

    @Test
    fun stapAFeedsSpsAndPpsAndReportsThem() {
        val seen = ArrayList<Int>()
        val d = RtpVideoDepacketizer { nal -> seen += nal[0].toInt() and 0x1F }
        val sps = byteArrayOf(0x67, 0x11)
        val pps = byteArrayOf(0x68, 0x22)
        val payload = byteArrayOf(24) + byteArrayOf(0, sps.size.toByte()) + sps +
            byteArrayOf(0, pps.size.toByte()) + pps
        val frames = d.feed(rtp(payload, ts = 1))
        assertEquals(1, frames.size)
        assertEquals(listOf(7, 8), seen)
        // 開始コード 4 + NAL 2 バイトを 2 本
        assertEquals(12, frames[0].data.size)
        assertFalse(frames[0].keyFrame)
    }

    @Test
    fun timestampChangeFlushesPendingAccessUnit() {
        val d = RtpVideoDepacketizer()
        // 単一 NAL（type 1, 非キーフレーム）+ marker 無し
        val pkt = rtp(byteArrayOf(0x41, 1, 2, 3), ts = 100, marker = false)
        assertTrue(d.feed(pkt, pkt.size).isEmpty())
        // 次のタイムスタンプで前の AU が出る
        val next = rtp(byteArrayOf(0x41, 4), ts = 200, marker = false)
        val flushed = d.feed(next, next.size)
        assertEquals(1, flushed.size)
        assertEquals(100L, flushed[0].timestamp)
    }

    @Test
    fun rtpExtensionAndPaddingDoNotShiftTheNal() {
        val d = RtpVideoDepacketizer()
        val payload = byteArrayOf(0x41, 0xAA.toByte(), 0xBB.toByte())
        // 拡張ヘッダ付き（4 + 4 バイト）＋パディング 3 バイト
        val pkt = rtp(payload, ts = 7, extension = true, padding = 3)
        val frames = d.feed(pkt, pkt.size)
        assertEquals(1, frames.size)
        assertTrue(frames[0].data.contentEquals(byteArrayOf(0, 0, 0, 1, 0x41, 0xAA.toByte(), 0xBB.toByte())))
    }

    @Test
    fun payloadOffsetHonorsCsrcListAndExtension() {
        val pkt = ByteArray(12 + 8 + 4) // CC=2（8 バイト）+ ペイロード 4
        pkt[0] = (0x80 or 2).toByte()
        assertEquals(20, RtpVideoDepacketizer.payloadOffset(pkt, pkt.size))

        val withExt = ByteArray(12 + 8) { 0 }
        withExt[0] = (0x80 or 0x10).toByte()
        withExt[12] = 0
        withExt[13] = 0
        withExt[12] = 0xBE.toByte()
        withExt[13] = 0xDE.toByte()
        withExt[14] = 0
        withExt[15] = 2 // 2 ワード = 8 バイト
        assertEquals(-1, RtpVideoDepacketizer.payloadOffset(withExt, withExt.size))
    }

    @Test
    fun shortOrBrokenPacketsAreIgnored() {
        val d = RtpVideoDepacketizer()
        assertTrue(d.feed(ByteArray(0), 0).isEmpty())
        assertTrue(d.feed(ByteArray(11), 11).isEmpty())
        assertTrue(d.feed(ByteArray(12), 12).isEmpty())
    }
}
