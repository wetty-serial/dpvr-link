package dev.dpvr.g5.ai

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import androidx.exifinterface.media.ExifInterface
import dev.dpvr.g5.core.SettingsRepository
import dev.dpvr.g5.wifi.MediaExport
import dev.dpvr.g5.wifi.MediaLibrary
import io.github.wettyserial.g5.G5Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** Gemini 画像生成・スタイル変換の結果型。 */
sealed class GeminiImageResult {
    class Success(
        val imageBytes: ByteArray,
        val mimeType: String,
    ) : GeminiImageResult() {
        override fun toString(): String = "GeminiImageResult.Success(mimeType=$mimeType, bytes=${imageBytes.size})"
    }

    sealed class Error : GeminiImageResult() {
        /** 設定に Gemini API キーが未入力。UI から設定画面へ誘導する。 */
        data object ApiKeyMissing : Error()

        /** 429 または RESOURCE_EXHAUSTED によるクォータ超過。 */
        data class QuotaExceeded(val httpStatus: Int, val message: String) : Error()

        /** クォータ以外の HTTP エラー（認証失敗・モデル不正・サーバエラー等）。 */
        data class HttpError(val httpStatus: Int, val message: String) : Error()

        /** タイムアウト・接続断などの通信エラー。 */
        data class NetworkError(val message: String) : Error()

        /** HTTP 200 だが応答に画像 part（inlineData）が含まれなかった。 */
        data object NoImageReturned : Error()

        /** JSON パースや Base64 デコードに失敗した。 */
        data class ParseError(val message: String) : Error()

        /** 入力画像・プロンプト・モデル名・ヘッダ文字などの不正。 */
        data class InvalidInput(val message: String) : Error()
    }
}

/**
 * Gemini API (`POST /v1beta/models/{model}:generateContent`) の画像スタイル変換クライアント（設計書 §5.4）。
 *
 * API キーは秘密値のため、[toString]・ログ・エラーメッセージのいずれにも出力しない。
 */
