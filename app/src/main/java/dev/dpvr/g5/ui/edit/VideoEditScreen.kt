package dev.dpvr.g5.ui.edit

import android.graphics.Bitmap
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.RenderEffect
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.view.TextureView
import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.CenterFocusStrong
import androidx.compose.material.icons.outlined.ContentCut
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RangeSlider
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import dev.dpvr.g5.R
import dev.dpvr.g5.edit.GeometryMath
import dev.dpvr.g5.edit.VideoEditRequest
import dev.dpvr.g5.edit.VideoExportPhase
import dev.dpvr.g5.edit.VideoExportScheduler
import dev.dpvr.g5.edit.VideoExportState
import dev.dpvr.g5.edit.VideoExportStatus
import dev.dpvr.g5.edit.VideoStabilize
import dev.dpvr.g5.ui.LocalSnackbarHostState
import dev.dpvr.g5.wifi.MediaLibrary
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import dev.dpvr.g5.ui.theme.Spacing

/** 下部タブ（設計 §3.3）。 */
private enum class VideoTool(@StringRes val label: Int, val icon: ImageVector) {
    STABILIZE(R.string.edit_stabilize, Icons.Outlined.CenterFocusStrong),
    TRIM(R.string.edit_trim, Icons.Outlined.ContentCut),
    ADJUST(R.string.edit_adjust, Icons.Outlined.Tune),
}

/** 補正パネルの 1 スライダー（リクエストモデルの色調 3 項目）。 */
private data class ToneSpec(
    @StringRes val label: Int,
    val get: (VideoEditRequest) -> Float,
    val set: (VideoEditRequest, Float) -> VideoEditRequest,
)

private val TONE_SPECS = listOf(
    ToneSpec(R.string.edit_brightness, { it.brightness }, { r, v -> r.copy(brightness = v) }),
    ToneSpec(R.string.edit_contrast, { it.contrast }, { r, v -> r.copy(contrast = v) }),
    ToneSpec(R.string.edit_saturation, { it.saturation }, { r, v -> r.copy(saturation = v) }),
)

/** トリム帯の抽出サムネ数（設計 §3.3 の等間隔 6 枚）。 */
private const val THUMB_COUNT = 6

/** 抽出サムネの 1 辺 [px]。 */
private const val THUMB_PX = 96

/** 位置表示の更新周期 [ms]。 */
private const val TICK_MS = 100L

