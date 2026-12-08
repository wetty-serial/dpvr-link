package dev.dpvr.g5.service

import org.junit.Assert.assertEquals
import org.junit.Test

/** 常駐通知の本文組み立て（§3 U2）。文字列は strings.xml 側で解決されるため、ここでは結合規則だけを見る。 */
class NotificationTextTest {
    private val sep = "・"

    @Test
    fun readyWithBattery() {
        assertEquals("接続済" + sep + "電池 85%", formatNotificationText("接続済", "電池 85%", null, sep))
    }

    @Test
    fun connectingWithoutBattery() {
        assertEquals("接続試行", formatNotificationText("接続試行", null, null, sep))
    }

    @Test
    fun disconnectedWithoutBattery() {
        assertEquals("未接続", formatNotificationText("未接続", null, null, sep))
    }

    @Test
    fun micOverridesBattery() {
        assertEquals("接続済" + sep + "音声入力中", formatNotificationText("接続済", "電池 42%", "音声入力中", sep))
    }

    @Test
    fun noDetailKeepsSinglePart() {
        val text = formatNotificationText("未接続", null, null, sep)
        assertEquals(1, text.split(sep).size)
    }
}
