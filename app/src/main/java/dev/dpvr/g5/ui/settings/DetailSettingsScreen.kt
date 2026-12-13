package dev.dpvr.g5.ui.settings

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Cast
import androidx.compose.material3.SnackbarResult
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
import androidx.compose.foundation.clickable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.dpvr.g5.R
import dev.dpvr.g5.core.SettingsRepository
import dev.dpvr.g5.g5
import dev.dpvr.g5.service.AppShutdown
import dev.dpvr.g5.stream.LiveController
import dev.dpvr.g5.stream.LiveRecorder
import dev.dpvr.g5.stream.LiveStreamer
import dev.dpvr.g5.ui.LocalSnackbarHostState
import dev.dpvr.g5.ui.findActivity
import dev.dpvr.g5.ui.theme.Spacing
import io.github.wettyserial.g5.state.ConnectionState
import io.github.wettyserial.g5.wifi.G5WifiClient
import kotlinx.coroutines.launch

/** 詳細設定: 配信先・機器詳細・機器保守・上級者向け機能の切り替え。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DetailSettingsScreen(onNavigate: (String) -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val caps by g5.capabilities.collectAsStateWithLifecycle()
    val connection by g5.connection.collectAsStateWithLifecycle()
    val capture by g5.capture.collectAsStateWithLifecycle()
    val repository = remember { SettingsRepository.get(context) }
    val settings by repository.settings.collectAsStateWithLifecycle()
    val live = remember { LiveController.get(context) }
    val liveRecording by live.recording.collectAsStateWithLifecycle()
    val liveStream by live.stream.collectAsStateWithLifecycle()
    val snackbar = LocalSnackbarHostState.current
    val scope = rememberCoroutineScope()
    var showCameraStop by rememberSaveable { mutableStateOf(false) }
    var showReboot by rememberSaveable { mutableStateOf(false) }
    var showShutdown by rememberSaveable { mutableStateOf(false) }
    var capInfo by remember { mutableStateOf<CapInfo?>(null) }

    val cameraStop = cameraStopPlan(
        connection = connection,
        recording = capture.video || liveRecording is LiveRecorder.State.Recording,
        streaming = liveStream is LiveStreamer.State.Live ||
            liveStream is LiveStreamer.State.Connecting ||
            liveStream is LiveStreamer.State.Reconnecting,
    )

    fun stopCamera() {
        showCameraStop = false
        val ok = runCatching {
            live.stopRecording()
            live.stopStream()
            live.stopPreview()
            G5WifiClient.powerDownCamera()
        }.isSuccess
        scope.launch {
            snackbar.showSnackbar(
                context.getString(if (ok) R.string.settings_camera_stop_done else R.string.settings_camera_stop_failed),
            )
        }
    }

    fun reboot() {
        showReboot = false
        val ok = runCatching {
            live.stopRecording()
            live.stopStream()
            live.stopPreview()
            g5.commands.dangerous.reboot()
        }.isSuccess
        scope.launch {
            snackbar.showSnackbar(
                context.getString(if (ok) R.string.settings_reboot_done else R.string.settings_camera_stop_failed),
            )
        }
    }

    fun shutdown() {
        showShutdown = false
        AppShutdown.shutdown(context)
        context.findActivity()?.finishAndRemoveTask()
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = Spacing.xl),
    ) {
        item {
            ListItem(
                headlineContent = { Text(stringResource(R.string.settings_section_streams)) },
                supportingContent = { Text(stringResource(R.string.settings_summary_count, settings.streamProfiles.size)) },
                leadingContent = { Icon(Icons.Outlined.Cast, contentDescription = null) },
                trailingContent = { Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null) },
                modifier = Modifier.clickable { onNavigate(SettingsRoutes.STREAMS) },
            )
            HorizontalDivider()
        }
        item { SettingsSectionHeader(R.string.settings_device_info) }
        item {
            val chips = capabilityChips(caps)
            FlowRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Spacing.lg, vertical = Spacing.xs),
                horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
                verticalArrangement = Arrangement.spacedBy(Spacing.sm),
            ) {
                if (chips.isEmpty()) {
                    Text(
                        stringResource(R.string.settings_cap_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    chips.forEach { c -> CapChip(stringResource(c.label)) { capInfo = c } }
                }
            }
        }
        item { SettingsValueItem(R.string.settings_series, seriesLabel(caps)) }
        item { SettingsValueItem(R.string.settings_project, caps.project.ifEmpty { dash() }) }
        item { SettingsValueItem(R.string.settings_customer, caps.customer.ifEmpty { dash() }) }
        item { SettingsValueItem(R.string.settings_bt_version, caps.btVersion.ifEmpty { dash() }) }
        item { SettingsValueItem(R.string.settings_isp_version, caps.ispVersion.ifEmpty { dash() }) }
        item {
            SettingsValueItem(
                R.string.settings_hw_version,
                if (caps.hwVersion > 0) caps.hwVersion.toString() else dash(),
            )
        }
        item { HorizontalDivider() }
        item { SettingsSectionHeader(R.string.settings_group_maintenance) }
        item {
            ListItem(
                headlineContent = { Text(stringResource(R.string.settings_camera_stop)) },
                supportingContent = { Text(stringResource(R.string.settings_camera_stop_hint)) },
                trailingContent = {
                    FilledTonalButton(
                        onClick = { if (cameraStop.needsConfirm) showCameraStop = true else stopCamera() },
                        enabled = cameraStop.enabled,
                    ) { Text(stringResource(R.string.settings_camera_stop)) }
                },
            )
        }
        item {
            ListItem(
                headlineContent = { Text(stringResource(R.string.settings_reboot)) },
                supportingContent = { Text(stringResource(R.string.settings_reboot_hint)) },
                trailingContent = {
                    FilledTonalButton(
                        onClick = { showReboot = true },
                        enabled = connection == ConnectionState.READY,
                    ) { Text(stringResource(R.string.settings_reboot)) }
                },
            )
        }
        item {
            ListItem(
                headlineContent = { Text(stringResource(R.string.settings_shutdown)) },
                supportingContent = { Text(stringResource(R.string.settings_shutdown_hint)) },
                trailingContent = {
                    FilledTonalButton(onClick = { showShutdown = true }) {
                        Text(stringResource(R.string.settings_shutdown))
                    }
                },
            )
        }
        item { HorizontalDivider() }
        item {
            SwitchItem(
                title = R.string.settings_advanced_enable,
                hint = R.string.settings_advanced_enable_hint,
                checked = settings.advancedEnabled,
                onChange = { on -> repository.persist("advancedEnabled") { setAdvancedEnabled(on) } },
            )
        }
    }

    capInfo?.let { c ->
        AlertDialog(
            onDismissRequest = { capInfo = null },
            title = { Text(stringResource(c.label)) },
            text = { Text(stringResource(c.info)) },
            confirmButton = {
                TextButton(onClick = { capInfo = null }) { Text(stringResource(R.string.close)) }
            },
        )
    }

    if (showReboot) {
        AlertDialog(
            onDismissRequest = { showReboot = false },
            title = { Text(stringResource(R.string.settings_reboot)) },
            text = { Text(stringResource(R.string.settings_reboot_confirm)) },
            confirmButton = {
                TextButton(onClick = { reboot() }) { Text(stringResource(R.string.settings_reboot)) }
            },
            dismissButton = {
                TextButton(onClick = { showReboot = false }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }

    if (showShutdown) {
        AlertDialog(
            onDismissRequest = { showShutdown = false },
            title = { Text(stringResource(R.string.settings_shutdown)) },
            text = { Text(stringResource(R.string.settings_shutdown_confirm)) },
            confirmButton = {
                TextButton(onClick = { shutdown() }) { Text(stringResource(R.string.settings_shutdown)) }
            },
            dismissButton = {
                TextButton(onClick = { showShutdown = false }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }

    if (showCameraStop) {
        AlertDialog(
            onDismissRequest = { showCameraStop = false },
            title = { Text(stringResource(R.string.settings_camera_stop)) },
            text = { Text(stringResource(R.string.settings_camera_stop_confirm)) },
            confirmButton = {
                TextButton(onClick = { stopCamera() }) { Text(stringResource(R.string.settings_camera_stop)) }
            },
            dismissButton = {
                TextButton(onClick = { showCameraStop = false }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
}
