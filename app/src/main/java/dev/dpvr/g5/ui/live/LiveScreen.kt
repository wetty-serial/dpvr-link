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
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.VideocamOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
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
import dev.dpvr.g5.ui.theme.Spacing
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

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
    val previewRunning = preview is G5RtspClient.State.Connecting || preview is G5RtspClient.State.Playing
    val streaming = state.stream is LiveStreamer.State.Live ||
        state.stream is LiveStreamer.State.Connecting ||
        state.stream is LiveStreamer.State.Reconnecting
    val recording = state.record is LiveRecorder.State.Recording

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        // 画面が低い（横向きなど）ときだけ本体をスクロールさせ、操作ボタンは常に下端へ置く
        val scrollable = maxHeight < 800.dp
        val scrollState = rememberScrollState()
        Column(Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .then(if (scrollable) Modifier.verticalScroll(scrollState) else Modifier),
            ) {
                LiveHeader(
                    playing = playing,
                    previewRunning = previewRunning,
                    onTogglePreview = onTogglePreview,
                )
                VideoPane(
                    preview = preview,
                    record = state.record,
                    playing = playing,
                    recording = recording,
                    showVideo = !fullscreen,
                    onRotate = onRotate,
                    onFullscreen = onFullscreen,
                    onRetry = onRetry,
                    surface = videoSurface,
                    // 縦に余裕があれば映像を伸ばして下の空きを埋める（低い画面はスクロールで 300dp 固定）
                    modifier = if (scrollable) Modifier.height(300.dp) else Modifier.weight(1f).heightIn(min = 300.dp),
                )
                CorrectionList(
                    audio = state.audio,
                    lowLight = state.lowLight,
                    enhance = state.enhance,
                    stabilize = state.stabilize,
                    playing = playing,
                    onAudio = onAudio,
                    onLowLight = onLowLight,
                    onEnhance = onEnhance,
                    onStabilize = onStabilize,
                )
                LiveStatus(
                    state = state,
                    playing = playing,
                    previewRunning = previewRunning,
                    streaming = streaming,
                    onSelectProfile = onSelectProfile,
                    onOpenStreamSettings = onOpenStreamSettings,
                )
            }
            BottomActions(
                recording = recording,
                streaming = streaming,
                selected = state.selected,
                onToggleRecording = onToggleRecording,
                onStartStream = onStartStream,
                onStopStream = onStopStream,
            )
        }
    }
}

/** 上部バー（64dp）: タイトル・解像度/フレームレート・プレビュー停止/開始。 */
@Composable
private fun LiveHeader(
    playing: G5RtspClient.State.Playing?,
    previewRunning: Boolean,
    onTogglePreview: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(64.dp)
            .padding(start = 16.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            stringResource(R.string.tab_live),
            style = MaterialTheme.typography.titleLarge,
        )
        if (playing != null && playing.width > 0) {
            Spacer(Modifier.width(12.dp))
            Text(
                stringResource(R.string.live_resolution_header, playing.width, playing.height, playing.fps),
                style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.weight(1f))
        TextButton(onClick = onTogglePreview) {
            Text(
                stringResource(
                    if (previewRunning) R.string.live_preview_stopped else R.string.live_preview_start,
                ),
            )
        }
    }
}

/**
 * 音声・暗所補正・鮮明化・手振れ補正の縦セグメント。行全体がチェックボックスとして切り替わる。
 * 音声と暗所補正は再生中だけ、鮮明化と手振れ補正は常に切り替えられる。
 */
@Composable
private fun CorrectionList(
    audio: Boolean,
    lowLight: Boolean,
    enhance: Boolean,
    stabilize: Boolean,
    playing: G5RtspClient.State.Playing?,
    onAudio: (Boolean) -> Unit,
    onLowLight: (Boolean) -> Unit,
    onEnhance: (Boolean) -> Unit,
    onStabilize: (Boolean) -> Unit,
) {
    val rows = listOf(
        Triple(stringResource(R.string.live_audio), audio, playing != null),
        Triple(stringResource(R.string.live_low_light), lowLight, playing != null),
        Triple(stringResource(R.string.live_enhance), enhance, true),
        Triple(stringResource(R.string.live_stabilize), stabilize, true),
    )
    val callbacks = listOf(onAudio, onLowLight, onEnhance, onStabilize)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .padding(top = 8.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        rows.forEachIndexed { index, (label, checked, enabled) ->
            ToggleRow(
                label = label,
                checked = checked,
                enabled = enabled,
                shape = segmentShape(index, rows.size),
                onCheckedChange = callbacks[index],
            )
        }
    }
}

