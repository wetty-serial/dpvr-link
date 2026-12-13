package dev.dpvr.g5.mcp

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.util.UUID

/** HTTP 層へ返す MCP 処理結果。 */
sealed interface McpHttpOutcome {
    /** JSON-RPC 応答を application/json で返す。 */
    data class JsonBody(
        val status: Int = 200,
        val body: String,
        val sessionId: String? = null,
    ) : McpHttpOutcome

    /** 通知受理（202 Accepted、本文なし）。 */
    data object AcceptedEmpty : McpHttpOutcome
}

/**
 * MCP Streamable HTTP の JSON-RPC 2.0 純粋ハンドラ（単発リクエスト専用・SSE 不使用）。
 * 対応メソッド: initialize / notifications/initialized / ping / tools/list / tools/call。
 */
class McpProtocolHandler(
    private val gateway: McpGateway,
    private val serverVersion: String = "1.0.0",
    private val sessionIdGenerator: () -> String = { UUID.randomUUID().toString() },
    private val onToolLog: (tool: String, ok: Boolean) -> Unit = { _, _ -> },
) {
    companion object {
        const val DEFAULT_PROTOCOL_VERSION = "2025-06-18"
        const val SERVER_NAME = "dpvr-link"

        private const val ERR_PARSE = -32700
        private const val ERR_INVALID_REQUEST = -32600
        private const val ERR_METHOD_NOT_FOUND = -32601
        private const val ERR_INVALID_PARAMS = -32602
        private const val ERR_INTERNAL = -32603

        const val MIN_RECORD_SEC = 1
        const val MAX_RECORD_SEC = 3600
        const val DEFAULT_LIST_LIMIT = 20
        const val MAX_LIST_LIMIT = 200
        const val DEFAULT_MAX_EDGE = 1024
        const val MIN_MAX_EDGE = 64
        const val MAX_MAX_EDGE = 4096

        private val VALID_AUTOCAP_MODES = setOf(
            "photo_interval",
            "video_interval",
            "continuous_video",
            "infinite_video",
            "infinite_audio",
        )
    }

    private val json = Json { ignoreUnknownKeys = true }

    /** POST /mcp の本文を処理して HTTP 応答を返す。 */
    suspend fun handlePost(bodyText: String): McpHttpOutcome {
        val parsed = runCatching { json.parseToJsonElement(bodyText) }.getOrNull()
            ?: return jsonError(JsonNull, ERR_PARSE, "Parse error")
        val obj = parsed as? JsonObject
            ?: return jsonError(JsonNull, ERR_INVALID_REQUEST, "Invalid Request: batch or non-object is not supported")

        val jsonrpc = (obj["jsonrpc"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val method = (obj["method"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val id = obj["id"] ?: JsonNull
        if (jsonrpc != "2.0" || method.isNullOrBlank()) {
            return jsonError(id, ERR_INVALID_REQUEST, "Invalid Request")
        }

        val params = obj["params"] as? JsonObject
        return when (method) {
            "initialize" -> handleInitialize(id, params)
            "notifications/initialized" -> McpHttpOutcome.AcceptedEmpty
            "ping" -> jsonResult(id, buildJsonObject {})
            "tools/list" -> jsonResult(id, buildToolsListResult())
            "tools/call" -> handleToolsCall(id, params)
            else -> jsonError(id, ERR_METHOD_NOT_FOUND, "Method not found: $method")
        }
    }

    private fun handleInitialize(id: JsonElement, params: JsonObject?): McpHttpOutcome {
        val clientVersion = params?.stringOrNull("protocolVersion")?.takeIf { it.isNotBlank() }
        val version = clientVersion ?: DEFAULT_PROTOCOL_VERSION
        val result = buildJsonObject {
            put("protocolVersion", version)
            putJsonObject("capabilities") {
                putJsonObject("tools") {}
            }
            putJsonObject("serverInfo") {
                put("name", SERVER_NAME)
                put("version", serverVersion)
            }
        }
        return jsonResult(id, result, sessionId = sessionIdGenerator())
    }

    private suspend fun handleToolsCall(id: JsonElement, params: JsonObject?): McpHttpOutcome {
        val name = params?.stringOrNull("name")?.takeIf { it.isNotBlank() }
            ?: return jsonError(id, ERR_INVALID_PARAMS, "Missing tool name")
        val args = when (val raw = params["arguments"]) {
            null, JsonNull -> buildJsonObject {}
            is JsonObject -> raw
            else -> return jsonError(id, ERR_INVALID_PARAMS, "arguments must be an object")
        }

        val toolResult = try {
            dispatchTool(name, args)
        } catch (e: UnknownToolException) {
            return jsonError(id, ERR_INVALID_PARAMS, "Unknown tool: ${e.toolName}")
        } catch (e: Exception) {
            McpToolResult.error("ツール実行エラー: ${e.message ?: e.javaClass.simpleName}")
        }

        onToolLog(name, !toolResult.isError)
        return jsonResult(id, encodeToolResult(toolResult))
    }

    private suspend fun dispatchTool(name: String, args: JsonObject): McpToolResult {
        return when (name) {
        "glass_status" -> gateway.glassStatus()
        "take_photo" -> {
            val preview = args.booleanOrDefault("preview", true)
                ?: return McpToolResult.error("preview は真偽値で指定してください")
            gateway.takePhoto(preview)
        }
        "start_video" -> {
            val seconds = args.optionalIntInRange("seconds", MIN_RECORD_SEC, MAX_RECORD_SEC)
                ?: return McpToolResult.error("seconds は $MIN_RECORD_SEC〜$MAX_RECORD_SEC の整数で指定してください")
            gateway.startVideo(seconds.value)
        }
        "stop_video" -> gateway.stopVideo()
        "start_audio" -> {
            val seconds = args.optionalIntInRange("seconds", MIN_RECORD_SEC, MAX_RECORD_SEC)
                ?: return McpToolResult.error("seconds は $MIN_RECORD_SEC〜$MAX_RECORD_SEC の整数で指定してください")
            gateway.startAudio(seconds.value)
        }
        "stop_audio" -> gateway.stopAudio()
        "autocapture_start" -> {
            val mode = args.stringOrNull("mode")
            if (mode == null || mode !in VALID_AUTOCAP_MODES) {
                return McpToolResult.error("mode は ${VALID_AUTOCAP_MODES.joinToString("/")} のいずれかで指定してください")
            }
            val intervalSec = args.optionalIntInRange("interval_sec", 1, 86400)
                ?: return McpToolResult.error("interval_sec は正の整数で指定してください")
            val clipSec = args.optionalIntInRange("clip_sec", 1, 3600)
                ?: return McpToolResult.error("clip_sec は正の整数で指定してください")
            val segmentSec = args.optionalIntInRange("segment_sec", 1, 86400)
                ?: return McpToolResult.error("segment_sec は正の整数で指定してください")
            val totalSec = args.optionalIntInRange("total_sec", 0, 86400 * 7)
                ?: return McpToolResult.error("total_sec は 0 以上の整数で指定してください")
            gateway.autoCaptureStart(
                mode = mode,
                intervalSec = intervalSec.value,
                clipSec = clipSec.value,
                segmentSec = segmentSec.value,
                totalSec = totalSec.value,
            )
        }
        "autocapture_stop" -> gateway.autoCaptureStop()
        "sync_from_glasses" -> gateway.syncFromGlasses()
        "list_media" -> {
            val limit = args.optionalIntInRange("limit", 1, MAX_LIST_LIMIT)
                ?: return McpToolResult.error("limit は 1〜$MAX_LIST_LIMIT の整数で指定してください")
            gateway.listMedia(limit.value ?: DEFAULT_LIST_LIMIT)
        }
        "get_photo" -> {
            val fileName = args.stringOrNull("name")?.takeIf { it.isNotBlank() }
                ?: return McpToolResult.error("name（ファイル名）を指定してください")
            val maxEdge = args.optionalIntInRange("max_edge", MIN_MAX_EDGE, MAX_MAX_EDGE)
                ?: return McpToolResult.error("max_edge は $MIN_MAX_EDGE〜$MAX_MAX_EDGE の整数で指定してください")
            gateway.getPhoto(fileName, maxEdge.value ?: DEFAULT_MAX_EDGE)
        }
        else -> throw UnknownToolException(name)
    }
    }

    private fun encodeToolResult(result: McpToolResult): JsonObject = buildJsonObject {
        putJsonArray("content") {
            addJsonObject {
                put("type", "text")
                put("text", result.text)
            }
            if (!result.imageBase64.isNullOrEmpty()) {
                addJsonObject {
                    put("type", "image")
                    put("data", result.imageBase64)
                    put("mimeType", result.imageMimeType ?: "image/jpeg")
                }
            }
        }
        if (result.isError) put("isError", true)
    }

    private fun buildToolsListResult(): JsonObject = buildJsonObject {
        put("tools", toolDefinitions())
    }

    private fun toolDefinitions(): JsonArray = buildJsonArray {
        addTool(
            name = "glass_status",
            description = "グラスの接続状態・電池残量・充電状態・録画/録音状態・保存ファイル数・自動撮影の状態を取得します。",
            schema = emptyObjectSchema(),
        )
        addTool(
            name = "take_photo",
            description = "グラスで写真を撮影します。preview=true（既定）はスマホへ送られたプレビュー JPEG（最大15秒待機）を画像で返します。false はグラス本体に保存します。",
            schema = buildJsonObject {
                put("type", "object")
                putJsonObject("properties") {
                    putJsonObject("preview") {
                        put("type", "boolean")
                        put("default", true)
                        put("description", "true: プレビュー JPEG を返却（本体非保存） / false: 本体保存のみ")
                    }
                }
            },
        )
        addTool(
            name = "start_video",
            description = "グラスの動画録画を開始します。seconds を指定すると指定秒後に自動停止します。",
            schema = buildJsonObject {
                put("type", "object")
                putJsonObject("properties") {
                    putJsonObject("seconds") {
                        put("type", "integer")
                        put("minimum", MIN_RECORD_SEC)
                        put("maximum", MAX_RECORD_SEC)
                        put("description", "自動停止までの秒数（1〜3600、省略時は手動停止）")
                    }
                }
            },
        )
        addTool(
            name = "stop_video",
            description = "グラスの動画録画を停止します。",
            schema = emptyObjectSchema(),
        )
        addTool(
            name = "start_audio",
            description = "グラスの録音を開始します。seconds を指定すると指定秒後に自動停止します。",
            schema = buildJsonObject {
                put("type", "object")
                putJsonObject("properties") {
                    putJsonObject("seconds") {
                        put("type", "integer")
                        put("minimum", MIN_RECORD_SEC)
                        put("maximum", MAX_RECORD_SEC)
                        put("description", "自動停止までの秒数（1〜3600、省略時は手動停止）")
                    }
                }
            },
        )
        addTool(
            name = "stop_audio",
            description = "グラスの録音を停止します。",
            schema = emptyObjectSchema(),
        )
        addTool(
            name = "autocapture_start",
            description = "自動撮影（間隔写真・間隔動画・連続動画・無限録画・無限録音）を開始します。既存の接続・電池ガードを通ります。",
            schema = buildJsonObject {
                put("type", "object")
                putJsonObject("properties") {
                    putJsonObject("mode") {
                        put("type", "string")
                        putJsonArray("enum") {
                            add("photo_interval")
                            add("video_interval")
                            add("continuous_video")
                            add("infinite_video")
                            add("infinite_audio")
                        }
                        put("description", "自動撮影モード")
                    }
                    putJsonObject("interval_sec") {
                        put("type", "integer")
                        put("minimum", 1)
                        put("description", "撮影・録画の間隔（秒）")
                    }
                    putJsonObject("clip_sec") {
                        put("type", "integer")
                        put("minimum", 1)
                        put("description", "動画1本のクリップ長（秒）")
                    }
                    putJsonObject("segment_sec") {
                        put("type", "integer")
                        put("minimum", 1)
                        put("description", "無限録音の区切り長（秒）")
                    }
                    putJsonObject("total_sec") {
                        put("type", "integer")
                        put("minimum", 0)
                        put("description", "合計時間（秒、0は無制限）")
                    }
                }
                putJsonArray("required") { add("mode") }
            },
        )
        addTool(
            name = "autocapture_stop",
            description = "実行中の自動撮影を停止します。",
            schema = emptyObjectSchema(),
        )
        addTool(
            name = "sync_from_glasses",
            description = "グラスに保存された写真・動画・録音の Wi-Fi 取り込みを開始します。取り込みが完了したファイルはグラス本体から自動削除されます。",
            schema = emptyObjectSchema(),
        )
        addTool(
            name = "list_media",
            description = "端末に取り込み済みの写真・動画・録音の一覧（名前・種類・サイズ・撮影日時・位置）を新しい順に返します。",
            schema = buildJsonObject {
                put("type", "object")
                putJsonObject("properties") {
                    putJsonObject("limit") {
                        put("type", "integer")
                        put("minimum", 1)
                        put("maximum", MAX_LIST_LIMIT)
                        put("default", DEFAULT_LIST_LIMIT)
                        put("description", "取得件数上限（既定 20）")
                    }
                }
            },
        )
        addTool(
            name = "get_photo",
            description = "端末に取り込み済みの写真を指定サイズ以下に縮小した JPEG 画像として返します。",
            schema = buildJsonObject {
                put("type", "object")
                putJsonObject("properties") {
                    putJsonObject("name") {
                        put("type", "string")
                        put("description", "list_media で得た写真ファイル名")
                    }
                    putJsonObject("max_edge") {
                        put("type", "integer")
                        put("minimum", MIN_MAX_EDGE)
                        put("maximum", MAX_MAX_EDGE)
                        put("default", DEFAULT_MAX_EDGE)
                        put("description", "長辺の最大ピクセル数（既定 1024）")
                    }
                }
                putJsonArray("required") { add("name") }
            },
        )
    }

    private fun emptyObjectSchema(): JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {}
    }

    private fun kotlinx.serialization.json.JsonArrayBuilder.addTool(
        name: String,
        description: String,
        schema: JsonObject,
    ) {
        addJsonObject {
            put("name", name)
            put("description", description)
            put("inputSchema", schema)
        }
    }

    private fun jsonResult(
        id: JsonElement,
        result: JsonElement,
        sessionId: String? = null,
    ): McpHttpOutcome.JsonBody {
        val obj = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("result", result)
        }
        return McpHttpOutcome.JsonBody(status = 200, body = json.encodeToString(obj), sessionId = sessionId)
    }

    private fun jsonError(id: JsonElement, code: Int, message: String): McpHttpOutcome.JsonBody {
        val obj = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            putJsonObject("error") {
                put("code", code)
                put("message", message)
            }
        }
        return McpHttpOutcome.JsonBody(status = 200, body = json.encodeToString(obj))
    }

    private class UnknownToolException(val toolName: String) : Exception()
}

private data class OptionalInt(val value: Int?)

private fun JsonObject.stringOrNull(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

/** 真偽値引数を読む。未指定は default、型違いは null。 */
private fun JsonObject.booleanOrDefault(key: String, default: Boolean): Boolean? {
    val el = this[key] ?: return default
    if (el is JsonNull) return default
    val p = el as? JsonPrimitive ?: return null
    if (p.isString) return null
    return p.booleanOrNull
}

/** 任意整数引数を読む。未指定は OptionalInt(null)、型違い・範囲外は null。 */
private fun JsonObject.optionalIntInRange(key: String, min: Int, max: Int): OptionalInt? {
    val el = this[key] ?: return OptionalInt(null)
    if (el is JsonNull) return OptionalInt(null)
    val p = el as? JsonPrimitive ?: return null
    if (p.isString) return null
    val v = p.intOrNull ?: return null
    if (v !in min..max) return null
    return OptionalInt(v)
}
