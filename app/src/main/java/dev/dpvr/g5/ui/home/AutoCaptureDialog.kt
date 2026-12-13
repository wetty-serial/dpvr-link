package dev.dpvr.g5.ui.home

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AlertDialogDefaults
import androidx.compose.material3.BasicAlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import dev.dpvr.g5.R
import dev.dpvr.g5.core.AutoCaptureMode
import dev.dpvr.g5.core.AutoCaptureParams
import dev.dpvr.g5.core.AutoCapturePhase
import dev.dpvr.g5.core.AutoCaptureState
import dev.dpvr.g5.core.Settings
import dev.dpvr.g5.core.autoCaptureElapsedSec
import dev.dpvr.g5.core.autoCaptureModeLabelRes
import dev.dpvr.g5.core.autoCaptureStopReasonLabelRes
import dev.dpvr.g5.core.formatAutoCaptureCount
import dev.dpvr.g5.core.formatAutoCaptureElapsed
import dev.dpvr.g5.ui.theme.Spacing
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

/** 間隔写真・間隔動画の間隔スライダー段階値（10 秒〜30 分）。 */
internal val AUTO_CAPTURE_INTERVAL_STEPS: List<Int> = listOf(
    10, 15, 30, 45, 60, 90, 120, 180, 300, 600, 900, 1800,
)

/** 間隔動画のクリップ長スライダー段階値（間隔と同じ）。 */
internal val AUTO_CAPTURE_CLIP_STEPS: List<Int> = AUTO_CAPTURE_INTERVAL_STEPS

/** 無限録画の合計時間スライダー段階値（15/30/60/120/240 分 + 無制限=0）。 */
internal val AUTO_CAPTURE_TOTAL_STEPS: List<Int> = listOf(
    900, 1800, 3600, 7200, 14400, 0,
)

/** 無限録音の区切り長スライダー段階値（5/10/15/30/60 分）。 */
internal val AUTO_CAPTURE_AUDIO_SEGMENT_STEPS: List<Int> = listOf(
    300, 600, 900, 1800, 3600,
)

/** 電池停止しきい値スライダー段階値（5〜50% + 解除=0）。1% 以下は設定に関係なく停止する。 */
internal val AUTO_CAPTURE_BATTERY_STEPS: List<Int> = listOf(
    5, 10, 15, 20, 30, 50, 0,
)

/** 設定値に最も近い段階値のインデックスを返す。 */
internal fun nearestStepIndex(steps: List<Int>, value: Int): Int {
    if (steps.isEmpty()) return 0
    val exact = steps.indexOf(value)
    if (exact >= 0) return exact
    if (value <= 0) {
        val zeroIdx = steps.indexOf(0)
        if (zeroIdx >= 0) return zeroIdx
    }
    var bestIdx = 0
    var bestDiff = Int.MAX_VALUE
    for (i in steps.indices) {
        val candidate = steps[i]
        if (candidate <= 0) continue
        val diff = abs(candidate - value)
        if (diff < bestDiff) {
            bestDiff = diff
            bestIdx = i
        }
    }
    return bestIdx
}

/**
 * 動画系モードで 1 本の長さが現在の録画長（0x02）と違う場合に、設定すべき録画長（秒）を返す。
 *
 * 連続動画のクリップ長はグラス側の 0x02 で決まる（アプリは停止を待つだけ）。0x02 がクリップ長より
 * 長いままだと 1 本がクリップ長＋30 秒の打ち切りまで続き、選んだ長さにならない（実機 2026-12-12）。
 */
internal fun requiredRecordLengthSec(
    mode: AutoCaptureMode,
    clipSec: Int,
    currentRecordSec: Int?,
): Int? = when (mode) {
    AutoCaptureMode.VIDEO_INTERVAL,
    AutoCaptureMode.CONTINUOUS_VIDEO,
    AutoCaptureMode.INFINITE_VIDEO,
    -> if (currentRecordSec != clipSec) clipSec else null
    AutoCaptureMode.PHOTO_INTERVAL,
    AutoCaptureMode.INFINITE_AUDIO,
    -> null
}

/** 開始拒否時の snackbar 文言。 */
internal fun autoCaptureRefusalMessage(context: Context, state: AutoCaptureState): String {
    val reasonRes = state.stopReason?.let(::autoCaptureStopReasonLabelRes)
    return when {
        state.lastError == "live_active" -> context.getString(R.string.auto_capture_stop_live_active)
        state.lastError == "not_ready" -> context.getString(R.string.status_disconnected)
        state.isActive -> context.getString(R.string.auto_capture_error_already_active)
        reasonRes != null -> context.getString(reasonRes)
        else -> context.getString(R.string.auto_capture_error_failed)
    }
}

