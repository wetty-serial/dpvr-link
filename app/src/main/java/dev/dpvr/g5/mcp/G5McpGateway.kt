package dev.dpvr.g5.mcp

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.util.Base64
import androidx.exifinterface.media.ExifInterface
import dev.dpvr.g5.ai.GlassImageBus
import dev.dpvr.g5.core.AutoCaptureController
import dev.dpvr.g5.core.AutoCaptureMode
import dev.dpvr.g5.core.AutoCaptureParams
import dev.dpvr.g5.core.AutoCaptureStopReason
import dev.dpvr.g5.core.CaptureController
import dev.dpvr.g5.core.SettingsRepository
import dev.dpvr.g5.edit.AutoStraighten
import dev.dpvr.g5.edit.PhotoOrientation
import dev.dpvr.g5.g5
import dev.dpvr.g5.wifi.MediaLibrary
import dev.dpvr.g5.wifi.MediaLocationTagger
import io.github.wettyserial.g5.G5Event
import io.github.wettyserial.g5.G5Log
import io.github.wettyserial.g5.state.ConnectionState
import io.github.wettyserial.g5.state.WearState
import io.github.wettyserial.g5.wifi.G5WifiClient
import io.github.wettyserial.g5.wifi.GlassFile
import io.github.wettyserial.g5.wifi.mediaKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Instant
import java.util.EnumMap

/**
 * 実機向け [McpGateway] 実装。
 * 撮影・録画・録音・自動撮影・Wi-Fi 取り込み・メディア参照のみを提供し、
 * 工場出荷・OTA・本体設定変更などの禁止コマンドは一切呼ばない。
 */
