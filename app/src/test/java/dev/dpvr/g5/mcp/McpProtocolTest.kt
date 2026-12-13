package dev.dpvr.g5.mcp

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [McpProtocolHandler] の JSON-RPC 2.0 処理とツール振り分けの単体テスト。 */
class McpProtocolTest {

    private val json = Json { ignoreUnknownKeys = true }

    /** 呼び出し履歴と返却値を制御できるフェイクゲートウェイ。 */
    private class FakeGateway : McpGateway {
        val calls = mutableListOf<String>()
        var nextResult: McpToolResult? = null

        private fun record(call: String, defaultText: String = "ok:$call"): McpToolResult {
            calls += call
            return nextResult ?: McpToolResult.ok(defaultText)
        }

        override suspend fun glassStatus(): McpToolResult = record("glass_status")
        override suspend fun takePhoto(preview: Boolean): McpToolResult = record("take_photo:$preview")
        override suspend fun startVideo(seconds: Int?): McpToolResult = record("start_video:$seconds")
        override suspend fun stopVideo(): McpToolResult = record("stop_video")
        override suspend fun startAudio(seconds: Int?): McpToolResult = record("start_audio:$seconds")
        override suspend fun stopAudio(): McpToolResult = record("stop_audio")
        override suspend fun autoCaptureStart(
            mode: String,
            intervalSec: Int?,
            clipSec: Int?,
            segmentSec: Int?,
            totalSec: Int?,
        ): McpToolResult = record("autocapture_start:$mode:$intervalSec:$clipSec:$segmentSec:$totalSec")

        override suspend fun autoCaptureStop(): McpToolResult = record("autocapture_stop")
        override suspend fun syncFromGlasses(): McpToolResult = record("sync_from_glasses")
        override suspend fun listMedia(limit: Int): McpToolResult = record("list_media:$limit")
        override suspend fun getPhoto(name: String, maxEdge: Int): McpToolResult = record("get_photo:$name:$maxEdge")
    }

    private fun parseJsonBody(outcome: McpHttpOutcome): JsonObject {
        assertTrue("JsonBody を期待: $outcome", outcome is McpHttpOutcome.JsonBody)
        val jb = outcome as McpHttpOutcome.JsonBody
        assertEquals(200, jb.status)
        return json.parseToJsonElement(jb.body).jsonObject
    }

    @Test
    fun initialize_echoesClientVersionAndIssuesSessionId() = runTest {
        val handler = McpProtocolHandler(
            gateway = FakeGateway(),
            serverVersion = "1.3.1",
            sessionIdGenerator = { "sess-fixed-1" },
        )
        val req = """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26"}}"""
        val outcome = handler.handlePost(req)
        assertTrue(outcome is McpHttpOutcome.JsonBody)
        val jb = outcome as McpHttpOutcome.JsonBody
        assertEquals("sess-fixed-1", jb.sessionId)

        val root = json.parseToJsonElement(jb.body).jsonObject
        assertEquals("2.0", root["jsonrpc"]?.jsonPrimitive?.content)
        assertEquals(1, root["id"]?.jsonPrimitive?.intOrNull)
        val result = root["result"]!!.jsonObject
        assertEquals("2025-03-26", result["protocolVersion"]?.jsonPrimitive?.content)
        assertNotNull(result["capabilities"]?.jsonObject?.get("tools"))
        val info = result["serverInfo"]!!.jsonObject
        assertEquals("dpvr-link", info["name"]?.jsonPrimitive?.content)
        assertEquals("1.3.1", info["version"]?.jsonPrimitive?.content)
    }

    @Test
    fun initialize_defaultsProtocolVersionWhenOmitted() = runTest {
        val handler = McpProtocolHandler(gateway = FakeGateway())
        val req = """{"jsonrpc":"2.0","id":"init-2","method":"initialize","params":{}}"""
        val root = parseJsonBody(handler.handlePost(req))
        val result = root["result"]!!.jsonObject
        assertEquals(McpProtocolHandler.DEFAULT_PROTOCOL_VERSION, result["protocolVersion"]?.jsonPrimitive?.content)
        assertEquals("init-2", root["id"]?.jsonPrimitive?.content)
    }

    @Test
    fun notificationsInitialized_returnsAcceptedEmpty() = runTest {
        val handler = McpProtocolHandler(gateway = FakeGateway())
        val req = """{"jsonrpc":"2.0","method":"notifications/initialized"}"""
        val outcome = handler.handlePost(req)
        assertEquals(McpHttpOutcome.AcceptedEmpty, outcome)
    }

