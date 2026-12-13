package dev.dpvr.g5.ui.live

import dev.dpvr.g5.g5

import android.content.pm.ActivityInfo
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.view.Surface
import android.view.TextureView
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.RotateRight
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.VideocamOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.dpvr.g5.R
import io.github.wettyserial.g5.state.Capabilities
import io.github.wettyserial.g5.state.ConnectionState
import dev.dpvr.g5.core.LiveRotation
import dev.dpvr.g5.core.SettingsRepository
import dev.dpvr.g5.core.StreamProfile
import dev.dpvr.g5.edit.LiveLowLightShader
import dev.dpvr.g5.media.LiveEnhance
import io.github.wettyserial.g5.rtsp.G5RtspClient
import dev.dpvr.g5.stream.LiveController
import dev.dpvr.g5.stream.LiveRecorder
import dev.dpvr.g5.stream.LiveStreamer
import io.github.wettyserial.g5.wifi.G5WifiClient
import dev.dpvr.g5.ui.LocalAppNavigate
import dev.dpvr.g5.ui.findActivity
import dev.dpvr.g5.ui.settings.SettingsRoutes
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import dev.dpvr.g5.ui.theme.Spacing

/** 左右 2 ペイン（映像｜操作）へ切り替える幅（§1.4-15 / §3 U8-⑤）。 */
private val WIDE_LAYOUT_MIN_WIDTH = 600.dp

/**
 * ライブ（設計書 §3 U8）。映像は TextureView に MediaCodec が描き、回転は setTransform で入れる
 * （G5 の縦撮りは 270° で正立）。録画は端末への MP4 保存で、配信とは独立に動く。
 * 全画面は別ウィンドウ（Dialog）で出すので、下部ナビ・上部バーも含めて全部隠れる。
 * 画面タップで 3 秒だけ「終了」が出る ＝ Discord の画面共有用。システム戻るでも終了できる。
 */
@Composable
fun LiveScreen(modifier: Modifier = Modifier) {
    val connection by g5.connection.collectAsStateWithLifecycle()
    val caps by g5.capabilities.collectAsStateWithLifecycle()
    LiveContent(connection = connection, caps = caps, modifier = modifier)
}

/** 未接続・非対応の空状態（従来の真っ白画面の解消）。機器設定へ誘導する。 */
@Composable
private fun LiveEmpty(connected: Boolean, modifier: Modifier) {
    val navigate = LocalAppNavigate.current
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(Spacing.xl),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(
            Icons.Filled.VideocamOff,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(48.dp),
        )
        Spacer(Modifier.height(Spacing.md))
        Text(
            stringResource(if (connected) R.string.live_unsupported else R.string.status_disconnected),
            style = MaterialTheme.typography.titleMedium,
        )
        Spacer(Modifier.height(Spacing.xs))
        Text(
            stringResource(if (connected) R.string.live_unsupported_hint else R.string.live_disconnected_hint),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(Spacing.lg))
        FilledTonalButton(onClick = { navigate(SettingsRoutes.DEVICE) }) {
            Text(stringResource(R.string.device_settings))
        }
    }
}

/** ライブの表示状態。スクリーンショットと Preview のために Composable から状態を切り離す。 */
internal data class LiveUiState(
    val preview: G5RtspClient.State = G5RtspClient.State.Idle,
    val stream: LiveStreamer.State = LiveStreamer.State.Idle,
    val link: G5WifiClient.Link = G5WifiClient.Link.Idle,
    val record: LiveRecorder.State = LiveRecorder.State.Idle,
    val audio: Boolean = false,
    val lowLight: Boolean = false,
    val enhance: Boolean = true,
    val stabilize: Boolean = true,
    val rotation: Int = 270,
    val profiles: List<StreamProfile> = emptyList(),
    val selected: StreamProfile? = null,
    val selectedIndex: Int = if (selected != null) profiles.indexOf(selected).coerceAtLeast(0) else 0,
)