/**
 * 動画編集画面（設計 §3.3）。
 *
 * - プレビューは `ExoPlayer` + `TextureView`。再生位置はトリム範囲でループし、色調は
 *   `TextureView.setRenderEffect`（`ColorMatrixColorFilter`）で即時反映する。
 * - 手ブレ補正 / トリム / 補正 の 3 タブ。`保存` は変更なし（`isNoOp`）なら無効。
 * - 押下で [VideoExportScheduler.enqueue] に積み、即座に戻る（進捗はギャラリー上部と通知）。
 * - 書出中は `処理中` カード（段階・`%`・`中止`）を出す。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VideoEditScreen(fileName: String, onExit: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbar = LocalSnackbarHostState.current
    // MediaLibrary.dir() は mkdirs するため Main スレッドで呼ばない（P2-13）。
    val file = remember(fileName) { File(File(context.filesDir, "media"), fileName) }
    val player = remember(fileName) { ExoPlayer.Builder(context).build() }

    var request by remember(fileName) { mutableStateOf(VideoEditRequest(sourceName = fileName)) }
    var durationMs by remember(fileName) { mutableLongStateOf(0L) }
    var videoAspect by remember(fileName) { mutableFloatStateOf(9f / 16f) }
    var thumbs by remember(fileName) { mutableStateOf(emptyList<Bitmap>()) }
    var loadFailed by remember(fileName) { mutableStateOf(false) }
    var toolIndex by rememberSaveable { mutableIntStateOf(0) }
    var playing by remember { mutableStateOf(false) }
    var ready by remember(fileName) { mutableStateOf(false) }
    var positionMs by remember { mutableLongStateOf(0L) }
    var discardDialog by remember { mutableStateOf(false) }
    val export by VideoExportStatus.state.collectAsStateWithLifecycle()

    val tool = VideoTool.entries[toolIndex.coerceIn(0, VideoTool.entries.lastIndex)]
    val changed = durationMs > 0L && !request.isNoOp(durationMs)

    LaunchedEffect(file) {
        val loaded = withContext(Dispatchers.IO) {
            if (!file.exists()) return@withContext null
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(file.absolutePath)
                val duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
                val width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                    ?.toIntOrNull() ?: 0
                val height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                    ?.toIntOrNull() ?: 0
                val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                    ?.toIntOrNull() ?: 0
                val aspect = if (width > 0 && height > 0) {
                    if (rotation % 180 == 0) width.toFloat() / height else height.toFloat() / width
                } else {
                    9f / 16f
                }
                val frames = if (duration > 0L) {
                    (0 until THUMB_COUNT).mapNotNull { index ->
                        val us = duration * 1000L * index / THUMB_COUNT
                        runCatching {
                            retriever.getScaledFrameAtTime(
                                us,
                                MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                                THUMB_PX,
                                THUMB_PX,
                            )
                        }.getOrNull()
                    }
                } else {
                    emptyList()
                }
                Triple(duration, aspect, frames)
            } catch (e: Exception) {
                null
            } finally {
                runCatching { retriever.release() }
            }
        }
        if (loaded == null) {
            loadFailed = true
        } else {
            durationMs = loaded.first
            videoAspect = loaded.second
            thumbs = loaded.third
            ready = true
        }
    }

    DisposableEffect(player, file) {
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                playing = isPlaying
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY && durationMs <= 0L) {
                    val reported = player.duration
                    if (reported > 0L) durationMs = reported
                }
            }
        }
        player.addListener(listener)
        onDispose {
            player.removeListener(listener)
            player.release()
        }
    }

    // 実在確認は LaunchedEffect の IO 側で済ませてから再生を始める（Main スレッド I/O をしない）
    LaunchedEffect(player, file, ready) {
        if (!ready) return@LaunchedEffect
        player.setMediaItem(MediaItem.fromUri(Uri.fromFile(file)))
        player.prepare()
        player.playWhenReady = true
    }

    // バックグラウンドで再生・デコーダ占有を続けない（P1-35）
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { player.pause() }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { player.pause() }

    // トリム範囲のループ再生と位置表示（設計 §3.3「トリム範囲内をループ再生」）
    LaunchedEffect(player, request.trimStartMs, request.trimEndMs, durationMs) {
        while (true) {
            val (start, end) = request.trimRangeMs(durationMs)
            if (durationMs > 0L && player.playbackState == Player.STATE_ENDED) {
                // 末尾まで達したらトリム先頭へ戻してループ再生を続ける
                player.seekTo(start)
                player.play()
            }
            if (player.isPlaying && durationMs > 0L) {
                val position = player.currentPosition
                if (position < start || position >= end) player.seekTo(start)
                positionMs = player.currentPosition
            }
            delay(TICK_MS)
        }
    }

    val togglePlay: () -> Unit = {
        if (player.isPlaying) {
            player.pause()
        } else {
            val (start, end) = request.trimRangeMs(durationMs)
            val position = player.currentPosition
            if (position < start || (durationMs > 0L && position >= end)) player.seekTo(start)
            player.play()
        }
    }

    val save: () -> Unit = {
        if (changed) {
            VideoExportScheduler.enqueue(context, request.sanitized())
            scope.launch { snackbar.showSnackbar(context.getString(R.string.edit_video_queued)) }
            onExit()
        }
    }

    // 変更ありで戻る時は破棄確認（P2-14: 写真編集と揃える）
    val requestExit: () -> Unit = { if (changed) discardDialog = true else onExit() }
    BackHandler(enabled = !discardDialog) { requestExit() }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.edit)) },
                navigationIcon = {
                    IconButton(onClick = requestExit) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.common_back),
                        )
                    }
                },
                actions = {
                    TextButton(onClick = save, enabled = changed) {
                        Text(stringResource(R.string.edit_save))
                    }
                },
            )
        },
        bottomBar = {
            NavigationBar {
                VideoTool.entries.forEach { entry ->
                    NavigationBarItem(
                        selected = tool == entry,
                        onClick = { toolIndex = entry.ordinal },
                        icon = { Icon(entry.icon, contentDescription = null) },
                        label = { Text(stringResource(entry.label)) },
                    )
                }
            }
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            if (export.isRunning) {
                ProcessingCard(
                    state = export,
                    onCancel = {
                        VideoExportScheduler.cancel(context)
                        VideoExportStatus.clear()
                    },
                )
            }
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentAlignment = Alignment.Center,
            ) {
                if (loadFailed) {
                    Text(
                        stringResource(R.string.edit_corrupt_file),
                        color = MaterialTheme.colorScheme.error,
                    )
                } else {
                    VideoPreview(
                        player = player,
                        request = request,
                        videoAspect = videoAspect,
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(Spacing.lg),
                    )
                }
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Spacing.sm),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = togglePlay) {
                    Icon(
                        imageVector = if (playing) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                        contentDescription = stringResource(
                            if (playing) R.string.edit_video_pause else R.string.edit_video_play,
                        ),
                    )
                }
                Text(
                    text = "${formatTime(positionMs)} / ${formatTime(durationMs)}",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            HorizontalDivider()
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 160.dp),
            ) {
                when (tool) {
                    VideoTool.STABILIZE -> StabilizePanel(
                        request = request,
                        onChange = { request = it },
                    )
                    VideoTool.TRIM -> TrimPanel(
                        request = request,
                        durationMs = durationMs,
                        thumbs = thumbs,
                        onChange = { request = it },
                    )
                    VideoTool.ADJUST -> TonePanel(
                        request = request,
                        onChange = { request = it },
                    )
                }
            }
        }
    }

    if (discardDialog) {
        AlertDialog(
            onDismissRequest = { discardDialog = false },
            title = { Text(stringResource(R.string.edit_discard)) },
            text = { Text(stringResource(R.string.edit_discard_message)) },
            confirmButton = {
                TextButton(onClick = {
                    discardDialog = false
                    onExit()
                }) { Text(stringResource(R.string.edit_discard)) }
            },
            dismissButton = {
                TextButton(onClick = { discardDialog = false }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
}

// ------------------------------------------------------------------------ プレビュー

/**
 * `ExoPlayer` の `TextureView` プレビュー。色調は `RenderEffect`（[toneMatrix]）で即時反映し、
 * 90° 回転はレイアウトを回転させて収まるよう辺を入れ替える（設計 §3.3）。
 */
