package dev.dpvr.g5.ui.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dev.dpvr.g5.R
import dev.dpvr.g5.ui.theme.Spacing

/** 録音ポップアップの状態（純粋データ）。 */
internal data class AudioCaptureSheetState(
    val recording: Boolean,
    val elapsedSec: Int,
)

/**
 * 録音専用ポップアップの本体（純粋 UI）。
 * [transferActive] が true のときは開始できないことを示し、[onStartStop] を呼ばせない。
 */
@Composable
internal fun AudioCapturePopupContent(
    state: AudioCaptureSheetState,
    transferActive: Boolean,
    onDismiss: () -> Unit,
    onStartStop: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Spacing.xl, vertical = Spacing.lg),
        verticalArrangement = Arrangement.spacedBy(Spacing.md),
    ) {
        Text(
            text = stringResource(R.string.audio_popup_title),
            style = MaterialTheme.typography.headlineSmall,
        )
        val stateText = when {
            transferActive -> stringResource(R.string.audio_state_transfer)
            state.recording -> stringResource(R.string.audio_state_recording)
            else -> stringResource(R.string.audio_state_stopped)
        }
        val elapsedText = formatAudioPopupElapsed(state.elapsedSec)
        Text(
            text = if (state.recording && !transferActive) {
                stringResource(R.string.audio_popup_status_recording, stateText, elapsedText)
            } else {
                stateText
            },
            style = MaterialTheme.typography.titleMedium,
            color = if (state.recording && !transferActive) {
                MaterialTheme.colorScheme.error
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
        )
        Text(
            text = stringResource(R.string.audio_popup_note),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (transferActive) {
            Text(
                text = stringResource(R.string.audio_popup_transfer_blocked),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(Spacing.sm, Alignment.End),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.close))
            }
            Button(
                onClick = onStartStop,
                enabled = !transferActive,
            ) {
                Text(
                    stringResource(
                        if (state.recording) R.string.auto_capture_stop else R.string.live_start,
                    ),
                )
            }
        }
    }
}

/** 録音経過時間の整形（mm:ss または h:mm:ss）。AutoCaptureNotifier の書式に合わせる。 */
internal fun formatAudioPopupElapsed(elapsedSec: Int): String {
    val safe = elapsedSec.coerceAtLeast(0)
    val h = safe / 3600
    val m = (safe % 3600) / 60
    val s = safe % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
}

/** 録音ボタン長押し用の画面下ポップアップ。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AudioCapturePopup(
    recording: Boolean,
    transferActive: Boolean,
    onDismiss: () -> Unit,
    onStartStop: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        AudioCapturePopupContent(
            state = AudioCaptureSheetState(recording = recording, elapsedSec = 0),
            transferActive = transferActive,
            onDismiss = onDismiss,
            onStartStop = onStartStop,
        )
    }
}