@Composable
private fun LiveContent(connection: ConnectionState, caps: Capabilities, modifier: Modifier) {
    val context = LocalContext.current
    val controller = remember { LiveController.get(context) }
    val repository = remember { SettingsRepository.get(context) }
    val settings by repository.settings.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val preview by controller.preview.collectAsStateWithLifecycle()
    val stream by controller.stream.collectAsStateWithLifecycle()
    val record by controller.recording.collectAsStateWithLifecycle()
    val link by G5WifiClient.link.collectAsStateWithLifecycle()
    val audio by controller.audioMonitor.collectAsStateWithLifecycle()
    val navigate = LocalAppNavigate.current
    // プレビュー・配信・録画が動いている間は BLE が瞬断しても操作 UI を消さない（停止できなくなるため）
    val active = preview !is G5RtspClient.State.Idle ||
        stream !is LiveStreamer.State.Idle ||
        record !is LiveRecorder.State.Idle
    if (!caps.hasLive) {
        LiveEmpty(connected = connection == ConnectionState.READY, modifier = modifier)
        return
    }
    if (connection != ConnectionState.READY && !active) {
        LiveEmpty(connected = false, modifier = modifier)
        return
    }

    // 保存値が無ければ機種の縦横撮影設定（0x48 の 0x61）から。不明なら 270（縦撮り）で正立
    val rotation = settings.liveRotation ?: LiveRotation.fromPortrait(caps.isPortraitShot)
    val lowLight = settings.liveLowLight
    val enhance = settings.liveEnhance
    val stabilize = settings.liveStabilize

    val profiles = settings.streamProfiles
    // 同名の配信先が 2 件あっても選べるよう、名前ではなく位置で選ぶ
    var selectedIndex by rememberSaveable { mutableIntStateOf(0) }
    val effectiveSelectedIndex = if (selectedIndex in profiles.indices) selectedIndex else 0
    val selected: StreamProfile? = profiles.getOrNull(effectiveSelectedIndex)
    var fullscreen by rememberSaveable { mutableStateOf(false) }
    // 暗所補正は保存値が単一の真実（全画面とも共有）。切替は即座にプレビューへ反映する。
    val toggleLowLight: (Boolean) -> Unit = { on -> scope.launch { repository.setLiveLowLight(on) } }
    // 鮮明化: 表示は即時、録画・配信は次に開始したときから反映
    val toggleEnhance: (Boolean) -> Unit = { on -> scope.launch { repository.setLiveEnhance(on) } }

    LiveScreenContent(
        state = LiveUiState(
            preview = preview,
            stream = stream,
            link = link,
            record = record,
            audio = audio,
            lowLight = lowLight,
            enhance = enhance,
            stabilize = stabilize,
            rotation = rotation,
            profiles = profiles,
            selected = selected,
            selectedIndex = effectiveSelectedIndex,
        ),
        fullscreen = fullscreen,
        onFullscreen = { fullscreen = true },
        onRetry = {
            // 失敗後はP2P・RTSPが残っているので、止めてから始め直す（startPreview が空振りしない）
            controller.stopPreview()
            controller.startPreview()
        },
        onTogglePreview = { controller.togglePreview() },
        onToggleRecording = { controller.toggleRecording() },
        onRotate = { scope.launch { repository.setLiveRotation(LiveRotation.normalize(rotation + 90)) } },
        onAudio = { controller.setAudioMonitor(it) },
        onLowLight = toggleLowLight,
        onEnhance = toggleEnhance,
        onStabilize = { on -> scope.launch { repository.setLiveStabilize(on) } },
        onStartStream = { selected?.let { controller.startStream(it) } },
        onStopStream = { controller.stopStream() },
        onSelectProfile = { index -> selectedIndex = index },
        onOpenStreamSettings = { navigate(SettingsRoutes.STREAMS) },
        videoSurface = { m -> VideoSurface(controller, rotation, lowLight, enhance, m) },
        modifier = modifier,
    )

    if (fullscreen) {
        FullscreenLive(
            controller = controller,
            ratio = LiveRotation.displayRatio(
                (preview as? G5RtspClient.State.Playing)?.width ?: 640,
                (preview as? G5RtspClient.State.Playing)?.height ?: 480,
                rotation,
            ),
            rotation = rotation,
            preview = preview,
            lowLight = lowLight,
            enhance = enhance,
            onExit = { fullscreen = false },
        )
    }
}

