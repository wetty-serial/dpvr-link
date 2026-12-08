// SPDX-License-Identifier: Apache-2.0
package io.github.wettyserial.g5.rtsp

/**
 * RFC 3640 MPEG4-GENERIC（mode=AAC-hbr, sizelength=13, indexlength=3, indexdeltalength=3）の
 * RTP ペイロードから生の AAC フレームを取り出す。純粋関数（Android 非依存）。
 *
 * レイアウト: [0..1] = AU-headers-length（ビット長）、続く AU ヘッダ（各 16bit = size13 + index3）、
 * その後に AU 本体が size バイトずつ並ぶ。1 パケットに複数 AU が入る場合も同じ。
 */
object AacDepacketizer {
    const val SIZE_BITS = 13
    const val INDEX_BITS = 3

    fun depacketize(payload: ByteArray): List<ByteArray> {
        if (payload.size < 4) return emptyList()
        val headerBits = ((payload[0].toInt() and 0xFF) shl 8) or (payload[1].toInt() and 0xFF)
        // AU ヘッダが無い（sizelength=0）ペイロードは丸ごと 1 AU とみなす
        if (headerBits == 0) return listOf(payload.copyOfRange(2, payload.size))
        val headerBytes = (headerBits + 7) / 8
        val dataStart = 2 + headerBytes
        if (dataStart > payload.size) return emptyList()

        val sizes = ArrayList<Int>()
        var bit = 0
        while (bit + SIZE_BITS <= headerBits) {
            sizes += readBits(payload, 2, bit, SIZE_BITS)
            bit += SIZE_BITS + INDEX_BITS
        }

        val frames = ArrayList<ByteArray>(sizes.size)
        var pos = dataStart
        for (size in sizes) {
            if (size <= 0) continue
            // 途中で切れたパケットは、完全に揃った AU だけ返す（デコーダへ半端な AU を渡さない）
            if (pos + size > payload.size) return frames
            frames += payload.copyOfRange(pos, pos + size)
            pos += size
        }
        return frames
    }

    private fun readBits(b: ByteArray, byteOffset: Int, bitOffset: Int, count: Int): Int {
        var v = 0
        for (i in 0 until count) {
            val bit = bitOffset + i
            val byte = b[byteOffset + bit / 8].toInt() and 0xFF
            v = (v shl 1) or ((byte shr (7 - bit % 8)) and 1)
        }
        return v
    }
}
