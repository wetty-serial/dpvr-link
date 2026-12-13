package dev.dpvr.g5.mcp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [McpAuth] のトークン生成・定数時間検証と [McpNetwork] の IP 選択・設定例生成の単体テスト。 */
class McpAuthAndNetworkTest {

    @Test
    fun generateToken_is32ByteUrlSafeBase64AndUnique() {
        val t1 = McpAuth.generateToken()
        val t2 = McpAuth.generateToken()
        // 32 バイトをパディングなし Base64 にすると 43 文字
        assertEquals(43, t1.length)
        assertEquals(43, t2.length)
        assertNotEquals(t1, t2)
        assertFalse(t1.contains('='))
        assertFalse(t1.contains('+'))
        assertFalse(t1.contains('/'))
    }

    @Test
    fun verifyBearerHeader_checksExactTokenInConstantTime() {
        val token = "secret-token-value-123456"
        assertTrue(McpAuth.verifyBearerHeader("Bearer $token", token))
        assertTrue(McpAuth.verifyBearerHeader("bearer $token", token))
        assertFalse(McpAuth.verifyBearerHeader(null, token))
        assertFalse(McpAuth.verifyBearerHeader("", token))
        assertFalse(McpAuth.verifyBearerHeader("Bearer ", token))
        assertFalse(McpAuth.verifyBearerHeader("Basic $token", token))
        assertFalse(McpAuth.verifyBearerHeader("Bearer ${token}x", token))
        assertFalse(McpAuth.verifyBearerHeader("Bearer secret-token-value-123457", token))
        assertFalse(McpAuth.verifyBearerHeader("Bearer $token", ""))
    }

    @Test
    fun constantTimeEquals_handlesSameDifferentAndLengths() {
        assertTrue(McpAuth.constantTimeEquals("abc", "abc"))
        assertTrue(McpAuth.constantTimeEquals("", ""))
        assertFalse(McpAuth.constantTimeEquals("abc", "abd"))
        assertFalse(McpAuth.constantTimeEquals("abc", "abcd"))
        assertFalse(McpAuth.constantTimeEquals("abcd", "abc"))
    }

    @Test
    fun isTailscaleCgnat_checks100_64_0_0_slash10Boundaries() {
        assertFalse(McpNetwork.isTailscaleCgnat(byteArrayOf(100, 63, 255.toByte(), 255.toByte())))
        assertTrue(McpNetwork.isTailscaleCgnat(byteArrayOf(100, 64, 0, 1)))
        assertTrue(McpNetwork.isTailscaleCgnat(byteArrayOf(100, 100, 50, 10)))
        assertTrue(McpNetwork.isTailscaleCgnat(byteArrayOf(100, 127, 255.toByte(), 254.toByte())))
        assertFalse(McpNetwork.isTailscaleCgnat(byteArrayOf(100, 128.toByte(), 0, 1)))
        assertFalse(McpNetwork.isTailscaleCgnat(byteArrayOf(192.toByte(), 168.toByte(), 1, 10)))
    }

    @Test
    fun selectPreferredIpv4_prefersTailscaleThenWifi() {
        val lo = InterfaceIpv4("lo", "127.0.0.1", byteArrayOf(127, 0, 0, 1), isLoopback = true, isLinkLocal = false)
        val ll = InterfaceIpv4("wlan0", "169.254.1.2", byteArrayOf(169.toByte(), 254.toByte(), 1, 2), isLoopback = false, isLinkLocal = true)
        val wifi = InterfaceIpv4("wlan0", "192.168.1.20", byteArrayOf(192.toByte(), 168.toByte(), 1, 20), isLoopback = false, isLinkLocal = false)
        val ts = InterfaceIpv4("tun0", "100.88.12.34", byteArrayOf(100, 88, 12, 34), isLoopback = false, isLinkLocal = false)

        assertEquals("100.88.12.34", McpNetwork.selectPreferredIpv4(listOf(lo, ll, wifi, ts)))
        assertEquals("192.168.1.20", McpNetwork.selectPreferredIpv4(listOf(lo, ll, wifi)))
        assertNull(McpNetwork.selectPreferredIpv4(listOf(lo, ll)))
    }

    @Test
    fun buildEndpointUrlAndConfigExample_matchExpectedShape() {
        val url = McpNetwork.buildEndpointUrl("100.88.12.34")
        assertEquals("http://100.88.12.34:8765/mcp", url)
        assertEquals("http://<IP>:8765/mcp", McpNetwork.buildEndpointUrl(null))

        val example = McpNetwork.buildConfigExample(url, "tok-xyz")
        val root = Json.parseToJsonElement(example).jsonObject
        val server = root["mcpServers"]!!.jsonObject["dpvr-link"]!!.jsonObject
        assertEquals(url, server["url"]?.jsonPrimitive?.content)
        assertEquals(
            "Bearer tok-xyz",
            server["headers"]!!.jsonObject["Authorization"]?.jsonPrimitive?.content,
        )
    }
}