/**
 * 状態を受け取るライブ本体。映像面は [videoSurface] として外から差し込む
 * （スクリーンショットでは空の面を渡し、TextureView を作らない）。
 */
@Composable
internal fun LiveScreenContent(
    state: LiveUiState,
    fullscreen: Boolean,
    onFullscreen: () -> Unit,
    onRetry: () -> Unit,
    onTogglePreview: () -> Unit,
    onToggleRecording: () -> Unit,
    onRotate: () -> Unit,
    onAudio: (Boolean) -> Unit,
    onLowLight: (Boolean) -> Unit,
    onEnhance: (Boolean) -> Unit,
    onStabilize: (Boolean) -> Unit,
    onStartStream: () -> Unit,
    onStopStream: () -> Unit,
    onSelectProfile: (Int) -> Unit,
    onOpenStreamSettings: () -> Unit,
    videoSurface: @Composable (Modifier) -> Unit,
    modifier: Modifier = Modifier,
) {
    val preview = state.preview
    val playing = preview as? G5RtspClient.State.Playing
    // 回転後（縦撮りなら 3:4）の枠で出す
    val ratio = LiveRotation.displayRatio(playing?.width ?: 640, playing?.height ?: 480, state.rotation)
    val previewRunning = preview is G5RtspClient.State.Connecting || preview is G5RtspClient.State.Playing
    val streaming = state.stream is LiveStreamer.State.Live ||
        state.stream is LiveStreamer.State.Connecting ||
        state.stream is LiveStreamer.State.Reconnecting
    val recording = state.record is LiveRecorder.State.Recording

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val wide = maxWidth >= WIDE_LAYOUT_MIN_WIDTH
        if (wide) {
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(Spacing.lg),
                horizontalArrangement = Arrangement.spacedBy(Spacing.md),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .weight(1.3f)
                        .fillMaxHeight(),
                    contentAlignment = Alignment.Center,
                ) {
                    BoxWithConstraints(Modifier.fillMaxSize()) {
                        val fitted = fit(maxWidth, maxHeight, ratio)
                        VideoPane(
                            ratio = ratio,
                            preview = preview,
                            showVideo = !fullscreen,
                            onRetry = onRetry,
                            surface = videoSurface,
                            modifier = Modifier.size(fitted.first, fitted.second),
                        )
                    }
                }
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(Spacing.md),
                ) {
                    PreviewCard(
                        record = state.record,
                        audio = state.audio,
                        playing = playing,
                        link = state.link,
                        previewRunning = previewRunning,
                        recording = recording,
                        onTogglePreview = onTogglePreview,
                        onToggleRecording = onToggleRecording,
                        onRotate = onRotate,
                        onAudio = onAudio,
                        lowLight = state.lowLight,
                        onLowLight = onLowLight,
                        enhance = state.enhance,
                        stabilize = state.stabilize,
                        onStabilize = onStabilize,
                        onEnhance = onEnhance,
                        onFullscreen = onFullscreen,
                    )
                    StreamCard(
                        stream = state.stream,
                        profiles = state.profiles,
                        selected = state.selected,
                        selectedIndex = state.selectedIndex,
                        streaming = streaming,
                        onSelect = onSelectProfile,
                        onStart = onStartStream,
                        onStop = onStopStream,
                        onSettings = onOpenStreamSettings,
                    )
                }
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(Spacing.lg),
                verticalArrangement = Arrangement.spacedBy(Spacing.md),
            ) {
                VideoPane(
                    ratio = ratio,
                    preview = preview,
                    showVideo = !fullscreen,
                    onRetry = onRetry,
                    surface = videoSurface,
                    modifier = Modifier.fillMaxWidth(),
                )
                PreviewCard(
                    record = state.record,
                    audio = state.audio,
                    playing = playing,
                    link = state.link,
                    previewRunning = previewRunning,
                    recording = recording,
                    onTogglePreview = onTogglePreview,
                    onToggleRecording = onToggleRecording,
                    onRotate = onRotate,
                    onAudio = onAudio,
                    lowLight = state.lowLight,
                    onLowLight = onLowLight,
                    enhance = state.enhance,
                    stabilize = state.stabilize,
                    onStabilize = onStabilize,
                    onEnhance = onEnhance,
                    onFullscreen = onFullscreen,
                )
                StreamCard(
                    stream = state.stream,
                    profiles = state.profiles,
                    selected = state.selected,
                    selectedIndex = state.selectedIndex,
                    streaming = streaming,
                    onSelect = onSelectProfile,
                    onStart = onStartStream,
                    onStop = onStopStream,
                    onSettings = onOpenStreamSettings,
                )
            }
        }
    }
}