class GeminiImageClient(
    private val apiKey: String,
    model: String = SettingsRepository.DEFAULT_GEMINI_IMAGE_MODEL,
    private val baseUrl: String = DEFAULT_BASE_URL,
    private val httpClient: OkHttpClient = sharedGeminiHttpClient,
) {
    val model: String = model.trim().ifEmpty { SettingsRepository.DEFAULT_GEMINI_IMAGE_MODEL }

    /**
     * [imageBytes] を [prompt] に従って変換し、応答の `inlineData` を返す。
     * API キーが空の場合は通信せず [GeminiImageResult.Error.ApiKeyMissing] を返す。
     */
    suspend fun transformImage(
        imageBytes: ByteArray,
        mimeType: String,
        prompt: String,
    ): GeminiImageResult {
        val key = apiKey.trim()
        if (key.isEmpty()) return GeminiImageResult.Error.ApiKeyMissing
        if (imageBytes.isEmpty()) return GeminiImageResult.Error.InvalidInput("empty image")
        if (prompt.isBlank()) return GeminiImageResult.Error.InvalidInput("empty prompt")
        if (model.any { it == '/' || it == '?' || it == '#' || it.isWhitespace() }) {
            return GeminiImageResult.Error.InvalidInput("invalid model id")
        }

        val endpoint = buildEndpoint()
            ?: return GeminiImageResult.Error.InvalidInput("invalid base url")

        val bodyJson = withContext(Dispatchers.Default) {
            val encoded = Base64.getEncoder().encodeToString(imageBytes)
            val payload = GeminiGenerateContentRequest(
                contents = listOf(
                    GeminiRequestContent(
                        parts = listOf(
                            GeminiRequestPart(text = prompt),
                            GeminiRequestPart(
                                inlineData = GeminiRequestInlineData(
                                    mimeType = mimeType.ifBlank { "image/jpeg" },
                                    data = encoded,
                                ),
                            ),
                        ),
                    ),
                ),
                generationConfig = GeminiGenerationConfig(
                    responseModalities = listOf("TEXT", "IMAGE"),
                ),
            )
            geminiJson.encodeToString(payload)
        }

        val request = try {
            Request.Builder()
                .url(endpoint)
                .header(API_KEY_HEADER, key)
                .post(bodyJson.toRequestBody(JSON_MEDIA_TYPE))
                .build()
        } catch (_: IllegalArgumentException) {
            // OkHttp の header() は不正文字を含む値自体を例外メッセージに入れることがあるため、固定文のみ返す
            return GeminiImageResult.Error.InvalidInput("invalid api key characters")
        }

        return try {
            withContext(Dispatchers.IO) {
                httpClient.newCall(request).execute().use { reply ->
                    val raw = reply.body?.string().orEmpty()
                    if (!reply.isSuccessful) {
                        classifyHttpError(reply.code, raw, key)
                    } else {
                        parseSuccessResponse(raw)
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            GeminiImageResult.Error.NetworkError(redactKey(e.message ?: "network error", key))
        }
    }

    private fun buildEndpoint() = baseUrl.trimEnd('/').toHttpUrlOrNull()
        ?.newBuilder()
        ?.addPathSegment("v1beta")
        ?.addPathSegment("models")
        ?.addPathSegment("$model:generateContent")
        ?.build()

    private fun classifyHttpError(status: Int, raw: String, key: String): GeminiImageResult.Error {
        val parsed = runCatching { geminiJson.decodeFromString<GeminiErrorEnvelope>(raw).error }.getOrNull()
        val rawMessage = parsed?.message?.takeIf { it.isNotBlank() } ?: "HTTP $status"
        val safeMessage = redactKey(rawMessage, key)
        val isQuota = status == 429 || parsed?.status.equals("RESOURCE_EXHAUSTED", ignoreCase = true)
        return if (isQuota) {
            GeminiImageResult.Error.QuotaExceeded(status, safeMessage)
        } else {
            GeminiImageResult.Error.HttpError(status, safeMessage)
        }
    }

    private fun parseSuccessResponse(raw: String): GeminiImageResult {
        val response = try {
            geminiJson.decodeFromString<GeminiGenerateContentResponse>(raw)
        } catch (e: SerializationException) {
            return GeminiImageResult.Error.ParseError(e.message ?: "malformed JSON")
        }
        val imagePart = response.candidates
            .asSequence()
            .flatMap { it.content?.parts.orEmpty().asSequence() }
            .mapNotNull { it.resolvedInlineData }
            .firstOrNull { !it.data.isNullOrBlank() }
            ?: return GeminiImageResult.Error.NoImageReturned

        val decoded = try {
            Base64.getMimeDecoder().decode(imagePart.data!!)
        } catch (e: IllegalArgumentException) {
            return GeminiImageResult.Error.ParseError(e.message ?: "invalid base64 image")
        }
        if (decoded.isEmpty()) return GeminiImageResult.Error.NoImageReturned
        return GeminiImageResult.Success(
            imageBytes = decoded,
            mimeType = imagePart.resolvedMimeType,
        )
    }

    private fun redactKey(text: String, key: String): String =
        if (key.isNotEmpty() && text.contains(key)) text.replace(key, "[REDACTED]") else text

    override fun toString(): String = "GeminiImageClient(model=$model)"

    companion object {
        const val DEFAULT_BASE_URL = "https://generativelanguage.googleapis.com"
        const val API_KEY_HEADER = "x-goog-api-key"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}

/** 送信用の準備済み画像バイト列。 */
internal class PreparedGeminiImage(
    val bytes: ByteArray,
    val mimeType: String,
    val downscaled: Boolean,
)

/**
 * ギャラリーの写真ファイルを Gemini 送信向けに読み込む。
 * [GeminiStyleTransform.MAX_INLINE_IMAGE_BYTES] 以下ならそのまま読み込み、超過時のみ長辺 2048px 以内に縮小する。
 */
internal object GeminiImagePreparer {
    private const val DOWNSCALE_JPEG_QUALITY = 85

    @Throws(IOException::class)
    fun prepare(file: File): PreparedGeminiImage {
        if (!file.isFile) throw IOException("image file not found")
        if (!GeminiStyleTransform.shouldDownscale(file.length())) {
            val mime = GeminiStyleTransform.mimeTypeForExtension(file.extension)
            return PreparedGeminiImage(
                bytes = file.readBytes(),
                mimeType = mime,
                downscaled = false,
            )
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            throw IOException("failed to decode image bounds")
        }
        val sampleSize = GeminiStyleTransform.computeInSampleSize(bounds.outWidth, bounds.outHeight)
        val decoded = BitmapFactory.decodeFile(
            file.absolutePath,
            BitmapFactory.Options().apply { inSampleSize = sampleSize },
        ) ?: throw IOException("failed to decode image")

        val (targetW, targetH) = GeminiStyleTransform.computeDownscaleDimensions(decoded.width, decoded.height)
        val scaled = if (targetW != decoded.width || targetH != decoded.height) {
            Bitmap.createScaledBitmap(decoded, targetW, targetH, true).also {
                if (it !== decoded) decoded.recycle()
            }
        } else {
            decoded
        }
        // 再圧縮で EXIF Orientation が消えるため、回転・反転を画素へ焼き込む
        val finalBitmap = applyExifOrientation(scaled, readOrientation(file))
        val outW = finalBitmap.width
        val outH = finalBitmap.height
        val out = ByteArrayOutputStream()
        try {
            if (!finalBitmap.compress(Bitmap.CompressFormat.JPEG, DOWNSCALE_JPEG_QUALITY, out)) {
                throw IOException("failed to compress downscaled image")
            }
        } finally {
            finalBitmap.recycle()
        }
        G5Log.i("GEMINI downscaled ${bounds.outWidth}x${bounds.outHeight} -> ${outW}x${outH} (${out.size()}B)")
        return PreparedGeminiImage(
            bytes = out.toByteArray(),
            mimeType = "image/jpeg",
            downscaled = true,
        )
    }

    private fun readOrientation(file: File): Int = runCatching {
        ExifInterface(file.absolutePath)
            .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
    }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

    private fun applyExifOrientation(bitmap: Bitmap, orientation: Int): Bitmap {
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.setScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.setRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> {
                matrix.setRotate(180f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.setRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.setRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.setRotate(-90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.setRotate(-90f)
            else -> return bitmap
        }
        val upright = runCatching {
            Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        }.getOrNull() ?: return bitmap
        if (upright !== bitmap) bitmap.recycle()
        return upright
    }
}

/**
 * 変換結果画像を [MediaLibrary] の編集ファイル命名で原子的に保存し、SAF 保存先が選ばれていれば複製する。
 */
internal object GeminiStyleSaver {
    @Throws(IOException::class)
    fun save(context: Context, source: File, imageBytes: ByteArray, mimeType: String): File {
        val ext = GeminiStyleTransform.extensionForMimeType(mimeType)
        val tmp = MediaLibrary.tempFile(context, ext)
        try {
            tmp.writeBytes(imageBytes)
            val target = MediaLibrary.newEditedFile(context, source, ext)
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            MediaExport.copyAsync(context, target)
            return target
        } catch (e: Exception) {
            tmp.delete()
            throw if (e is IOException) e else IOException(e.message, e)
        }
    }
}

// ── Wire models ────────────────────────────────────────────────────────────────────────────────

internal val geminiJson: Json = Json {
    ignoreUnknownKeys = true
    isLenient = true
    encodeDefaults = true
    explicitNulls = false
}

@Serializable
internal data class GeminiGenerateContentRequest(
    val contents: List<GeminiRequestContent>,
    val generationConfig: GeminiGenerationConfig,
)

@Serializable
internal data class GeminiRequestContent(
    val parts: List<GeminiRequestPart>,
)

@Serializable
internal data class GeminiRequestPart(
    val text: String? = null,
    @SerialName("inline_data") val inlineData: GeminiRequestInlineData? = null,
)

@Serializable
internal data class GeminiRequestInlineData(
    @SerialName("mime_type") val mimeType: String,
    val data: String,
)

@Serializable
internal data class GeminiGenerationConfig(
    val responseModalities: List<String> = listOf("TEXT", "IMAGE"),
)

@Serializable
internal data class GeminiGenerateContentResponse(
    val candidates: List<GeminiCandidate> = emptyList(),
)

@Serializable
internal data class GeminiCandidate(
    val content: GeminiResponseContent? = null,
    val finishReason: String? = null,
)

@Serializable
internal data class GeminiResponseContent(
    val parts: List<GeminiResponsePart> = emptyList(),
)

@Serializable
internal data class GeminiResponsePart(
    val text: String? = null,
    @SerialName("inlineData") val inlineData: GeminiResponseInlineData? = null,
    @SerialName("inline_data") val inlineDataSnake: GeminiResponseInlineData? = null,
) {
    val resolvedInlineData: GeminiResponseInlineData? get() = inlineData ?: inlineDataSnake
}

@Serializable
internal data class GeminiResponseInlineData(
    @SerialName("mimeType") val mimeType: String? = null,
    @SerialName("mime_type") val mimeTypeSnake: String? = null,
    val data: String? = null,
) {
    val resolvedMimeType: String get() = (mimeType ?: mimeTypeSnake).orEmpty().ifBlank { "image/png" }
}

@Serializable
internal data class GeminiErrorEnvelope(
    val error: GeminiErrorBody? = null,
)

@Serializable
internal data class GeminiErrorBody(
    val code: Int? = null,
    val message: String? = null,
    val status: String? = null,
)

internal val sharedGeminiHttpClient: OkHttpClient by lazy {
    OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()
}
