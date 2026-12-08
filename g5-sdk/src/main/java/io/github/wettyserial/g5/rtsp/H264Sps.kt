// SPDX-License-Identifier: Apache-2.0
package io.github.wettyserial.g5.rtsp

/**
 * H.264 の SPS（NAL type 7）から画像サイズだけを取り出す最小パーサ。
 *
 * 画面（Surface）が無い状態でも `State.Playing` を出せるようにするためだけに使う
 * （配信・録画はプレビューを開いていない状態からボタンで始められる）。解析できなければ null。
 */
object H264Sps {

    /** SPS NAL（開始コード付きでも可、先頭は NAL ヘッダ）から (幅, 高さ)。解析失敗は null。 */
    fun widthHeight(sps: ByteArray): Pair<Int, Int>? = try {
        val nal = stripStartCode(sps)
        if (nal.size < MIN_NAL_BYTES) {
            null
        } else {
            parse(Bits(unescape(nal), 8))
        }
    } catch (_: Exception) {
        null
    }

    private fun parse(r: Bits): Pair<Int, Int>? {
        val profile = r.u(8)
        r.skip(8) // constraint_set flags + reserved
        r.skip(8) // level_idc
        r.ue() // seq_parameter_set_id
        var chromaFormat = 1
        if (profile in HIGH_PROFILES) {
            chromaFormat = r.ue()
            if (chromaFormat == 3) r.skip(1)
            r.ue() // bit_depth_luma_minus8
            r.ue() // bit_depth_chroma_minus8
            r.skip(1) // qpprime_y_zero_transform_bypass_flag
            if (r.u(1) == 1) {
                val lists = if (chromaFormat != 3) 8 else 12
                for (i in 0 until lists) {
                    if (r.u(1) == 1) skipScalingList(r, if (i < 6) 16 else 64)
                }
            }
        }
        r.ue() // log2_max_frame_num_minus4
        when (r.ue()) { // pic_order_cnt_type
            0 -> r.ue() // log2_max_pic_order_cnt_lsb_minus4
            1 -> {
                r.skip(1) // delta_pic_order_always_zero_flag
                r.se()    // offset_for_non_ref_pic
                r.se()    // offset_for_top_to_bottom_field
                val n = r.ue()
                repeat(n) { r.se() }
            }
        }
        r.ue()    // max_num_ref_frames
        r.skip(1) // gaps_in_frame_num_value_allowed_flag
        val wMbs = r.ue() + 1
        val hMap = r.ue() + 1
        val frameMbsOnly = r.u(1)
        if (frameMbsOnly == 0) r.skip(1) // mb_adaptive_frame_field_flag
        r.skip(1)                        // direct_8x8_inference_flag
        var left = 0
        var right = 0
        var top = 0
        var bottom = 0
        if (r.u(1) == 1) { // frame_cropping_flag
            left = r.ue()
            right = r.ue()
            top = r.ue()
            bottom = r.ue()
        }
        val cropUnitX = when (chromaFormat) {
            1, 2 -> 2 // 4:2:0 / 4:2:2
            else -> 1
        }
        val cropUnitY = when (chromaFormat) {
            1 -> 2 * (2 - frameMbsOnly) // 4:2:0
            2 -> 2 - frameMbsOnly       // 4:2:2
            else -> 2 - frameMbsOnly    // mono / 4:4:4
        }
        val width = wMbs * 16 - cropUnitX * (left + right)
        val height = (2 - frameMbsOnly) * hMap * 16 - cropUnitY * (top + bottom)
        return if (width > 0 && height > 0) width to height else null
    }

    private fun skipScalingList(r: Bits, size: Int) {
        var lastScale = 8
        var nextScale = 8
        for (j in 0 until size) {
            if (nextScale != 0) {
                val delta = r.se()
                nextScale = (lastScale + delta + 256) % 256
            }
            lastScale = if (nextScale == 0) lastScale else nextScale
        }
    }

    /** 先頭の開始コード（00 00 01 / 00 00 00 01）を落とす。無ければそのまま。 */
    private fun stripStartCode(data: ByteArray): ByteArray = when {
        data.size >= 4 && data[0].toInt() == 0 && data[1].toInt() == 0 &&
            data[2].toInt() == 0 && data[3].toInt() == 1 -> data.copyOfRange(4, data.size)
        data.size >= 3 && data[0].toInt() == 0 && data[1].toInt() == 0 && data[2].toInt() == 1 ->
            data.copyOfRange(3, data.size)
        else -> data
    }

    /** emulation prevention（00 00 03）を除去して RBSP にする。 */
    private fun unescape(nal: ByteArray): ByteArray {
        val out = ByteArray(nal.size)
        var n = 0
        var zeros = 0
        for (b in nal) {
            val v = b.toInt() and 0xFF
            if (zeros >= 2 && v == 0x03) {
                zeros = 0
                continue
            }
            out[n++] = b
            zeros = if (v == 0) zeros + 1 else 0
        }
        return out.copyOf(n)
    }

    /** ビット読み出し。範囲外は例外（呼び出し側で null に落とす）。 */
    private class Bits(private val data: ByteArray, private var pos: Int = 0) {

        fun u(count: Int): Int {
            var v = 0
            repeat(count) {
                if (pos >= data.size * 8) throw IllegalStateException("sps eof")
                val bit = (data[pos / 8].toInt() shr (7 - pos % 8)) and 1
                v = (v shl 1) or bit
                pos++
            }
            return v
        }

        fun skip(count: Int) {
            pos += count
            if (pos > data.size * 8) throw IllegalStateException("sps eof")
        }

        /** 符号なし指数ゴロム。 */
        fun ue(): Int {
            var leading = 0
            while (u(1) == 0) {
                leading++
                if (leading > 32) throw IllegalStateException("sps bad ue")
            }
            if (leading == 0) return 0
            return ((1 shl leading) - 1) + u(leading)
        }

        /** 符号付き指数ゴロム。 */
        fun se(): Int {
            val v = ue()
            return if (v % 2 == 0) -(v / 2) else (v + 1) / 2
        }
    }

    private const val MIN_NAL_BYTES = 4
    private val HIGH_PROFILES = setOf(100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135)
}