/**
 * 映像枠と状態オーバーレイ（§3 U8-②）。停止・接続中・失敗を黒い四角のまま放置しない。
 * 全画面表示中は本体側の Surface を外しておく（同じ TextureView を 2 枚にしない）。
 */
@Composable
private fun VideoPane(
    ratio: Float,
    preview: G5RtspClient.State,
    showVideo: Boolean,
    onRetry: () -> Unit,
    surface: @Composable (Modifier) -> Unit,
    modifier: Modifier,
) {
    Surface(modifier = modifier.aspectRatio(ratio), color = Color.Black) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            if (showVideo) {
                // 映像面は接続中から置いておく。デコーダは Surface が無いと作られず、
                // Playing はデコード出力で初めて立つため、Playing まで待つと永遠に黒画面になる。
                if (preview is G5RtspClient.State.Connecting || preview is G5RtspClient.State.Playing) {
                    surface(Modifier.fillMaxSize())
                }
                when (preview) {
                    G5RtspClient.State.Idle -> VideoMessage(
                        icon = Icons.Filled.VideocamOff,
                        text = stringResource(R.string.live_preview_stopped),
                    )
                    G5RtspClient.State.Connecting -> VideoMessage(
                        progress = true,
                        text = stringResource(R.string.live_state_connecting),
                    )
                    is G5RtspClient.State.Playing -> Unit
                    is G5RtspClient.State.Failed -> VideoMessage(
                        icon = Icons.Filled.ErrorOutline,
                        text = stringResource(R.string.live_state_failed),
                        detail = preview.reason,
                        action = stringResource(R.string.common_retry),
                        onAction = onRetry,
                    )
                }
            }
        }
    }
}

