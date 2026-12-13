package dev.dpvr.g5.ui.home

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import dev.dpvr.g5.R
import dev.dpvr.g5.ui.theme.Spacing
import kotlin.math.roundToInt

/**
 * スライダーの段数。仕様書のメディア音量は 0〜16 だが、実機（2026-12-12）は 11〜16 を受け付けず
 * 10 で頭打ちになるため、UI は 0〜10 にする（それ以上は動かしても何も起きない）。
 */
internal const val GLASS_VOLUME_MAX = 10

/**
 * ホームの音量行。グラス本体のメディア音量をスライダーで決め、
 * チェックを入れると消音（0）を維持する。消音中はスライダーを触らせない。
 */
@Composable
internal fun VolumeCard(
    media: Int,
    muted: Boolean,
    connected: Boolean,
    onMediaChange: (Int) -> Unit,
    onMutedChange: (Boolean) -> Unit,
) {
    val shown = media.coerceIn(0, GLASS_VOLUME_MAX)
    // ドラッグ中はローカル値で追い、指を離したときだけ 1 回送る（BLE とデータ保存の連射を避ける）
    var dragValue by remember { mutableStateOf<Int?>(null) }
    // 切断・消音でドラッグ値が残らないようリセットする
    LaunchedEffect(connected, muted) { dragValue = null }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Spacing.xl)
            .heightIn(min = 56.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(R.string.volume_title),
            style = MaterialTheme.typography.bodyLarge,
        )
        Slider(
            value = (dragValue ?: shown).toFloat(),
            onValueChange = { dragValue = it.roundToInt() },
            onValueChangeFinished = {
                dragValue?.let { onMediaChange(it) }
                dragValue = null
            },
            valueRange = 0f..GLASS_VOLUME_MAX.toFloat(),
            steps = GLASS_VOLUME_MAX - 1,
            enabled = connected && !muted,
            modifier = Modifier
                .weight(1f)
                .padding(horizontal = Spacing.sm),
        )
        Text(
            // 消音中は 0（「消音」はチェックの文言と重なるので出さない）
            text = if (muted) "0" else (dragValue ?: shown).toString(),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(
            modifier = Modifier
                .toggleable(
                    value = muted,
                    enabled = connected,
                    role = Role.Checkbox,
                    onValueChange = onMutedChange,
                )
                .padding(start = Spacing.xs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Checkbox(checked = muted, onCheckedChange = null, enabled = connected)
            Text(
                text = stringResource(R.string.volume_mute),
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}
