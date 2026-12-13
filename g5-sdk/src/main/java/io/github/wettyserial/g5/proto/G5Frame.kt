// SPDX-License-Identifier: Apache-2.0
package io.github.wettyserial.g5.proto

/** 復号済み 1 フレーム。data は内容で比較する（data class 既定の参照比較ではテスト・重複判定が壊れる）。 */
internal data class Frame(val cmd: Int, val data: ByteArray) {
    override fun equals(other: Any?): Boolean =
        other is Frame && cmd == other.cmd && data.contentEquals(other.data)

    override fun hashCode(): Int = 31 * cmd + data.contentHashCode()
}

/**
 * AB 55 | LEN(2,BE) | CMD | DATA... | CRC
 * LEN = DATA長 + 2（CMD と CRC を含む）
 * CRC = (CMD + ΣDATA) & 0xFF
 * グラス→アプリの応答ヘッダは AC 55（受信側は両方を受ける）。
 */
internal object G5Frame {
    private const val HEAD0 = 0xAB
    private const val HEAD1 = 0x55
    private const val RESP0 = 0xAC
    private const val RESP1 = 0x55
    private const val HEAD_LEN = 4

    fun encode(cmd: Int, data: ByteArray = ByteArray(0)): ByteArray {
        val len = data.size + 2
        return byteArrayOf(
            HEAD0.toByte(), HEAD1.toByte(),
            (len shr 8).toByte(), len.toByte(),
            cmd.toByte(),
        ) + data + byteArrayOf(crc(cmd, data).toByte())
    }

    /** AC55/AB55 フレームを (cmd, data) に。ヘッダ・長さ・CRC が合わなければ null。 */
    fun decode(bytes: ByteArray?): Pair<Int, ByteArray>? =
        bytes?.let { decodeAt(it, 0) }?.let { Pair(it.cmd, it.data) }

    /**
     * 1 通知に連結された複数フレームを先頭から順に復号する。
     * 途中のゴミは 1 バイトずつ読み飛ばし、長さが足りない末尾は捨てる。
     */
    fun decodeAll(bytes: ByteArray?): List<Frame> {
        if (bytes == null) return emptyList()
        val out = ArrayList<Frame>(2)
        var i = 0
        while (i + HEAD_LEN + 2 <= bytes.size) {
            val frame = decodeAt(bytes, i)
            if (frame == null) { i++; continue }
            out += frame
            i += HEAD_LEN + frame.data.size + 2
        }
        return out
    }

    /** offset を先頭とする 1 フレーム。ヘッダ・長さ・CRC が合わなければ null。 */
    private fun decodeAt(bytes: ByteArray, offset: Int): Frame? {
        if (offset + HEAD_LEN + 2 > bytes.size) return null
        val h0 = bytes[offset].toInt() and 0xFF
        val h1 = bytes[offset + 1].toInt() and 0xFF
        val head = h0 == HEAD0 && h1 == HEAD1 || h0 == RESP0 && h1 == RESP1
        if (!head) return null
        val len = ((bytes[offset + 2].toInt() and 0xFF) shl 8) or (bytes[offset + 3].toInt() and 0xFF)
        if (len < 2 || offset + HEAD_LEN + len > bytes.size) return null
        val cmd = bytes[offset + 4].toInt() and 0xFF
        val dataLen = len - 2
        val data = if (dataLen > 0) bytes.copyOfRange(offset + 5, offset + 5 + dataLen) else ByteArray(0)
        if (crc(cmd, data) != (bytes[offset + HEAD_LEN + len - 1].toInt() and 0xFF)) return null
        return Frame(cmd, data)
    }

    private fun crc(cmd: Int, data: ByteArray): Int {
        var sum = cmd and 0xFF
        for (b in data) sum = (sum + (b.toInt() and 0xFF)) and 0xFF
        return sum
    }

    fun hex(bytes: ByteArray?): String =
        bytes?.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) } ?: "null"
}
