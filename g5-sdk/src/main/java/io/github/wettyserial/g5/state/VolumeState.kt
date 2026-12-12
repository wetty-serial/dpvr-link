// SPDX-License-Identifier: Apache-2.0
package io.github.wettyserial.g5.state

import io.github.wettyserial.g5.proto.VolumeTarget

/**
 * グラス本体の音量（0x69 の応答・自発通知 `[通知音, メディア, 通話]`）。
 * 例 `0A 08 0F` は通知 10・メディア 8・通話 15。
 */
data class VolumeState(val notification: Int, val media: Int, val call: Int) {
    /** メディアだけを差し替えた値（ミュートの上書きに使う）。 */
    fun withMedia(value: Int): VolumeState = copy(media = value.coerceIn(0, VolumeTarget.MEDIA.max))

    companion object {
        internal fun parse(data: ByteArray): VolumeState? {
            if (data.size < 3) return null
            val n = data[0].toInt() and 0xFF
            val m = data[1].toInt() and 0xFF
            val c = data[2].toInt() and 0xFF
            if (n > VolumeTarget.NOTIFY.max || m > VolumeTarget.MEDIA.max || c > VolumeTarget.CALL.max) return null
            return VolumeState(n, m, c)
        }
    }
}