/** 映像枠の中の状態表示（停止・接続中・失敗＋再試行）。 */
@Composable
private fun VideoMessage(
    text: String,
    icon: ImageVector? = null,
    detail: String? = null,
    progress: Boolean = false,
    action: String? = null,
    onAction: (() -> Unit)? = null,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(Spacing.lg),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        when {
            progress -> CircularProgressIndicator(
                color = Color.White,
                strokeWidth = Spacing.stroke,
                modifier = Modifier.size(28.dp),
            )
            icon != null -> Icon(
                icon,
                contentDescription = null,
                tint = Color.White.copy(alpha = 0.7f),
                modifier = Modifier.size(40.dp),
            )
        }
        Spacer(Modifier.height(Spacing.sm))
        Text(text, color = Color.White, style = MaterialTheme.typography.labelLarge)
        if (detail != null) {
            Spacer(Modifier.height(Spacing.xs))
            Text(
                detail,
                color = Color.White.copy(alpha = 0.7f),
                style = MaterialTheme.typography.bodySmall,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (action != null && onAction != null) {
            Spacer(Modifier.height(Spacing.md))
            FilledTonalButton(onClick = onAction) { Text(action) }
        }
    }
}

/** プレビュー操作カード：開始/停止・全画面・録画・回転・音声・暗所補正（§3 U8-③ / §3.4）。 */
@Composable
private fun PreviewCard(
    record: LiveRecorder.State,
    audio: Boolean,
    playing: G5RtspClient.State.Playing?,
    link: G5WifiClient.Link,
    previewRunning: Boolean,
    recording: Boolean,
    lowLight: Boolean,
    onTogglePreview: () -> Unit,
    onToggleRecording: () -> Unit,
    onRotate: () -> Unit,
    onAudio: (Boolean) -> Unit,
    onLowLight: (Boolean) -> Unit,
    enhance: Boolean,
    onEnhance: (Boolean) -> Unit,
    stabilize: Boolean,
    onStabilize: (Boolean) -> Unit,
    onFullscreen: () -> Unit,
) {
    val resolution = if (playing != null && playing.width > 0) {
        stringResource(R.string.live_resolution_value, playing.width, playing.height, playing.fps)
    } else {
        stringResource(R.string.live_value_none)
    }
    ElevatedCard {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(Spacing.lg),
            verticalArrangement = Arrangement.spacedBy(Spacing.md),
        ) {
            Text(stringResource(R.string.live_preview_title), style = MaterialTheme.typography.titleSmall)
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm), verticalAlignment = Alignment.CenterVertically) {
                FilledTonalButton(onClick = onTogglePreview, modifier = Modifier.weight(1f)) {
                    Text(stringResource(if (previewRunning) R.string.live_stop else R.string.live_start))
                }
                OutlinedButton(
                    onClick = onFullscreen,
                    enabled = playing != null,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(stringResource(R.string.live_fullscreen))
                }
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                FilledTonalButton(
                    onClick = onToggleRecording,
                    colors = if (recording) {
                        ButtonDefaults.filledTonalButtonColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer,
                            contentColor = MaterialTheme.colorScheme.onErrorContainer,
                        )
                    } else {
                        ButtonDefaults.filledTonalButtonColors()
                    },
                ) {
                    Icon(Icons.Filled.FiberManualRecord, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(Spacing.sm))
                    Text(stringResource(if (recording) R.string.live_rec_stop else R.string.live_rec_start))
                }
                // M3 の最小タッチターゲット（48dp）を維持する（縮めない）
                IconButton(onClick = onRotate) {
                    Icon(
                        Icons.AutoMirrored.Filled.RotateRight,
                        contentDescription = stringResource(R.string.live_rec_rotate),
                    )
                }
                FilterChip(
                    selected = audio,
                    onClick = { onAudio(!audio) },
                    enabled = playing != null,
                    label = { Text(stringResource(R.string.live_audio)) },
                )
                FilterChip(
                    selected = lowLight,
                    onClick = { onLowLight(!lowLight) },
                    enabled = playing != null,
                    label = { Text(stringResource(R.string.live_low_light)) },
                )
                FilterChip(
                    selected = enhance,
                    onClick = { onEnhance(!enhance) },
                    label = { Text(stringResource(R.string.live_enhance)) },
                )
                // 録画の後処理（手振れ補正＋ノイズ除去）。次に止めた録画から効く
                FilterChip(
                    selected = stabilize,
                    onClick = { onStabilize(!stabilize) },
                    label = { Text(stringResource(R.string.live_stabilize)) },
                )
            }
            HorizontalDivider()
            KeyValue(stringResource(R.string.live_resolution_fps), resolution)
            LinkRow(playing, link, previewRunning)
            when (record) {
                LiveRecorder.State.Idle -> KeyValue(
                    stringResource(R.string.live_rec_state),
                    stringResource(R.string.live_state_idle),
                )
                is LiveRecorder.State.Recording -> {
                    KeyValue(
                        stringResource(R.string.live_rec_state),
                        stringResource(R.string.live_rec_state_recording),
                        MaterialTheme.colorScheme.error,
                    )
                    Text(
                        stringResource(
                            R.string.live_elapsed,
                            record.elapsedMs / 60_000,
                            record.elapsedMs / 1000 % 60,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                is LiveRecorder.State.Failed -> {
                    KeyValue(
                        stringResource(R.string.live_rec_state),
                        stringResource(R.string.live_rec_failed),
                        MaterialTheme.colorScheme.error,
                    )
                    Text(
                        record.reason,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        }
    }
}

/** 配信カード：配信先チップと配信/配信停止。未登録なら配信先設定へ直誘導（§3 U8-③）。 */
@Composable
private fun StreamCard(
    stream: LiveStreamer.State,
    profiles: List<StreamProfile>,
    selected: StreamProfile?,
    selectedIndex: Int,
    streaming: Boolean,
    onSelect: (Int) -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onSettings: () -> Unit,
) {
    ElevatedCard {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(Spacing.lg),
            verticalArrangement = Arrangement.spacedBy(Spacing.md),
        ) {
            Text(stringResource(R.string.live_stream_title), style = MaterialTheme.typography.titleSmall)
            if (profiles.isEmpty() && !streaming) {
                Text(
                    stringResource(R.string.live_stream_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                FilledTonalButton(onClick = onSettings) {
                    Text(stringResource(R.string.live_stream_settings))
                }
            } else {
                if (profiles.isNotEmpty()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
                    ) {
                        profiles.forEachIndexed { index, profile ->
                            FilterChip(
                                selected = index == selectedIndex,
                                onClick = { onSelect(index) },
                                enabled = !streaming,
                                label = { Text(profile.name) },
                            )
                        }
                    }
                } else {
                    // 配信先が消えても配信中は止められるようにする
                    Text(
                        stringResource(R.string.live_stream_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Button(onClick = { if (streaming) onStop() else onStart() }, enabled = streaming || selected != null) {
                    Text(stringResource(if (streaming) R.string.live_stream_stop else R.string.live_stream_start))
                }
            }
            HorizontalDivider()
            when (stream) {
                LiveStreamer.State.Idle -> KeyValue(
                    stringResource(R.string.live_stream_state),
                    stringResource(R.string.live_state_idle),
                )
                LiveStreamer.State.Connecting -> Row(
                    horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(Spacing.md), strokeWidth = Spacing.stroke)
                    Text(
                        stringResource(R.string.live_state_connecting),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                is LiveStreamer.State.Reconnecting -> Row(
                    horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(Spacing.md), strokeWidth = Spacing.stroke)
                    Text(
                        stringResource(R.string.live_state_reconnecting, stream.attempt, stream.max),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                is LiveStreamer.State.Live -> {
                    KeyValue(
                        stringResource(R.string.live_stream_state),
                        stringResource(R.string.live_state_live),
                        MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        stringResource(R.string.live_kbps, stream.kbps),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        stringResource(R.string.live_elapsed, stream.elapsedSec / 60, stream.elapsedSec % 60),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                is LiveStreamer.State.Failed -> {
                    KeyValue(
                        stringResource(R.string.live_stream_state),
                        stringResource(R.string.live_state_failed),
                        MaterialTheme.colorScheme.error,
                    )
                    Text(
                        stream.reason,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        }
    }
}

/**
 * 接続の段階。受信中は受信量と途切れ回数、接続までは Wi-Fi の段階（要求 → 探索 → 接続 n/8 → 映像待ち）。
 */
@Composable
private fun LinkRow(playing: G5RtspClient.State.Playing?, link: G5WifiClient.Link, previewRunning: Boolean) {
    val label = stringResource(R.string.live_link)
    if (playing != null) {
        KeyValue(
            label,
            stringResource(R.string.live_link_playing, playing.kbps, playing.stalls),
            if (playing.stalls > 0 || playing.kbps == 0) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
        )
        return
    }
    if (!previewRunning) {
        KeyValue(label, stringResource(R.string.live_state_idle))
        return
    }
    val text = when (link) {
        G5WifiClient.Link.Idle, G5WifiClient.Link.Requesting -> stringResource(R.string.live_link_requesting)
        G5WifiClient.Link.Searching -> stringResource(R.string.live_link_searching)
        is G5WifiClient.Link.Connecting -> stringResource(R.string.live_link_connecting, link.attempt, link.max)
        G5WifiClient.Link.Linked -> stringResource(R.string.live_link_linked)
        G5WifiClient.Link.Lost -> stringResource(R.string.live_link_lost)
    }
    KeyValue(label, text, if (link == G5WifiClient.Link.Lost) MaterialTheme.colorScheme.error else Color.Unspecified)
}

/** ラベル＋値の 1 行（状態の要約）。 */
@Composable
private fun KeyValue(label: String, value: String, valueColor: Color = Color.Unspecified) {
    Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm), verticalAlignment = Alignment.CenterVertically) {
        Text(
            label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(value, style = MaterialTheme.typography.bodyMedium, color = valueColor)
    }
}

/**
 * 映像枠。SurfaceView はビュー変換が効かず回転できないので TextureView を使い、
 * Surface の生成/破棄でコントローラの出力先を差し替える（デコーダは止めない）。
 * 暗所補正は表示だけに効かせる（AGSL の RenderEffect をこの TextureView のレイヤに掛ける）。
 */
@Composable
private fun VideoSurface(
    controller: LiveController,
    rotation: Int,
    lowLight: Boolean,
    enhance: Boolean,
    modifier: Modifier,
) {
    val latestRotation by rememberUpdatedState(rotation)
    // 鮮明化の近傍距離 = 元映像 1 画素が画面で何 px か（短辺 480 画素を枠の短辺へ拡大して表示している）
    var viewShortPx by remember { mutableIntStateOf(0) }
    // シェーダ生成はトグル・枠サイズ変更時だけ。毎フレーム作り直さない（描画コストは 1 パス <1ms）。
    // 生成に失敗（予約語・GPU 非対応・永続化された ON のまま）しても落とさず、補正なしで表示する
    val renderEffect = remember(lowLight, enhance, viewShortPx) {
        val sharp = if (enhance && viewShortPx > 0) LiveEnhance.createRenderEffectOrNull(viewShortPx / SOURCE_SHORT_SIDE) else null
        val dark = if (lowLight) LiveLowLightShader.createRenderEffectOrNull() else null
        val chained = when {
            sharp != null && dark != null -> android.graphics.RenderEffect.createChainEffect(dark, sharp)
            else -> sharp ?: dark
        }
        chained?.asComposeRenderEffect()
    }
    // 生成→破棄をまたいで 1 枚だけ保持する（available のたびに差し替え、detach で必ず解放）
    val surface = remember { AttachedSurface() }
    AndroidView(
        modifier = modifier
            .onSizeChanged { viewShortPx = minOf(it.width, it.height) }
            .graphicsLayer { this.renderEffect = renderEffect },
        factory = { ctx ->
            val view = TextureView(ctx)
            view.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                    surface.attach(controller, Surface(st))
                    applyLiveTransform(view, latestRotation)
                }

                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {
                    applyLiveTransform(view, latestRotation)
                }

                override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                    surface.detach(controller)
                    return true
                }

                override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
            }
            view.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> applyLiveTransform(view, latestRotation) }
            view
        },
        update = { view -> applyLiveTransform(view, rotation) },
        onRelease = { surface.detach(controller) },
    )
}

/** TextureView の Surface 1 枚。差し替え時も解放時も二重 detach しない。 */
private class AttachedSurface {
    private var current: Surface? = null

    @Synchronized
    fun attach(controller: LiveController, s: Surface) {
        detachLocked(controller)
        current = s
        controller.attachSurface(s)
    }

    @Synchronized
    fun detach(controller: LiveController) = detachLocked(controller)

    private fun detachLocked(controller: LiveController) {
        current?.let { s ->
            current = null
            runCatching { controller.detachSurface(s) }
            runCatching { s.release() }
        }
    }
}

/**
 * TextureView はバッファをビュー全体へ引き伸ばして描く。回転前に一度「回転後の枠」の
 * 縦横比へ戻してから回すと、拡大も切り取りも無しで枠に収まる。
 */
private fun applyLiveTransform(view: TextureView, rotation: Int) {
    val w = view.width.toFloat()
    val h = view.height.toFloat()
    if (w <= 0f || h <= 0f) return
    val (sx, sy) = LiveRotation.preScale(w, h, rotation)
    val matrix = Matrix()
    matrix.setScale(sx, sy, w / 2f, h / 2f)
    matrix.postRotate(LiveRotation.normalize(rotation).toFloat(), w / 2f, h / 2f)
    view.setTransform(matrix)
}

/** 全画面（Discord 画面共有用）。別ウィンドウなのでアプリのバーも隠れる。 */
@Composable
private fun FullscreenLive(
    controller: LiveController,
    ratio: Float,
    rotation: Int,
    preview: G5RtspClient.State,
    lowLight: Boolean,
    enhance: Boolean,
    onExit: () -> Unit,
) {
    val context = LocalContext.current
    var exitVisible by rememberSaveable { mutableStateOf(false) }
    var taps by rememberSaveable { mutableIntStateOf(0) }

    Dialog(
        onDismissRequest = onExit,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
            dismissOnBackPress = true,
            dismissOnClickOutside = false,
        ),
    ) {
        // 予測型戻る（enableOnBackInvokedCallback）でも確実に閉じる
        BackHandler(onBack = onExit)

        val dialogWindow = (LocalView.current.parent as? DialogWindowProvider)?.window
        // 映像（回転後）が縦長なら端末も縦、横長なら横にする（縦撮りを横画面に小さく出さない）
        val portrait = ratio < 1f
        DisposableEffect(portrait) {
            val activity = context.findActivity()
            activity?.requestedOrientation = if (portrait) {
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            } else {
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            }
            dialogWindow?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            dialogWindow?.insetsController?.apply {
                hide(WindowInsets.Type.systemBars())
                systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
            onDispose {
                // 構成変更（再生成）では縦横を戻さない。戻すと landscape→再生成→また縦…の無限ループになる
                if (activity?.isChangingConfigurations != true) {
                    activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                }
                dialogWindow?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                dialogWindow?.insetsController?.show(WindowInsets.Type.systemBars())
            }
        }

        Box(
            Modifier
                .fillMaxSize()
                .background(Color.Black)
                .pointerInput(Unit) {
                    detectTapGestures {
                        exitVisible = true
                        taps++
                    }
                },
        ) {
            BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                val fitted = fit(maxWidth, maxHeight, ratio)
                // Connecting でも面を出す（デコーダは Surface が無いと作られず Playing に到達しない）
                if (preview is G5RtspClient.State.Connecting || preview is G5RtspClient.State.Playing) {
                    VideoSurface(controller, rotation, lowLight, enhance, Modifier.size(fitted.first, fitted.second))
                } else {
                    VideoMessage(
                        text = stringResource(
                            if (preview is G5RtspClient.State.Failed) R.string.live_state_failed else R.string.live_preview_stopped,
                        ),
                    )
                }
            }
            if (exitVisible) {
                Box(
                    Modifier
                        .align(Alignment.BottomCenter)
                        .safeDrawingPadding(),
                ) {
                    Button(onClick = onExit, modifier = Modifier.padding(Spacing.xl)) {
                        Text(stringResource(R.string.live_exit))
                    }
                }
            }
        }

        LaunchedEffect(taps) {
            if (exitVisible) {
                delay(3000)
                exitVisible = false
            }
        }
    }
}

/** 画面内に比率を保って収まる大きさ。測れていない（0dp）ときは Infinity を作らない。 */
private fun fit(maxWidth: Dp, maxHeight: Dp, ratio: Float): Pair<Dp, Dp> {
    if (ratio <= 0f || maxWidth.value <= 0f || maxHeight.value <= 0f) return 0.dp to 0.dp
    val width = if (maxWidth / maxHeight > ratio) maxHeight * ratio else maxWidth
    return width to width / ratio
}

/** G5 ライブ映像の短辺（640x480 固定。docs/live-investigation.md）。表示の鮮明化の近傍距離に使う。 */
private const val SOURCE_SHORT_SIDE = 480f
