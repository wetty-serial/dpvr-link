// SPDX-License-Identifier: Apache-2.0
package io.github.wettyserial.g5.rtsp

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * ハードウェア AVC エンコーダの CSD 分解（`csd-0` に SPS+PPS を連結する端末への対応）。
 */
class AvcCsdTest {

    private val sps = byteArrayOf(0x67, 0x42, 0x00, 0x1E.toByte(), 0x11, 0x22)
    private val pps = byteArrayOf(0x68, 0xCE.toByte(), 0x3C, 0x80.toByte())

    private fun annexB(vararg nals: ByteArray): ByteArray {
        val out = ArrayList<Byte>()
        for (nal in nals) {
            out += listOf(0, 0, 0, 1).map { it.toByte() }
            out += nal.toList()
        }
        return out.toByteArray()
    }

    @Test
    fun splitsConcatenatedSpsAndPpsInCsd0() {
        // Qualcomm 等は csd-0 = SPS+PPS 連結、csd-1 = null
        val sets = AvcCsd.parameterSets(annexB(sps, pps), null)
        assertEquals(sps.toList(), sets!!.sps.toList())
        assertEquals(pps.toList(), sets.pps.toList())
    }

    @Test
    fun splitsStandardSeparateCsd() {
        val sets = AvcCsd.parameterSets(annexB(sps), annexB(pps))!!
        assertEquals(sps.toList(), sets.sps.toList())
        assertEquals(pps.toList(), sets.pps.toList())
    }

    @Test
    fun acceptsThreeByteStartCode() {
        val csd = byteArrayOf(0, 0, 1) + sps + byteArrayOf(0, 0, 1) + pps
        val sets = AvcCsd.parameterSets(csd, null)!!
        assertEquals(sps.toList(), sets.sps.toList())
        assertEquals(pps.toList(), sets.pps.toList())
    }

    @Test
    fun returnsNullWhenOnlyOneSetIsPresent() {
        assertNull(AvcCsd.parameterSets(annexB(sps), null))
        assertNull(AvcCsd.parameterSets(annexB(pps), null))
        assertNull(AvcCsd.parameterSets(null, null))
    }

    @Test
    fun splitAnnexBKeepsNalBytesAndStartCodeAddsItBack() {
        val nals = AvcCsd.splitAnnexB(annexB(sps, pps))
        assertEquals(2, nals.size)
        assertArrayEquals(sps, nals[0])
        assertArrayEquals(pps, nals[1])
        assertArrayEquals(byteArrayOf(0, 0, 0, 1) + sps, AvcCsd.withStartCode(nals[0]))
    }

    @Test
    fun splitAnnexBWithoutStartCodeTreatsWholeBufferAsOneNal() {
        assertArrayEquals(sps, AvcCsd.splitAnnexB(sps)[0])
        assertEquals(0, AvcCsd.splitAnnexB(ByteArray(0)).size)
    }
}
