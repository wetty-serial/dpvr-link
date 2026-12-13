package dev.dpvr.g5.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuAnchorType
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.dpvr.g5.R
import dev.dpvr.g5.ai.HermesAuthMode
import dev.dpvr.g5.ai.HermesClient
import dev.dpvr.g5.ai.HermesConfig
import dev.dpvr.g5.ai.HermesProfile
import dev.dpvr.g5.core.AiMode
import dev.dpvr.g5.core.AuthMode
import dev.dpvr.g5.core.SettingsRepository
import dev.dpvr.g5.ui.LocalSnackbarHostState
import kotlinx.coroutines.launch
import dev.dpvr.g5.ui.theme.Spacing

internal data class TestOutcome(
    val ok: Boolean,
    val reason: String?,
    val live: Boolean?,
    val liveReason: String?,
)

/** AI 設定の表示状態。スクリーンショットと Preview のために Composable から状態を切り離す。 */
internal data class AiSettingsUiState(
    val url: String = "",
    val token: String = "",
    val tokenVisible: Boolean = false,
    val authMode: AuthMode = AuthMode.SESSION_TOKEN,
    val profile: String = "",
    val profiles: List<HermesProfile> = emptyList(),
    val profileMenuOpen: Boolean = false,
    val aiMode: AiMode = AiMode.CHAINED,
    val testing: Boolean = false,
    val outcome: TestOutcome? = null,
    val dirty: Boolean = false,
    val geminiApiKey: String = "",
    val geminiApiKeyVisible: Boolean = false,
    val geminiImageModel: String = SettingsRepository.DEFAULT_GEMINI_IMAGE_MODEL,
    val geminiDirty: Boolean = false,
)

/** AI 設定の操作。 */
internal data class AiSettingsActions(
    val onUrlChange: (String) -> Unit = {},
    val onTokenChange: (String) -> Unit = {},
    val onToggleTokenVisible: () -> Unit = {},
    val onAuthMode: (AuthMode) -> Unit = {},
    val onSave: () -> Unit = {},
    val onTest: () -> Unit = {},
    val onProfileMenu: (Boolean) -> Unit = {},
    val onProfile: (String) -> Unit = {},
    val onAiMode: (AiMode) -> Unit = {},
    val onGeminiApiKeyChange: (String) -> Unit = {},
    val onToggleGeminiApiKeyVisible: () -> Unit = {},
    val onGeminiImageModelChange: (String) -> Unit = {},
    val onSaveGemini: () -> Unit = {},
)

