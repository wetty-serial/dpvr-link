package dev.dpvr.g5.edit

import io.github.wettyserial.g5.G5Log

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.effect.Brightness
import androidx.media3.effect.Contrast
import androidx.media3.effect.HslAdjustment
import androidx.media3.effect.Presentation
import androidx.media3.effect.RgbAdjustment
import androidx.media3.effect.ScaleAndRotateTransformation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import dev.dpvr.g5.R
import dev.dpvr.g5.edit.stabilize.StabilizationTrack
import dev.dpvr.g5.edit.stabilize.StabilizeMatrixEffect
import dev.dpvr.g5.edit.stabilize.TrajectorySmoother
import dev.dpvr.g5.edit.stabilize.VideoMotionEstimator
import dev.dpvr.g5.ui.MainActivity
import dev.dpvr.g5.wifi.MediaLibrary
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** 進捗通知として流す 1 サンプル（全体 %）。 */
private data class ExportProgress(val phase: VideoExportPhase, val percent: Int)

/**
 * 動画書出の WorkManager ワーカー（設計 §4.3・§4.3.3）。
 *
 * Pass 1（[VideoMotionEstimator]、0〜40%）→ Pass 2（Media3 `Transformer` + [StabilizeMatrixEffect]、40〜100%）
 * を Foreground Service `dataSync` の中で実行し、結果は `filesDir/media/<stem>_edit_<ts>.mp4` へ
 * 原子的に確定する（元ファイルは残す＝非破壊）。進捗は [VideoExportStatus]（画面）と
 * `WorkInfo.progress`（プロセス外）の両方へ出す。
 */
