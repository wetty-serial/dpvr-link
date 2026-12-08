// SPDX-License-Identifier: Apache-2.0
package io.github.wettyserial.g5.wifi

/** 受信済み / 総バイト。size が不明（0 以下）なら 0f。進捗バー用。 */
fun progressFraction(bytes: Long, size: Long): Float =
    if (size <= 0) 0f else (bytes.toDouble() / size).coerceIn(0.0, 1.0).toFloat()

/** 区間の平均速度（B/s）。区間が 0ms 以下なら 0。 */
fun bytesPerSecond(current: Long, start: Long, elapsedMs: Long): Long =
    if (elapsedMs <= 0) 0L else ((current - start).coerceAtLeast(0L)) * 1000 / elapsedMs