    @Test
    fun ping_returnsEmptyObjectResult() = runTest {
        val handler = McpProtocolHandler(gateway = FakeGateway())
        val req = """{"jsonrpc":"2.0","id":7,"method":"ping"}"""
        val root = parseJsonBody(handler.handlePost(req))
        assertEquals(7, root["id"]?.jsonPrimitive?.intOrNull)
        assertEquals(0, root["result"]!!.jsonObject.size)
    }

    @Test
    fun toolsList_containsAllRequiredToolsWithSchemas() = runTest {
        val handler = McpProtocolHandler(gateway = FakeGateway())
        val req = """{"jsonrpc":"2.0","id":2,"method":"tools/list"}"""
        val root = parseJsonBody(handler.handlePost(req))
        val tools = root["result"]!!.jsonObject["tools"]!!.jsonArray
        val names = tools.map { it.jsonObject["name"]!!.jsonPrimitive.content }.toSet()

        val expected = setOf(
            "glass_status",
            "take_photo",
            "start_video",
            "stop_video",
            "start_audio",
            "stop_audio",
            "autocapture_start",
            "autocapture_stop",
            "sync_from_glasses",
            "list_media",
            "get_photo",
        )
        assertEquals(expected, names)

        for (t in tools) {
            val obj = t.jsonObject
            assertTrue(obj["description"]!!.jsonPrimitive.content.isNotBlank())
            val schema = obj["inputSchema"]!!.jsonObject
            assertEquals("object", schema["type"]?.jsonPrimitive?.content)
        }

        // sync_from_glasses の説明に自動削除される旨があること
        val syncTool = tools.first { it.jsonObject["name"]!!.jsonPrimitive.content == "sync_from_glasses" }.jsonObject
        assertTrue(syncTool["description"]!!.jsonPrimitive.content.contains("自動削除"))
    }

    @Test
    fun toolsCall_dispatchesAllToolsAndLogs() = runTest {
        val gw = FakeGateway()
        val logs = mutableListOf<Pair<String, Boolean>>()
        val handler = McpProtocolHandler(
            gateway = gw,
            onToolLog = { name, ok -> logs += name to ok },
        )

        val requests = listOf(
            """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"glass_status"}}""",
            """{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"take_photo"}}""",
            """{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"take_photo","arguments":{"preview":false}}}""",
            """{"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"start_video","arguments":{"seconds":30}}}""",
            """{"jsonrpc":"2.0","id":5,"method":"tools/call","params":{"name":"stop_video"}}""",
            """{"jsonrpc":"2.0","id":6,"method":"tools/call","params":{"name":"start_audio","arguments":{"seconds":120}}}""",
            """{"jsonrpc":"2.0","id":7,"method":"tools/call","params":{"name":"stop_audio"}}""",
            """{"jsonrpc":"2.0","id":8,"method":"tools/call","params":{"name":"autocapture_start","arguments":{"mode":"photo_interval","interval_sec":15,"total_sec":600}}}""",
            """{"jsonrpc":"2.0","id":9,"method":"tools/call","params":{"name":"autocapture_stop"}}""",
            """{"jsonrpc":"2.0","id":10,"method":"tools/call","params":{"name":"sync_from_glasses"}}""",
            """{"jsonrpc":"2.0","id":11,"method":"tools/call","params":{"name":"list_media"}}""",
            """{"jsonrpc":"2.0","id":12,"method":"tools/call","params":{"name":"get_photo","arguments":{"name":"IMG_0001.JPG","max_edge":512}}}""",
        )

        for (req in requests) {
            val root = parseJsonBody(handler.handlePost(req))
            val result = root["result"]!!.jsonObject
            assertNull(result["isError"])
            val content = result["content"]!!.jsonArray
            assertEquals("text", content[0].jsonObject["type"]?.jsonPrimitive?.content)
        }

        assertEquals(
            listOf(
                "glass_status",
                "take_photo:true",
                "take_photo:false",
                "start_video:30",
                "stop_video",
                "start_audio:120",
                "stop_audio",
                "autocapture_start:photo_interval:15:null:null:600",
                "autocapture_stop",
                "sync_from_glasses",
                "list_media:20",
                "get_photo:IMG_0001.JPG:512",
            ),
            gw.calls,
        )
        assertEquals(12, logs.size)
        assertTrue(logs.all { it.second })
    }