/** セグメント 1 行（56dp）。先頭だけ上 20dp、末尾だけ下 20dp、中間は 4dp の角丸。 */
@Composable
private fun ToggleRow(
    label: String,
    checked: Boolean,
    enabled: Boolean,
    shape: RoundedCornerShape,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(56.dp)
            .clip(shape)
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .toggleable(
                value = checked,
                enabled = enabled,
                role = Role.Checkbox,
                onValueChange = onCheckedChange,
            )
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(
            checked = checked,
            onCheckedChange = null,
            enabled = enabled,
        )
        Spacer(Modifier.width(16.dp))
        Text(
            label,
            style = MaterialTheme.typography.bodyLarge,
            color = if (enabled) {
                MaterialTheme.colorScheme.onSurface
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
        )
    }
}

private fun segmentShape(index: Int, count: Int): RoundedCornerShape {
    val outer = 20.dp
    val inner = 4.dp
    return RoundedCornerShape(
        topStart = if (index == 0) outer else inner,
        topEnd = if (index == 0) outer else inner,
        bottomStart = if (index == count - 1) outer else inner,
        bottomEnd = if (index == count - 1) outer else inner,
    )
}

/** 受信・配信先の 2 列グリッド。配信先が複数あるときだけ選択チップをここへ置く。 */
@Composable
private fun LiveStatus(
    state: LiveUiState,
    playing: G5RtspClient.State.Playing?,
    previewRunning: Boolean,
    streaming: Boolean,
    onSelectProfile: (Int) -> Unit,
    onOpenStreamSettings: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp)
            .padding(top = 14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        StatusRow(key = stringResource(R.string.live_receive)) {
            ReceiveValue(playing = playing, link = state.link, previewRunning = previewRunning)
        }
        StatusRow(key = stringResource(R.string.live_destination)) {
            Text(
                text = state.selected?.name ?: stringResource(R.string.live_stream_empty),
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            Spacer(Modifier.width(8.dp))
            TextButton(onClick = onOpenStreamSettings) {
                Text(stringResource(R.string.live_stream_settings))
            }
        }
        if (state.profiles.size > 1) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                state.profiles.forEachIndexed { index, profile ->
                    FilterChip(
                        selected = index == state.selectedIndex,
                        onClick = { onSelectProfile(index) },
                        enabled = !streaming,
                        label = { Text(profile.name) },
                    )
                }
            }
        }
        StreamStatusLine(state.stream)
        RecordStatusLine(state.record)
    }
}

@Composable
private fun StatusRow(
    key: String,
    content: @Composable RowScope.() -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            key,
            modifier = Modifier.width(64.dp),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(
            modifier = Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically,
            content = content,
        )
    }
}

/** 受信値。再生中は kbps と途切れ回数（全角スペース区切り）、接続段階は従来どおり出す。 */
@Composable
private fun ReceiveValue(
    playing: G5RtspClient.State.Playing?,
    link: G5WifiClient.Link,
    previewRunning: Boolean,
) {
    if (playing != null) {
        val error = playing.stalls > 0 || playing.kbps == 0
        Text(
            stringResource(R.string.live_receive_value, playing.kbps, playing.stalls),
            style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
            color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
        )
        return
    }
    if (!previewRunning) {
        Text(
            stringResource(R.string.live_state_idle),
            style = MaterialTheme.typography.bodyMedium,
        )
        return
    }
    val text = when (link) {
        G5WifiClient.Link.Idle, G5WifiClient.Link.Requesting -> stringResource(R.string.live_link_requesting)
        G5WifiClient.Link.Searching -> stringResource(R.string.live_link_searching)
        is G5WifiClient.Link.Connecting -> stringResource(R.string.live_link_connecting, link.attempt, link.max)
        G5WifiClient.Link.Linked -> stringResource(R.string.live_link_linked)
        G5WifiClient.Link.Lost -> stringResource(R.string.live_link_lost)
    }
    Text(
        text,
        style = MaterialTheme.typography.bodyMedium,
        color = if (link == G5WifiClient.Link.Lost) {
            MaterialTheme.colorScheme.error
        } else {
            MaterialTheme.colorScheme.onSurface
        },
    )
}

