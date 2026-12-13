package dev.dpvr.g5.mcp

import java.security.SecureRandom
import java.util.Base64

/**
 * MCP サーバーの Bearer トークン生成と定数時間検証。
 * トークン値はログへ一切出さない。
 */
object McpAuth {
    private const val TOKEN_BYTES = 32
    private const val BEARER_PREFIX = "Bearer "
    private val random = SecureRandom()

    /** 32 バイト乱数から URL-safe Base64（パディングなし）のトークンを生成する。 */
    fun generateToken(): String {
        val buf = ByteArray(TOKEN_BYTES)
        random.nextBytes(buf)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(buf)
    }

    /** `Authorization: Bearer <token>` ヘッダーを定数時間比較で検証する。 */
    fun verifyBearerHeader(headerValue: String?, expectedToken: String): Boolean {
        if (expectedToken.isEmpty() || headerValue == null) return false
        if (headerValue.length <= BEARER_PREFIX.length) return false
        if (!headerValue.regionMatches(0, BEARER_PREFIX, 0, BEARER_PREFIX.length, ignoreCase = true)) {
            return false
        }
        val presented = headerValue.substring(BEARER_PREFIX.length)
        return constantTimeEquals(expectedToken, presented)
    }

    /** UTF-8 バイト列を長さ違いも含めて定数時間で比較する。 */
    fun constantTimeEquals(expected: String, actual: String): Boolean {
        val a = expected.toByteArray(Charsets.UTF_8)
        val b = actual.toByteArray(Charsets.UTF_8)
        var diff = a.size xor b.size
        val maxLen = maxOf(a.size, b.size)
        for (i in 0 until maxLen) {
            val x = if (i < a.size) a[i].toInt() else 0
            val y = if (i < b.size) b[i].toInt() else 0
            diff = diff or (x xor y)
        }
        return diff == 0
    }
}
