package dev.dpvr.g5.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.dpvr.g5.R
import dev.dpvr.g5.core.GlassAction
import dev.dpvr.g5.core.SettingsRepository
import dev.dpvr.g5.core.Settings
import dev.dpvr.g5.input.InputEvent
import dev.dpvr.g5.input.effectiveAction
import dev.dpvr.g5.input.syncInputMapping
import dev.dpvr.g5.ui.theme.Spacing

private data class InputGroup(val title: Int, val events: List<InputEvent>)

/**
 * 実機プローブ（SPEC §6/§8）で到達した入力だけを出す。
 * メディアボタン・頷き・首振りは到達しないので画面から外す（enum と保存キーは残す）。
 */
private val GROUPS = listOf(
    InputGroup(
        R.string.settings_input_group_notice,
        listOf(InputEvent.GLASS_PHOTO, InputEvent.GLASS_AUDIO_REC, InputEvent.GLASS_VIDEO),
    ),
    InputGroup(
        R.string.settings_input_group_touch,
        listOf(InputEvent.SWIPE_FORWARD, InputEvent.SWIPE_BACK),
    ),    InputGroup(
        R.string.settings_input_group_wear,
        listOf(InputEvent.WEAR_ON, InputEvent.WEAR_OFF),
    ),
    InputGroup(R.string.settings_input_group_voice, listOf(InputEvent.WAKE_WORD)),
)

/** タップ割当 ON のときだけ出すタップ入力（キーは MediaKeyMap が MEDIA_PLAY_PAUSE_* に寄せる）。 */
private val TAP_EVENTS = listOf(
    InputEvent.MEDIA_PLAY_PAUSE_SINGLE,
    InputEvent.MEDIA_PLAY_PAUSE_DOUBLE,
    InputEvent.MEDIA_PLAY_PAUSE_TRIPLE,
    InputEvent.MEDIA_PLAY_PAUSE_LONG,
)

private val ACTIONS = listOf(
    GlassAction.NONE,
    GlassAction.TAKE_PHOTO,
    GlassAction.TOGGLE_VIDEO,
    GlassAction.TOGGLE_AUDIO_REC,
    GlassAction.INVOKE_AI,
    GlassAction.TOGGLE_LIVE_VIEW,
    GlassAction.TOGGLE_STREAM,
    GlassAction.TOGGLE_LIVE_RECORD,
)

/** 操作割当: 入力種別ごとの動作選択と入力テストへの入口。 */
@Composable
fun ActionSettingsScreen(onInputTest: () -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val repository = remember { SettingsRepository.get(context) }
    val settings by repository.settings.collectAsStateWithLifecycle()
    // 回転でダイアログが消えないよう、選択中の入力は id で保存する
    var editingId by rememberSaveable { mutableStateOf<String?>(null) }
    val editing = editingId?.let { InputEvent.of(it) }

    ActionSettingsContent(
        settings = settings,
        onInputTest = onInputTest,
        onTapCapture = { on -> repository.persist("tapCapture") { setTapCapture(on) } },
        onEdit = { event -> editingId = event.id },
        modifier = modifier,
        showInputTest = settings.advancedEnabled,
    )

    editing?.let { event ->
        ActionDialog(
            event = event,
            current = effectiveAction(event, settings.actionMap),
            onDismiss = { editingId = null },
            onSelect = { action ->
                editingId = null
                repository.persist("action") { setAction(event.id, action) }
                // 常駐サービスが動いていなくても実行側（InputMapping）へ即時反映する
                syncInputMapping(settings.actionMap + (event.id to action))
            },
        )
    }
}

/** 状態を受け取る操作割当本体（スクリーンショット用）。 */
@Composable
internal fun ActionSettingsContent(
    settings: Settings,
    onInputTest: () -> Unit,
    onTapCapture: (Boolean) -> Unit,
    onEdit: (InputEvent) -> Unit,
    modifier: Modifier = Modifier,
    showInputTest: Boolean = false,
) {
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = Spacing.xl),
    ) {
        GROUPS.forEach { group ->
            item { SettingsSectionHeader(group.title) }
            if (group.title == R.string.settings_input_group_touch) {
                item {
                    ListItem(
                        headlineContent = { Text(stringResource(R.string.settings_input_tap_capture)) },
                        supportingContent = { Text(stringResource(R.string.settings_input_tap_conflict)) },
                        trailingContent = {
                            // 行全体で切り替える（スイッチと行で別々のセマンティクスにしない）
                            Switch(checked = settings.tapCapture, onCheckedChange = null)
                        },
                        modifier = Modifier.toggleable(
                            value = settings.tapCapture,
                            role = Role.Switch,
                            onValueChange = onTapCapture,
                        ),
                    )
                    HorizontalDivider()
                }
            }
            val events = if (group.title == R.string.settings_input_group_touch && settings.tapCapture) {
                TAP_EVENTS + group.events
            } else {
                group.events
            }
            items(events, key = { it.id }) { event ->
                ListItem(
                    headlineContent = { Text(inputLabel(event)) },
                    supportingContent = inputHint(event)?.let { hint -> { Text(hint) } },
                    trailingContent = {
                        Text(
                            text = actionLabel(effectiveAction(event, settings.actionMap)),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    },
                    modifier = Modifier.clickable { onEdit(event) },
                )
                HorizontalDivider()
            }
        }
        if (showInputTest) {
            item {
                ListItem(
                    headlineContent = { Text(stringResource(R.string.settings_input_test)) },
                    trailingContent = {
                        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null)
                    },
                    modifier = Modifier.clickable(onClick = onInputTest),
                )
                HorizontalDivider()
            }
        }
    }
}

@Composable
private fun ActionDialog(
    event: InputEvent,
    current: GlassAction,
    onDismiss: () -> Unit,
    onSelect: (GlassAction) -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(inputLabel(event)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                ACTIONS.forEach { action ->
                    // §3 U12-②: 選択行は 48dp 以上を明示する。
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .selectable(
                                selected = action == current,
                                role = Role.RadioButton,
                                onClick = { onSelect(action) },
                            )
                            .padding(vertical = Spacing.sm),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = action == current, onClick = null)
                        Spacer(Modifier.width(Spacing.sm))
                        Text(actionLabel(action))
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}
