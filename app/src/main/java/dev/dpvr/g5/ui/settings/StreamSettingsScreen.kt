package dev.dpvr.g5.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.outlined.Cast
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.dpvr.g5.R
import dev.dpvr.g5.core.SettingsRepository
import dev.dpvr.g5.core.StreamProfile
import dev.dpvr.g5.core.StreamProtocol
import dev.dpvr.g5.ui.LocalAppFab
import dev.dpvr.g5.ui.LocalSnackbarHostState
import kotlinx.coroutines.launch
import dev.dpvr.g5.ui.theme.Spacing

/** 編集中でない状態（[rememberSaveable] に載せられるよう index だけで持つ）。 */
private const val NO_EDITOR = -1

/** 配信先: プロファイル一覧と追加・編集・削除。 */
@Composable
fun StreamSettingsScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val repository = remember { SettingsRepository.get(context) }
    val settings by repository.settings.collectAsStateWithLifecycle()
    val profiles = settings.streamProfiles
    val scope = rememberCoroutineScope()
    val snackbar = LocalSnackbarHostState.current
    val savedMessage = stringResource(R.string.settings_saved)
    val deletedMessage = stringResource(R.string.delete_done)
    val fab = LocalAppFab.current
    // 回転・戻るで入力が消えないよう、編集中の位置だけを保存する
    var editorOpen by rememberSaveable { mutableStateOf(false) }
    var editorIndex by rememberSaveable { mutableIntStateOf(NO_EDITOR) }
    var deleting by rememberSaveable { mutableIntStateOf(NO_EDITOR) }

    fun openEditor(index: Int) {
        editorIndex = index
        editorOpen = true
    }

    StreamSettingsContent(
        profiles = profiles,
        onAdd = { openEditor(NO_EDITOR) },
        onEdit = { index -> openEditor(index) },
        modifier = modifier,
        showFab = false,
    )
    // FAB は AppScaffold のスロットへ置く（Snackbar に隠れない）
    DisposableEffect(Unit) {
        fab.value = {
            ExtendedFloatingActionButton(
                onClick = { openEditor(NO_EDITOR) },
                icon = { Icon(Icons.Filled.Add, contentDescription = null) },
                text = { Text(stringResource(R.string.settings_add)) },
            )
        }
        onDispose { fab.value = null }
    }

    if (editorOpen) {
        StreamEditDialog(
            initial = profiles.getOrNull(editorIndex),
            // 同名は 2 件目以降が選べなくなるので弾く（自分自身は除く）
            nameTaken = { name ->
                profiles.withIndex().any { (i, p) ->
                    i != editorIndex && p.name.trim().equals(name.trim(), ignoreCase = true)
                }
            },
            onDismiss = { editorOpen = false },
            onSave = { profile ->
                // 保存は最新値を読み直して組み立てる（古い一覧で上書きしない）
                val updated = repository.settings.value.streamProfiles.toMutableList()
                if (editorIndex !in updated.indices) {
                    updated.add(profile)
                } else {
                    updated[editorIndex] = profile
                }
                editorOpen = false
                repository.persist("streams") { setStreamProfiles(updated) }
                scope.launch { snackbar.showSnackbar(savedMessage) }
            },
            onDelete = {
                deleting = editorIndex
                editorOpen = false
            },
        )
    }

    if (deleting != NO_EDITOR) {
        val index = deleting
        val name = profiles.getOrNull(index)?.name.orEmpty()
        AlertDialog(
            onDismissRequest = { deleting = NO_EDITOR },
            title = { Text(stringResource(R.string.delete)) },
            text = { Text(stringResource(R.string.settings_stream_delete_message, name)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        val indexToDelete = index
                        deleting = NO_EDITOR
                        val updated = repository.settings.value.streamProfiles.toMutableList()
                        if (indexToDelete in updated.indices) updated.removeAt(indexToDelete)
                        repository.persist("streams") { setStreamProfiles(updated) }
                        scope.launch { snackbar.showSnackbar(deletedMessage) }
                    },
                ) { Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { deleting = NO_EDITOR }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
}

@Composable
private fun StreamEditDialog(
    initial: StreamProfile?,
    nameTaken: (String) -> Boolean,
    onDismiss: () -> Unit,
    onSave: (StreamProfile) -> Unit,
    onDelete: () -> Unit,
) {
    var name by rememberSaveable { mutableStateOf(initial?.name.orEmpty()) }
    var protocol by rememberSaveable { mutableStateOf(initial?.protocol ?: StreamProtocol.RTMP) }
    var url by rememberSaveable { mutableStateOf(initial?.url.orEmpty()) }
    var key by rememberSaveable { mutableStateOf(initial?.key.orEmpty()) }
    var keyVisible by rememberSaveable { mutableStateOf(false) }
    val duplicate = name.isNotBlank() && nameTaken(name)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.settings_stream_title)) },
        text = {
            Column(
                modifier = Modifier
                    .verticalScroll(rememberScrollState())
                    .widthIn(max = 480.dp),
                verticalArrangement = Arrangement.spacedBy(Spacing.md),
            ) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(stringResource(R.string.settings_stream_name)) },
                    singleLine = true,
                    isError = duplicate,
                    supportingText = if (duplicate) {
                        { Text(stringResource(R.string.settings_stream_name_duplicate)) }
                    } else {
                        null
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    text = stringResource(R.string.settings_stream_protocol),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                    StreamProtocol.entries.forEachIndexed { index, entry ->
                        SegmentedButton(
                            selected = protocol == entry,
                            onClick = { protocol = entry },
                            shape = SegmentedButtonDefaults.itemShape(index, StreamProtocol.entries.size),
                            label = { Text(protocolLabel(entry)) },
                        )
                    }
                }
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it },
                    label = { Text(stringResource(R.string.settings_stream_url)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = key,
                    onValueChange = { key = it },
                    label = { Text(stringResource(R.string.settings_stream_key)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    visualTransformation = if (keyVisible) {
                        VisualTransformation.None
                    } else {
                        PasswordVisualTransformation()
                    },
                    trailingIcon = {
                        // §3 U12-①: 表示切替に読み上げ用の説明を付ける。
                        IconButton(onClick = { keyVisible = !keyVisible }) {
                            Icon(
                                imageVector = if (keyVisible) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                                contentDescription = stringResource(
                                    if (keyVisible) R.string.password_hide else R.string.password_show,
                                ),
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onSave(StreamProfile(name.trim(), protocol, url.trim(), key.trim())) },
                enabled = name.isNotBlank() && url.isNotBlank() && !duplicate,
            ) { Text(stringResource(R.string.settings_save)) }
        },
        dismissButton = {
            Row {
                if (initial != null) {
                    TextButton(onClick = onDelete) {
                        Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error)
                    }
                }
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
            }
        },
    )
}

@Composable
private fun protocolLabel(protocol: StreamProtocol): String = stringResource(
    when (protocol) {
        StreamProtocol.RTMP -> R.string.settings_protocol_rtmp
        StreamProtocol.RTSP -> R.string.settings_protocol_rtsp
        StreamProtocol.SRT -> R.string.settings_protocol_srt
    },
)

/** 状態を受け取る配信先一覧（スクリーンショット用）。編集・削除のダイアログは状態側に残す。 */
@Composable
internal fun StreamSettingsContent(
    profiles: List<StreamProfile>,
    onAdd: () -> Unit,
    onEdit: (Int) -> Unit,
    modifier: Modifier = Modifier,
    showFab: Boolean = true,
) {
    Box(modifier.fillMaxSize()) {
        if (profiles.isEmpty()) {
            // §3 U11-④: 空状態は中央ビューにする。
            Column(
                modifier = Modifier.fillMaxSize().padding(bottom = Spacing.fabClearance),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Icon(
                    imageVector = Icons.Outlined.Cast,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(48.dp),
                )
                Spacer(Modifier.height(Spacing.sm))
                Text(
                    text = stringResource(R.string.settings_stream_empty),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = Spacing.fabClearance),
            ) {
                itemsIndexed(profiles, key = { index, profile -> "${index}:${profile.name}" }) { index, profile ->
                    ListItem(
                        headlineContent = { Text(profile.name) },
                        supportingContent = { Text(profile.url) },
                        trailingContent = {
                            Text(
                                text = protocolLabel(profile.protocol),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        },
                        modifier = Modifier.clickable { onEdit(index) },
                    )
                    HorizontalDivider()
                }
            }
        }
        // showFab=false のときは AppScaffold の FAB スロットへ出す（Snackbar と重ならない）
        if (showFab) {
            ExtendedFloatingActionButton(
                onClick = onAdd,
                icon = { Icon(Icons.Filled.Add, contentDescription = null) },
                text = { Text(stringResource(R.string.settings_add)) },
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(Spacing.lg),
            )
        }
    }
}