@Composable
private fun VideoPreview(
    player: ExoPlayer,
    request: VideoEditRequest,
    videoAspect: Float,
    modifier: Modifier = Modifier,
) {
    BoxWithConstraints(modifier = modifier, contentAlignment = Alignment.Center) {
        val rotated = request.rotate90 % 180 != 0
        val shownAspect = (if (rotated) 1f / videoAspect else videoAspect).coerceIn(0.1f, 10f)
        val shownWidth = min(maxWidth.value, maxHeight.value * shownAspect)
        val shownHeight = shownWidth / shownAspect
        // 回転しても潰れないよう、回転前の辺を入れ替えた実寸で要求する（P1-35）
        val viewWidth = (if (rotated) shownHeight else shownWidth).coerceAtLeast(1f)
        val viewHeight = (if (rotated) shownWidth else shownHeight).coerceAtLeast(1f)
        val hasTone = request.brightness != 0f || request.contrast != 0f || request.saturation != 0f
        val effect = remember(request.brightness, request.contrast, request.saturation) {
            // 無補正で恒等行列を掛けない（P2-14）
            if (!hasTone) {
                null
            } else {
                RenderEffect.createColorFilterEffect(
                    ColorMatrixColorFilter(
                        toneMatrix(request.brightness, request.contrast, request.saturation),
                    ),
                )
            }
        }
        // 水平補正は回転後の縦横比で自動ズームし、黒縁を出さない
        val aspect = (viewWidth / viewHeight).coerceIn(0.1f, 10f)
        val zoom = GeometryMath.autoZoomForAngle(request.levelDegrees, aspect)
        AndroidView(
            factory = { ctx -> TextureView(ctx).also { player.setVideoTextureView(it) } },
            update = { view -> view.setRenderEffect(effect) },
            onRelease = { view -> player.clearVideoTextureView(view) },
            modifier = Modifier
                .requiredSize(viewWidth.dp, viewHeight.dp)
                .graphicsLayer {
                    rotationZ = request.rotate90 + request.levelDegrees
                    scaleX = zoom
                    scaleY = zoom
                },
        )
    }
}

