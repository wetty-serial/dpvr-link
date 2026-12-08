// SPDX-License-Identifier: Apache-2.0
package io.github.wettyserial.g5.rtsp

/**
 * RTP タイムスタンプ（32bit で wrap する）を先頭パケットからの経過 µs に直す。
 * 映像（90kHz）と音声（16kHz）で別インスタンスを持つ。1 周は 90kHz で約 13.3 時間。
 *
 * 差分は **32bit の符号付き差分を 64bit に累積** する（[micros]）。`(ts - base) and 0xFFFFFFFF` 方式は、
 * 初回より小さいタイムスタンプが 1 件来ただけで約 13.3 時間跳ね、以後の単調ガードで永久に凍結する。
 * 32bit の差分が正なら前進、0 なら重複、負なら遅延到着（捨てる）として扱う。
 */
class RtpClock(private val clockRate: Int) {
    private var started = false
    /** 直前の 32bit タイムスタンプ（生値）。 */
    private var lastTs = 0L
    /** 基準からの累積 tick（64bit・単調非減少）。 */
    private var ticks = 0L
    private var lastUs = 0L

    /** 基準を取り直す（次のタイムスタンプが 0 になる）。 */
    fun reset() {
        started = false
        lastTs = 0L
        ticks = 0L
        lastUs = 0L
    }

    /** 基準からの差分（tick）。wrap をまたいでも単調に増える。 */
    fun delta(ts: Long): Long {
        if (!started) {
            started = true
            lastTs = ts and MASK
            ticks = 0L
            lastUs = 0L
            return 0L
        }
        val t = ts and MASK
        val diff = (t - lastTs).toInt() // 32bit wrap を符号付き差分として扱う
        if (diff > 0) {
            ticks += diff
            lastTs = t
        }
        return ticks
    }

    /** 経過 µs。同じタイムスタンプや逆行（古いパケット）では直前の値を返すので単調。 */
    fun micros(ts: Long): Long {
        val us = delta(ts) * 1_000_000L / clockRate
        if (us < lastUs) return lastUs
        lastUs = us
        return us
    }

    companion object {
        const val MASK = 0xFFFF_FFFFL
    }
}
