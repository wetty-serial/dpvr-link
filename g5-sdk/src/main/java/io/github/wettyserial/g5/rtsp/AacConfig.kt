// SPDX-License-Identifier: Apache-2.0
package io.github.wettyserial.g5.rtsp

/**
 * SDP fmtp の `config=...`（AAC の AudioSpecificConfig を 16 進で書いたもの、G5 は 1408 = AAC-LC 16 kHz mono）の読み口。
 * MediaMuxer の音声トラックは csd-0 にこのバイト列をそのまま要求する。
 */
object AacConfig {
    /** 偶数長の 16 進だけを受ける。空・奇数長・16 進以外は null。 */
    fun fromHex(hex: String?): ByteArray? {
        if (hex.isNullOrEmpty() || hex.length % 2 != 0) return null
        if (hex.any { !it.isHexDigit() }) return null
        return ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }

    private fun Char.isHexDigit(): Boolean = this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'
}