class VideoExportWorker(appContext: Context, params: WorkerParameters) :
    CoroutineWorker(appContext, params) {

    /** 進捗 Data に載せる元ファイル名（プロセス外の画面復元用）。 */
    private var sourceName = ""

    /** この実行の WorkManager ID（[VideoExportStatus] の競合防止キー）。 */
    private var jobWorkId = ""

    private var lastProgressAtMs = 0L
    private var lastForegroundAtMs = 0L
    private var lastForegroundPercent = -1
    private var lastForegroundPhase: VideoExportPhase? = null

    override suspend fun getForegroundInfo(): ForegroundInfo =
        foregroundInfo(VideoExportPhase.ANALYZING, 0)

    override suspend fun doWork(): Result = coroutineScope {
        val request = VideoEditRequest.fromJson(inputData.getString(KEY_REQUEST_JSON))
            ?: return@coroutineScope Result.failure(workDataOf(KEY_MESSAGE to "invalid request"))
        val ctx = applicationContext
        sourceName = request.sourceName
        val source = File(MediaLibrary.dir(ctx), request.sourceName)
        if (!source.isFile) {
            VideoExportStatus.fail(id.toString(), "source not found: ${request.sourceName}")
            return@coroutineScope Result.failure(workDataOf(KEY_MESSAGE to "source not found"))
        }

        val workId = id.toString()
        jobWorkId = workId
        val progress = Channel<ExportProgress>(Channel.CONFLATED)
        // CancellationException は握り潰さず再スローして停止を妨げない（P1-33）
        val publisher = launch {
            for (p in progress) {
                try {
                    publishProgress(p)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    G5Log.i("EXPORT progress failed: ${e.javaClass.simpleName}")
                }
            }
        }
        var temp: File? = null
        try {
            cleanStaleTempFiles(ctx)
            runCatching { setForeground(foregroundInfo(VideoExportPhase.ANALYZING, 0)) }
                .onFailure { G5Log.i("EXPORT foreground failed: ${it.javaClass.simpleName}: ${it.message}") }
            VideoExportStatus.begin(request.sourceName, workId)

            val (durationMs, probeW, probeH) = probeMetadata(source)
            val req = request.sanitized()
            val (startMs, endMs) = req.trimRangeMs(durationMs)

            // ---- Pass 1: モーション抽出（設計 §4.3 の 0〜40%）
            val preset = when (req.stabilize) {
                VideoStabilize.OFF -> null
                VideoStabilize.STANDARD -> TrajectorySmoother.Preset.STANDARD
                VideoStabilize.STRONG -> TrajectorySmoother.Preset.STRONG
            }
            val track = preset?.let {
                withContext(Dispatchers.Default) {
                    VideoMotionEstimator.analyze(
                        file = source,
                        trimStartUs = startMs * 1_000L,
                        trimEndUs = endMs * 1_000L,
                        preset = it,
                        onProgress = { f ->
                            progress.trySend(ExportProgress(VideoExportPhase.ANALYZING, (f * ANALYZE_SHARE).toInt()))
                        },
                        shouldContinue = { !isStopped },
                    )
                }
            }

            // ---- Pass 2: Media3 Transformer で書き出し（設計 §4.3 の 40〜100%）
            val width = track?.width ?: probeW
            val height = track?.height ?: probeH
            val edited = buildEditedMediaItem(source, req, startMs, endMs, durationMs, track?.track, width, height)
            temp = MediaLibrary.tempFile(ctx, EXT)
            val base = if (track == null) 0 else ANALYZE_SHARE
            val span = 100 - base
            runTransformer(ctx, edited, temp) { percent ->
                progress.trySend(ExportProgress(VideoExportPhase.EXPORTING, base + percent * span / 100))
            }
            progress.trySend(ExportProgress(VideoExportPhase.EXPORTING, 100))
            progress.close()
            publisher.join()

            // ---- 原子的確定（設計 §4.1: `.tmp_*` → `<stem>_edit_<ts>.mp4`）
            val output = MediaLibrary.newEditedFile(ctx, source, EXT)
            if (output.exists()) output.delete()
            if (!temp.renameTo(output)) throw IOException("rename failed: ${temp.name}")
            temp = null
            VideoExportStatus.done(workId, output.name)
            Result.success(workDataOf(KEY_OUTPUT to output.name, KEY_SOURCE to request.sourceName))
        } catch (e: CancellationException) {
            // runTransformer が Transformer.cancel() の完了（CountDownLatch）を待ってから戻るため、
            // ここでの削除は cancel 後に走る（P0-11: 後から .tmp_* が再作成されない）。
            temp?.let { runCatching { it.delete() } }
            progress.cancel()
            publisher.cancel()
            VideoExportStatus.cancelled(workId)
            throw e
        } catch (e: Exception) {
            temp?.let { runCatching { it.delete() } }
            progress.cancel()
            publisher.cancel()
            val message = e.message ?: e.javaClass.simpleName
            VideoExportStatus.fail(workId, message)
            Result.failure(workDataOf(KEY_MESSAGE to message, KEY_SOURCE to request.sourceName))
        }
    }

    /** Pass 2 の Effect 列（設計 §4.3: ブレ補正 → 色調 → 16px 整列 → 90° 回転）。 */
    private fun buildEditedMediaItem(
        source: File,
        request: VideoEditRequest,
        startMs: Long,
        endMs: Long,
        durationMs: Long,
        track: StabilizationTrack?,
        width: Int,
        height: Int,
    ): EditedMediaItem {
        val builder = MediaItem.Builder().setUri(Uri.fromFile(source))
        // P0-10: 尺が取れない（durationMs == 0）・トリム未指定なら ClippingConfiguration を付けない。
        // setEndPositionMs(0) は 0ms 出力または build() の IllegalArgumentException になる。
        if (request.needsClipping(durationMs)) {
            val clip = MediaItem.ClippingConfiguration.Builder().setStartPositionMs(startMs)
            request.clipEndMs(durationMs)?.let { clip.setEndPositionMs(it) }
            builder.setClippingConfiguration(clip.build())
        }
        val mediaItem = builder.build()

        val videoEffects = ArrayList<Effect>()
        // ブレ補正は無くても水平補正だけは行列で掛ける（zoom=1 の空トラック）。
        val stabilizeTrack = track ?: if (request.levelDegrees != 0f) {
            StabilizationTrack(emptyList(), 1f)
        } else {
            null
        }
        stabilizeTrack?.let { videoEffects += StabilizeMatrixEffect(it, request.levelDegrees) }
        toneEffects(request, videoEffects)
        // 端末のエンコーダがそのままの寸法を受け付けるなら切り落とさない。受け付けないときだけ 16px に揃える
        if (width > 0 && height > 0 && !VideoAlignment.encoderAccepts(width, height)) {
            val (alignedW, alignedH) = VideoAlignment.alignedSize(width, height)
            videoEffects += Presentation.createForWidthAndHeight(
                alignedW, alignedH, Presentation.LAYOUT_SCALE_TO_FIT_WITH_CROP,
            )
        }
        val rotation = VideoEditRequest.normalizeRotation(request.rotate90)
        if (rotation != 0) {
            // 90° 回転は ScaleAndRotate に分離（設計 §4.3.2 の推奨）。最後に掛けて寸法を入れ替える。
            // Media3 は反時計回り・Compose は時計回りなので符号を反転する（P1-31）
            videoEffects += ScaleAndRotateTransformation.Builder()
                .setRotationDegrees(VideoEffectMath.exportRotationDegrees(rotation))
                .build()
        }
        return EditedMediaItem.Builder(mediaItem)
            .setEffects(Effects(emptyList(), videoEffects))
            .build()
    }

    /** 色調（設計 §4.3 の VideoToneEffects: Contrast / RgbAdjustment / HslAdjustment）。中立値は積まない。 */
    private fun toneEffects(request: VideoEditRequest, out: MutableList<Effect>) {
        if (request.brightness != 0f) {
            out += Brightness(request.brightness.coerceIn(-1f, 1f))
        }
        val contrast = VideoEffectMath.contrast(request)
        var saturation = request.saturation * 50f
        var redScale = 1f + request.temperature * 0.15f
        var blueScale = 1f - request.temperature * 0.15f
        when (request.filter) {
            VideoFilter.VIVID -> saturation += 22f
            VideoFilter.NATURAL -> saturation += 6f
            VideoFilter.WARM -> {
                redScale *= 1.08f
                blueScale *= 0.92f
            }

            VideoFilter.CINEMA -> {
                saturation -= 10f
                blueScale *= 1.05f
            }

            VideoFilter.MONO -> saturation = -100f
            VideoFilter.NONE -> Unit
        }
        if (contrast != 0f) out += Contrast(contrast)
        if (saturation != 0f) {
            out += HslAdjustment.Builder().adjustSaturation(saturation.coerceIn(-100f, 100f)).build()
        }
        if (redScale != 1f || blueScale != 1f) {
            out += RgbAdjustment.Builder()
                .setRedScale(redScale.coerceAtLeast(0f))
                .setBlueScale(blueScale.coerceAtLeast(0f))
                .build()
        }
    }

    /**
     * Media3 `Transformer` を専用 Looper で実行し、完了/失敗まで待つ（設計 §4.3.3）。
     *
     * `Transformer` の全メソッドは application looper 上で呼ぶ必要があるため、`start` と
     * `getProgress` は HandlerThread に投げ、結果は continuation でコルーチンへ返す。
     */
    private suspend fun runTransformer(
        ctx: Context,
        edited: EditedMediaItem,
        output: File,
        onProgress: (Int) -> Unit,
    ) = suspendCancellableCoroutine<Unit> { cont ->
        val thread = HandlerThread(THREAD_NAME).apply { start() }
        val handler = Handler(thread.looper)
        val holder = ProgressHolder()
        val transformerRef = AtomicReference<Transformer?>(null)
        val finished = AtomicBoolean(false)
        // キャンセル時に「Transformer.cancel() が終わるまで」待つ（P0-11: temp 削除との競合防止）
        val stopped = CountDownLatch(1)

        fun finish() {
            if (!finished.compareAndSet(false, true)) return
            // 残っている内部メッセージ（Media3 の解放処理）は quitSafely が流し切る。
            // removeCallbacksAndMessages で消すと解放が漏れるので消さない。
            thread.quitSafely()
        }

        val poller = object : Runnable {
            override fun run() {
                if (finished.get()) return
                val transformer = transformerRef.get() ?: return
                val state = transformer.getProgress(holder)
                if (state == Transformer.PROGRESS_STATE_AVAILABLE) onProgress(holder.progress)
                handler.postDelayed(this, PROGRESS_POLL_MS)
            }
        }

        val listener = object : Transformer.Listener {
            override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                finish()
                // 終了後にキャンセルが来ても 2 秒ブロックしないよう解放する
                stopped.countDown()
                if (cont.isActive) cont.resume(Unit)
            }

            override fun onError(
                composition: Composition,
                exportResult: ExportResult,
                exportException: ExportException,
            ) {
                finish()
                stopped.countDown()
                if (cont.isActive) cont.resumeWithException(exportException)
            }
        }

        handler.post {
            // キャンセル済みなら Transformer を開始しない（開始すると temp が後から再作成される）
            if (!cont.isActive) {
                finish()
                stopped.countDown()
                return@post
            }
            try {
                val transformer = Transformer.Builder(ctx)
                    .setLooper(thread.looper)
                    .setVideoMimeType(MimeTypes.VIDEO_H264)
                    .addListener(listener)
                    .build()
                transformerRef.set(transformer)
                transformer.start(edited, output.absolutePath)
                handler.postDelayed(poller, PROGRESS_POLL_MS)
            } catch (t: Throwable) {
                finish()
                stopped.countDown()
                if (cont.isActive) cont.resumeWithException(t)
            }
        }
        cont.invokeOnCancellation {
            handler.post {
                runCatching { transformerRef.get()?.cancel() }
                finish()
                stopped.countDown()
            }
            // cancel() の完了（≒ エンコーダ停止）まで最大 2 秒待つ。呼び出し側はその後に temp を消す。
            runCatching { stopped.await(2, TimeUnit.SECONDS) }
        }
    }

    private suspend fun publishProgress(p: ExportProgress) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastProgressAtMs >= PROGRESS_DB_INTERVAL_MS) {
            lastProgressAtMs = now
            setProgress(workDataOf(KEY_PHASE to p.phase.name, KEY_PERCENT to p.percent, KEY_SOURCE to sourceName))
        }
        val phaseChanged = lastForegroundPhase != p.phase
        if (phaseChanged || p.percent >= lastForegroundPercent + FOREGROUND_PERCENT_STEP ||
            now - lastForegroundAtMs >= FOREGROUND_INTERVAL_MS
        ) {
            lastForegroundPhase = p.phase
            lastForegroundPercent = p.percent
            lastForegroundAtMs = now
            runCatching { setForeground(foregroundInfo(p.phase, p.percent)) }
        }
        VideoExportStatus.publish(jobWorkId, p.phase, p.percent)
    }

    /** ForegroundInfo（設計 §4.3.3: `dataSync`・チャンネル `dpvr_media_export`・IMPORTANCE_LOW）。 */
    private fun foregroundInfo(phase: VideoExportPhase, percent: Int): ForegroundInfo {
        val ctx = applicationContext
        val manager = ctx.getSystemService(NotificationManager::class.java)
        // チャンネル生成は初回だけ（進捗更新のたびに作り直さない）
        if (manager.getNotificationChannel(CHANNEL) == null) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL,
                    ctx.getString(R.string.edit_video_export_channel),
                    NotificationManager.IMPORTANCE_LOW,
                ),
            )
        }
        val label = ctx.getString(
            if (phase == VideoExportPhase.ANALYZING) {
                R.string.edit_video_analyzing
            } else {
                R.string.edit_video_exporting
            },
        )
        val open = PendingIntent.getActivity(
            ctx,
            0,
            Intent(ctx, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val pct = percent.coerceIn(0, 100)
        val notification: Notification = Notification.Builder(ctx, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_glasses)
            .setContentTitle(ctx.getString(R.string.edit_video_export_channel))
            .setContentText(ctx.getString(R.string.edit_video_progress, label, pct))
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setShowWhen(false)
            .setProgress(100, pct, false)
            .build()
        return ForegroundInfo(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
    }

    /** 異常終了で残った `.tmp_*.mp4` を掃除する（ワーカーは直列なので実行中の他人の一時ファイルは無い）。 */
    private fun cleanStaleTempFiles(ctx: Context) {
        val dir = MediaLibrary.dir(ctx)
        val files = dir.listFiles() ?: return
        for (file in files) {
            val name = file.name
            if (file.isFile && name.startsWith(".tmp_") && name.endsWith(".$EXT")) {
                runCatching { file.delete() }
            }
        }
    }

    /** 元動画の尺 [ms] と表示向きの解像度（回転メタデータ適用後）。読めなければ 0。 */
    private fun probeMetadata(file: File): Triple<Long, Int, Int> {
        var durationMs = 0L
        var width = 0
        var height = 0
        var rotation = 0
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(file.absolutePath)
            durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L
            width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                ?.toIntOrNull() ?: 0
            height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                ?.toIntOrNull() ?: 0
            rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                ?.toIntOrNull() ?: 0
        } catch (e: Exception) {
            // 壊れたファイルでも寸法が取れれば 16px 整列だけは効かせたいので extractor へフォールバックする。
        } finally {
            runCatching { retriever.release() }
        }
        if (width <= 0 || height <= 0) {
            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(file.absolutePath)
                for (i in 0 until extractor.trackCount) {
                    val format = extractor.getTrackFormat(i)
                    val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                    if (!mime.startsWith("video/")) continue
                    width = format.getInteger(MediaFormat.KEY_WIDTH)
                    height = format.getInteger(MediaFormat.KEY_HEIGHT)
                    if (format.containsKey("rotation-degrees")) {
                        rotation = runCatching { format.getInteger("rotation-degrees") }.getOrDefault(0)
                    }
                    break
                }
            } catch (e: Exception) {
                width = 0
                height = 0
            } finally {
                runCatching { extractor.release() }
            }
        }
        val (displayW, displayH) = VideoMotionEstimator.displaySize(width, height, rotation)
        return Triple(durationMs, displayW, displayH)
    }

    companion object {
        /** 入力 Data のキー（JSON 化した [VideoEditRequest]）。 */
        internal const val KEY_REQUEST_JSON = "request_json"

        /** 進捗 Data のキー（`WorkInfo.progress`）。 */
        internal const val KEY_PHASE = "phase"
        internal const val KEY_PERCENT = "percent"

        /** 出力 Data のキー（`WorkInfo.outputData`）。 */
        internal const val KEY_OUTPUT = "output"
        internal const val KEY_MESSAGE = "message"

        /** 元ファイル名のキー（進捗・出力 Data 共通）。 */
        internal const val KEY_SOURCE = "source"

        private const val EXT = "mp4"

        /** Pass 1 が使う全体進捗の割合（設計 §4.3: 0〜40%）。 */
        private const val ANALYZE_SHARE = 40

        private const val CHANNEL = "dpvr_media_export"
        private const val NOTIFICATION_ID = 2
        private const val THREAD_NAME = "dpvr-video-export"
        private const val PROGRESS_POLL_MS = 250L
        private const val PROGRESS_DB_INTERVAL_MS = 500L
        private const val FOREGROUND_INTERVAL_MS = 1_000L
        private const val FOREGROUND_PERCENT_STEP = 5
    }
}

