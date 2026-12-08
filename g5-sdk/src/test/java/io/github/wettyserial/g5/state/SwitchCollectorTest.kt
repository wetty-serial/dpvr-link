// SPDX-License-Identifier: Apache-2.0
package io.github.wettyserial.g5.state

import io.github.wettyserial.g5.proto.Frame
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 0x48 の応答は 0x48 ではなく項目ごとに別 CMD のフレームで連続して届く（SPEC §4 / §7）。
 * 1 フレーム待ちではなく、届いた項目を集めて能力判定に使う。
 */
class SwitchCollectorTest {

    @Test
    fun responsesWithDifferentCmdsAreCollected() {
        val c = SwitchCollector()
        listOf(
            0x01 to byteArrayOf(0x32),
            0x02 to byteArrayOf(0x00, 0x3C),
            0x04 to byteArrayOf(0x31),
            0x61 to byteArrayOf(0x30),
        ).forEach { (cmd, data) -> c.accept(Frame(cmd, data)) }
        assertEquals(setOf(0x01, 0x02, 0x04, 0x61), c.ids())
        assertEquals(0x30, c.portraitShot)
    }

    @Test
    fun unrelatedCommandsAreNotTreatedAsSwitches() {
        val c = SwitchCollector()
        c.accept(Frame(0x45, ByteArray(9)))
        c.accept(Frame(0x42, byteArrayOf(0, 10)))
        c.accept(Frame(0x48, byteArrayOf(0x61, 0x30))) // 架空の 0x48 単体応答は無視
        assertTrue(c.ids().isEmpty())
        assertNull(c.portraitShot)
    }

    @Test
    fun lastPortraitValueWins() {
        val c = SwitchCollector()
        c.accept(Frame(0x61, byteArrayOf(0x30)))
        c.accept(Frame(0x61, byteArrayOf(0x31)))
        assertEquals(0x31, c.portraitShot)
    }

    @Test
    fun portraitSwitchWithoutDataKeepsPrevious() {
        val c = SwitchCollector()
        c.accept(Frame(0x61, byteArrayOf(0x30)))
        c.accept(Frame(0x61, ByteArray(0)))
        assertEquals(0x30, c.portraitShot)
    }

    @Test
    fun collectedSwitchesDriveCapabilities() {
        val c = SwitchCollector()
        listOf(0x02 to byteArrayOf(0x00, 0x3C), 0x61 to byteArrayOf(0x30))
            .forEach { (cmd, data) -> c.accept(Frame(cmd, data)) }
        val caps = buildCapabilities(
            CapabilitiesProbe(
                version = parseVersion(byteArrayOf(1, 3, 6, 1, 3, 5, 2)),
                project = parseProject("S3\u0000\u0000DPVR".toByteArray()),
                switchIds = c.ids(),
                sawFileCount = true,
                portraitShot = c.portraitShot,
            ),
        )
        assertEquals(DeviceSeries.S, caps.series)
        assertTrue("項目 0x02（録画）があれば録画可", caps.hasVideo)
        assertEquals(true, caps.isPortraitShot)
    }
}
