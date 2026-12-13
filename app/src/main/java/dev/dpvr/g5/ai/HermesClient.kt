package dev.dpvr.g5.ai

import java.io.File
import java.io.IOException
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Hermes dashboard REST client (design §7.1, §7.2, §7.5): profiles, sessions, messages, STT, TTS and
 * GPT-Live. Auth header follows [HermesConfig.authMode]; `?profile=` is added whenever the config
 * names one. Every method returns [HermesResult], so callers see network/HTTP/parse failures.
 */
class HermesClient(
    private val config: HermesConfig,
    private val httpClient: OkHttpClient = sharedHermesHttpClient,
) {
    /** Auth/URL smoke test: `GET /api/profiles`. */
    suspend fun testConnection(): HermesResult<List<HermesProfile>> = listProfiles()

    suspend fun listProfiles(): HermesResult<List<HermesProfile>> =
        get("api/profiles", query = query()).decodeWith { hermesJson.decodeFromString<HermesProfileList>(it).profiles }

    suspend fun listSessions(limit: Int = 50, offset: Int = 0): HermesResult<HermesSessionList> =
        get(
            "api/sessions",
            query = query(
                "limit" to limit.toString(),
                "offset" to offset.toString(),
                "order" to "recent",
                "archived" to "exclude",
            ),
        ).decodeWith { hermesJson.decodeFromString<HermesSessionList>(it) }

    suspend fun getSession(sessionId: String): HermesResult<HermesSession> {
        if (sessionId.isBlank()) return emptyArgument("session id")
        return get("api/sessions", sessionId, query = query())
            .decodeWith { hermesJson.decodeFromString<HermesSession>(it) }
    }

    suspend fun getMessages(sessionId: String, limit: Int = 100, offset: Int = 0): HermesResult<HermesMessageList> {
        if (sessionId.isBlank()) return emptyArgument("session id")
        return get(
            "api/sessions",
            sessionId,
            "messages",
            query = query(
                "limit" to limit.toString(),
                "offset" to offset.toString(),
                "order" to "latest",
                "inline_images" to "false",
            ),
        ).decodeWith { hermesJson.decodeFromString<HermesMessageList>(it) }
    }

    /**
     * `POST /api/audio/transcribe` with the clip as a `data:audio/wav;base64,…` URL (25 MB server cap).
     * An empty transcript is a normal 200 (silence), not an error.
     */
    suspend fun transcribe(wavBytes: ByteArray): HermesResult<HermesTranscription> {
        if (wavBytes.isEmpty()) return emptyArgument("WAV payload")
        // 25 MB の Base64 化は呼び出し元（Main）でやらない。
        val body = withContext(Dispatchers.Default) {
            val dataUrl = "data:audio/wav;base64," + Base64.getEncoder().encodeToString(wavBytes)
            hermesJson.encodeToString(HermesTranscribeRequest(dataUrl = dataUrl))
        }
        return post("api/audio/transcribe", body).decodeWith { hermesJson.decodeFromString<HermesTranscription>(it) }
    }

    /** `POST /api/audio/speak`; the reply's `data:audio/…;base64,…` URL is decoded to bytes. */
    suspend fun speak(text: String): HermesResult<HermesAudio> {
        if (text.isBlank()) return emptyArgument("TTS text")
        val posted = post("api/audio/speak", hermesJson.encodeToString(HermesSpeakRequest(text)))
        if (posted is HermesResult.Err) return posted
        // Base64 デコードも呼び出し元（Main）でやらない。
        return withContext(Dispatchers.Default) {
            posted.decodeWith { raw ->
                val response = hermesJson.decodeFromString<HermesSpeakResponse>(raw)
                val (mimeType, bytes) = decodeDataUrl(response.dataUrl)
                HermesAudio(bytes = bytes, mimeType = mimeType.ifEmpty { response.mimeType })
            }
        }
    }

    suspend fun voiceLiveStatus(): HermesResult<HermesVoiceLiveStatus> =
        get("api/audio/voice-live/status", query = query())
            .decodeWith { hermesJson.decodeFromString<HermesVoiceLiveStatus>(it) }

    /**
     * `POST /api/audio/voice-live/session`. [sdpOffer] is sent byte-exact: the vendor's SDP parser
     * needs the trailing CRLF, so it is never trimmed (design §7.5, `speech/voice/live.py`).
     */
    suspend fun voiceLiveSession(
        sdpOffer: String,
        history: List<HermesLiveHistoryTurn> = emptyList(),
    ): HermesResult<HermesVoiceLiveSession> {
        if (sdpOffer.isBlank()) return emptyArgument("SDP offer")
        val body = hermesJson.encodeToString(
            HermesVoiceLiveSessionRequest(sdp = sdpOffer, history = history.ifEmpty { null }),
        )
        return post("api/audio/voice-live/session", body)
            .decodeWith { hermesJson.decodeFromString<HermesVoiceLiveSession>(it) }
    }

    /**
     * `POST /api/files/upload-stream` へファイルをストリーミング送信する（上限 100MB）。
     * 大きな動画で OOM にならないよう `file.asRequestBody` で直接送る。
     */
    suspend fun uploadFileStream(
        file: File,
        remotePath: String,
        mimeType: String = "application/octet-stream",
        overwrite: Boolean = true,
        profile: String? = config.takeProfile(),
    ): HermesResult<HermesUploadedFile> {
        if (remotePath.isBlank()) return emptyArgument("remote path")
        if (!file.isFile) {
            return HermesResult.Err(HermesError(HermesErrorKind.PROTOCOL, "file not found: ${file.name}"))
        }
        val mediaType = runCatching { mimeType.toMediaType() }.getOrElse { OCTET_STREAM_MEDIA_TYPE }
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("file", file.name, file.asRequestBody(mediaType))
            .addFormDataPart("path", remotePath)
            .addFormDataPart("overwrite", overwrite.toString())
            .build()
        return execute("POST", listOf("api", "files", "upload-stream"), queryWithProfile(profile), body)
            .decodeWith { hermesJson.decodeFromString<HermesUploadedFile>(it) }
    }

    // ── plumbing ────────────────────────────────────────────────────────────────────────────

    private suspend fun get(
        vararg path: String,
        query: Map<String, String?> = emptyMap(),
    ): HermesResult<String> = execute("GET", path.toList(), query, body = null)

    private suspend fun post(path: String, json: String): HermesResult<String> =
        execute("POST", listOf(path), query(), json.toRequestBody(JSON_MEDIA_TYPE))

    private suspend fun execute(
        method: String,
        path: List<String>,
        query: Map<String, String?>,
        body: RequestBody?,
    ): HermesResult<String> {
        val url = try {
            config.httpUrl(path, query)
        } catch (e: IllegalArgumentException) {
            return HermesResult.Err(HermesError(HermesErrorKind.PROTOCOL, "Invalid Hermes base URL: ${config.baseUrl}"))
        }
        val request = try {
            Request.Builder().url(url).method(method, body).authorize().build()
        } catch (e: IllegalArgumentException) {
            // header() は非 ASCII・制御文字で IllegalArgumentException を投げる（P0-02）。
            return HermesResult.Err(invalidHeader())
        }
        return try {
            // P0-01: execute() だけでなく本文の読込・クローズまで IO ディスパッチャで完結させる。
            withContext(Dispatchers.IO) {
                val call = httpClient.newCall(request)
                // コルーチン取消で大きなファイル送信を即中断する
                val cancelHandle = coroutineContext[Job]?.invokeOnCompletion { cause ->
                    if (cause != null) call.cancel()
                }
                try {
                    call.execute().use { reply ->
                        val text = reply.body?.string().orEmpty()
                        if (reply.isSuccessful) {
                            HermesResult.Ok(text)
                        } else {
                            val kind = if (reply.code == 401 || reply.code == 403) {
                                HermesErrorKind.AUTH
                            } else {
                                HermesErrorKind.HTTP
                            }
                            HermesResult.Err(HermesError(kind, errorMessage(text, reply.code), httpStatus = reply.code))
                        }
                    }
                } catch (e: IOException) {
                    if (!coroutineContext.isActive) coroutineContext.ensureActive()
                    throw e
                } finally {
                    cancelHandle?.dispose()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            HermesResult.Err(HermesError(HermesErrorKind.NETWORK, e.message ?: "network error"))
        }
    }

    private fun invalidHeader(): HermesError = HermesError(
        HermesErrorKind.PROTOCOL,
        "トークン/認証ヘッダに使えない文字が含まれています（全角・改行など）",
    )

    private fun Request.Builder.authorize(): Request.Builder = when (config.authMode) {
        HermesAuthMode.SESSION_TOKEN -> header("X-Hermes-Session-Token", config.token)
        HermesAuthMode.BEARER -> header("Authorization", "Bearer ${config.token}")
    }

    private fun query(vararg pairs: Pair<String, String?>): Map<String, String?> =
        queryWithProfile(config.takeProfile(), *pairs)

    private fun queryWithProfile(profile: String?, vararg pairs: Pair<String, String?>): Map<String, String?> {
        val query = mutableMapOf<String, String?>()
        pairs.forEach { (key, value) -> query[key] = value }
        profile?.takeIf { it.isNotBlank() }?.let { query["profile"] = it }
        return query
    }

    private fun errorMessage(raw: String, status: Int): String {
        val detail = runCatching {
            val objectBody = hermesJson.parseToJsonElement(raw) as? JsonObject
            objectBody?.get("detail").asString() ?: objectBody?.get("error").asString()
        }.getOrNull()
        return detail?.takeIf { it.isNotBlank() } ?: "HTTP $status"
    }

    private fun emptyArgument(what: String): HermesResult<Nothing> =
        HermesResult.Err(HermesError(HermesErrorKind.PROTOCOL, "$what is empty"))

    private companion object {
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        val OCTET_STREAM_MEDIA_TYPE = "application/octet-stream".toMediaType()
    }
}

/** `data:<mime>;base64,<payload>` → mime + bytes; throws [IllegalArgumentException] when malformed. */
internal fun decodeDataUrl(dataUrl: String): Pair<String, ByteArray> {
    require(dataUrl.startsWith("data:")) { "Not a data URL" }
    val comma = dataUrl.indexOf(',')
    require(comma > 0) { "Data URL has no payload" }
    val header = dataUrl.substring(5, comma)
    require(header.endsWith(";base64")) { "Data URL is not base64" }
    val mimeType = header.removeSuffix(";base64").substringBefore(';').trim()
    val bytes = Base64.getDecoder().decode(dataUrl.substring(comma + 1))
    return mimeType to bytes
}

/** Decodes a JSON body, turning serialization trouble into [HermesErrorKind.PARSE]. */
internal inline fun <T> HermesResult<String>.decodeWith(block: (String) -> T): HermesResult<T> = when (this) {
    is HermesResult.Err -> this
    is HermesResult.Ok -> try {
        HermesResult.Ok(block(value))
    } catch (e: SerializationException) {
        HermesResult.Err(HermesError(HermesErrorKind.PARSE, e.message ?: "malformed JSON response"))
    } catch (e: IllegalArgumentException) {
        HermesResult.Err(HermesError(HermesErrorKind.PARSE, e.message ?: "malformed response"))
    }
}

internal fun defaultHermesHttpClient(): OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(10, TimeUnit.SECONDS)
    .readTimeout(60, TimeUnit.SECONDS)
    .writeTimeout(30, TimeUnit.SECONDS)
    .build()

/**
 * プロセスで 1 個だけ使う OkHttpClient（P1-01）。REST / WS / 接続テストで使い回す。
 * OkHttpClient はスレッドセーフなので、設定変更ごとに作り直す必要はない（作り直すと接続プールと
 * スレッドが増えるだけ）。
 */
internal val sharedHermesHttpClient: OkHttpClient by lazy { defaultHermesHttpClient() }