/**
 * 動画書出の投入口（設計 §3.3 の `VideoExportScheduler.enqueue`）。UI はこの 3 つだけ使えばよい。
 *
 * - [enqueue] で投入（`tag = video_export`、直列実行）。戻り値は WorkRequest の id。
 * - [workInfos] で `WorkInfo` の Flow（状態・出力名・プロセス外の進捗）。
 * - [cancel] で中止。
 *
 * 250ms 単位の細かい進捗は [VideoExportStatus.state]（`StateFlow`）が正本。
 */
object VideoExportScheduler {

    /** WorkManager のタグ・ユニーク名。 */
    const val TAG = "video_export"

    /** 投入。既に実行中なら後ろへ直列に並べる（同時エンコードで熱暴走しないように）。 */
    fun enqueue(ctx: Context, request: VideoEditRequest): UUID {
        val work = OneTimeWorkRequestBuilder<VideoExportWorker>()
            .setInputData(workDataOf(VideoExportWorker.KEY_REQUEST_JSON to request.sanitized().toJson()))
            .addTag(TAG)
            .build()
        WorkManager.getInstance(ctx).enqueueUniqueWork(TAG, ExistingWorkPolicy.APPEND_OR_REPLACE, work)
        return work.id
    }

    /** 投入済み書出の一覧（新しい順は WorkManager 任せ。UI は RUNNING を探す）。 */
    fun workInfos(ctx: Context): Flow<List<WorkInfo>> =
        WorkManager.getInstance(ctx).getWorkInfosByTagFlow(TAG)