class G5McpGateway(
    context: Context,
    private val serviceScope: CoroutineScope,
) : McpGateway {
    private enum class RecordKind(val label: String, val logName: String) {
        VIDEO("録画", "video"),
        AUDIO("録音", "audio"),
    }

    private val appContext = context.applicationContext
    private val json = Json { prettyPrint = false }
    private val timerLock = Any()
    private val stopJobs = EnumMap<RecordKind, Job>(RecordKind::class.java)

    /** 自動停止タイマーをすべて取り消す（サービス停止・MCP 停止時）。 */
    fun cancelTimers() {
        synchronized(timerLock) {
            stopJobs.values.forEach { it.cancel() }
            stopJobs.clear()
        }
    }

    override suspend fun glassStatus(): McpToolResult {
        val wear = refreshWear()
        val conn = g5.connection.value
        val bat = g5.battery.value
        val cap = g5.capture.value
        val files = g5.fileCount.value
        val wifiBusy = g5.wifiTransferActive.value
        val auto = AutoCaptureController.state.value

        val body = buildJsonObject {
            put("connection", conn.name.lowercase())
            put("connected", conn == ConnectionState.READY)
            put("battery_percent", bat?.percent)
            put("charging", bat?.charging)
            put("wear", wear.name.lowercase())
            put("recording_video", cap.video)
            put("recording_audio", cap.audio)
            put("wifi_transfer_active", wifiBusy)
            put("glass_file_count", files)
            putJsonObject("autocapture") {
                put("active", auto.isActive)
                put("phase", auto.phase.name.lowercase())
                put("mode", auto.mode?.name?.lowercase())
                put("count", auto.count)
                put("stop_reason", auto.stopReason?.name?.lowercase())
            }
        }
        return McpToolResult.ok(json.encodeToString(body))
    }

    override suspend fun takePhoto(preview: Boolean): McpToolResult {
        checkReadyAndIdle()?.let { return it }
        if (!g5.capabilities.value.hasCamera) {
            return McpToolResult.error("このグラスはカメラ非対応です")
        }
        if (preview) {
            val img = GlassImageBus.capture(PREVIEW_TIMEOUT_MS)
                ?: return McpToolResult.error("撮影コマンドを送信できなかったか、プレビュー画像の受信がタイムアウトしました（15秒）")
            val jpeg = withContext(Dispatchers.IO) {
                runCatching { AutoStraighten.processJpeg(appContext, img.data) }
                    .onFailure { G5Log.i("MCP preview straighten ERR ${it.javaClass.simpleName}: ${it.message}") }
                    .getOrNull()
            } ?: img.data
            val b64 = Base64.encodeToString(jpeg, Base64.NO_WRAP)
            val note = if (img.complete) "" else "。転送が欠けたため画像の一部が崩れています"
            return McpToolResult(
                text = "撮影完了（プレビュー受信: ${jpeg.size} バイト$note）",
                imageBase64 = b64,
                imageMimeType = "image/jpeg",
                isError = false,
            )
        }
        if (!CaptureController.takePhoto()) {
            return McpToolResult.error("撮影コマンドを送信できませんでした")
        }
        return McpToolResult.ok("撮影コマンドを送信しました（グラス本体に保存されます）")
    }

    override suspend fun startVideo(seconds: Int?): McpToolResult = startRecording(RecordKind.VIDEO, seconds)

    override suspend fun stopVideo(): McpToolResult = stopRecording(RecordKind.VIDEO)

    override suspend fun startAudio(seconds: Int?): McpToolResult = startRecording(RecordKind.AUDIO, seconds)

    override suspend fun stopAudio(): McpToolResult = stopRecording(RecordKind.AUDIO)

    private fun startRecording(kind: RecordKind, seconds: Int?): McpToolResult {
        checkReadyAndIdle()?.let { return it }
        val supported = when (kind) {
            RecordKind.VIDEO -> g5.capabilities.value.hasVideo
            RecordKind.AUDIO -> g5.capabilities.value.hasAudioRecord
        }
        if (!supported) {
            return McpToolResult.error("このグラスは${kind.label}非対応です")
        }
        if (AutoCaptureController.state.value.isActive) {
            return McpToolResult.error("自動撮影の実行中は手動${kind.label}を開始できません")
        }
        val active = when (kind) {
            RecordKind.VIDEO -> g5.capture.value.video
            RecordKind.AUDIO -> g5.capture.value.audio
        }
        if (active) {
            return McpToolResult.error("すでに${kind.label}中です")
        }
        val sent = when (kind) {
            RecordKind.VIDEO -> CaptureController.setVideo(true)
            RecordKind.AUDIO -> CaptureController.setAudioRec(true)
        }
        if (!sent) {
            return McpToolResult.error("${kind.label}開始コマンドを送信できませんでした")
        }
        scheduleAutoStop(kind, seconds)
        val detail = if (seconds != null) "${kind.label}を開始しました（${seconds}秒後に自動停止）" else "${kind.label}を開始しました"
        return McpToolResult.ok(detail)
    }

    private fun stopRecording(kind: RecordKind): McpToolResult {
        cancelTimer(kind)
        checkReadyAndIdle()?.let { return it }
        val supported = when (kind) {
            RecordKind.VIDEO -> g5.capabilities.value.hasVideo
            RecordKind.AUDIO -> g5.capabilities.value.hasAudioRecord
        }
        if (!supported) {
            return McpToolResult.error("このグラスは${kind.label}非対応です")
        }
        val sent = when (kind) {
            RecordKind.VIDEO -> CaptureController.setVideo(false)
            RecordKind.AUDIO -> CaptureController.setAudioRec(false)
        }
        if (!sent) {
            return McpToolResult.error("${kind.label}停止コマンドを送信できませんでした")
        }
        return McpToolResult.ok("${kind.label}を停止しました")
    }

    override suspend fun autoCaptureStart(
        mode: String,
        intervalSec: Int?,
        clipSec: Int?,
        segmentSec: Int?,
        totalSec: Int?,
    ): McpToolResult {
        val autoMode = when (mode) {
            "photo_interval" -> AutoCaptureMode.PHOTO_INTERVAL
            "video_interval" -> AutoCaptureMode.VIDEO_INTERVAL
            "continuous_video" -> AutoCaptureMode.CONTINUOUS_VIDEO
            "infinite_video" -> AutoCaptureMode.INFINITE_VIDEO
            "infinite_audio" -> AutoCaptureMode.INFINITE_AUDIO
            else -> return McpToolResult.error("未対応の自動撮影モードです: $mode")
        }
        val settings = SettingsRepository.get(appContext).current()
        val defaultInterval = if (autoMode == AutoCaptureMode.PHOTO_INTERVAL) {
            settings.autoPhotoIntervalSec
        } else {
            settings.autoVideoIntervalSec
        }
        val params = AutoCaptureParams(
            intervalSec = intervalSec ?: defaultInterval,
            clipSec = clipSec ?: settings.autoVideoClipSec,
            segmentSec = segmentSec ?: settings.autoAudioSegmentSec,
            totalSec = totalSec ?: settings.autoInfiniteTotalSec,
        )
        val accepted = AutoCaptureController.start(autoMode, params)
        if (!accepted) {
            return McpToolResult.error(autoCaptureFailureReason())
        }
        val st = AutoCaptureController.state.value
        return McpToolResult.ok("自動撮影を開始しました（mode=$mode, phase=${st.phase.name.lowercase()}）")
    }

    override suspend fun autoCaptureStop(): McpToolResult {
        val wasActive = AutoCaptureController.state.value.isActive
        AutoCaptureController.stop()
        return McpToolResult.ok(if (wasActive) "自動撮影を停止しました" else "実行中の自動撮影はありません")
    }

    override suspend fun syncFromGlasses(): McpToolResult {
        if (g5.connection.value != ConnectionState.READY) {
            return McpToolResult.error("グラスが未接続です")
        }
        if (g5.wifiTransferActive.value) {
            return McpToolResult.error("すでに Wi-Fi 転送中です")
        }
        G5WifiClient.fetchAll(appContext)
        return McpToolResult.ok("グラスからの Wi-Fi 取り込みを開始しました（取り込み完了したファイルはグラス本体から自動削除されます）")
    }

    override suspend fun listMedia(limit: Int): McpToolResult = withContext(Dispatchers.IO) {
        val items = MediaLibrary.list(appContext).take(limit)
        val body = buildJsonObject {
            put("count", items.size)
            putJsonArray("items") {
                for (item in items) {
                    val loc = MediaLocationTagger.readLocation(item.file, item.kind)
                    addJsonObject {
                        put("name", item.file.name)
                        put("kind", item.kind.name.lowercase())
                        put("size", item.size)
                        put("captured_at", Instant.ofEpochMilli(item.modified).toString())
                        if (loc != null) {
                            putJsonObject("location") {
                                put("lat", loc.first)
                                put("lon", loc.second)
                            }
                        }
                    }
                }
            }
        }
        McpToolResult.ok(json.encodeToString(body))
    }

    override suspend fun getPhoto(name: String, maxEdge: Int): McpToolResult = withContext(Dispatchers.IO) {
        // パストラバーサル防止: 単純なファイル名のみ許可
        if (name.contains('/') || name.contains('\\') || name.startsWith(".") || File(name).name != name) {
            return@withContext McpToolResult.error("不正なファイル名です")
        }
        val file = File(MediaLibrary.dir(appContext), name)
        if (!file.isFile) {
            return@withContext McpToolResult.error("指定された写真が見つかりません: $name")
        }
        if (mediaKind(file.name) != GlassFile.Kind.PHOTO) {
            return@withContext McpToolResult.error("写真ファイルではありません: $name")
        }
        // 取り込み時に判定モデルが無く未補正のまま残った写真もここで直す（処理済みなら何もしない）
        // 判定モデルの取得（約 80MB）はここでは待たない
        if (PhotoOrientation.hasModel(appContext)) runCatching { AutoStraighten.process(appContext, file) }
        val jpeg = decodeResizedJpeg(file, maxEdge)
            ?: return@withContext McpToolResult.error("写真の読み込みに失敗しました: $name")
        val b64 = Base64.encodeToString(jpeg, Base64.NO_WRAP)
        McpToolResult(
            text = "写真を取得しました（name=$name, bytes=${jpeg.size}）",
            imageBase64 = b64,
            imageMimeType = "image/jpeg",
            isError = false,
        )
    }

    /**
     * 装着状態を 0x45 で問い合わせ、応答（最大 [WEAR_TIMEOUT_MS]）を待って返す。
     * 未接続・装着検出なしは UNKNOWN、応答が無ければ手元の最後の値。
     */
    private suspend fun refreshWear(): WearState {
        if (g5.connection.value != ConnectionState.READY || !g5.capabilities.value.hasWearDetect) {
            return WearState.UNKNOWN
        }
        // Wi-Fi 転送中は問い合わせを重ねない
        if (g5.wifiTransferActive.value) return g5.wear.value
        // 状態フローへの反映は非同期なので、応答の中身から直接読む
        val reply = coroutineScope {
            val waiter = async(start = CoroutineStart.UNDISPATCHED) {
                withTimeoutOrNull(WEAR_TIMEOUT_MS) { g5.events.first { it is G5Event.Action } as G5Event.Action }
            }
            g5.pollOnce()
            waiter.await()
        } ?: return g5.wear.value
        return if (reply.state.wear) WearState.WORN else WearState.NOT_WORN
    }

    private fun checkReadyAndIdle(): McpToolResult? {
        if (g5.connection.value != ConnectionState.READY) {
            return McpToolResult.error("グラスが未接続です")
        }
        if (g5.wifiTransferActive.value) {
            return McpToolResult.error("Wi-Fi転送中のため実行できません")
        }
        return null
    }

    private fun autoCaptureFailureReason(): String {
        val st = AutoCaptureController.state.value
        if (st.isActive) return "すでに自動撮影が実行中です（${st.mode?.name?.lowercase()}）"
        return when (st.stopReason) {
            AutoCaptureStopReason.BATTERY_LOW -> "電池残量が少ないため自動撮影を開始できません（${st.lastError.orEmpty()}）"
            AutoCaptureStopReason.UNSUPPORTED -> "このグラスは指定された自動撮影モードに非対応です"
            AutoCaptureStopReason.LIVE_ACTIVE -> "ライブ実行中のため自動撮影を開始できません"
            else -> when (st.lastError) {
                "live_active" -> "ライブ実行中のため自動撮影を開始できません"
                "not_ready" -> "グラスが未接続のため自動撮影を開始できません"
                else -> "自動撮影を開始できませんでした"
            }
        }
    }

    private fun scheduleAutoStop(kind: RecordKind, seconds: Int?) {
        synchronized(timerLock) {
            stopJobs.remove(kind)?.cancel()
            if (seconds != null) {
                stopJobs[kind] = serviceScope.launch {
                    delay(seconds * 1_000L)
                    val active = when (kind) {
                        RecordKind.VIDEO -> g5.capture.value.video
                        RecordKind.AUDIO -> g5.capture.value.audio
                    }
                    if (active && g5.connection.value == ConnectionState.READY) {
                        when (kind) {
                            RecordKind.VIDEO -> CaptureController.setVideo(false)
                            RecordKind.AUDIO -> CaptureController.setAudioRec(false)
                        }
                        G5Log.i("MCP auto-stop ${kind.logName} after ${seconds}s")
                    }
                }
            }
        }
    }

    private fun cancelTimer(kind: RecordKind) {
        synchronized(timerLock) {
            stopJobs.remove(kind)?.cancel()
        }
    }

    /** EXIF 回転を反映しつつ長辺 [maxEdge] 以下に縮小した JPEG バイト列を返す。 */
    private fun decodeResizedJpeg(file: File, maxEdge: Int): ByteArray? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        val srcW = bounds.outWidth
        val srcH = bounds.outHeight
        if (srcW <= 0 || srcH <= 0) return null

        var sample = 1
        while (maxOf(srcW / (sample * 2), srcH / (sample * 2)) >= maxEdge) {
            sample *= 2
        }
        val decoded = BitmapFactory.decodeFile(
            file.absolutePath,
            BitmapFactory.Options().apply { inSampleSize = sample },
        ) ?: return null

        val oriented = applyExifOrientation(decoded, file)
        val currentMax = maxOf(oriented.width, oriented.height)
        val scaled = if (currentMax > maxEdge) {
            val ratio = maxEdge.toFloat() / currentMax.toFloat()
            val dstW = (oriented.width * ratio).toInt().coerceAtLeast(1)
            val dstH = (oriented.height * ratio).toInt().coerceAtLeast(1)
            Bitmap.createScaledBitmap(oriented, dstW, dstH, true).also {
                if (it !== oriented) oriented.recycle()
            }
        } else {
            oriented
        }

        return try {
            val out = ByteArrayOutputStream()
            if (!scaled.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)) null else out.toByteArray()
        } finally {
            scaled.recycle()
        }
    }

    private fun applyExifOrientation(src: Bitmap, file: File): Bitmap {
        val orientation = runCatching {
            ExifInterface(file.absolutePath).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL,
            )
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> { matrix.postRotate(90f); matrix.postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_TRANSVERSE -> { matrix.postRotate(270f); matrix.postScale(-1f, 1f) }
            else -> return src
        }
        return Bitmap.createBitmap(src, 0, 0, src.width, src.height, matrix, true).also {
            if (it !== src) src.recycle()
        }
    }

    companion object {
        private const val PREVIEW_TIMEOUT_MS = 15_000L
        private const val WEAR_TIMEOUT_MS = 2_000L
        private const val JPEG_QUALITY = 85
    }
}
