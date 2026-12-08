// SPDX-License-Identifier: Apache-2.0
package io.github.wettyserial.g5.state

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CapabilitiesTest {

    private val g5Version = byteArrayOf(1, 3, 6, 1, 3, 5, 2)
    private val g5Project = project("S3", "DPVR")
    private val g5Action = ActionState(
        photo = true, video = false, audio = false, volumeUp = false, volumeDown = false,
        nod = false, shake = false, play = false, wear = true,
    )

    @Test
    fun parsesVersionAndProject() {
        val version = parseVersion(g5Version)!!
        assertEquals("1.3.6", version.btVersion)
        assertEquals("1.3.5", version.ispVersion)
        assertEquals(2, version.hwVersion)

        val project = parseProject(g5Project)!!
        assertEquals("S3", project.project)
        assertEquals("DPVR", project.customer)
    }

    @Test
    fun s3IsSeriesSWithP2pAndAllFeatures() {
        val caps = buildCapabilities(
            CapabilitiesProbe(
                version = parseVersion(g5Version),
                project = parseProject(g5Project),
                switchIds = setOf(0x01, 0x02, 0x04),
                sawFileCount = true,
                action = g5Action,
                voiceCmdDisable = 0x00,
            )
        )
        assertEquals(DeviceSeries.S, caps.series)
        assertEquals("S3", caps.project)
        assertEquals("DPVR", caps.customer)
        assertEquals("1.3.6", caps.btVersion)
        assertEquals("1.3.5", caps.ispVersion)
        assertEquals(2, caps.hwVersion)
        assertTrue(caps.hasCamera)
        assertTrue(caps.hasVideo)
        assertTrue(caps.hasAudioRecord)
        assertEquals(WifiTransportMode.P2P, caps.wifiMode)
        assertTrue(caps.hasLive)
        assertTrue(caps.hasWakeWordOpus)
        assertTrue(caps.hasWearDetect)
        assertTrue(caps.hasImuGestures)
    }

    @Test
    fun portraitShotSwitchBecomesInitialRotationHint() {
        val base = CapabilitiesProbe(
            version = parseVersion(g5Version),
            project = parseProject(g5Project),
            sawFileCount = true,
        )
        assertTrue(buildCapabilities(base.copy(portraitShot = 0x30)).isPortraitShot == true)
        assertFalse(buildCapabilities(base.copy(portraitShot = 0x31)).isPortraitShot == true)
        assertNull(buildCapabilities(base).isPortraitShot)
    }

    @Test
    fun skIsSeriesSkWithP2p() {
        val caps = buildCapabilities(
            CapabilitiesProbe(
                version = parseVersion(g5Version),
                project = parseProject(project("SK01", "DPVR")),
                action = g5Action,
            )
        )
        assertEquals(DeviceSeries.SK, caps.series)
        assertEquals(WifiTransportMode.P2P, caps.wifiMode)
        assertTrue(caps.hasLive)
    }

    @Test
    fun tInTheMiddleIsNotSeriesT() {
        // SPEC §9: 案件名が "T" で始まる機種だけ AP。途中に T を含む S 系を巻き込まない
        val caps = buildCapabilities(
            CapabilitiesProbe(
                version = parseVersion(g5Version),
                project = parseProject(project("S3T1", "DPVR")),
                action = g5Action,
            )
        )
        assertEquals(DeviceSeries.S, caps.series)
        assertEquals(WifiTransportMode.P2P, caps.wifiMode)
    }

    @Test
    fun tIsSeriesTWithAp() {
        val caps = buildCapabilities(
            CapabilitiesProbe(
                version = parseVersion(g5Version),
                project = parseProject(project("T10", "DPVR")),
                action = g5Action,
            )
        )
        assertEquals(DeviceSeries.T, caps.series)
        assertEquals(WifiTransportMode.AP, caps.wifiMode)
        assertTrue(caps.hasLive)
    }

    @Test
    fun cameraLessModelHidesCameraLiveAndAudio() {
        val noIsp = byteArrayOf(1, 3, 6, 0, 0, 0, 2)
        val caps = buildCapabilities(
            CapabilitiesProbe(
                version = parseVersion(noIsp),
                project = parseProject(project("S1", "DPVR")),
            )
        )
        assertEquals(DeviceSeries.S, caps.series)
        assertEquals("0.0.0", caps.ispVersion)
        assertFalse(caps.hasCamera)
        assertFalse(caps.hasVideo)
        assertFalse(caps.hasAudioRecord)
        assertEquals(WifiTransportMode.NONE, caps.wifiMode)
        assertFalse(caps.hasLive)
        assertFalse(caps.hasWakeWordOpus)
        assertFalse(caps.hasWearDetect)
        assertFalse(caps.hasImuGestures)
    }

    @Test
    fun unknownWithoutProject() {
        val caps = buildCapabilities(CapabilitiesProbe(action = g5Action))
        assertEquals(DeviceSeries.UNKNOWN, caps.series)
        assertFalse(caps.hasCamera)
        assertEquals(WifiTransportMode.NONE, caps.wifiMode)
    }

    @Test
    fun shortPayloadsAreRejected() {
        assertNull(parseVersion(byteArrayOf(1, 3, 6)))
        assertNull(parseProject(byteArrayOf('S'.code.toByte(), '3'.code.toByte())))
        assertNull(ActionState.parse(ByteArray(8)))
    }

    private fun project(name: String, customer: String): ByteArray {
        fun field(s: String) = s.padEnd(4, '\u0000').take(4).toByteArray(Charsets.UTF_8)
        return field(name) + field(customer)
    }
}
