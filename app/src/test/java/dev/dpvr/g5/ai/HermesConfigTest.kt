package dev.dpvr.g5.ai

import org.junit.Assert.assertEquals
import org.junit.Test

/** `HermesConfig` の URL 組み立て（P2-06: IPv6 の角括弧）。 */
class HermesConfigTest {
    @Test
    fun `ipv6 hosts keep their brackets in the websocket url`() {
        val config = HermesConfig("http://[::1]:9119", "tok-123")

        assertEquals("ws://[::1]:9119/api/ws?token=tok-123", config.webSocketUrl("token" to "tok-123"))
    }

    @Test
    fun `https becomes wss and ipv4 hosts stay bare`() {
        val config = HermesConfig("https://hermes.example:9119", "tok-123")

        assertEquals("wss://hermes.example:9119/api/ws?ticket=tk", config.webSocketUrl("ticket" to "tk"))
    }
}
