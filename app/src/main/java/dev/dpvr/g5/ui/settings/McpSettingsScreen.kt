package dev.dpvr.g5.ui.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.dpvr.g5.R
import dev.dpvr.g5.core.SettingsRepository
import dev.dpvr.g5.mcp.McpNetwork
import dev.dpvr.g5.ui.LocalSnackbarHostState
import dev.dpvr.g5.ui.theme.Spacing
import kotlinx.coroutines.launch

/** MCP 連携の設定画面。スイッチ・接続先 URL・認証鍵・設定例 JSON の複製を提供する。 */
@Composable
fun McpSettingsScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val repository = remember { SettingsRepository.get(context) }
    val settings by repository.settings.collectAsStateWithLifecycle()
    val snackbar = LocalSnackbarHostState.current
    val scope = rememberCoroutineScope()

    var hostIp by remember { mutableStateOf(McpNetwork.resolveHostIpv4()) }
    var tokenVisible by remember { mutableStateOf(false) }
    var confirmRegenerate by rememberSaveable { mutableStateOf(false) }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        hostIp = McpNetwork.resolveHostIpv4()
    }

    val endpointUrl = remember(hostIp) { McpNetwork.buildEndpointUrl(hostIp) }
    val token = settings.mcpToken
    val hasToken = token.isNotEmpty()
    val maskedToken = remember(hasToken) { if (hasToken) "•".repeat(24) else "" }
    val displayedToken = if (tokenVisible) token else maskedToken
    val exampleForDisplay = remember(endpointUrl, token, tokenVisible) {
        McpNetwork.buildConfigExample(
            url = endpointUrl,
            token = when {
                !hasToken -> "<TOKEN>"
                tokenVisible -> token
                else -> "••••••••"
            },
        )
    }
    val exampleForCopy = remember(endpointUrl, token) {
        McpNetwork.buildConfigExample(endpointUrl, token)
    }

    val copiedMessage = stringResource(R.string.settings_copied)
    val regeneratedMessage = stringResource(R.string.settings_mcp_regenerated)
    val copyText: (String) -> Unit = { value ->
        copyToClipboard(context, value)
        scope.launch { snackbar.showSnackbar(copiedMessage) }
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = Spacing.xl),
    ) {
        item {
            Text(
                text = stringResource(R.string.settings_mcp_description),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.md),
            )
        }
        item {
            ListItem(
                headlineContent = { Text(stringResource(R.string.settings_section_mcp)) },
                supportingContent = {
                    Text(
                        stringResource(
                            if (settings.mcpEnabled) R.string.settings_mcp_on else R.string.settings_mcp_off,
                        ),
                    )
                },
                trailingContent = {
                    Switch(
                        checked = settings.mcpEnabled,
                        onCheckedChange = null,
                    )
                },
                modifier = Modifier.toggleable(
                    value = settings.mcpEnabled,
                    role = Role.Switch,
                    onValueChange = { on ->
                        repository.persist("mcpEnabled") { setMcpEnabled(on) }
                    },
                ),
            )
            HorizontalDivider()
        }
        item {
            McpInfoCard(
                title = stringResource(R.string.settings_mcp_endpoint),
                body = endpointUrl,
                modifier = Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.sm),
                actions = {
                    FilledTonalButton(onClick = { copyText(endpointUrl) }) {
                        Text(stringResource(R.string.settings_copy))
                    }
                },
            )
        }
        item {
            McpInfoCard(
                title = stringResource(R.string.settings_mcp_token),
                body = if (hasToken) displayedToken else stringResource(R.string.settings_mcp_token_unset),
                modifier = Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.sm),
                headerTrailing = {
                    IconButton(
                        enabled = hasToken,
                        onClick = { tokenVisible = !tokenVisible },
                    ) {
                        Icon(
                            imageVector = if (tokenVisible) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                            contentDescription = stringResource(
                                if (tokenVisible) R.string.settings_mcp_hide else R.string.settings_mcp_show,
                            ),
                        )
                    }
                },
                actions = {
                    FilledTonalButton(
                        enabled = hasToken,
                        onClick = { copyText(token) },
                    ) {
                        Text(stringResource(R.string.settings_copy))
                    }
                    OutlinedButton(
                        enabled = hasToken,
                        onClick = { confirmRegenerate = true },
                    ) {
                        Text(stringResource(R.string.settings_mcp_regenerate))
                    }
                },
            )
        }
        item {
            McpInfoCard(
                title = stringResource(R.string.settings_mcp_example),
                body = exampleForDisplay,
                modifier = Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.sm),
                actions = {
                    FilledTonalButton(
                        enabled = hasToken,
                        onClick = { copyText(exampleForCopy) },
                    ) {
                        Text(stringResource(R.string.settings_copy))
                    }
                },
            )
        }
    }

    if (confirmRegenerate) {
        AlertDialog(
            onDismissRequest = { confirmRegenerate = false },
            title = { Text(stringResource(R.string.settings_mcp_regenerate_title)) },
            text = { Text(stringResource(R.string.settings_mcp_regenerate_message)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmRegenerate = false
                        repository.persist("mcpToken") { regenerateMcpToken() }
                        scope.launch { snackbar.showSnackbar(regeneratedMessage) }
                    },
                ) {
                    Text(stringResource(R.string.settings_mcp_regenerate))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmRegenerate = false }) {
                    Text(stringResource(R.string.settings_mcp_cancel))
                }
            },
        )
    }
}

@Composable
private fun McpInfoCard(
    title: String,
    body: String,
    modifier: Modifier = Modifier,
    headerTrailing: (@Composable () -> Unit)? = null,
    actions: @Composable () -> Unit,
) {
    ElevatedCard(modifier = modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(Spacing.lg),
            verticalArrangement = Arrangement.spacedBy(Spacing.sm),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f),
                )
                headerTrailing?.invoke()
            }
            Text(
                text = body,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
            ) {
                actions()
            }
        }
    }
}

private fun copyToClipboard(context: Context, text: String) {
    context.getSystemService(ClipboardManager::class.java)
        ?.setPrimaryClip(ClipData.newPlainText(context.getString(R.string.app_name), text))
}
