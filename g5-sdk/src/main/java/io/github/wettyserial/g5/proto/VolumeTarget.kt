// SPDX-License-Identifier: Apache-2.0
package io.github.wettyserial.g5.proto

/**
 * 0x70 で設定できるグラス本体の音量の対象（DATA 1 バイト目）。
 * 上限はメディアだけ 16 で、通知・通話は 15（docs/device-control.md [実機]）。
 */
enum class VolumeTarget(val code: Int, val max: Int) {
    NOTIFY(0x00, 15),
    MEDIA(0x01, 16),
    CALL(0x02, 15),
}
