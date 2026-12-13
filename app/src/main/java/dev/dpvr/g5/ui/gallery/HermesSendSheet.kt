package dev.dpvr.g5.ui.gallery

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuAnchorType
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.dpvr.g5.R
import dev.dpvr.g5.ai.AiRuntime
import dev.dpvr.g5.ai.BatchSendOutcome
import dev.dpvr.g5.ai.BatchSendProgress
import dev.dpvr.g5.ai.HermesAuthMode
import dev.dpvr.g5.ai.HermesBatchSend
import dev.dpvr.g5.ai.HermesClient
import dev.dpvr.g5.ai.HermesConfig
import dev.dpvr.g5.ai.HermesProfile
import dev.dpvr.g5.ai.HermesResult
import dev.dpvr.g5.core.AuthMode
import dev.dpvr.g5.core.SettingsRepository
import dev.dpvr.g5.ui.theme.Spacing
import dev.dpvr.g5.wifi.LocalMedia
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * ギャラリー複数選択から Hermes へ一括送信するシート。
 * プロファイル選択・定型チップ付き指示文・件数/サイズ・100MB 超過除外・進捗と取消を持つ。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HermesSendSheet(
    selected: List<LocalMedia>,
    onDismiss: () -> Unit,
    onSent: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val repository = remember { SettingsRepository.get(context) }
    val settings by repository.settings.collectAsStateWithLifecycle()

    val partition = remember(selected) {
        HermesBatchSend.partitionBySizeLimit(selected, sizeOf = { it.size })
    }
    val totalBytes = remember(partition) {
        partition.sendable.sumOf { it.size.coerceAtLeast(0L) }
    }

    var selectedProfile by remember { mutableStateOf(settings.hermesProfile) }
    var profileInitialized by remember { mutableStateOf(false) }
    var profiles by remember { mutableStateOf<List<HermesProfile>>(emptyList()) }
    var profileMenuOpen by remember { mutableStateOf(false) }
    var profileLoadFailed by remember { mutableStateOf(false) }
    var instruction by remember { mutableStateOf("") }
    var sending by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf<BatchSendProgress?>(null) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var sendJob by remember { mutableStateOf<Job?>(null) }

    // 設定の初回読み込みに追従して既定プロファイルを反映する
    LaunchedEffect(settings.hermesProfile) {
        if (!profileInitialized) {
            selectedProfile = settings.hermesProfile
            if (settings.hermesBaseUrl.isNotBlank()) profileInitialized = true
        }
    }

    val baseConfig = remember(settings.hermesBaseUrl, settings.hermesToken, settings.authMode, settings.hermesProfile) {
        HermesConfig(
            baseUrl = settings.hermesBaseUrl.trim(),
            token = settings.hermesToken.trim(),
            authMode = if (settings.authMode == AuthMode.BEARER) {
                HermesAuthMode.BEARER
            } else {
                HermesAuthMode.SESSION_TOKEN
            },
            profile = settings.hermesProfile.ifBlank { null },
        )
    }

    // シート表示時にプロファイル一覧を取得する
    LaunchedEffect(baseConfig) {
        if (baseConfig.baseUrl.isBlank()) return@LaunchedEffect
        profileLoadFailed = false
        when (val result = HermesClient(baseConfig).listProfiles()) {
            is HermesResult.Ok -> profiles = result.value
            is HermesResult.Err -> profileLoadFailed = true
        }
    }

    // シート破棄時に送信中ジョブを止める
    DisposableEffect(Unit) {
        onDispose { sendJob?.cancel() }
    }

    val presets = listOf(
        stringResource(R.string.hermes_send_preset_merge_video),
        stringResource(R.string.hermes_send_preset_summarize),
        stringResource(R.string.hermes_send_preset_diary),
    )

    ModalBottomSheet(
        onDismissRequest = { if (!sending) onDismiss() },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Spacing.lg),
            verticalArrangement = Arrangement.spacedBy(Spacing.md),
        ) {
            Text(
                text = stringResource(R.string.hermes_send_title),
                style = MaterialTheme.typography.titleLarge,
            )

            // 件数と合計サイズ（100MB 超過ファイルは除外して案内）
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                Text(
                    text = if (partition.sendable.isEmpty()) {
                        stringResource(R.string.hermes_send_no_files)
                    } else {
                        stringResource(
                            R.string.hermes_send_summary,
                            partition.sendable.size,
                            HermesBatchSend.formatByteSize(totalBytes),
                        )
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (partition.oversized.isNotEmpty()) {
                    val names = partition.oversized.joinToString("、") { it.file.name }
                    Text(
                        text = stringResource(R.string.hermes_send_oversized, partition.oversized.size, names),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }

            // プロファイル選択
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                ExposedDropdownMenuBox(
                    expanded = profileMenuOpen && !sending,
                    onExpandedChange = { if (!sending) profileMenuOpen = it },
                ) {
                    val selectedLabel = profiles
                        .firstOrNull { it.name == selectedProfile }
                        ?.let { it.displayName.ifBlank { it.name } }
                        ?: selectedProfile.ifBlank { stringResource(R.string.settings_ai_profile_default) }
                    OutlinedTextField(
                        value = selectedLabel,
                        onValueChange = {},
                        readOnly = true,
                        enabled = !sending,
                        label = { Text(stringResource(R.string.settings_ai_profile)) },
                        trailingIcon = {
                            ExposedDropdownMenuDefaults.TrailingIcon(expanded = profileMenuOpen && !sending)
                        },
                        modifier = Modifier
                            .menuAnchor(MenuAnchorType.PrimaryNotEditable)
                            .fillMaxWidth(),
                    )
                    ExposedDropdownMenu(
                        expanded = profileMenuOpen && !sending,
                        onDismissRequest = { profileMenuOpen = false },
                    ) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.settings_ai_profile_default)) },
                            onClick = {
                                selectedProfile = ""
                                profileMenuOpen = false
                            },
                        )
                        profiles.forEach { profile ->
                            DropdownMenuItem(
                                text = { Text(profile.displayName.ifBlank { profile.name }) },
                                onClick = {
                                    selectedProfile = profile.name
                                    profileMenuOpen = false
                                },
                            )
                        }
                    }
                }
                if (profileLoadFailed) {
                    Text(
                        text = stringResource(R.string.hermes_send_profile_load_failed),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // 定型チップ
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
            ) {
                presets.forEach { preset ->
                    AssistChip(
                        onClick = { instruction = preset },
                        enabled = !sending,
                        label = { Text(preset) },
                    )
                }
            }

            // 指示文入力
            OutlinedTextField(
                value = instruction,
                onValueChange = { instruction = it },
                enabled = !sending,
                label = { Text(stringResource(R.string.hermes_send_instruction)) },
                minLines = 2,
                maxLines = 4,
                modifier = Modifier.fillMaxWidth(),
            )

            // 進捗表示
            if (sending) {
                Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                    val current = progress
                    if (current is BatchSendProgress.Uploading && current.total > 1) {
                        val fraction = ((current.index - 1).toFloat() / current.total).coerceIn(0f, 1f)
                        LinearProgressIndicator(
                            progress = { fraction },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                    val statusText = when (current) {
                        is BatchSendProgress.Uploading -> stringResource(
                            R.string.hermes_send_progress,
                            current.index,
                            current.total,
                            current.fileName,
                        )
                        BatchSendProgress.Submitting -> stringResource(R.string.hermes_send_submitting)
                        BatchSendProgress.Preparing, null -> stringResource(R.string.hermes_send_preparing)
                    }
                    Text(
                        text = statusText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            // 失敗理由
            errorMessage?.let { message ->
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            // 取消・送信ボタン
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(Spacing.sm, Alignment.End),
            ) {
                TextButton(
                    onClick = {
                        if (sending) {
                            sendJob?.cancel()
                            sendJob = null
                            sending = false
                            progress = null
                        } else {
                            onDismiss()
                        }
                    },
                ) {
                    Text(stringResource(R.string.cancel))
                }
                Button(
                    enabled = !sending && partition.sendable.isNotEmpty() && instruction.isNotBlank(),
                    onClick = {
                        errorMessage = null
                        sending = true
                        progress = BatchSendProgress.Preparing
                        sendJob = scope.launch {
                            try {
                                val outcome = AiRuntime.sendMediaBatch(
                                    context = context,
                                    config = baseConfig,
                                    files = partition.sendable,
                                    instruction = instruction,
                                    profile = selectedProfile.ifBlank { null },
                                    onProgress = { progress = it },
                                )
                                when (outcome) {
                                    is BatchSendOutcome.Success -> {
                                        sending = false
                                        progress = null
                                        sendJob = null
                                        onSent()
                                    }
                                    is BatchSendOutcome.Failure -> {
                                        errorMessage = if (outcome.fileName != null) {
                                            context.getString(
                                                R.string.hermes_send_failed_file,
                                                outcome.fileName,
                                                outcome.reason,
                                            )
                                        } else {
                                            outcome.reason
                                        }
                                        sending = false
                                        progress = null
                                        sendJob = null
                                    }
                                }
                            } catch (e: CancellationException) {
                                sending = false
                                progress = null
                                sendJob = null
                                throw e
                            }
                        }
                    },
                ) {
                    Text(stringResource(R.string.ai_action_send))
                }
            }
            Spacer(Modifier.height(Spacing.xl))
        }
    }
}
