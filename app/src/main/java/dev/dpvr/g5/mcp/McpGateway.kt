package dev.dpvr.g5.mcp

/** MCP ツール実行の戻り値。text は必須、画像があるときは Base64 JPEG を併載する。 */
data class McpToolResult(
    val text: String,
    val imageBase64: String? = null,
    val imageMimeType: String? = null,
    val isError: Boolean = false,
) {
    companion object {
        fun ok(text: String) = McpToolResult(text = text, isError = false)
        fun error(reason: String) = McpToolResult(text = reason, isError = true)
    }
}

/**
 * MCP ツールからグラス・端末ライブラリへアクセスする抽象ゲートウェイ。
 * 単体テストではフェイク実装に差し替える。
 */
interface McpGateway {
    suspend fun glassStatus(): McpToolResult
    suspend fun takePhoto(preview: Boolean): McpToolResult
    suspend fun startVideo(seconds: Int?): McpToolResult
    suspend fun stopVideo(): McpToolResult
    suspend fun startAudio(seconds: Int?): McpToolResult
    suspend fun stopAudio(): McpToolResult
    suspend fun autoCaptureStart(
        mode: String,
        intervalSec: Int?,
        clipSec: Int?,
        segmentSec: Int?,
        totalSec: Int?,
    ): McpToolResult
    suspend fun autoCaptureStop(): McpToolResult
    suspend fun syncFromGlasses(): McpToolResult
    suspend fun listMedia(limit: Int): McpToolResult
    suspend fun getPhoto(name: String, maxEdge: Int): McpToolResult
}