    @Test
    fun toolsCall_encodesImageContentAndErrorFlag() = runTest {
        val gw = FakeGateway()
        val logs = mutableListOf<Pair<String, Boolean>>()
        val handler = McpProtocolHandler(gateway = gw, onToolLog = { t, ok -> logs += t to ok })

        gw.nextResult = McpToolResult(
            text = "撮影完了",
            imageBase64 = "AAECAw==",
            imageMimeType = "image/jpeg",
            isError = false,
        )
        val okRoot = parseJsonBody(
            handler.handlePost("""{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"take_photo"}}"""),
        )
        val okContent = okRoot["result"]!!.jsonObject["content"]!!.jsonArray
        assertEquals(2, okContent.size)
        assertEquals("image", okContent[1].jsonObject["type"]?.jsonPrimitive?.content)
        assertEquals("AAECAw==", okContent[1].jsonObject["data"]?.jsonPrimitive?.content)
        assertEquals("image/jpeg", okContent[1].jsonObject["mimeType"]?.jsonPrimitive?.content)

        gw.nextResult = McpToolResult.error("グラスが未接続です")
        val errRoot = parseJsonBody(
            handler.handlePost("""{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"start_video"}}"""),
        )
        val errResult = errRoot["result"]!!.jsonObject
        assertEquals(true, errResult["isError"]?.jsonPrimitive?.booleanOrNull)
        assertEquals("グラスが未接続です", errResult["content"]!!.jsonArray[0].jsonObject["text"]?.jsonPrimitive?.content)
        assertEquals(listOf("take_photo" to true, "start_video" to false), logs)
    }

    @Test
    fun toolsCall_validatesArgumentsAndRejectsUnknownTool() = runTest {
        val gw = FakeGateway()
        val handler = McpProtocolHandler(gateway = gw)

        // seconds 範囲外
        val badSec = parseJsonBody(
            handler.handlePost("""{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"start_video","arguments":{"seconds":9999}}}"""),
        )
        assertEquals(true, badSec["result"]!!.jsonObject["isError"]?.jsonPrimitive?.booleanOrNull)

        // mode 不正
        val badMode = parseJsonBody(
            handler.handlePost("""{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"autocapture_start","arguments":{"mode":"invalid"}}}"""),
        )
        assertEquals(true, badMode["result"]!!.jsonObject["isError"]?.jsonPrimitive?.booleanOrNull)

        // get_photo の name 欠落
        val missingName = parseJsonBody(
            handler.handlePost("""{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"get_photo","arguments":{}}}"""),
        )
        assertEquals(true, missingName["result"]!!.jsonObject["isError"]?.jsonPrimitive?.booleanOrNull)

        // 未知ツールは -32602
        val unknown = parseJsonBody(
            handler.handlePost("""{"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"factory_reset"}}"""),
        )
        assertEquals(-32602, unknown["error"]!!.jsonObject["code"]?.jsonPrimitive?.intOrNull)
        assertTrue(gw.calls.isEmpty())
    }

    @Test
    fun unknownMethod_returnsMinus32601() = runTest {
        val handler = McpProtocolHandler(gateway = FakeGateway())
        val root = parseJsonBody(
            handler.handlePost("""{"jsonrpc":"2.0","id":99,"method":"resources/list"}"""),
        )
        assertEquals(99, root["id"]?.jsonPrimitive?.intOrNull)
        val error = root["error"]!!.jsonObject
        assertEquals(-32601, error["code"]?.jsonPrimitive?.intOrNull)
        assertFalse(error["message"]!!.jsonPrimitive.content.isBlank())
    }

    @Test
    fun malformedAndBatchRequests_returnJsonRpcErrors() = runTest {
        val handler = McpProtocolHandler(gateway = FakeGateway())

        // 構文エラー -> -32700
        val parseErr = parseJsonBody(handler.handlePost("{broken"))
        assertEquals(-32700, parseErr["error"]!!.jsonObject["code"]?.jsonPrimitive?.intOrNull)

        // バッチ配列は非対応 -> -32600
        val batchErr = parseJsonBody(handler.handlePost("""[{"jsonrpc":"2.0","id":1,"method":"ping"}]"""))
        assertEquals(-32600, batchErr["error"]!!.jsonObject["code"]?.jsonPrimitive?.intOrNull)

        // jsonrpc バージョン不正 -> -32600
        val badVer = parseJsonBody(handler.handlePost("""{"jsonrpc":"1.0","id":1,"method":"ping"}"""))
        assertEquals(-32600, badVer["error"]!!.jsonObject["code"]?.jsonPrimitive?.intOrNull)
    }
}
