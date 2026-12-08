package dev.dpvr.g5.ai

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl

/** How the dashboard token rides on REST calls (design §7.1). */
enum class HermesAuthMode {
    /** Default: `X-Hermes-Session-Token: <token>`. */
    SESSION_TOKEN,

    /** Behind a reverse proxy that owns `Authorization`: `Authorization: Bearer <token>`. */
    BEARER,
}

/**
 * Dashboard connection settings. Persistence (Keystore / DataStore) is another worker's job: this is
 * a plain value object. [baseUrl] is the single dashboard URL (design §7.1), e.g.
 * `https://hermes.example:9119` or `http://192.168.1.20:9119`.
 */
data class HermesConfig(
    val baseUrl: String,
    val token: String,
    val authMode: HermesAuthMode = HermesAuthMode.SESSION_TOKEN,
    /** Server profile name; `null`/blank means the dashboard's default profile. */
    val profile: String? = null,
) {
    internal fun takeProfile(): String? = profile?.takeIf { it.isNotBlank() }

    /** `baseUrl` + path segments, with `?profile=` appended after the caller's query. */
    internal fun httpUrl(path: List<String>, query: Map<String, String?> = emptyMap()): HttpUrl {
        val builder = baseHttpUrl().newBuilder()
        if (path.isNotEmpty()) builder.addPathSegments(path.joinToString("/"))
        query.forEach { (key, value) -> if (value != null) builder.addQueryParameter(key, value) }
        return builder.build()
    }

    /**
     * `ws(s)://…/api/ws?<credential>=…` — http becomes ws and https becomes wss. The credential is
     * either the one-shot `ticket` or the legacy `token` (design §7.1 step 3).
     */
    internal fun webSocketUrl(credential: Pair<String, String>): String {
        val url = httpUrl(listOf("api", "ws"), mapOf(credential.first to credential.second))
        val scheme = if (url.isHttps) "wss" else "ws"
        // HttpUrl.host は IPv6 の角括弧を落とすため、付け直さないと `ws://::1:9119` になる（P2-06）。
        val host = if (url.host.contains(':')) "[${url.host}]" else url.host
        return "$scheme://$host:${url.port}${url.encodedPath}?${url.encodedQuery}"
    }

    private fun baseHttpUrl(): HttpUrl = (baseUrl.trimEnd('/') + "/").toHttpUrl()
}
