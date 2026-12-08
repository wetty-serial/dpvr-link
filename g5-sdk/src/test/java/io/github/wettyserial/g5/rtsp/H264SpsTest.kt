// SPDX-License-Identifier: Apache-2.0
package io.github.wettyserial.g5.rtsp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * SPS からの画像サイズ取得（Surface が無い状態でも Playing を出して配信・録画を開始できるようにする）。
 */
class H264SpsTest {

    /** テスト用のビット列ライタ（Annex-B の emulation prevention も付ける）。 */
    private class BitWriter {
        private val bits = StringBuilder()

        fun bit(v: Int): BitWriter {
            bits.append(if (v and 1 == 1) '1' else '0')
            return this
        }

        fun fixed(value: Int, count: Int): BitWriter {
            for (i in count - 1 downTo 0) bit((value ushr i) and 1)
            return this
        }

        /** 符号なし指数ゴロム。 */
        fun ue(value: Int): BitWriter {
            val n = value + 1
            val len = 32 - Integer.numberOfLeadingZeros(n)
            repeat(len - 1) { bit(0) }
            fixed(n, len)
            return this
        }

        fun build(): ByteArray {
            val padded = bits.toString().padEnd((bits.length + 7) / 8 * 8, '0')
            val raw = ByteArray(padded.length / 8) {
                padded.substring(it * 8, it * 8 + 8).toInt(2).toByte()
            }
            // 00 00 0x を 00 00 03 0x にする（H.264 の emulation prevention）
            val out = ArrayList<Byte>(raw.size + 8)
            var zeros = 0
            for (b in raw) {
                val v = b.toInt() and 0xFF
                if (zeros >= 2 && v <= 3) {
                    out += 0x03.toByte()
                    zeros = 0
                }
                out += b
                zeros = if (v == 0) zeros + 1 else 0
            }
            return out.toByteArray()
        }
    }

    /** profile=baseline, 640x480, frame_mbs_only=1, cropping 無し。 */
    private fun sps640x480(): ByteArray {
        val w = BitWriter()
            .fixed(66, 8)  // profile_idc
            .fixed(0, 8)   // constraint flags
            .fixed(30, 8)  // level_idc
            .ue(0)         // seq_parameter_set_id
            .ue(0)         // log2_max_frame_num_minus4
            .ue(0)         // pic_order_cnt_type
            .ue(0)         // log2_max_pic_order_cnt_lsb_minus4
            .ue(1)         // max_num_ref_frames
            .bit(0)        // gaps_in_frame_num_value_allowed_flag
            .ue(39)        // pic_width_in_mbs_minus1 → 640
            .ue(29)        // pic_height_in_map_units_minus1 → 480
            .bit(1)        // frame_mbs_only_flag
            .bit(1)        // direct_8x8_inference_flag
            .bit(0)        // frame_cropping_flag
            .bit(0)        // vui_parameters_present_flag
            .build()
        return byteArrayOf(0x67) + w
    }

    @Test
    fun readsWidthAndHeightFromBaselineSps() {
        assertEquals(640 to 480, H264Sps.widthHeight(sps640x480()))
    }

    @Test
    fun acceptsStartCodePrefixedSps() {
        val withStartCode = byteArrayOf(0, 0, 0, 1) + sps640x480()
        assertEquals(640 to 480, H264Sps.widthHeight(withStartCode))
    }

    @Test
    fun garbageReturnsNullInsteadOfThrowing() {
        assertNull(H264Sps.widthHeight(ByteArray(0)))
        assertNull(H264Sps.widthHeight(byteArrayOf(0x67.toByte())))
        assertNull(H264Sps.widthHeight(byteArrayOf(0x67, 0, 0)))
        // 途中で切れた SPS は null（例外を投げない）
        assertNull(H264Sps.widthHeight(sps640x480().copyOf(6)))
    }
}
