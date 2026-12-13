package dev.dpvr.g5.ai

import dev.dpvr.g5.wifi.LocalMedia
import io.github.wettyserial.g5.wifi.GlassFile
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.ensureActive

/** 100MB 制限で振り分けた送信対象と除外一覧。 */
data class SizePartition<T>(
    val sendable: List<T>,
    val oversized: List<T>,
)

/** ギャラリー一括送信の進捗状態。 */
sealed interface BatchSendProgress {
    data object Preparing : BatchSendProgress
    data class Uploading(val index: Int, val total: Int, val fileName: String) : BatchSendProgress
    data object Submitting : BatchSendProgress
}

/** ギャラリー一括送信の結果。 */
sealed interface BatchSendOutcome {
    data class Success(val snapshot: HermesSessionSnapshot, val promptText: String) : BatchSendOutcome
    data class Failure(val fileName: String?, val reason: String) : BatchSendOutcome
}

/** ギャラリー複数選択の Hermes 送信に使う純粋関数と送信手順。 */
object HermesBatchSend {
    /** Hermes upload-stream の 1 ファイル上限（100MB）。 */
    const val MAX_UPLOAD_BYTES: Long = 100L * 1024L * 1024L

    private val INBOX_STAMP_FORMAT: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.US)

    /** 上限サイズ以内と超過に振り分ける。 */
    fun <T> partitionBySizeLimit(
        items: List<T>,
        sizeOf: (T) -> Long,
        limitBytes: Long = MAX_UPLOAD_BYTES,
    ): SizePartition<T> {
        val sendable = mutableListOf<T>()
        val oversized = mutableListOf<T>()
        for (item in items) {
            if (sizeOf(item) <= limitBytes) sendable.add(item) else oversized.add(item)
        }
        return SizePartition(sendable = sendable, oversized = oversized)
    }

    /** アップロード先ディレクトリ用の日時印（`yyyyMMdd-HHmmss`）を作る。 */
    fun formatInboxStamp(instant: Instant, zone: ZoneId = ZoneId.systemDefault()): String =
        INBOX_STAMP_FORMAT.format(instant.atZone(zone))

    /** アップロード先パス（`~/dpvr-link/inbox/<stamp>/<fileName>`）を組み立てる。 */
    fun buildInboxPath(stamp: String, fileName: String): String {
        val safeStamp = stamp.trim().replace('/', '_').replace('\\', '_').ifBlank { "inbox" }
        val safeName = fileName.trim().replace('/', '_').replace('\\', '_').ifBlank { "file" }
        return "~/dpvr-link/inbox/$safeStamp/$safeName"
    }

    /** 指示文と `@file:...` 参照群を改行で並べた本文を組み立てる。 */
    fun buildPromptBody(instruction: String, refTexts: List<String>): String {
        val trimmed = instruction.trim()
        val refs = refTexts.map { it.trim() }.filter { it.isNotEmpty() }
        return buildList {
            if (trimmed.isNotEmpty()) add(trimmed)
            addAll(refs)
        }.joinToString("\n")
    }

    /** 表示用のファイルサイズ文字列を返す。 */
    fun formatByteSize(bytes: Long): String {
        val value = bytes.coerceAtLeast(0L)
        return when {
            value >= 1024L * 1024L * 1024L -> String.format(Locale.US, "%.1f GB", value / (1024.0 * 1024.0 * 1024.0))
            value >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB", value / (1024.0 * 1024.0))
            value >= 1024L -> String.format(Locale.US, "%.0f KB", value / 1024.0)
            else -> "$value B"
        }
    }

    /** ローカルメディアの MIME 型を推定する。 */
    fun mimeTypeForMedia(media: LocalMedia): String = when (media.kind) {
        GlassFile.Kind.PHOTO -> if (media.file.extension.equals("png", true)) "image/png" else "image/jpeg"
        GlassFile.Kind.VIDEO -> "video/mp4"
        GlassFile.Kind.AUDIO -> when (media.file.extension.lowercase(Locale.US)) {
            "mp3" -> "audio/mpeg"
            "m4a" -> "audio/mp4"
            "ogg", "opus" -> "audio/ogg"
            else -> "audio/wav"
        }
    }

    /**
     * 新規セッション作成 → 各ファイルの upload-stream ＋ file.attach → prompt.submit を順に実行する。
     */
    suspend fun sendFilesToNewSession(
        rest: HermesClient,
        ws: HermesWsClient,
        files: List<LocalMedia>,
        instruction: String,
        profile: String?,
        onProgress: (BatchSendProgress) -> Unit = {},
        now: () -> Instant = { Instant.now() },
        submitPrompt: suspend (HermesSessionSnapshot, String, String?) -> HermesResult<HermesPromptReceipt>,
    ): BatchSendOutcome {
        val normalizedProfile = profile?.takeIf { it.isNotBlank() }
        onProgress(BatchSendProgress.Preparing)
        val snapshot = when (val created = ws.sessionCreate(profile = normalizedProfile)) {
            is HermesResult.Ok -> created.value
            is HermesResult.Err -> return BatchSendOutcome.Failure(null, created.error.message)
        }
        val runtimeId = snapshot.sessionId
        if (runtimeId.isBlank()) {
            return BatchSendOutcome.Failure(null, "session id is empty")
        }

        val stamp = formatInboxStamp(now())
        val refTexts = ArrayList<String>(files.size)
        for ((index, media) in files.withIndex()) {
            coroutineContext.ensureActive()
            val fileName = media.file.name
            onProgress(BatchSendProgress.Uploading(index + 1, files.size, fileName))
            val remotePath = buildInboxPath(stamp, fileName)
            when (
                val uploaded = rest.uploadFileStream(
                    file = media.file,
                    remotePath = remotePath,
                    mimeType = mimeTypeForMedia(media),
                    overwrite = true,
                    profile = normalizedProfile,
                )
            ) {
                is HermesResult.Err -> return BatchSendOutcome.Failure(fileName, uploaded.error.message)
                is HermesResult.Ok -> if (!uploaded.value.ok) {
                    return BatchSendOutcome.Failure(fileName, "upload rejected")
                }
            }
            coroutineContext.ensureActive()
            when (
                val attached = ws.fileAttach(
                    runtimeId = runtimeId,
                    path = remotePath,
                    name = fileName,
                    profile = normalizedProfile,
                )
            ) {
                is HermesResult.Err -> return BatchSendOutcome.Failure(fileName, attached.error.message)
                is HermesResult.Ok -> {
                    val ref = attached.value.refText.trim()
                    if (!attached.value.attached || ref.isEmpty()) {
                        val reason = attached.value.message?.takeIf { it.isNotBlank() } ?: "attach failed"
                        return BatchSendOutcome.Failure(fileName, reason)
                    }
                    refTexts.add(ref)
                }
            }
        }

        coroutineContext.ensureActive()
        val promptText = buildPromptBody(instruction, refTexts)
        onProgress(BatchSendProgress.Submitting)
        return when (val submitted = submitPrompt(snapshot, promptText, normalizedProfile)) {
            is HermesResult.Ok -> BatchSendOutcome.Success(snapshot, promptText)
            is HermesResult.Err -> BatchSendOutcome.Failure(null, submitted.error.message)
        }
    }
}
