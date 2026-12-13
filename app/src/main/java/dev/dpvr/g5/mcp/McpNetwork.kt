package dev.dpvr.g5.mcp

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.net.Inet4Address
import java.net.NetworkInterface

/** ネットワークインタフェース上の IPv4 候補。 */
data class InterfaceIpv4(
    val name: String,
    val address: String,
    val bytes: ByteArray,
    val isLoopback: Boolean,
    val isLinkLocal: Boolean,
)

/**
 * MCP 接続先アドレスの解決と設定例 JSON の組み立て。
 * Tailscale（100.64.0.0/10）があれば最優先し、無ければ Wi-Fi の IPv4 を使う。
 */
object McpNetwork {
    const val DEFAULT_PORT = 8765
    const val ENDPOINT_PATH = "/mcp"

    private val prettyJson = Json { prettyPrint = true }

    /** 端末の有効なインタフェースから接続先 IPv4 を選ぶ。見つからなければ null。 */
    fun resolveHostIpv4(): String? {
        val candidates = runCatching { enumerateIpv4() }.getOrDefault(emptyList())
        return selectPreferredIpv4(candidates)
    }

    /** 接続先 URL を組み立てる。IP 未取得時はプレースホルダを使う。 */
    fun buildEndpointUrl(host: String?, port: Int = DEFAULT_PORT): String {
        val h = host?.takeIf { it.isNotBlank() } ?: "<IP>"
        return "http://$h:$port$ENDPOINT_PATH"
    }

    /** Hermes / Claude 系エージェント向けの MCP 設定 JSON 例を作る。 */
    fun buildConfigExample(url: String, token: String): String {
        val obj = buildJsonObject {
            putJsonObject("mcpServers") {
                putJsonObject("dpvr-link") {
                    put("url", url)
                    putJsonObject("headers") {
                        put("Authorization", "Bearer $token")
                    }
                }
            }
        }
        return prettyJson.encodeToString(obj)
    }

    /** CGNAT / Tailscale 帯域（100.64.0.0/10: 100.64.0.0〜100.127.255.255）か判定する。 */
    fun isTailscaleCgnat(ipv4Bytes: ByteArray): Boolean {
        if (ipv4Bytes.size != 4) return false
        val first = ipv4Bytes[0].toInt() and 0xFF
        val second = ipv4Bytes[1].toInt() and 0xFF
        return first == 100 && second in 64..127
    }

    /**
     * 優先順位:
     * 1. Tailscale 帯域（100.64.0.0/10）のうち tailscale/tun インタフェース
     * 2. その他の Tailscale 帯域（100.64.0.0/10）
     * 3. Wi-Fi（wlan*）の非ループバック・非リンクローカル IPv4
     * 4. その他の非ループバック・非リンクローカル IPv4
     */
    internal fun selectPreferredIpv4(candidates: List<InterfaceIpv4>): String? {
        val usable = candidates.filter { !it.isLoopback && !it.isLinkLocal && it.bytes.size == 4 }
        if (usable.isEmpty()) return null
        val tailscale = usable.filter { isTailscaleCgnat(it.bytes) }
        if (tailscale.isNotEmpty()) {
            return tailscale.firstOrNull {
                it.name.startsWith("tailscale", ignoreCase = true) ||
                    it.name.startsWith("tun", ignoreCase = true)
            }?.address ?: tailscale.first().address
        }
        val wifi = usable.firstOrNull { it.name.startsWith("wlan", ignoreCase = true) }
        if (wifi != null) return wifi.address
        return usable.first().address
    }

    private fun enumerateIpv4(): List<InterfaceIpv4> {
        val out = mutableListOf<InterfaceIpv4>()
        val ifaces = NetworkInterface.getNetworkInterfaces() ?: return out
        for (iface in ifaces) {
            val up = runCatching { iface.isUp && !iface.isLoopback }.getOrDefault(false)
            if (!up) continue
            for (addr in iface.inetAddresses) {
                if (addr is Inet4Address) {
                    val host = addr.hostAddress ?: continue
                    out += InterfaceIpv4(
                        name = iface.name.orEmpty(),
                        address = host,
                        bytes = addr.address,
                        isLoopback = addr.isLoopbackAddress,
                        isLinkLocal = addr.isLinkLocalAddress,
                    )
                }
            }
        }
        return out
    }
}
