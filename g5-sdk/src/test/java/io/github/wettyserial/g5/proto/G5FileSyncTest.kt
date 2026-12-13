// SPDX-License-Identifier: Apache-2.0
package io.github.wettyserial.g5.proto

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * aa15 の 5258 フレーム（52 58 | LEN | CMD | … | CHK | 58 52）の組み立て。
 * 壊れた LEN・範囲外アドレス・分断ヘッダで例外を投げないことを確かめる。
 */
class G5FileSyncTest {

    private val logs = mutableListOf<String>()
    private val files = mutableListOf<Pair<Int, ByteArray>>()
    private val complete = mutableListOf<Boolean>()
    private val sync = G5FileSync({ logs += it }, { type, data, ok -> files += type to data; complete += ok })

    /** LEN = CMD〜CHK のバイト数、CHK = (CMD + Σ本体) & 0xFF。 */
    private fun frame(cmd: Int, body: ByteArray): ByteArray {
        var chk = cmd
        for (b in body) chk = (chk + (b.toInt() and 0xFF)) and 0xFF
        val len = body.size + 2
        return byteArrayOf(
            0x52, 0x58, (len shr 8).toByte(), len.toByte(), cmd.toByte(),
        ) + body + byteArrayOf(chk.toByte(), 0x58, 0x52)
    }

    private fun start(total: Int, type: Int = 2): ByteArray = frame(
        0x97,
        byteArrayOf(
            (total ushr 24).toByte(), (total ushr 16).toByte(), (total ushr 8).toByte(), total.toByte(), type.toByte(),
        ),
    )

    private fun data(addr: Int, body: ByteArray): ByteArray = frame(
        0x98,
        byteArrayOf((addr ushr 24).toByte(), (addr ushr 16).toByte(), (addr ushr 8).toByte(), addr.toByte()) + body,
    )

    private fun end(): ByteArray = frame(0x99, byteArrayOf(0x00))

    @Test
    fun assemblesFileFromStartDataEnd() {
        sync.feed(start(total = 6) + data(0, byteArrayOf(1, 2, 3)) + data(3, byteArrayOf(4, 5, 6)) + end())
        assertEquals(6, (files.single().second.size))
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5, 6), files.single().second)
        assertEquals(2, files.single().first)
        assertTrue(complete.single())
    }

    @Test
    fun missingMiddleChunkIsReportedIncomplete() {
        // 実機 2026-12-13: 0x0D90 の通知が丸ごと抜け、0 埋めの JPEG が「全部受信」扱いで渡っていた
        sync.feed(start(total = 9) + data(0, byteArrayOf(1, 2, 3)) + data(6, byteArrayOf(7, 8, 9)) + end())
        assertEquals(9, files.single().second.size)
        assertFalse(complete.single())
        assertTrue(logs.any { it.contains("missing=3") })
    }

    @Test
    fun headerSplitAcrossNotificationsIsJoined() {
        val all = start(total = 3) + data(0, byteArrayOf(9, 8, 7)) + end()
        // 2 バイトずつに分断して届けても組み立てられる
        for (i in all.indices step 2) sync.feed(all.copyOfRange(i, minOf(i + 2, all.size)))
        assertArrayEquals(byteArrayOf(9, 8, 7), files.single().second)
    }

    @Test
    fun trailingStartByteIsKeptForNextNotification() {
        val all = start(total = 2) + data(0, byteArrayOf(0x52, 0x58)) + end()
        // 先頭 1 バイト(0x52)だけの通知 → 残り全部
        sync.feed(all.copyOfRange(0, 1))
        sync.feed(all.copyOfRange(1, all.size))
        assertArrayEquals(byteArrayOf(0x52, 0x58), files.single().second)
    }

    @Test
    fun corruptedLengthDoesNotThrow() {
        val broken = byteArrayOf(0x52, 0x58, 0x00, 0x00, 0x97.toByte(), 0x58, 0x52)
        sync.feed(broken)
        sync.feed(byteArrayOf(0x00, 0x11, 0x22))
        assertTrue("壊れたフレームはファイルにしない", files.isEmpty())
    }

    @Test
    fun negativeTotalIsRefusedWithoutAllocation() {
        sync.feed(frame(0x97, byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0x02)) + end())
        assertTrue(files.isEmpty())
        assertTrue(logs.any { it.contains("refused") })
    }

    @Test
    fun hugeTotalIsRefused() {
        sync.feed(start(total = Int.MAX_VALUE) + data(0, byteArrayOf(1, 2)) + end())
        assertTrue(files.isEmpty())
        assertTrue(logs.any { it.contains("refused total=2147483647") })
    }

    @Test
    fun addressOverflowIsRejected() {
        sync.feed(start(total = 8) + data(addr = -256, body = byteArrayOf(1, 2, 3)))
        assertTrue(logs.any { it.contains("out of range") })
        // 範囲外でもプロセスは生きており、後続の正常フレームは処理できる
        sync.feed(data(0, byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)) + end())
        assertArrayEquals(ByteArray(8) { (it + 1).toByte() }, files.last().second)
    }

    @Test
    fun checksumMismatchIsDropped() {
        val bad = start(total = 2)
        bad[bad.size - 3] = (bad[bad.size - 3].toInt() xor 0xFF).toByte() // CHK を壊す
        sync.feed(bad + data(0, byteArrayOf(1, 2)) + end())
        assertTrue(files.isEmpty())
        assertTrue(logs.any { it.contains("chk") })
    }

    @Test
    fun endBeforeAllDataTruncatesToMaxEnd() {
        sync.feed(start(total = 10) + data(0, byteArrayOf(1, 2, 3)) + end())
        assertArrayEquals(byteArrayOf(1, 2, 3), files.single().second)
    }

    @Test
    fun dataBeforeStartIsIgnored() {
        sync.feed(data(0, byteArrayOf(1, 2, 3)) + end())
        assertTrue(files.isEmpty())
        assertTrue(logs.any { it.contains("ignored") })
    }

    @Test
    fun multipleFramesInOneNotification() {
        sync.feed(start(total = 4) + data(0, byteArrayOf(1, 2)) + data(2, byteArrayOf(3, 4)) + end())
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), files.single().second)
    }
}
