package dev.dpvr.g5.ui.settings

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import androidx.compose.ui.unit.dp
import dev.dpvr.g5.R
import io.github.wettyserial.g5.ble.G5BleTransport
import dev.dpvr.g5.core.SettingsRepository
import dev.dpvr.g5.core.GlassAction
import dev.dpvr.g5.input.InputEvent
import dev.dpvr.g5.ui.theme.Spacing

/**
 * 設定保存用のアプリ寿命スコープ。画面を離れる・回転で `store.edit` がキャンセルされると
 * 保存が消えるため、画面の寿命に縛らない（設定は唯一の正本なので落とさない）。
 */
private val settingsSaveScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

/** 設定を画面の寿命と切り離して保存する。失敗はログだけ残す（保存できなくても画面は落とさない）。 */
internal fun SettingsRepository.persist(label: String, block: suspend SettingsRepository.() -> Unit) {
    settingsSaveScope.launch {
        runCatching { this@persist.block() }
            .onFailure { G5BleTransport.log("SETTINGS save failed ($label): ${it.javaClass.simpleName}") }
    }
}

/** 設定内の小見出し。TalkBack の見出し移動に乗せるため `heading()` を付ける（§3 U12-③）。 */
@Composable
fun SettingsSectionHeader(@StringRes title: Int, modifier: Modifier = Modifier) {
    Text(
        text = stringResource(title),
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
        modifier = modifier
            .padding(start = Spacing.lg, end = Spacing.lg, top = Spacing.xl, bottom = Spacing.sm)
            .semantics { heading() },
    )
}

/** ラベルと値の 1 行（機器情報など）。 */
@Composable
fun SettingsValueItem(@StringRes label: Int, value: String, modifier: Modifier = Modifier) {
    ListItem(
        modifier = modifier,
        headlineContent = { Text(stringResource(label)) },
        trailingContent = {
            Text(
                text = value,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
    )
}

@StringRes
fun actionLabelRes(action: GlassAction): Int = when (action) {
    GlassAction.NONE -> R.string.settings_action_none
    GlassAction.TAKE_PHOTO -> R.string.settings_action_photo
    GlassAction.TOGGLE_VIDEO -> R.string.settings_action_video
    GlassAction.TOGGLE_AUDIO_REC -> R.string.settings_action_audio
    GlassAction.INVOKE_AI -> R.string.settings_action_ai
    GlassAction.TOGGLE_LIVE_VIEW -> R.string.settings_action_live
    GlassAction.TOGGLE_STREAM -> R.string.settings_action_stream
    GlassAction.TOGGLE_LIVE_RECORD -> R.string.settings_action_live_record
}

@Composable
fun actionLabel(action: GlassAction): String = stringResource(actionLabelRes(action))

/** 入力種別の表示名（タップは「タップ2回」、その他のメディアボタンは「再生 2回」のように種別 + 判定）。 */
@Composable
fun inputLabel(event: InputEvent): String {
    if (event.isMediaButton) {
        val prefix = event.id.substringBeforeLast('_')
        val pattern = event.id.substringAfterLast('_')
        if (prefix == "MEDIA_PLAY_PAUSE") {
            val label = when (pattern) {
                "SINGLE" -> R.string.settings_input_tap_single
                "DOUBLE" -> R.string.settings_input_tap_double
                "TRIPLE" -> R.string.settings_input_tap_triple
                else -> R.string.settings_input_tap_long
            }
            return stringResource(label)
        }
        val button = when (prefix) {
            "MEDIA_NEXT" -> R.string.settings_input_next
            "MEDIA_PREVIOUS" -> R.string.settings_input_previous
            else -> R.string.settings_input_headset
        }
        val patternLabel = when (pattern) {
            "SINGLE" -> R.string.settings_input_single
            "DOUBLE" -> R.string.settings_input_double
            "TRIPLE" -> R.string.settings_input_triple
            else -> R.string.settings_input_long
        }
        return stringResource(R.string.settings_input_pattern, stringResource(button), stringResource(patternLabel))
    }
    val label = when (event) {
        InputEvent.GLASS_PHOTO -> R.string.settings_input_notice_photo
        InputEvent.GLASS_AUDIO_REC -> R.string.settings_input_notice_audio
        InputEvent.GLASS_VIDEO -> R.string.settings_input_notice_video
        InputEvent.SWIPE_FORWARD -> R.string.settings_input_swipe_forward
        InputEvent.SWIPE_BACK -> R.string.settings_input_swipe_back
        InputEvent.WEAR_ON -> R.string.settings_input_wear_on
        InputEvent.WEAR_OFF -> R.string.settings_input_wear_off
        InputEvent.WAKE_WORD -> R.string.settings_input_wake_word
        InputEvent.NOD -> R.string.settings_input_nod
        InputEvent.SHAKE -> R.string.settings_input_shake
        else -> R.string.settings_input_unknown
    }
    return stringResource(label)
}

/** 入力の補足行（無ければ null）。実機で確かめた挙動だけを出す。 */
@Composable
fun inputHint(event: InputEvent): String? = when (event) {
    InputEvent.SWIPE_FORWARD, InputEvent.SWIPE_BACK -> stringResource(R.string.settings_input_hint_volume)
    InputEvent.WAKE_WORD -> stringResource(R.string.settings_input_hint_unverified)
    else -> null
}