/**
 * プレビュー用の色調行列。`明るさ` は加算、`コントラスト` は中間調基準の拡縮、
 * `彩度` は輝度加重の混合（書き出し側の値域 -1..1 と一致）。
 */
private fun toneMatrix(brightness: Float, contrast: Float, saturation: Float): ColorMatrix {
    val scale = 1f + contrast.coerceIn(-1f, 1f) * 0.5f
    val offset = 128f * (1f - scale) + brightness.coerceIn(-1f, 1f) * 120f
    val tone = ColorMatrix(
        floatArrayOf(
            scale, 0f, 0f, 0f, offset,
            0f, scale, 0f, 0f, offset,
            0f, 0f, scale, 0f, offset,
            0f, 0f, 0f, 1f, 0f,
        ),
    )
    val saturationMatrix = ColorMatrix().apply {
        setSaturation((1f + saturation.coerceIn(-1f, 1f)).coerceIn(0f, 2f))
    }
    tone.postConcat(saturationMatrix)
    return tone
}

// -------------------------------------------------------------------------- パネル

/** 手ブレ補正タブ（設計 §3.3: 強度・切抜目安・90° 回転・水平）。 */
@Composable
private fun StabilizePanel(request: VideoEditRequest, onChange: (VideoEditRequest) -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Spacing.lg, vertical = Spacing.sm),
    ) {
        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
            VideoStabilize.entries.forEachIndexed { index, entry ->
                SegmentedButton(
                    selected = request.stabilize == entry,
                    onClick = { onChange(request.copy(stabilize = entry)) },
                    shape = SegmentedButtonDefaults.itemShape(index, VideoStabilize.entries.size),
                    label = { Text(stringResource(stabilizeLabel(entry))) },
                )
            }
        }
        Text(
            text = stringResource(R.string.edit_video_zoom, String.format(Locale.US, "%.2f", request.stabilize.zoom)),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(vertical = Spacing.xs),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            OutlinedButton(onClick = {
                onChange(request.copy(rotate90 = VideoEditRequest.normalizeRotation(request.rotate90 - 90)))
            }) { Text(stringResource(R.string.edit_rotate_left)) }
            OutlinedButton(onClick = {
                onChange(request.copy(rotate90 = VideoEditRequest.normalizeRotation(request.rotate90 + 90)))
            }) { Text(stringResource(R.string.edit_rotate_right)) }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.edit_level), style = MaterialTheme.typography.labelMedium)
            Slider(
                value = request.levelDegrees.coerceIn(-15f, 15f),
                onValueChange = { raw ->
                    // 0° 付近はスナップ（写真編集と同じ操作感）
                    onChange(request.copy(levelDegrees = if (abs(raw) < 0.5f) 0f else raw))
                },
                valueRange = -15f..15f,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = String.format(Locale.US, "%+.1f°", request.levelDegrees),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.width(52.dp),
            )
        }
    }
}