/** 配信の接続中・再接続中・失敗はここに残す（録画中と配信停止はボタン側で示す）。 */
@Composable
private fun StreamStatusLine(stream: LiveStreamer.State) {
    when (stream) {
        LiveStreamer.State.Idle -> Unit
        LiveStreamer.State.Connecting -> StatusProgress(stringResource(R.string.live_state_connecting))
        is LiveStreamer.State.Reconnecting -> StatusProgress(
            stringResource(R.string.live_state_reconnecting, stream.attempt, stream.max),
        )
        is LiveStreamer.State.Live -> Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                stringResource(R.string.live_state_live),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.secondary,
            )
            Text(
                stringResource(R.string.live_kbps, stream.kbps),
                style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                stringResource(R.string.live_elapsed, stream.elapsedSec / 60, stream.elapsedSec % 60),
                style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        is LiveStreamer.State.Failed -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                stringResource(R.string.live_state_failed),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
            Text(
                stream.reason,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
}

@Composable
private fun RecordStatusLine(record: LiveRecorder.State) {
    if (record is LiveRecorder.State.Failed) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                stringResource(R.string.live_rec_failed),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
            Text(
                record.reason,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
}

@Composable
private fun StatusProgress(text: String) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = Spacing.stroke)
        Text(text, style = MaterialTheme.typography.bodyMedium)
    }
}

/** 下端の 2 大ボタン（64dp・全角丸）。録画中は赤、配信中も赤で停止を示す。 */
@Composable
private fun BottomActions(
    recording: Boolean,
    streaming: Boolean,
    selected: StreamProfile?,
    onToggleRecording: () -> Unit,
    onStartStream: () -> Unit,
    onStopStream: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (recording) {
            Button(
                onClick = onToggleRecording,
                modifier = Modifier
                    .weight(1f)
                    .height(64.dp),
                shape = CircleShape,
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError,
                ),
            ) {
                RecordingLabel(recording = true)
            }
        } else {
            FilledTonalButton(
                onClick = onToggleRecording,
                modifier = Modifier
                    .weight(1f)
                    .height(64.dp),
                shape = CircleShape,
            ) {
                RecordingLabel(recording = false)
            }
        }
        FilledTonalButton(
            onClick = { if (streaming) onStopStream() else onStartStream() },
            enabled = streaming || selected != null,
            modifier = Modifier
                .weight(1f)
                .height(64.dp),
            shape = CircleShape,
            colors = if (streaming) {
                ButtonDefaults.filledTonalButtonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError,
                )
            } else {
                ButtonDefaults.filledTonalButtonColors()
            },
        ) {
            Text(stringResource(if (streaming) R.string.live_stream_stop else R.string.live_stream_start))
        }
    }
}

@Composable
private fun RecordingLabel(recording: Boolean) {
    Icon(
        Icons.Filled.FiberManualRecord,
        contentDescription = null,
        modifier = Modifier.size(20.dp),
    )
    Spacer(Modifier.width(8.dp))
    Text(stringResource(if (recording) R.string.live_rec_stop else R.string.live_rec_start))
}

/**
 * 映像枠（左右 16dp・角丸 28dp。高さは呼び出し側が決める）と状態オーバーレイ。
 * 全画面表示中は本体側の Surface を外しておく（同じ TextureView を 2 枚にしない）。
 */
@Composable
private fun VideoPane(
    preview: G5RtspClient.State,
    record: LiveRecorder.State,
    playing: G5RtspClient.State.Playing?,
    recording: Boolean,
    showVideo: Boolean,
    onRotate: () -> Unit,
    onFullscreen: () -> Unit,
    onRetry: () -> Unit,
    surface: @Composable (Modifier) -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .clip(RoundedCornerShape(28.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHighest),
        contentAlignment = Alignment.Center,
    ) {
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
            if (recording && record is LiveRecorder.State.Recording) {
                Surface(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(16.dp),
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError,
                ) {
                    Text(
                        text = stringResource(
                            R.string.live_recording_elapsed,
                            record.elapsedMs / 60_000,
                            record.elapsedMs / 1000 % 60,
                        ),
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"),
                    )
                }
            }
            Row(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                VideoPill(label = stringResource(R.string.live_rec_rotate), onClick = onRotate)
                VideoPill(
                    label = stringResource(R.string.live_fullscreen),
                    onClick = onFullscreen,
                    enabled = playing != null,
                )
            }
        }
    }
}

/** 映像に重ねる小さなピル（surfaceContainerHighest・全角丸）。 */
@Composable
private fun VideoPill(
    label: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Text(
            text = label,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
            style = MaterialTheme.typography.labelLarge,
        )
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
    contentColor: Color = MaterialTheme.colorScheme.onSurface,
    secondaryColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    accentColor: Color = MaterialTheme.colorScheme.primary,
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
                color = accentColor,
                strokeWidth = Spacing.stroke,
                modifier = Modifier.size(28.dp),
            )
            icon != null -> Icon(
                icon,
                contentDescription = null,
                tint = secondaryColor,
                modifier = Modifier.size(40.dp),
            )
        }
        Spacer(Modifier.height(Spacing.sm))
        Text(text, color = contentColor, style = MaterialTheme.typography.labelLarge)
        if (detail != null) {
            Spacer(Modifier.height(Spacing.xs))
            Text(
                detail,
                color = secondaryColor,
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