/** AI: Hermes 接続先・トークン・認証方式・プロファイル・音声モード・接続テスト。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AiSettingsScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val repository = remember { SettingsRepository.get(context) }
    val settings by repository.settings.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val snackbar = LocalSnackbarHostState.current
    val savedMessage = stringResource(R.string.settings_saved)
    val urlMissing = stringResource(R.string.settings_ai_url_missing)

    var url by rememberSaveable(settings.hermesBaseUrl) { mutableStateOf(settings.hermesBaseUrl) }
    var token by rememberSaveable(settings.hermesToken) { mutableStateOf(settings.hermesToken) }
    var tokenVisible by remember { mutableStateOf(false) }
    var profiles by remember { mutableStateOf(emptyList<HermesProfile>()) }
    var profileMenu by remember { mutableStateOf(false) }
    var testing by remember { mutableStateOf(false) }
    var outcome by remember { mutableStateOf<TestOutcome?>(null) }
    var geminiApiKey by rememberSaveable(settings.geminiApiKey) { mutableStateOf(settings.geminiApiKey) }
    var geminiApiKeyVisible by remember { mutableStateOf(false) }
    var geminiImageModel by rememberSaveable(settings.geminiImageModel) { mutableStateOf(settings.geminiImageModel) }
    // §3 U11-③: 未保存の変更があるかを出して保存ボタンの格を変える。
    val dirty = url.trim() != settings.hermesBaseUrl || token.trim() != settings.hermesToken
    val geminiDirty = geminiApiKey.trim() != settings.geminiApiKey ||
        geminiImageModel.trim().ifEmpty { SettingsRepository.DEFAULT_GEMINI_IMAGE_MODEL } != settings.geminiImageModel

    val runTest: () -> Unit = runTest@{
        if (testing) return@runTest
        if (url.isBlank()) {
            outcome = TestOutcome(ok = false, reason = urlMissing, live = null, liveReason = null)
            return@runTest
        }
        testing = true
        outcome = null
        val config = HermesConfig(
            baseUrl = url.trim(),
            // 全角・改行の混入は trim で落とし、それでも駄目なら PROTOCOL として返る（P0-02）。
            token = token.trim(),
            authMode = if (settings.authMode == AuthMode.BEARER) {
                HermesAuthMode.BEARER
            } else {
                HermesAuthMode.SESSION_TOKEN
            },
            profile = settings.hermesProfile.ifBlank { null },
        )
        scope.launch {
            // 例外・キャンセルでもボタンを無効のまま残さない（P0-02）。
            try {
                val client = HermesClient(config)
                val profilesResult = client.testConnection()
                val statusResult = if (profilesResult.isOk) client.voiceLiveStatus() else null
                profiles = profilesResult.valueOrNull().orEmpty()
                outcome = if (profilesResult.errorOrNull() != null) {
                    TestOutcome(
                        ok = false,
                        reason = profilesResult.errorOrNull()?.message,
                        live = null,
                        liveReason = null,
                    )
                } else {
                    val status = statusResult?.valueOrNull()
                    TestOutcome(
                        ok = true,
                        reason = null,
                        live = status?.available,
                        liveReason = status?.reason ?: statusResult?.errorOrNull()?.message,
                    )
                }
            } finally {
                testing = false
            }
        }
    }

    AiSettingsContent(
        state = AiSettingsUiState(
            url = url,
            token = token,
            tokenVisible = tokenVisible,
            authMode = settings.authMode,
            profile = settings.hermesProfile,
            profiles = profiles,
            profileMenuOpen = profileMenu,
            aiMode = settings.aiMode,
            testing = testing,
            outcome = outcome,
            dirty = dirty,
            geminiApiKey = geminiApiKey,
            geminiApiKeyVisible = geminiApiKeyVisible,
            geminiImageModel = geminiImageModel,
            geminiDirty = geminiDirty,
        ),
        actions = AiSettingsActions(
            onUrlChange = { url = it },
            onTokenChange = { token = it },
            onToggleTokenVisible = { tokenVisible = !tokenVisible },
            onAuthMode = { mode -> scope.launch { repository.setAuthMode(mode) } },
            onSave = {
                scope.launch {
                    repository.setHermesBaseUrl(url.trim())
                    repository.setHermesToken(token.trim())
                    snackbar.showSnackbar(savedMessage)
                }
            },
            onTest = runTest,
            onProfileMenu = { profileMenu = it },
            onProfile = { name -> profileMenu = false; scope.launch { repository.setHermesProfile(name) } },
            onAiMode = { mode -> scope.launch { repository.setAiMode(mode) } },
            onGeminiApiKeyChange = { geminiApiKey = it },
            onToggleGeminiApiKeyVisible = { geminiApiKeyVisible = !geminiApiKeyVisible },
            onGeminiImageModelChange = { geminiImageModel = it },
            onSaveGemini = {
                scope.launch {
                    repository.setGeminiApiKey(geminiApiKey.trim())
                    repository.setGeminiImageModel(geminiImageModel.trim())
                    snackbar.showSnackbar(savedMessage)
                }
            },
        ),
        modifier = modifier,
    )
}

/** 状態を受け取る AI 設定本体（スクリーンショット用）。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AiSettingsContent(
    state: AiSettingsUiState,
    actions: AiSettingsActions,
    modifier: Modifier = Modifier,
) {
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = Spacing.xl),
    ) {
        item {
            OutlinedTextField(
                value = state.url,
                onValueChange = actions.onUrlChange,
                label = { Text(stringResource(R.string.settings_ai_url)) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = Spacing.lg, end = Spacing.lg, top = Spacing.sm, bottom = Spacing.xs),
            )
        }
        item {
            OutlinedTextField(
                value = state.token,
                onValueChange = actions.onTokenChange,
                label = { Text(stringResource(R.string.settings_ai_token)) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                visualTransformation = if (state.tokenVisible) {
                    VisualTransformation.None
                } else {
                    PasswordVisualTransformation()
                },
                trailingIcon = {
                    // §3 U12-①: 表示切替に読み上げ用の説明を付ける。
                    IconButton(onClick = actions.onToggleTokenVisible) {
                        Icon(
                            imageVector = if (state.tokenVisible) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                            contentDescription = stringResource(
                                if (state.tokenVisible) R.string.password_hide else R.string.password_show,
                            ),
                        )
                    }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = Spacing.lg, end = Spacing.lg, bottom = Spacing.sm),
            )
        }
        item {
            // 見出しは上 24・下 8（余白の規則）
            Column(modifier = Modifier.padding(start = Spacing.lg, end = Spacing.lg, top = Spacing.xl)) {
                Text(
                    text = stringResource(R.string.settings_ai_auth),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = Spacing.sm),
                )
                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                    SegmentedButton(
                        selected = state.authMode == AuthMode.SESSION_TOKEN,
                        onClick = { actions.onAuthMode(AuthMode.SESSION_TOKEN) },
                        shape = SegmentedButtonDefaults.itemShape(0, 2),
                        label = { Text(stringResource(R.string.settings_ai_auth_session)) },
                    )
                    SegmentedButton(
                        selected = state.authMode == AuthMode.BEARER,
                        onClick = { actions.onAuthMode(AuthMode.BEARER) },
                        shape = SegmentedButtonDefaults.itemShape(1, 2),
                        label = { Text(stringResource(R.string.settings_ai_auth_bearer)) },
                    )
                }
            }
        }
        item {
            // §3 U11-③: 保存と接続テストを 1 行に並べる。未保存変更がある間は `保存` を強調する。
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = Spacing.lg, end = Spacing.lg, top = Spacing.lg),
                horizontalArrangement = Arrangement.spacedBy(Spacing.md),
            ) {
                if (state.dirty) {
                    Button(onClick = actions.onSave, enabled = !state.testing) {
                        Text(stringResource(R.string.settings_save))
                    }
                } else {
                    FilledTonalButton(onClick = actions.onSave, enabled = !state.testing) {
                        Text(stringResource(R.string.settings_save))
                    }
                }
                OutlinedButton(onClick = actions.onTest, enabled = !state.testing) {
                    Text(
                        stringResource(
                            if (state.testing) R.string.settings_ai_testing else R.string.settings_ai_test,
                        )
                    )
                }
            }
        }
        item { HorizontalDivider(modifier = Modifier.padding(vertical = Spacing.sm)) }
        item {
            ExposedDropdownMenuBox(
                expanded = state.profileMenuOpen,
                onExpandedChange = { actions.onProfileMenu(!state.profileMenuOpen) },
                modifier = Modifier.padding(start = Spacing.lg, end = Spacing.lg, top = Spacing.xl, bottom = Spacing.sm),
            ) {
                OutlinedTextField(
                    value = state.profile.ifBlank {
                        stringResource(R.string.settings_ai_profile_default)
                    },
                    onValueChange = {},
                    readOnly = true,
                    label = { Text(stringResource(R.string.settings_ai_profile)) },
                    trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = state.profileMenuOpen) },
                    modifier = Modifier
                        .menuAnchor(MenuAnchorType.PrimaryNotEditable)
                        .fillMaxWidth(),
                )
                ExposedDropdownMenu(
                    expanded = state.profileMenuOpen,
                    onDismissRequest = { actions.onProfileMenu(false) },
                ) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.settings_ai_profile_default)) },
                        onClick = { actions.onProfile("") },
                    )
                    state.profiles.forEach { profile ->
                        DropdownMenuItem(
                            text = { Text(profile.name.ifBlank { profile.displayName }) },
                            onClick = { actions.onProfile(profile.name) },
                        )
                    }
                }
            }
        }
        item {
            Column(modifier = Modifier.padding(start = Spacing.lg, end = Spacing.lg, top = Spacing.xl)) {
                Text(
                    text = stringResource(R.string.settings_ai_mode),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = Spacing.sm),
                )
                val liveDisabled = state.outcome?.live == false
                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                    SegmentedButton(
                        selected = state.aiMode == AiMode.CHAINED,
                        onClick = { actions.onAiMode(AiMode.CHAINED) },
                        shape = SegmentedButtonDefaults.itemShape(0, 2),
                        label = { Text(stringResource(R.string.settings_ai_mode_chained)) },
                    )
                    SegmentedButton(
                        selected = state.aiMode == AiMode.LIVE,
                        onClick = { actions.onAiMode(AiMode.LIVE) },
                        enabled = !liveDisabled,
                        shape = SegmentedButtonDefaults.itemShape(1, 2),
                        label = { Text(stringResource(R.string.settings_ai_mode_live)) },
                    )
                }
            }
        }
        state.outcome?.let { result ->
            item {
                ElevatedCard(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = Spacing.lg, end = Spacing.lg, top = Spacing.md),
                ) {
                    Column(
                        modifier = Modifier.padding(Spacing.lg),
                        verticalArrangement = Arrangement.spacedBy(Spacing.sm),
                    ) {
                        Row {
                            Text(
                                text = stringResource(R.string.settings_ai_test),
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = stringResource(
                                    if (result.ok) {
                                        R.string.settings_ai_result_ok
                                    } else {
                                        R.string.settings_ai_result_failed
                                    },
                                ),
                                style = MaterialTheme.typography.bodyMedium,
                                color = if (result.ok) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.error
                                },
                            )
                        }
                        result.reason?.takeIf { it.isNotBlank() }?.let {
                            Text(
                                text = it,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Row {
                            Text(
                                text = stringResource(R.string.settings_ai_mode_live),
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = when (result.live) {
                                    true -> stringResource(R.string.settings_ai_live_yes)
                                    false -> stringResource(R.string.settings_ai_live_no)
                                    null -> stringResource(R.string.settings_value_none)
                                },
                                style = MaterialTheme.typography.bodyMedium,
                                color = when (result.live) {
                                    true -> MaterialTheme.colorScheme.primary
                                    false -> MaterialTheme.colorScheme.error
                                    null -> MaterialTheme.colorScheme.onSurfaceVariant
                                },
                            )
                        }
                        result.liveReason?.takeIf { it.isNotBlank() }?.let {
                            Text(
                                text = it,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
        item { HorizontalDivider(modifier = Modifier.padding(vertical = Spacing.lg)) }
        item {
            Text(
                text = stringResource(R.string.settings_ai_gemini_section),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = Spacing.lg, end = Spacing.lg, top = Spacing.xs, bottom = Spacing.sm),
            )
        }
        item {
            OutlinedTextField(
                value = state.geminiApiKey,
                onValueChange = actions.onGeminiApiKeyChange,
                label = { Text(stringResource(R.string.settings_ai_gemini_api_key)) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                visualTransformation = if (state.geminiApiKeyVisible) {
                    VisualTransformation.None
                } else {
                    PasswordVisualTransformation()
                },
                trailingIcon = {
                    IconButton(onClick = actions.onToggleGeminiApiKeyVisible) {
                        Icon(
                            imageVector = if (state.geminiApiKeyVisible) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                            contentDescription = stringResource(
                                if (state.geminiApiKeyVisible) R.string.password_hide else R.string.password_show,
                            ),
                        )
                    }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = Spacing.lg, end = Spacing.lg, bottom = Spacing.sm),
            )
        }
        item {
            OutlinedTextField(
                value = state.geminiImageModel,
                onValueChange = actions.onGeminiImageModelChange,
                label = { Text(stringResource(R.string.settings_ai_gemini_image_model)) },
                placeholder = { Text(SettingsRepository.DEFAULT_GEMINI_IMAGE_MODEL) },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = Spacing.lg, end = Spacing.lg, bottom = Spacing.sm),
            )
        }
        item {
            Text(
                text = stringResource(R.string.gemini_privacy_notice),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.xs),
            )
        }
        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = Spacing.lg, end = Spacing.lg, top = Spacing.md),
                horizontalArrangement = Arrangement.spacedBy(Spacing.md),
            ) {
                if (state.geminiDirty) {
                    Button(onClick = actions.onSaveGemini) {
                        Text(stringResource(R.string.settings_save))
                    }
                } else {
                    FilledTonalButton(onClick = actions.onSaveGemini) {
                        Text(stringResource(R.string.settings_save))
                    }
                }
            }
        }
    }
}
