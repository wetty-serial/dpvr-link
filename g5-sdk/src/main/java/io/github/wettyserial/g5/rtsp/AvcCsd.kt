// SPDX-License-Identifier: Apache-2.0
package io.github.wettyserial.g5.rtsp

/**
 * H.264 の CSD（Annex-B）を SPS / PPS に分解する。
 *
 * Qualcomm など一部のハードウェア AVC エンコーダは `csd-0` に SPS+PPS を連結して返し、`csd-1` を
 * 持たない。`csd-1` があること前提で `IllegalStateException("encoder csd missing")` にすると、
 * そういう端末では回転配信が一切動かない。開始コード（00 00 01 / 00 00 00 01）で分割して
 * NAL type 7（SPS）と 8（PPS）を取り出す。純粋関数なので単体テスト対象。
 */
object AvcCsd {

    data class ParameterSets(val sps: ByteArray, val pps: ByteArray) {
        override fun equals(other: Any?): Boolean =
            other is ParameterSets && sps.contentEquals(other.sps) && pps.contentEquals(other.pps)

        override fun hashCode(): Int = 31 * sps.contentHashCode() + pps.contentHashCode()
    }

    /** 開始コード付きの 1 本の NAL。無ければ空配列。 */
    fun withStartCode(nal: ByteArray): ByteArray = START_CODE + nal

    /**
     * 開始コード区切りで NAL に分割する（開始コードは含めない）。
     * 先頭に開始コードが無い場合は 1 本の NAL として扱う。
     */
    fun splitAnnexB(data: ByteArray): List<ByteArray> {
        val out = ArrayList<ByteArray>(4)
        var i = 0
        var start = -1
        while (i + 2 < data.size) {
            val isStart = data[i].toInt() == 0 && data[i + 1].toInt() == 0 && data[i + 2].toInt() == 1
            if (isStart) {
                if (start >= 0) addNal(out, data, start, i)
                i += 3
                start = i
            } else {
                i++
            }
        }
        if (start < 0) {
            // 開始コードが無い: 丸ごと 1 NAL
            if (data.isNotEmpty()) out += data
        } else {
            addNal(out, data, start, data.size)
        }
        return out
    }

    /** NAL を [from, to) から取り出す。4 バイト開始コード（00 00 00 01）の 4 バイト目を NAL に含めない。 */
    private fun addNal(out: MutableList<ByteArray>, data: ByteArray, from: Int, to: Int) {
        var end = to
        if (end > from && data[end - 1].toInt() == 0) end--
        if (end > from) out += data.copyOfRange(from, end)
    }

    /**
     * `csd-0` / `csd-1`（どちらも null 可、Annex-B）から SPS と PPS を取り出す。
     * SPS+PPS が `csd-0` に連結されているハードウェアエンコーダにも対応する。
     * 見つからなければ null。
     */
    fun parameterSets(csd0: ByteArray?, csd1: ByteArray?): ParameterSets? {
        if (csd0 == null && csd1 == null) return null
        var sps: ByteArray? = null
        var pps: ByteArray? = null
        for (csd in listOfNotNull(csd0, csd1)) {
            for (nal in splitAnnexB(csd)) {
                if (nal.isEmpty()) continue
                when (nal[0].toInt() and 0x1F) {
                    7 -> if (sps == null) sps = nal
                    8 -> if (pps == null) pps = nal
                }
            }
            if (sps != null && pps != null) break
        }
        return if (sps != null && pps != null) ParameterSets(sps, pps) else null
    }

    private val START_CODE = byteArrayOf(0, 0, 0, 1)
}
