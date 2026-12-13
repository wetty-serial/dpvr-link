package dev.dpvr.g5.ui.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.VolumeOff
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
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
import kotlin.math.roundToInt
import androidx.compose.ui.semantics.Role
import dev.dpvr.g5.R
import dev.dpvr.g5.ui.theme.SlateCard
import dev.dpvr.g5.ui.theme.Spacing

/**
 * スライダーの段数。仕様書のメディア音量は 0〜16 だが、実機（2026-12-12）は 11〜16 を受け付けず
 * 10 で頭打ちになるため、UI は 0〜10 にする（それ以上は動かしても何も起きない）。
 */
internal const val GLASS_VOLUME_MAX = 10

/**
 * ホームの音量カード。グラス本体のメディア音量をスライダーで決め、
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
    SlateCard(modifier = Modifier.fillMaxWidth()) {
        val shown = media.coerceIn(0, GLASS_VOLUME_MAX)
        // ドラッグ中はローカル値で追い、指を離したときだけ 1 回送る（BLE とデータ保存の連射を避ける）
        var dragValue by remember { mutableStateOf<Int?>(null) }
        // 切断・消音でドラッグ値が残らないようリセットする
        LaunchedEffect(connected, muted) { dragValue = null }
        Column(modifier = Modifier.padding(Spacing.md), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = if (muted) Icons.Filled.VolumeOff else Icons.Filled.VolumeUp,
                    contentDescription = null,
                    tint = if (muted) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.secondary,
                    modifier = Modifier.padding(horizontal = Spacing.xs),
                )
                Text(
                    text = stringResource(R.string.volume_title),
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = if (muted) stringResource(R.string.volume_muted_value) else (dragValue ?: shown).toString(),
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
                        .padding(start = Spacing.sm),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
                ) {
                    Checkbox(checked = muted, onCheckedChange = null, enabled = connected)
                    Text(
                        text = stringResource(R.string.volume_mute),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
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
                colors = SliderDefaults.colors(
                    thumbColor = MaterialTheme.colorScheme.secondary,
                    activeTrackColor = MaterialTheme.colorScheme.secondary,
                    inactiveTrackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                ),
            )
        }
    }
}