    /** 実行中・待機中の書出をすべて中止する。 */
    fun cancel(ctx: Context) {
        WorkManager.getInstance(ctx).cancelAllWorkByTag(TAG)
    }

    /** `WorkInfo` から表示用の状態を作る（プロセス外で進捗が失われた場合のフォールバック）。 */
    fun stateOf(info: WorkInfo?): VideoExportState {
        if (info == null) return VideoExportState()
        val progress = info.progress
        val output = info.outputData
        val phase = progress.getString(VideoExportWorker.KEY_PHASE)
            ?.let { name -> runCatching { VideoExportPhase.valueOf(name) }.getOrNull() }
        val percent = progress.getInt(VideoExportWorker.KEY_PERCENT, 0)
        val source = progress.getString(VideoExportWorker.KEY_SOURCE)
            ?: output.getString(VideoExportWorker.KEY_SOURCE).orEmpty()
        val workId = info.id.toString()
        return when (info.state) {
            WorkInfo.State.RUNNING -> VideoExportState(
                phase = phase ?: VideoExportPhase.ANALYZING,
                percent = percent,
                sourceName = source,
                workId = workId,
            )

            WorkInfo.State.SUCCEEDED -> VideoExportState(
                phase = VideoExportPhase.DONE,
                percent = 100,
                sourceName = source,
                outputName = output.getString(VideoExportWorker.KEY_OUTPUT).orEmpty(),
                workId = workId,
            )

            WorkInfo.State.FAILED -> VideoExportState(
                phase = VideoExportPhase.FAILED,
                percent = percent,
                sourceName = source,
                message = output.getString(VideoExportWorker.KEY_MESSAGE),
                workId = workId,
            )

            WorkInfo.State.CANCELLED -> VideoExportState(
                phase = VideoExportPhase.CANCELLED,
                percent = percent,
                sourceName = source,
                workId = workId,
            )

            WorkInfo.State.ENQUEUED, WorkInfo.State.BLOCKED -> VideoExportState(
                sourceName = source,
                workId = workId,
            )
        }
    }
}
