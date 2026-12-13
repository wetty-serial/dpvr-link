package dev.dpvr.g5.ui.settings

import dev.dpvr.g5.g5

import android.content.Context
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.BugReport
import androidx.compose.material.icons.outlined.CameraAlt
import androidx.compose.material.icons.outlined.Devices
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Keyboard
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material.icons.outlined.TouchApp
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.dpvr.g5.BuildConfig
import dev.dpvr.g5.R
import dev.dpvr.g5.core.AiMode
import io.github.wettyserial.g5.state.ConnectionState
import dev.dpvr.g5.core.GlassAction
import dev.dpvr.g5.core.SettingsRepository
import dev.dpvr.g5.input.InputEvent
import dev.dpvr.g5.input.effectiveAction
import java.net.URI
import dev.dpvr.g5.ui.theme.SlateCard
import dev.dpvr.g5.ui.theme.Spacing

/** 設定トップの 1 行。要約（`supportingContent`）は現在値から組み立てる（§3 U11-①）。 */
private data class SettingsEntry(
    @StringRes val title: Int,
    val route: String,
    val icon: ImageVector,
    val summary: String,
)

/** 設定トップの各行に出す要約。 [SettingsScreen] が現在値から組み立てる。 */
internal data class SettingsSummaries(
    val device: String = "",
    val sync: String = "",
    val capture: String = "",
    val actions: String = "",
    val detail: String = "",
    val ai: String = "",
    val version: String = "",
    val mcp: String = "",
    val advanced: Boolean = false,
)

/**
 * 設定のルート一覧。上級者向け機能が OFF のときは、AI連携・MCP連携・入力テスト・
 * 診断ログ表示を出さない（すべて隠す）。
 */
@Composable
fun SettingsScreen(onNavigate: (String) -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val connection by g5.connection.collectAsStateWithLifecycle()
    val caps by g5.capabilities.collectAsStateWithLifecycle()
    val settings by remember { SettingsRepository.get(context) }.settings.collectAsStateWithLifecycle()
    var deviceName by remember { mutableStateOf(associationName(context)) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { deviceName = associationName(context) }

    val none = stringResource(R.string.settings_summary_unset)
    val deviceSummary = stringResource(
        R.string.settings_summary_join,
        connectionLabel(connection),
        deviceName.ifBlank { none },
    )
    val syncCount = listOf(settings.autoSyncPhotos, settings.autoSyncVideos).count { it }
    val syncSummary = stringResource(
        R.string.settings_summary_sync,
        syncCount,
        folderLabel(settings.exportTreeUri) ?: none,
    )
    val captureSummary = stringResource(
        R.string.settings_summary_capture,
        caps.recordSec?.let { recordLengthLabel(it) } ?: none,
        batteryStopLabel(settings.autoCaptureMinBatteryPercent),
    )
    val actionSummary = stringResource(
        R.string.settings_summary_count,
        assignedActionCount(settings.actionMap),
    )
    val detailSummary = stringResource(R.string.settings_summary_detail, settings.streamProfiles.size)
    val aiSummary = if (settings.effectiveAiProvider == dev.dpvr.g5.core.AiProvider.HERMES) {
        stringResource(
            R.string.settings_summary_join,
            urlHost(settings.hermesBaseUrl).ifBlank { none },
            stringResource(
                if (settings.aiMode == AiMode.LIVE) R.string.settings_ai_mode_live else R.string.settings_ai_mode_chained,
            ),
        )
    } else {
        settings.openAiModel.ifBlank { none }
    }
    val mcpSummary = stringResource(
        if (settings.mcpEnabled) R.string.settings_mcp_on else R.string.settings_mcp_off,
    )
    SettingsContent(
        summaries = SettingsSummaries(
            device = deviceSummary,
            sync = syncSummary,
            capture = captureSummary,
            actions = actionSummary,
            detail = detailSummary,
            ai = aiSummary,
            version = BuildConfig.VERSION_NAME,
            mcp = mcpSummary,
            advanced = settings.advancedEnabled,
        ),
        onNavigate = onNavigate,
        modifier = modifier,
    )
}

@Composable
private fun batteryStopLabel(percent: Int): String =
    if (percent <= 0) {
        stringResource(R.string.auto_capture_battery_off)
    } else {
        stringResource(R.string.auto_capture_battery_percent, percent)
    }

/** 状態を受け取る設定トップ本体（スクリーンショット用）。 */
@Composable
internal fun SettingsContent(
    summaries: SettingsSummaries,
    onNavigate: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val basic = listOf(
        SettingsEntry(R.string.settings_section_device, SettingsRoutes.DEVICE, Icons.Outlined.Devices, summaries.device),
        SettingsEntry(R.string.settings_section_sync_save, SettingsRoutes.SYNC, Icons.Outlined.Sync, summaries.sync),
        SettingsEntry(R.string.settings_section_capture, SettingsRoutes.CAPTURE, Icons.Outlined.CameraAlt, summaries.capture),
        SettingsEntry(R.string.settings_section_actions, SettingsRoutes.ACTIONS, Icons.Outlined.TouchApp, summaries.actions),
        SettingsEntry(R.string.settings_section_ai, SettingsRoutes.AI, Icons.Outlined.AutoAwesome, summaries.ai),
    )
    val management = listOf(
        SettingsEntry(R.string.settings_section_detail, SettingsRoutes.DETAIL, Icons.Outlined.Settings, summaries.detail),
        SettingsEntry(R.string.settings_section_info, SettingsRoutes.INFO, Icons.Outlined.Info, summaries.version),
    )
    val advanced = if (summaries.advanced) {
        listOf(
            SettingsEntry(R.string.settings_section_mcp, SettingsRoutes.MCP, Icons.Outlined.Hub, summaries.mcp),
            SettingsEntry(R.string.settings_input_test, SettingsRoutes.INPUT_TEST, Icons.Outlined.Keyboard, ""),
            SettingsEntry(
                R.string.settings_section_diagnostic,
                SettingsRoutes.DIAGNOSTIC,
                Icons.Outlined.BugReport,
                "",
            ),
        )
    } else {
        emptyList()
    }
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(vertical = Spacing.sm),
        verticalArrangement = Arrangement.spacedBy(Spacing.md),
    ) {
        item(key = "basic") {
            SettingsCard(entries = basic, onNavigate = onNavigate)
        }
        item(key = "management") {
            SettingsCard(entries = management, onNavigate = onNavigate)
        }
        if (advanced.isNotEmpty()) {
            item(key = "advanced_header") {
                SettingsSectionHeader(R.string.settings_group_advanced)
            }
            item(key = "advanced") {
                SettingsCard(entries = advanced, onNavigate = onNavigate)
            }
        }
    }
}

