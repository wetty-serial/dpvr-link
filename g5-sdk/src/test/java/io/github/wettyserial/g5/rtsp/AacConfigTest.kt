// SPDX-License-Identifier: Apache-2.0
package io.github.wettyserial.g5.rtsp

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AacConfigTest {

    @Test
    fun g5SdpConfigIsAacLc16kMono() {
        // 1408: audioObjectType=2(LC) / samplingFrequencyIndex=8(16 kHz) / channelConfig=1(mono)
        assertArrayEquals(byteArrayOf(0x14, 0x08), AacConfig.fromHex("1408"))
    }

    @Test
    fun acceptsUpperAndLowerCaseHex() {
        assertArrayEquals(byteArrayOf(0x14, 0xAB.toByte()), AacConfig.fromHex("14AB"))
        assertArrayEquals(byteArrayOf(0x14, 0xAB.toByte()), AacConfig.fromHex("14ab"))
    }

    @Test
    fun rejectsMissingOrMalformed() {
        assertNull(AacConfig.fromHex(null))
        assertNull(AacConfig.fromHex(""))
        assertNull(AacConfig.fromHex("140"))     // 奇数長
        assertNull(AacConfig.fromHex("14xz"))    // 16 進以外
    }

    @Test
    fun parsesLongerConfig() {
        assertEquals(4, AacConfig.fromHex("12105600")!!.size)
    }
}
