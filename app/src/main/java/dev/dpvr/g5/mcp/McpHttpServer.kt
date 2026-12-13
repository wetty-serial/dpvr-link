package dev.dpvr.g5.mcp

import fi.iki.elonen.NanoHTTPD
import io.github.wettyserial.g5.G5Log
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayOutputStream

/**
 * MCP Streamable HTTP 用の組み込み HTTP サーバー（NanoHTTPD、全インタフェース待受・ポート 8765）。
 * - 全リクエストで Authorization: Bearer を定数時間検証（不一致は 401）
 * - GET /mcp は 405 Method Not Allowed（SSE 不使用）
 * - POST /mcp は本文 1MB 上限で JSON-RPC 2.0 を処理し application/json で返す
 */
class McpHttpServer(
    port: Int = McpNetwork.DEFAULT_PORT,
    private val tokenProvider: () -> String,
    private val handler: McpProtocolHandler,
) : NanoHTTPD("0.0.0.0", port) {

    override fun serve(session: IHTTPSession): Response {
        // 全リクエストで認証を最優先に検証（エンドポイント探索も含め未認証は 401）
        val expected = tokenProvider()
        val authHeader = session.headers["authorization"]
        if (!McpAuth.verifyBearerHeader(authHeader, expected)) {
            return newFixedLengthResponse(
                STATUS_UNAUTHORIZED,
                MIME_JSON,
                """{"error":"Unauthorized"}""",
            ).apply {
                addHeader("WWW-Authenticate", "Bearer")
            }
        }

        if (session.uri != McpNetwork.ENDPOINT_PATH) {
            return newFixedLengthResponse(STATUS_NOT_FOUND, MIME_PLAINTEXT, "Not Found")
        }

        if (session.method != Method.POST) {
            return newFixedLengthResponse(STATUS_METHOD_NOT_ALLOWED, MIME_PLAINTEXT, "Method Not Allowed").apply {
                addHeader("Allow", "POST")
            }
        }

        val body = when (val read = readRequestBody(session)) {
            is BodyReadResult.Ok -> read.text
            is BodyReadResult.TooLarge -> {
                return newFixedLengthResponse(STATUS_PAYLOAD_TOO_LARGE, MIME_JSON, """{"error":"Payload Too Large"}""")
            }
            is BodyReadResult.BadRequest -> {
                return newFixedLengthResponse(STATUS_BAD_REQUEST, MIME_JSON, """{"error":"${read.message}"}""")
            }
        }

        val outcome = try {
            runBlocking { handler.handlePost(body) }
        } catch (e: Exception) {
            G5Log.i("MCP serve ERR ${e.javaClass.simpleName}")
            return newFixedLengthResponse(STATUS_INTERNAL_ERROR, MIME_JSON, """{"error":"Internal Server Error"}""")
        }

        return when (outcome) {
            is McpHttpOutcome.AcceptedEmpty -> {
                newFixedLengthResponse(STATUS_ACCEPTED, MIME_PLAINTEXT, "")
            }
            is McpHttpOutcome.JsonBody -> {
                val status = statusFor(outcome.status)
                newFixedLengthResponse(status, MIME_JSON, outcome.body).apply {
                    if (!outcome.sessionId.isNullOrBlank()) {
                        addHeader("Mcp-Session-Id", outcome.sessionId)
                    }
                }
            }
        }
    }

    private sealed interface BodyReadResult {
        data class Ok(val text: String) : BodyReadResult
        data object TooLarge : BodyReadResult
        data class BadRequest(val message: String) : BodyReadResult
    }

    /** Content-Length に従い上限 1MB まで安全に本文を読み取る。 */
    private fun readRequestBody(session: IHTTPSession): BodyReadResult {
        val lenHeader = session.headers["content-length"]?.trim()
            ?: return BodyReadResult.BadRequest("Content-Length required")
        val contentLength = lenHeader.toLongOrNull()
            ?: return BodyReadResult.BadRequest("Invalid Content-Length")
        if (contentLength < 0L) return BodyReadResult.BadRequest("Invalid Content-Length")
        if (contentLength > MAX_BODY_BYTES) return BodyReadResult.TooLarge
        if (contentLength == 0L) return BodyReadResult.Ok("")

        val target = contentLength.toInt()
        val out = ByteArrayOutputStream(minOf(target, 16 * 1024))
        val buf = ByteArray(8 * 1024)
        var remaining = target
        val input = session.inputStream
        while (remaining > 0) {
            val n = input.read(buf, 0, minOf(buf.size, remaining))
            if (n < 0) break
            out.write(buf, 0, n)
            remaining -= n
        }
        return BodyReadResult.Ok(out.toString(Charsets.UTF_8.name()))
    }

    private fun statusFor(code: Int): Response.IStatus = when (code) {
        200 -> STATUS_OK
        202 -> STATUS_ACCEPTED
        400 -> STATUS_BAD_REQUEST
        401 -> STATUS_UNAUTHORIZED
        404 -> STATUS_NOT_FOUND
        405 -> STATUS_METHOD_NOT_ALLOWED
        413 -> STATUS_PAYLOAD_TOO_LARGE
        else -> STATUS_INTERNAL_ERROR
    }

    private class HttpStatus(
        private val code: Int,
        private val reason: String,
    ) : Response.IStatus {
        override fun getRequestStatus(): Int = code
        override fun getDescription(): String = "$code $reason"
    }

    companion object {
        const val MAX_BODY_BYTES = 1024 * 1024
        private const val MIME_JSON = "application/json; charset=utf-8"

        private val STATUS_OK = HttpStatus(200, "OK")
        private val STATUS_ACCEPTED = HttpStatus(202, "Accepted")
        private val STATUS_BAD_REQUEST = HttpStatus(400, "Bad Request")
        private val STATUS_UNAUTHORIZED = HttpStatus(401, "Unauthorized")
        private val STATUS_NOT_FOUND = HttpStatus(404, "Not Found")
        private val STATUS_METHOD_NOT_ALLOWED = HttpStatus(405, "Method Not Allowed")
        private val STATUS_PAYLOAD_TOO_LARGE = HttpStatus(413, "Payload Too Large")
        private val STATUS_INTERNAL_ERROR = HttpStatus(500, "Internal Server Error")
    }
}