/** 機能ドメインごとの設定カード。行の間だけ 1dp のヘアラインで区切る。 */
@Composable
private fun SettingsCard(entries: List<SettingsEntry>, onNavigate: (String) -> Unit) {
    SlateCard(modifier = Modifier.padding(horizontal = Spacing.lg)) {
        Column {
            entries.forEachIndexed { index, entry ->
                EntryRow(entry, onNavigate)
                if (index < entries.lastIndex) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                }
            }
        }
    }
}

@Composable
private fun EntryRow(entry: SettingsEntry, onNavigate: (String) -> Unit) {
    ListItem(
        headlineContent = { Text(stringResource(entry.title)) },
        supportingContent = entry.summary.takeIf { it.isNotEmpty() }?.let {
            { Text(text = it, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        },
        leadingContent = { Icon(entry.icon, contentDescription = null) },
        trailingContent = {
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null)
        },
        modifier = Modifier.clickable { onNavigate(entry.route) },
    )
}

/**
 * 割当済みの件数（要約行用）。既定割当（例: ウェイクワード→AI呼出）も効いているので、
 * 明示保存された `actionMap` だけを数えると 0 件に見えてしまう。実効割当で数える。
 */
internal fun assignedActionCount(actionMap: Map<String, GlassAction>): Int =
    InputEvent.entries.count { effectiveAction(it, actionMap) != GlassAction.NONE }

/** 関連付け済みの機器名（未関連付けは空）。 */
private fun associationName(context: Context): String =
    g5.pairing.association()?.displayName?.toString()?.takeIf { it.isNotBlank() }
        ?: g5.pairing.bondedDevice()?.name.orEmpty()

@Composable
private fun connectionLabel(state: ConnectionState): String = stringResource(
    when (state) {
        ConnectionState.READY -> R.string.status_connected
        ConnectionState.CONNECTING -> R.string.status_connecting
        ConnectionState.DISCONNECTED -> R.string.status_disconnected
    },
)

/** 接続先 URL のホスト部（表示用）。URL 未設定・解析不能なら空。 */
private fun urlHost(url: String): String {
    if (url.isBlank()) return ""
    return runCatching { URI(url).host }.getOrNull()?.takeIf { it.isNotBlank() } ?: url
}