/** 自動撮影の開始・停止ダイアログ（設計 §5.3）。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AutoCaptureDialog(
    state: AutoCaptureState,
    initialMode: AutoCaptureMode,
    settings: Settings,
    currentRecordSec: Int?,
    onDismiss: () -> Unit,
    onModeSelected: (AutoCaptureMode) -> Unit,
    onBatteryStopChange: (Int) -> Unit,
    onStart: (mode: AutoCaptureMode, params: AutoCaptureParams, newRecordSec: Int?) -> Unit,
    onStop: () -> Unit,
) {
    // 停止中は押したボタンのモードを選ぶ（前回のモードが残ると「録画」長押しで間隔写真が開く）
    // 連続動画は連続録画（INFINITE_VIDEO）に統合した（2026-12-13）。古い呼び出しは連続録画として開く
    var mode by remember {
        mutableStateOf((if (state.isActive) state.mode ?: initialMode else initialMode).let { if (it == AutoCaptureMode.CONTINUOUS_VIDEO) AutoCaptureMode.INFINITE_VIDEO else it })
    }
    var photoIntervalIdx by remember {
        mutableIntStateOf(nearestStepIndex(AUTO_CAPTURE_INTERVAL_STEPS, settings.autoPhotoIntervalSec))
    }
    var videoIntervalIdx by remember {
        mutableIntStateOf(nearestStepIndex(AUTO_CAPTURE_INTERVAL_STEPS, settings.autoVideoIntervalSec))
    }
    var videoClipIdx by remember {
        mutableIntStateOf(nearestStepIndex(AUTO_CAPTURE_CLIP_STEPS, settings.autoVideoClipSec))
    }
    var infiniteTotalIdx by remember {
        mutableIntStateOf(nearestStepIndex(AUTO_CAPTURE_TOTAL_STEPS, settings.autoInfiniteTotalSec))
    }
    var audioSegmentIdx by remember {
        mutableIntStateOf(nearestStepIndex(AUTO_CAPTURE_AUDIO_SEGMENT_STEPS, settings.autoAudioSegmentSec))
    }
    var batteryStopIdx by remember {
        mutableIntStateOf(nearestStepIndex(AUTO_CAPTURE_BATTERY_STEPS, settings.autoCaptureMinBatteryPercent))
    }
    var pendingRecordSec by remember { mutableStateOf<Int?>(null) }

    fun currentParams(): AutoCaptureParams = when (mode) {
        AutoCaptureMode.PHOTO_INTERVAL -> AutoCaptureParams(
            intervalSec = AUTO_CAPTURE_INTERVAL_STEPS[photoIntervalIdx],
            clipSec = AUTO_CAPTURE_CLIP_STEPS[videoClipIdx],
            totalSec = AUTO_CAPTURE_TOTAL_STEPS[infiniteTotalIdx],
        )
        AutoCaptureMode.VIDEO_INTERVAL -> AutoCaptureParams(
            intervalSec = AUTO_CAPTURE_INTERVAL_STEPS[videoIntervalIdx],
            clipSec = AUTO_CAPTURE_CLIP_STEPS[videoClipIdx],
            totalSec = AUTO_CAPTURE_TOTAL_STEPS[infiniteTotalIdx],
        )
        AutoCaptureMode.CONTINUOUS_VIDEO -> AutoCaptureParams(
            intervalSec = 0, // 連続動画: 間隔なし
            clipSec = AUTO_CAPTURE_CLIP_STEPS[videoClipIdx],
            totalSec = 0, // 連続動画: 合計上限なし
        )
        AutoCaptureMode.INFINITE_VIDEO -> AutoCaptureParams(
            intervalSec = AUTO_CAPTURE_INTERVAL_STEPS[videoIntervalIdx],
            clipSec = AUTO_CAPTURE_CLIP_STEPS[videoClipIdx],
            totalSec = AUTO_CAPTURE_TOTAL_STEPS[infiniteTotalIdx],
        )
        AutoCaptureMode.INFINITE_AUDIO -> AutoCaptureParams(
            segmentSec = AUTO_CAPTURE_AUDIO_SEGMENT_STEPS[audioSegmentIdx],
            totalSec = AUTO_CAPTURE_TOTAL_STEPS[infiniteTotalIdx],
        )
    }

    val confirmSec = pendingRecordSec
    if (confirmSec != null) {
        RecordLengthConfirmDialog(
            targetSec = confirmSec,
            onDismiss = { pendingRecordSec = null },
            onConfirm = {
                pendingRecordSec = null
                onStart(mode, currentParams(), confirmSec)
            },
        )
    } else {
        BasicAlertDialog(onDismissRequest = onDismiss) {
            AutoCaptureDialogCard(
                state = state,
                selectedMode = mode,
                photoIntervalIdx = photoIntervalIdx,
                videoIntervalIdx = videoIntervalIdx,
                videoClipIdx = videoClipIdx,
                infiniteTotalIdx = infiniteTotalIdx,
                audioSegmentIdx = audioSegmentIdx,
                batteryStopIdx = batteryStopIdx,
                onSelectMode = {
                    mode = it
                    onModeSelected(it)
                },
                onPhotoIntervalChange = { photoIntervalIdx = it },
                onVideoIntervalChange = { videoIntervalIdx = it },
                onVideoClipChange = { videoClipIdx = it },
                onInfiniteTotalChange = { infiniteTotalIdx = it },
                onAudioSegmentChange = { audioSegmentIdx = it },
                onBatteryStopChange = {
                    batteryStopIdx = it
                    onBatteryStopChange(AUTO_CAPTURE_BATTERY_STEPS[it])
                },
                onDismiss = onDismiss,
                onStartClick = {
                    val params = currentParams()
                    val needRecordSec = requiredRecordLengthSec(mode, params.clipSec, currentRecordSec)
                    if (needRecordSec != null) {
                        pendingRecordSec = needRecordSec
                    } else {
                        onStart(mode, params, null)
                    }
                },
                onStopClick = onStop,
            )
        }
    }
}

/** 録画長変更（0x02）の事前確認ダイアログ。 */
@Composable
private fun RecordLengthConfirmDialog(
    targetSec: Int,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val label = formatAutoCaptureDuration(targetSec)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.settings_record_length)) },
        text = { Text(stringResource(R.string.auto_capture_record_length_confirm, label)) },
        confirmButton = {
            Button(onClick = onConfirm) { Text(stringResource(R.string.live_start)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}

/**
 * 自動撮影ダイアログのカード本体（スクリーンショットテストと共有する純粋 UI）。
 * [fixedElapsedSec] を指定すると経過時間の 1 秒更新を止めて固定値で描画する。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AutoCaptureDialogCard(
    state: AutoCaptureState,
    selectedMode: AutoCaptureMode,
    photoIntervalIdx: Int,
    videoIntervalIdx: Int,
    videoClipIdx: Int,
    infiniteTotalIdx: Int,
    batteryStopIdx: Int,
    onSelectMode: (AutoCaptureMode) -> Unit,
    onPhotoIntervalChange: (Int) -> Unit,
    onVideoIntervalChange: (Int) -> Unit,
    onVideoClipChange: (Int) -> Unit,
    onInfiniteTotalChange: (Int) -> Unit,
    onBatteryStopChange: (Int) -> Unit,
    onDismiss: () -> Unit,
    onStartClick: () -> Unit,
    onStopClick: () -> Unit,
    audioSegmentIdx: Int = nearestStepIndex(AUTO_CAPTURE_AUDIO_SEGMENT_STEPS, 1800),
    onAudioSegmentChange: (Int) -> Unit = {},
    fixedElapsedSec: Int? = null,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = AlertDialogDefaults.shape,
        color = AlertDialogDefaults.containerColor,
        tonalElevation = AlertDialogDefaults.TonalElevation,
    ) {
        Column(
            modifier = Modifier.padding(Spacing.xl),
            verticalArrangement = Arrangement.spacedBy(Spacing.md),
        ) {
            Text(
                text = stringResource(R.string.auto_capture_title),
                style = MaterialTheme.typography.headlineSmall,
                color = AlertDialogDefaults.titleContentColor,
            )

            if (state.isActive) {
                RunningContent(state = state, fixedElapsedSec = fixedElapsedSec)
            } else {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
                    verticalArrangement = Arrangement.spacedBy(Spacing.xs),
                ) {
                    AutoCaptureMode.entries.filter { it != AutoCaptureMode.CONTINUOUS_VIDEO }.forEach { m ->
                        FilterChip(
                            selected = selectedMode == m,
                            onClick = { onSelectMode(m) },
                            label = { Text(stringResource(autoCaptureModeLabelRes(m))) },
                        )
                    }
                }

                when (selectedMode) {
                    AutoCaptureMode.PHOTO_INTERVAL -> {
                        StepSliderRow(
                            label = stringResource(R.string.auto_capture_interval),
                            valueLabel = formatAutoCaptureDuration(AUTO_CAPTURE_INTERVAL_STEPS[photoIntervalIdx]),
                            index = photoIntervalIdx,
                            lastIndex = AUTO_CAPTURE_INTERVAL_STEPS.lastIndex,
                            onIndexChange = onPhotoIntervalChange,
                        )
                    }
                    AutoCaptureMode.VIDEO_INTERVAL -> {
                        StepSliderRow(
                            label = stringResource(R.string.auto_capture_clip_length),
                            valueLabel = formatAutoCaptureDuration(AUTO_CAPTURE_CLIP_STEPS[videoClipIdx]),
                            index = videoClipIdx,
                            lastIndex = AUTO_CAPTURE_CLIP_STEPS.lastIndex,
                            onIndexChange = onVideoClipChange,
                        )
                        StepSliderRow(
                            label = stringResource(R.string.auto_capture_interval),
                            valueLabel = formatAutoCaptureDuration(AUTO_CAPTURE_INTERVAL_STEPS[videoIntervalIdx]),
                            index = videoIntervalIdx,
                            lastIndex = AUTO_CAPTURE_INTERVAL_STEPS.lastIndex,
                            onIndexChange = onVideoIntervalChange,
                        )
                        StepSliderRow(
                            label = stringResource(R.string.auto_capture_total_duration),
                            valueLabel = formatAutoCaptureDuration(
                                AUTO_CAPTURE_TOTAL_STEPS[infiniteTotalIdx],
                                zeroAsUnlimited = true,
                            ),
                            index = infiniteTotalIdx,
                            lastIndex = AUTO_CAPTURE_TOTAL_STEPS.lastIndex,
                            onIndexChange = onInfiniteTotalChange,
                        )
                    }
                    AutoCaptureMode.CONTINUOUS_VIDEO -> {
                        StepSliderRow(
                            label = stringResource(R.string.auto_capture_clip_length),
                            valueLabel = formatAutoCaptureDuration(AUTO_CAPTURE_CLIP_STEPS[videoClipIdx]),
                            index = videoClipIdx,
                            lastIndex = AUTO_CAPTURE_CLIP_STEPS.lastIndex,
                            onIndexChange = onVideoClipChange,
                        )
                    }
                    AutoCaptureMode.INFINITE_VIDEO -> {
                        StepSliderRow(
                            label = stringResource(R.string.auto_capture_clip_length),
                            valueLabel = formatAutoCaptureDuration(AUTO_CAPTURE_CLIP_STEPS[videoClipIdx]),
                            index = videoClipIdx,
                            lastIndex = AUTO_CAPTURE_CLIP_STEPS.lastIndex,
                            onIndexChange = onVideoClipChange,
                        )
                        StepSliderRow(
                            label = stringResource(R.string.auto_capture_total_duration),
                            valueLabel = formatAutoCaptureDuration(
                                AUTO_CAPTURE_TOTAL_STEPS[infiniteTotalIdx],
                                zeroAsUnlimited = true,
                            ),
                            index = infiniteTotalIdx,
                            lastIndex = AUTO_CAPTURE_TOTAL_STEPS.lastIndex,
                            onIndexChange = onInfiniteTotalChange,
                        )
                    }
                    AutoCaptureMode.INFINITE_AUDIO -> {
                        StepSliderRow(
                            label = stringResource(R.string.auto_capture_audio_segment),
                            valueLabel = formatAutoCaptureDuration(AUTO_CAPTURE_AUDIO_SEGMENT_STEPS[audioSegmentIdx]),
                            index = audioSegmentIdx,
                            lastIndex = AUTO_CAPTURE_AUDIO_SEGMENT_STEPS.lastIndex,
                            onIndexChange = onAudioSegmentChange,
                        )
                        StepSliderRow(
                            label = stringResource(R.string.auto_capture_total_duration),
                            valueLabel = formatAutoCaptureDuration(
                                AUTO_CAPTURE_TOTAL_STEPS[infiniteTotalIdx],
                                zeroAsUnlimited = true,
                            ),
                            index = infiniteTotalIdx,
                            lastIndex = AUTO_CAPTURE_TOTAL_STEPS.lastIndex,
                            onIndexChange = onInfiniteTotalChange,
                        )
                    }
                }

                StepSliderRow(
                    label = stringResource(R.string.auto_capture_battery_stop),
                    valueLabel = formatAutoCaptureBatteryPercent(AUTO_CAPTURE_BATTERY_STEPS[batteryStopIdx]),
                    index = batteryStopIdx,
                    lastIndex = AUTO_CAPTURE_BATTERY_STEPS.lastIndex,
                    onIndexChange = onBatteryStopChange,
                )

                Text(
                    text = stringResource(R.string.auto_capture_caution),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = stringResource(R.string.auto_capture_battery_caution),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(Spacing.sm, Alignment.End),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (state.isActive) {
                    TextButton(onClick = onDismiss) {
                        Text(stringResource(R.string.close))
                    }
                    Button(
                        onClick = onStopClick,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer,
                            contentColor = MaterialTheme.colorScheme.onErrorContainer,
                        ),
                    ) {
                        Text(stringResource(R.string.auto_capture_stop))
                    }
                } else {
                    TextButton(onClick = onDismiss) {
                        Text(stringResource(R.string.cancel))
                    }
                    Button(onClick = onStartClick) {
                        Text(stringResource(R.string.live_start))
                    }
                }
            }
        }
    }
}

@Composable
private fun RunningContent(state: AutoCaptureState, fixedElapsedSec: Int?) {
    val context = LocalContext.current
    val mode = state.mode ?: AutoCaptureMode.PHOTO_INTERVAL
    val elapsedText = rememberAutoCaptureElapsedText(state, fixedElapsedSec)
    val countText = formatAutoCaptureCount(context, mode, state.count)
    val modeText = stringResource(autoCaptureModeLabelRes(mode))
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
        Text(
            text = stringResource(R.string.auto_capture_running_status, modeText, elapsedText, countText),
            style = MaterialTheme.typography.titleMedium,
            color = AlertDialogDefaults.textContentColor,
        )
        val subStatusRes = when (state.phase) {
            AutoCapturePhase.PAUSED_TRANSFER -> R.string.auto_capture_paused_transfer
            AutoCapturePhase.WAITING_RECONNECT -> R.string.auto_capture_waiting_reconnect
            else -> null
        }
        if (subStatusRes != null) {
            Text(
                text = stringResource(subStatusRes),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Text(
            text = stringResource(R.string.auto_capture_caution),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun StepSliderRow(
    label: String,
    valueLabel: String,
    index: Int,
    lastIndex: Int,
    onIndexChange: (Int) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = valueLabel,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        Slider(
            value = index.toFloat(),
            onValueChange = { onIndexChange(it.roundToInt().coerceIn(0, lastIndex)) },
            valueRange = 0f..lastIndex.toFloat(),
            steps = (lastIndex - 1).coerceAtLeast(0),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

/** 電池停止しきい値の表示（0 = 解除、それ以外は %）。 */
@Composable
internal fun formatAutoCaptureBatteryPercent(percent: Int): String = when {
    percent <= 0 -> stringResource(R.string.auto_capture_battery_off)
    else -> stringResource(R.string.auto_capture_battery_percent, percent)
}

/** 既存の settings_minutes / settings_seconds 表記に合わせて秒数を整形する。 */
@Composable
internal fun formatAutoCaptureDuration(sec: Int, zeroAsUnlimited: Boolean = false): String = when {
    sec == 0 && zeroAsUnlimited -> stringResource(R.string.auto_capture_unlimited)
    sec % 60 == 0 -> stringResource(R.string.settings_minutes, sec / 60)
    else -> stringResource(R.string.settings_seconds, sec)
}

/** 自動撮影の経過時間（mm:ss または h:mm:ss）。実行中のみ 1 秒周期で更新する。 */
@Composable
internal fun rememberAutoCaptureElapsedText(
    state: AutoCaptureState,
    fixedElapsedSec: Int? = null,
): String {
    if (fixedElapsedSec != null) return formatAutoCaptureElapsed(fixedElapsedSec)
    var elapsedSec by remember(state.startedAtMs) {
        mutableIntStateOf(autoCaptureElapsedSec(state.startedAtMs))
    }
    LaunchedEffect(state.isActive, state.startedAtMs) {
        if (!state.isActive || state.startedAtMs <= 0L) {
            elapsedSec = 0
            return@LaunchedEffect
        }
        while (true) {
            elapsedSec = autoCaptureElapsedSec(state.startedAtMs)
            delay(1_000L)
        }
    }
    return formatAutoCaptureElapsed(elapsedSec)
}
