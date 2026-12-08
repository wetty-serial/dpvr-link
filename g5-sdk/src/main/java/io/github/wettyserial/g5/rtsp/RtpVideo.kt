// SPDX-License-Identifier: Apache-2.0
package io.github.wettyserial.g5.rtsp

import java.io.ByteArrayOutputStream

/**
 * RTP（H.264, RFC 6184）のデパケット。1 パケット = 1 NAL / STAP-A / FU-A。
 * RTP ヘッダの CSRC（CC）・拡張（X）・パディング（P）を考慮してペイロード範囲を決める。
 * 完成した Access Unit（Annex-B）を [Frame] として返す。Android 非依存なので単体テスト対象。
 */
class RtpVideoDepacketizer(
    /** SPS（type 7）/ PPS（type 8）を見つけたときの通知。呼び出し側が SDP 由来の値を作り直すのに使う。 */
    private val onParameterSet: (ByteArray) -> Unit = {},
) {

    data class Frame(val data: ByteArray, val keyFrame: Boolean, val timestamp: Long)

    private val au = ByteArrayOutputStream()
    private val fu = ByteArrayOutputStream()
    /** FU-A を開始（S=1）から組み立てているか。S を落とした断片を連結しないためのフラグ。 */
    private var fuActive = false
    private var auTs = -1L
    private var keyFrame = false

    fun reset() {
        au.reset()
        fu.reset()
        fuActive = false
        auTs = -1L
        keyFrame = false
    }

    /** [len] バイト有効な RTP パケットを食わせ、完成した AU を返す（marker かタイムスタンプ変化で確定）。 */
    fun feed(pkt: ByteArray, len: Int = pkt.size): List<Frame> {
        if (len < HEADER_BYTES) return emptyList()
        val off = payloadOffset(pkt, len)
        if (off < 0 || off >= len) return emptyList()
        val end = payloadEnd(pkt, len)
        if (end <= off) return emptyList()
        val ts = timestamp(pkt)
        val marker = (pkt[1].toInt() and 0x80) != 0
        val out = ArrayList<Frame>(1)
        if (auTs != -1L && ts != auTs) flush(auTs, out)
        auTs = ts
        when (val type = pkt[off].toInt() and 0x1F) {
            in 1..23 -> appendNal(pkt.copyOfRange(off, end))
            24 -> { // STAP-A
                var p = off + 1
                while (p + 2 <= end) {
                    val n = ((pkt[p].toInt() and 0xFF) shl 8) or (pkt[p + 1].toInt() and 0xFF)
                    p += 2
                    if (n <= 0 || p + n > end) break
                    appendNal(pkt.copyOfRange(p, p + n))
                    p += n
                }
            }
            28 -> { // FU-A: [0]=FU indicator, [1]=FU header, [2..]=断片
                // ペイロードが 1 バイト（ヘッダのみ）でも落ちないよう先に長さを見る
                if (end - off < FU_HEADER_BYTES) return out
                val fh = pkt[off + 1].toInt() and 0xFF
                val start = fh and 0x80 != 0
                val stop = fh and 0x40 != 0
                if (start) {
                    fu.reset()
                    fuActive = true
                    fu.write((pkt[off].toInt() and 0xE0) or (fh and 0x1F))
                } else if (!fuActive) {
                    // 先頭（S=1）を落とした断片。つなぐ先が無いので捨てる
                    return out
                }
                fu.write(pkt, off + 2, end - off - 2)
                if (stop) {
                    val nal = fu.toByteArray()
                    fu.reset()
                    fuActive = false
                    if (nal.isNotEmpty()) appendNal(nal)
                }
            }
            // 25..27 / 29..31 は未対応（Frag 以外の予約・拡張）。壊さず捨てる
        }
        if (marker) {
            flush(auTs, out)
            auTs = -1L
        }
        return out
    }

    private fun appendNal(nal: ByteArray) {
        if (nal.isEmpty()) return
        // 壊れたストリームで 1 つの AU が無限に育たないように上限を設ける（超えたら捨てて作り直す）
        if (nal.size > MAX_NAL_BYTES || au.size() + nal.size > MAX_AU_BYTES) {
            reset()
            return
        }
        val type = nal[0].toInt() and 0x1F
        if (type == 7 || type == 8) runCatching { onParameterSet(nal) }
        if (type == 5) keyFrame = true
        au.write(START_CODE)
        au.write(nal)
    }

    private fun flush(ts: Long, out: MutableList<Frame>) {
        if (au.size() == 0) return
        val data = au.toByteArray()
        val key = keyFrame
        au.reset()
        keyFrame = false
        out += Frame(data, key, ts)
    }

    companion object {
        private const val HEADER_BYTES = 12
        private const val FU_HEADER_BYTES = 2

        /** 1 NAL / 1 AU の上限（OOM 防御）。4MB の AU は 640x480 の H.264 ではあり得ない。 */
        private const val MAX_NAL_BYTES = 2 * 1024 * 1024
        private const val MAX_AU_BYTES = 4 * 1024 * 1024
        private val START_CODE = byteArrayOf(0, 0, 0, 1)

        /** RTP のタイムスタンプ（32bit BE、ヘッダ [4..7]）。 */
        fun timestamp(pkt: ByteArray): Long =
            ((pkt[4].toLong() and 0xFF) shl 24) or ((pkt[5].toLong() and 0xFF) shl 16) or
                ((pkt[6].toLong() and 0xFF) shl 8) or (pkt[7].toLong() and 0xFF)

        /** ペイロード先頭位置（CSRC と拡張ヘッダを飛ばす）。不正なら -1。 */
        fun payloadOffset(pkt: ByteArray, len: Int = pkt.size): Int {
            if (len < HEADER_BYTES) return -1
            val cc = pkt[0].toInt() and 0x0F
            var off = HEADER_BYTES + cc * 4
            if (off > len) return -1
            if ((pkt[0].toInt() and 0x10) != 0) { // X: 拡張ヘッダあり
                if (off + 4 > len) return -1
                // [off..off+1] = プロファイル、[off+2..off+3] = 長さ（32bit ワード数）
                val words = ((pkt[off + 2].toInt() and 0xFF) shl 8) or (pkt[off + 3].toInt() and 0xFF)
                off += 4 + words * 4
                if (off > len) return -1
            }
            return off
        }

        /** ペイロード終端（P: 末尾パディングの分だけ詰める）。 */
        fun payloadEnd(pkt: ByteArray, len: Int = pkt.size): Int {
            if (pkt[0].toInt() and 0x20 == 0) return len
            val pad = pkt[len - 1].toInt() and 0xFF
            if (pad <= 0) return len
            val end = len - pad
            return if (end <= HEADER_BYTES) len else end
        }
    }
}
