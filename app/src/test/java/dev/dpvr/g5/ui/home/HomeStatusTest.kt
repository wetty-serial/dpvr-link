package dev.dpvr.g5.ui.home

import io.github.wettyserial.g5.state.ConnectionState
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * ホームの接続状態ラベル判定（§3 U7-①）。文言は strings.xml 側で解決するため、ここでは状態の割り当てだけを見る。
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
}
