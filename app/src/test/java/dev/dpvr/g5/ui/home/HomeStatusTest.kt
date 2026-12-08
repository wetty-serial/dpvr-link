package dev.dpvr.g5.ui.home

import io.github.wettyserial.g5.state.ConnectionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ホームの表示判定（§3 U6-② / U7-①・③）。文言は strings.xml 側で解決するため、ここでは状態の割り当てだけを見る。
 */
class HomeStatusTest {

    @Test
    fun readyIsConnected() {
        assertEquals(ConnectionLabel.CONNECTED, connectionLabel(ConnectionState.READY, everReady = false))
        assertEquals(ConnectionLabel.CONNECTED, connectionLabel(ConnectionState.READY, everReady = true))
    }

    @Test
    fun firstConnectingIsNotConnected() {
        assertEquals(ConnectionLabel.CONNECTING, connectionLabel(ConnectionState.CONNECTING, everReady = false))
    }

    @Test
    fun connectingAfterReadyIsReconnecting() {
        assertEquals(ConnectionLabel.RECONNECTING, connectionLabel(ConnectionState.CONNECTING, everReady = true))
    }

    @Test
    fun disconnectedStaysDisconnected() {
        assertEquals(ConnectionLabel.DISCONNECTED, connectionLabel(ConnectionState.DISCONNECTED, everReady = true))
    }

    @Test
    fun lowBatteryIsAlertEvenWhileCharging() {
        assertEquals(BatteryLevel.ALERT, batteryLevel(20, charging = false))
        assertEquals(BatteryLevel.ALERT, batteryLevel(5, charging = true))
        assertEquals(BatteryLevel.ALERT, batteryLevel(0, charging = false))
    }

    @Test
    fun chargingAboveThresholdShowsCharging() {
        assertEquals(BatteryLevel.CHARGING, batteryLevel(21, charging = true))
        assertEquals(BatteryLevel.CHARGING, batteryLevel(100, charging = true))
    }

    @Test
    fun bandsFollowRemainingPercent() {
        assertEquals(BatteryLevel.LOW, batteryLevel(21, charging = false))
        assertEquals(BatteryLevel.LOW, batteryLevel(40, charging = false))
        assertEquals(BatteryLevel.MEDIUM, batteryLevel(41, charging = false))
        assertEquals(BatteryLevel.MEDIUM, batteryLevel(70, charging = false))
        assertEquals(BatteryLevel.HIGH, batteryLevel(71, charging = false))
        assertEquals(BatteryLevel.HIGH, batteryLevel(90, charging = false))
        assertEquals(BatteryLevel.FULL, batteryLevel(91, charging = false))
        assertEquals(BatteryLevel.FULL, batteryLevel(100, charging = false))
    }

    @Test
    fun setupCardShownUntilAssociatedAndGranted() {
        assertTrue(needsSetup(associated = false, missingPermissions = emptyList()))
        assertTrue(needsSetup(associated = false, missingPermissions = listOf("BLUETOOTH_SCAN")))
        assertTrue(needsSetup(associated = true, missingPermissions = listOf("POST_NOTIFICATIONS")))
        assertFalse(needsSetup(associated = true, missingPermissions = emptyList()))
    }
}
