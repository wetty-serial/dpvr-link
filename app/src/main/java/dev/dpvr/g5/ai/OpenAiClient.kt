package dev.dpvr.g5.ai

import java.io.IOException
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** 全リクエストの先頭に入れる役割指示。 */
internal const val OPENAI_SYSTEM_PROMPT =
    "あなたはスマートグラス DPVR G5 の利用者を助けるアシスタントです。日本語で簡潔に答えてください。"

/** ストリーム 1 行の解釈結果。 */
internal sealed interface SseEvent {
    data class Delta(val text: String) : SseEvent
    data object Done : SseEvent
}

/** `data: {...}` 行から本文差分を取り出す。[DONE] は [SseEvent.Done]、対象外・空差分は null。 */
internal fun parseSseLine(line: String): SseEvent? {
    if (!line.startsWith("data:")) return null
    val payload = line.removePrefix("data:").trim()
    if (payload == "[DONE]") return SseEvent.Done
    val frame = runCatching { hermesJson.parseToJsonElement(payload) as? JsonObject }.getOrNull() ?: return null
    val delta = ((frame["choices"] as? JsonArray)?.firstOrNull() as? JsonObject)?.get("delta") as? JsonObject
        ?: return null
    val text = (delta["content"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
    return SseEvent.Delta(text)
}

/** チャット完了リクエストの JSON を組み立てる（純粋関数・テスト用）。 */
internal fun buildChatRequest(config: OpenAiConfig, messages: List<ChatMessage>): String {
    val array = buildJsonArray {
        addJsonObject {
            put("role", "system")
            put("content", OPENAI_SYSTEM_PROMPT)
        }
        for (message in messages) {
            addJsonObject {
                put("role", if (message.role == ChatRole.USER) "user" else "assistant")
                val images = message.allImages
                if (message.role == ChatRole.USER && images.isNotEmpty()) {
                    putJsonArray("content") {
                        addJsonObject {
                            put("type", "text")
                            put("text", message.text)
                        }
                        for (image in images) {
                            addJsonObject {
                                put("type", "image_url")
                                putJsonObject("image_url") {
                                    put("url", "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(image))
                                }
                            }
                        }
                    }
                } else {
                    put("content", message.text)
                }
            }
        }
    }
    return buildJsonObject {
        put("model", config.model)
        put("stream", true)
        put("messages", array)
    }.toString()
}

@Serializable
private data class TranscriptionResponse(val text: String = "")

/**
 * OpenAI 互換 API のクライアント（OkHttp）。チャットは SSE で逐次、STT は multipart。
 * [chatOverride] はテスト用の差し込み口（null なら実 HTTP）。
 */
class OpenAiClient(
    private val config: OpenAiConfig,
    private val http: OkHttpClient = defaultOpenAiHttpClient(),
    private val chatOverride: (suspend (List<ChatMessage>, (String) -> Unit) -> Result<String>)? = null,
) {
    /** `POST /chat/completions`（stream=true）。戻り値は全文。 */
    suspend fun streamChat(messages: List<ChatMessage>, onDelta: (String) -> Unit): Result<String> {
        chatOverride?.let { return it(messages, onDelta) }
        if (config.model.isBlank()) return Result.failure(IllegalStateException("モデル未設定"))
        return try {
            withContext(Dispatchers.IO) {
                val body = buildChatRequest(config, messages)
                    .toRequestBody("application/json; charset=utf-8".toMediaType())
                val request = Request.Builder()
                    .url(config.endpointBase + "/chat/completions")
                    .authorize()
                    .post(body)
                    .build()
                val call = http.newCall(request)
                // コルーチン取消で即座に通信を止める
                val cancelHandle = coroutineContext[Job]?.invokeOnCompletion { if (it != null) call.cancel() }
                try {
                    call.execute().use { reply ->
                        if (!reply.isSuccessful) {
                            val detail = reply.body?.string().orEmpty()
                            return@withContext Result.failure(IllegalStateException(httpError(reply.code, detail)))
                        }
                        val source = reply.body?.source()
                            ?: return@withContext Result.failure(IllegalStateException("応答本文がありません"))
                        val full = StringBuilder()
                        while (true) {
                            val line = source.readUtf8Line() ?: break
                            coroutineContext.ensureActive()
                            when (val event = parseSseLine(line)) {
                                is SseEvent.Delta -> {
                                    full.append(event.text)
                                    onDelta(event.text)
                                }
                                SseEvent.Done -> break
                                null -> Unit
                            }
                        }
                        Result.success(full.toString())
                    }
                } finally {
                    cancelHandle?.dispose()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            coroutineContext.ensureActive()
            Result.failure(IllegalStateException(e.message ?: "通信に失敗"))
        } catch (e: IllegalArgumentException) {
            Result.failure(IllegalStateException("API URL が不正: ${e.message}"))
        }
    }

    /** `POST /audio/transcriptions`（audio.wav・model=sttModel・language=ja）。 */
    suspend fun transcribe(wav: ByteArray): Result<String> {
        if (wav.isEmpty()) return Result.failure(IllegalArgumentException("音声が空です"))
        return try {
            withContext(Dispatchers.IO) {
                val multipart = MultipartBody.Builder()
                    .setType(MultipartBody.FORM)
                    .addFormDataPart("file", "audio.wav", wav.toRequestBody("audio/wav".toMediaType()))
                    .addFormDataPart("model", config.sttModel)
                    .addFormDataPart("language", "ja")
                    .build()
                val request = Request.Builder()
                    .url(config.endpointBase + "/audio/transcriptions")
                    .authorize()
                    .post(multipart)
                    .build()
                val call = http.newCall(request)
                val cancelHandle = coroutineContext[Job]?.invokeOnCompletion { if (it != null) call.cancel() }
                try {
                    call.execute().use { reply ->
                        val raw = reply.body?.string().orEmpty()
                        if (!reply.isSuccessful) {
                            return@withContext Result.failure(IllegalStateException(httpError(reply.code, raw)))
                        }
                        val text = runCatching {
                            hermesJson.decodeFromString<TranscriptionResponse>(raw).text
                        }.getOrElse {
                            return@withContext Result.failure(IllegalStateException("文字起こし結果を読めません"))
                        }
                        Result.success(text)
                    }
                } finally {
                    cancelHandle?.dispose()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            coroutineContext.ensureActive()
            Result.failure(IllegalStateException(e.message ?: "通信に失敗"))
        } catch (e: IllegalArgumentException) {
            Result.failure(IllegalStateException("API URL が不正: ${e.message}"))
        }
    }

    private fun Request.Builder.authorize(): Request.Builder =
        if (config.apiKey.isNotBlank()) header("Authorization", "Bearer ${config.apiKey}") else this

    /** `HTTP <code>: <error.message | 本文先頭300文字>`。 */
    private fun httpError(code: Int, body: String): String {
        val detail = runCatching {
            val obj = hermesJson.parseToJsonElement(body) as JsonObject
            ((obj["error"] as? JsonObject)?.get("message") as? JsonPrimitive)?.content
        }.getOrNull()
        return "HTTP $code: " + (detail?.takeIf { it.isNotBlank() } ?: body.take(300))
    }
}

/** 読み取り待ちを長くとる OkHttpClient（ストリーム用）。 */
internal fun defaultOpenAiHttpClient(): OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(15, TimeUnit.SECONDS)
    .readTimeout(120, TimeUnit.SECONDS)
    .writeTimeout(60, TimeUnit.SECONDS)
    .build()
