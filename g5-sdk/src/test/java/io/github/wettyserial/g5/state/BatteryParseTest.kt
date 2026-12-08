// SPDX-License-Identifier: Apache-2.0
package io.github.wettyserial.g5.state

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 0x17 応答 [10 の位, 1 の位, 充電]。桁は 0x30+n、0x3A(':') = 10。 */
class BatteryParseTest {

    @Test
    fun parsesTwoDigits() {
        assertEquals(Battery(33, false), parseBattery(byteArrayOf(0x33, 0x33, 0x00)))
        assertEquals(Battery(5, false), parseBattery(byteArrayOf(0x30, 0x35, 0x00)))
        assertEquals(Battery(42, true), parseBattery(byteArrayOf(0x34, 0x32, 0x01)))
    }

    @Test
    fun colonAsTenMeansFull() {
        assertEquals(Battery(100, true), parseBattery(byteArrayOf(0x3A, 0x30, 0x01)))
        assertEquals(Battery(100, false), parseBattery(byteArrayOf(0x3A, 0x30, 0x00)))
    }

    @Test
    fun rejectsShortOrNonDigit() {
        assertNull(parseBattery(byteArrayOf(0x33, 0x33)))
        assertNull(parseBattery(byteArrayOf(0x41, 0x30, 0x00)))
        assertNull(parseBattery(byteArrayOf(0x30, 0x2F, 0x00)))
    }

    @Test
    fun onesDigitNeverMeansTen() {
        // 1 の位に ':'(=10) は来ない。5A を 60% と誤読しない
        assertNull(parseBattery(byteArrayOf(0x35, 0x3A, 0x00)))
        assertNull(parseBattery(byteArrayOf(0x3A, 0x31, 0x00)))
        assertEquals(Battery(100, false), parseBattery(byteArrayOf(0x3A, 0x30, 0x00)))
    }

    @Test
    fun chargingFlagIsAnyNonZero() {
        assertEquals(Battery(80, true), parseBattery(byteArrayOf(0x38, 0x30, 0x01)))
        assertEquals(Battery(80, false), parseBattery(byteArrayOf(0x38, 0x30, 0x00)))
    }

    @Test
    fun batteryStatusNotificationIsParsed() {
        // 0x53 [充電(01/00), 残量(数値)]
        assertEquals(Battery(85, true), parseBatteryStatus(byteArrayOf(0x01, 0x55)))
        assertEquals(Battery(12, false), parseBatteryStatus(byteArrayOf(0x00, 12)))
        assertEquals(Battery(100, false), parseBatteryStatus(byteArrayOf(0x00, 100)))
    }

    @Test
    fun batteryStatusRejectsInvalidValues() {
        assertNull(parseBatteryStatus(byteArrayOf(0x01)))
        assertNull(parseBatteryStatus(byteArrayOf(0x01, 101)))
        assertNull(parseBatteryStatus(byteArrayOf(0x01, 0xFF.toByte())))
    }
}