/** トリムタブ（設計 §3.3: 等間隔 6 枚のサムネ列＋最小 1.0 秒の `RangeSlider`）。 */
@Composable
private fun TrimPanel(
    request: VideoEditRequest,
    durationMs: Long,
    thumbs: List<Bitmap>,
    onChange: (VideoEditRequest) -> Unit,
) {
    val safeDurationMs = durationMs.coerceAtLeast(0L)
    val duration = safeDurationMs.toFloat()
    val start = request.trimStartMs.coerceIn(0L, safeDurationMs).toFloat()
    val end = if (request.trimEndMs <= 0L) duration else request.trimEndMs.toFloat().coerceIn(0f, duration)
    val gap = VideoEditRequest.MIN_DURATION_MS.toFloat().coerceAtMost(duration.coerceAtLeast(1f))
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Spacing.lg, vertical = Spacing.sm),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(56.dp),
            horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
        ) {
            if (thumbs.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(vertical = Spacing.xs),
                    contentAlignment = Alignment.Center,
                ) {
                    if (durationMs <= 0L) {
                        Text(
                            stringResource(R.string.edit_corrupt_file),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            } else {
                val images = remember(thumbs) { thumbs.map { it.asImageBitmap() } }
                images.forEach { image ->
                    Image(
                        bitmap = image,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .padding(vertical = Spacing.xs),
                    )
                }
            }
        }
        RangeSlider(
            value = start..end,
            onValueChange = { range ->
                var newStart = range.start.coerceIn(0f, duration)
                var newEnd = range.endInclusive.coerceIn(0f, duration)
                if (newEnd - newStart < gap) {
                    if (newStart != start) {
                        newStart = (newEnd - gap).coerceIn(0f, duration)
                    } else {
                        newEnd = (newStart + gap).coerceIn(0f, duration)
                    }
                }
                onChange(
                    request.copy(
                        trimStartMs = newStart.roundToLong(),
                        trimEndMs = newEnd.roundToLong(),
                    ),
                )
            },
            valueRange = 0f..duration.coerceAtLeast(1f),
            enabled = durationMs > 0L,
        )
        Text(
            text = "${formatTime(start.roundToLong())}〜${formatTime(end.roundToLong())}",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** 補正タブ（設計 §3.3: 明るさ・コントラスト・彩度）。 */
@Composable
private fun TonePanel(request: VideoEditRequest, onChange: (VideoEditRequest) -> Unit) {
    var specIndex by rememberSaveable { mutableIntStateOf(0) }
    val spec = TONE_SPECS[specIndex.coerceIn(0, TONE_SPECS.lastIndex)]
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Spacing.lg, vertical = Spacing.sm),
    ) {
        LazyRow(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            items(TONE_SPECS) { entry ->
                FilterChip(
                    selected = entry == spec,
                    onClick = { specIndex = TONE_SPECS.indexOf(entry) },
                    label = { Text(stringResource(entry.label)) },
                )
            }
        }
        Spacer(Modifier.height(Spacing.xs))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Slider(
                value = spec.get(request).coerceIn(-1f, 1f),
                onValueChange = { onChange(spec.set(request, it)) },
                valueRange = -1f..1f,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.size(Spacing.sm))
            Text(
                text = formatTone(spec.get(request)),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.width(44.dp),
            )
        }
    }
}

/** 書出中の `処理中` カード（段階・`%`・`中止`、設計 §3.1 の段階ラベルを共用）。 */
@Composable
private fun ProcessingCard(state: VideoExportState, onCancel: () -> Unit) {
    val phaseLabel = stringResource(
        when (state.phase) {
            VideoExportPhase.ANALYZING -> R.string.edit_video_analyzing
            VideoExportPhase.EXPORTING -> R.string.edit_video_exporting
            else -> R.string.edit_video_processing
        },
    )
    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer,
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Spacing.lg, vertical = Spacing.sm),
    ) {
        Column(modifier = Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.sm)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(R.string.edit_video_processing),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                )
                Spacer(Modifier.width(Spacing.sm))
                Text(
                    stringResource(R.string.edit_video_progress, phaseLabel, state.percent),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onCancel) {
                    Text(stringResource(R.string.edit_video_cancel))
                }
            }
            LinearProgressIndicator(
                progress = { state.percent / 100f },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

// -------------------------------------------------------------------------- helpers

@StringRes
private fun stabilizeLabel(stabilize: VideoStabilize): Int = when (stabilize) {
    VideoStabilize.OFF -> R.string.edit_stab_off
    VideoStabilize.STANDARD -> R.string.edit_stab_standard
    VideoStabilize.STRONG -> R.string.edit_stab_strong
}

/** `00:02.4` 形式（設計 §3.3 の `00:02.4 / 00:06.0`）。 */
private fun formatTime(ms: Long): String {
    val tenths = ms.coerceAtLeast(0L) / 100L
    return String.format(Locale.US, "%02d:%02d.%d", tenths / 600, (tenths / 10) % 60, tenths % 10)
}

/** 色調スライダの数値表示（双極 -100..+100）。 */
private fun formatTone(value: Float): String {
    val scaled = (value * 100f).roundToInt()
    return if (scaled > 0) "+$scaled" else "$scaled"
}
