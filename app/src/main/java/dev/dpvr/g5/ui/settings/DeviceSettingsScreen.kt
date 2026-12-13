package dev.dpvr.g5.ui.settings

import dev.dpvr.g5.service.AppShutdown

import dev.dpvr.g5.g5

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.provider.Settings as AndroidSettings
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import dev.dpvr.g5.core.LocationLog
import dev.dpvr.g5.core.SettingsRepository
import dev.dpvr.g5.wifi.MediaExport
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.dpvr.g5.R
import io.github.wettyserial.g5.state.ConnectionState
import io.github.wettyserial.g5.proto.G5Commands
import io.github.wettyserial.g5.state.Capabilities
import io.github.wettyserial.g5.state.DeviceSeries
import io.github.wettyserial.g5.state.WifiTransportMode
import dev.dpvr.g5.ui.LocalSnackbarHostState
import dev.dpvr.g5.ui.findActivity
import dev.dpvr.g5.ui.home.BLE_PERMISSIONS
import dev.dpvr.g5.ui.home.PairingDialog
import dev.dpvr.g5.ui.home.missingPermissions
import dev.dpvr.g5.stream.LiveController
import dev.dpvr.g5.stream.LiveRecorder
import dev.dpvr.g5.stream.LiveStreamer
import dev.dpvr.g5.ui.theme.Spacing
import io.github.wettyserial.g5.wifi.G5WifiClient
import kotlinx.coroutines.launch

/** 機器: 関連付け状態・機種情報・能力一覧・関連付け/解除。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
// 権限は MainActivity の起動時に一括要求する。端末専用アプリなので実行時チェックは起動時の要求に寄せる。
@SuppressLint("MissingPermission")
fun DeviceSettingsScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val caps by g5.capabilities.collectAsStateWithLifecycle()
    var associated by remember { mutableStateOf(g5.pairing.association() != null) }
    var deviceName by remember { mutableStateOf(g5.pairing.bondedDevice()?.name.orEmpty()) }
    var showUnbind by rememberSaveable { mutableStateOf(false) }
    var showPairing by rememberSaveable { mutableStateOf(false) }
    val snackbar = LocalSnackbarHostState.current
    val scope = rememberCoroutineScope()
    val live = remember { LiveController.get(context) }
    val connection by g5.connection.collectAsStateWithLifecycle()
    val capture by g5.capture.collectAsStateWithLifecycle()
    val liveRecording by live.recording.collectAsStateWithLifecycle()
    val liveStream by live.stream.collectAsStateWithLifecycle()
    var showCameraStop by rememberSaveable { mutableStateOf(false) }
    var showReboot by rememberSaveable { mutableStateOf(false) }
    var showShutdown by rememberSaveable { mutableStateOf(false) }
    var showBackgroundLocation by rememberSaveable { mutableStateOf(false) }
    var capInfo by remember { mutableStateOf<CapInfo?>(null) }
    val repository = remember { SettingsRepository.get(context) }
    val settings by repository.settings.collectAsStateWithLifecycle()
    // 保存先フォルダ（SAF ツリー）。権限を永続化してから保存し、既存の取得済みを複製する
    val folderLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        runCatching { context.contentResolver.takePersistableUriPermission(uri, flags) }
        repository.persist("exportTreeUri") {
            setExportTreeUri(uri.toString())
            MediaExport.copyLibraryAsync(context, uri.toString())
        }
    }
    val cameraStop = cameraStopPlan(
        connection = connection,
        recording = capture.video || liveRecording is LiveRecorder.State.Recording,
        streaming = liveStream is LiveStreamer.State.Live ||
            liveStream is LiveStreamer.State.Connecting ||
            liveStream is LiveStreamer.State.Reconnecting,
    )
    val permissionMessage = stringResource(R.string.setup_permission_grant)
    // 関連付け（CDM）は BLE 権限が要る。未付与のまま呼ぶと SecurityException で落ちるので先に要求する
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
        if (granted.values.all { it }) {
            showPairing = true
        } else {
            scope.launch { snackbar.showSnackbar(permissionMessage) }
        }
    }
    // 常時位置権限の結果: 許可されたら位置記録を ON、拒否ならスイッチを戻す（OFF のまま）
    val backgroundLocationLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            repository.persist("locationLog") { setLocationLog(true) }
        } else {
            repository.persist("locationLog") { setLocationLog(false) }
            scope.launch { snackbar.showSnackbar(permissionMessage) }
        }
    }
    // 前面位置権限の結果: 許可されたら続けて「常に許可」の説明ダイアログへ進む
    val locationPermissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
        val fineOrCoarse = granted[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
            granted[Manifest.permission.ACCESS_COARSE_LOCATION] == true
        if (!fineOrCoarse) {
            repository.persist("locationLog") { setLocationLog(false) }
            scope.launch { snackbar.showSnackbar(permissionMessage) }
        } else if (LocationLog.hasBackgroundPermission(context)) {
            repository.persist("locationLog") { setLocationLog(true) }
        } else {
            showBackgroundLocation = true
        }
    }

    fun toggleLocationLog(on: Boolean) {
        if (!on) {
            repository.persist("locationLog") { setLocationLog(false) }
            return
        }
        when {
            !LocationLog.hasPermission(context) -> locationPermissionLauncher.launch(
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION,
                ),
            )
            !LocationLog.hasBackgroundPermission(context) -> showBackgroundLocation = true
            else -> repository.persist("locationLog") { setLocationLog(true) }
        }
    }

    // ライブ（録画・配信・RTSP）→ Wi-Fi 転送を止めたうえで、セッションの有無に関係なく 0x44 30 01 を送る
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

    // 0x60 は ISP（カメラ・Wi-Fi）の電源も落とすので、ライブ系を先に畳んでから送る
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

    // アプリの終了: カメラ停止 → 切断 → 常駐停止 → 画面を閉じる。次に開くまで自動接続しない
    fun shutdown() {
        showShutdown = false
        AppShutdown.shutdown(context)
        context.findActivity()?.finishAndRemoveTask()
    }

    fun associate() {
        val missing = context.missingPermissions(BLE_PERMISSIONS)
        if (missing.isNotEmpty()) {
            permissionLauncher.launch(missing.toTypedArray())
            return
        }
        showPairing = true
    }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        associated = g5.pairing.association() != null
        deviceName = g5.pairing.bondedDevice()?.name.orEmpty()
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = Spacing.xl),
    ) {
        item {
            ListItem(
                headlineContent = { Text(stringResource(R.string.settings_association)) },
                trailingContent = {
                    Text(
                        text = stringResource(
                            if (associated) R.string.settings_associated else R.string.settings_unassociated,
                        ),
                        color = if (associated) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.error
                        },
                        style = MaterialTheme.typography.bodyMedium,
                    )
                },
            )
            HorizontalDivider()
        }
        item {
            SettingsValueItem(
                R.string.settings_device_name,
                deviceName.ifEmpty { stringResource(R.string.settings_value_none) },
            )
        }
        item { HorizontalDivider() }
        item { SettingsSectionHeader(R.string.settings_capabilities) }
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
        item { HorizontalDivider(modifier = Modifier.padding(top = Spacing.md)) }
        if (caps.hasVideo) {
            item {
                RecordLengthItem(
                    sec = caps.recordSec,
                    enabled = connection == ConnectionState.READY,
                    onSelect = { g5.commands.dangerous.recordLength(it) },
                )
            }
            item { HorizontalDivider() }
        }
        item { SettingsSectionHeader(R.string.settings_sync) }
        item {
            SwitchItem(
                title = R.string.settings_sync_photos,
                hint = R.string.settings_sync_photos_hint,
                checked = settings.autoSyncPhotos,
                onChange = { on -> repository.persist("autoSyncPhotos") { setAutoSyncPhotos(on) } },
            )
        }
        item {
            SwitchItem(
                title = R.string.settings_sync_videos,
                hint = R.string.settings_sync_videos_hint,
                checked = settings.autoSyncVideos,
                onChange = { on -> repository.persist("autoSyncVideos") { setAutoSyncVideos(on) } },
            )
        }
        item {
            SwitchItem(
                title = R.string.settings_location_log,
                hint = R.string.settings_location_log_hint,
                checked = settings.locationLog,
                onChange = { on -> toggleLocationLog(on) },
            )
        }
        item {
            ListItem(
                headlineContent = { Text(stringResource(R.string.settings_export_folder)) },
                supportingContent = {
                    Text(
                        folderLabel(settings.exportTreeUri) ?: stringResource(R.string.settings_export_folder_none),
                    )
                },
                trailingContent = {
                    Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                        if (settings.exportTreeUri.isNotEmpty()) {
                            TextButton(onClick = {
                                val old = settings.exportTreeUri
                                runCatching {
                                    context.contentResolver.releasePersistableUriPermission(
                                        android.net.Uri.parse(old),
                                        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                                    )
                                }
                                repository.persist("exportTreeUri") { setExportTreeUri("") }
                            }) { Text(stringResource(R.string.settings_export_folder_clear)) }
                        }
                        FilledTonalButton(onClick = { folderLauncher.launch(null) }) {
                            Text(stringResource(R.string.settings_export_folder_pick))
                        }
                    }
                },
            )
        }
        item { HorizontalDivider() }
        // §3 U11-②: 型番・各版は普段使わないので `詳細情報` へ分離する。
        item { SettingsSectionHeader(R.string.settings_detail) }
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
        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Spacing.lg, vertical = Spacing.md),
                horizontalArrangement = Arrangement.spacedBy(Spacing.md),
            ) {
                FilledTonalButton(onClick = { associate() }) {
                    Text(stringResource(R.string.settings_association))
                }
                // 未関連付けでは解除できない（§3 U11-②）。
                TextButton(onClick = { showUnbind = true }, enabled = associated) {
                    Text(stringResource(R.string.settings_unbind))
                }
            }
        }
        item { HorizontalDivider() }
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

    if (showPairing) {
        // ホームと同じ手順ダイアログ（5 秒長押し）を使う
        PairingDialog(
            onDismiss = { showPairing = false },
            onStart = {
                showPairing = false
                runCatching { context.findActivity()?.let { g5.pairing.associate(it) } }
                    .onFailure { scope.launch { snackbar.showSnackbar(context.getString(R.string.failed)) } }
            },
        )
    }

    if (showBackgroundLocation) {
        AlertDialog(
            onDismissRequest = { showBackgroundLocation = false },
            title = { Text(stringResource(R.string.settings_location_bg_title)) },
            text = { Text(stringResource(R.string.settings_location_bg_message)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showBackgroundLocation = false
                        backgroundLocationLauncher.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
                    },
                ) { Text(stringResource(R.string.settings_location_bg_confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { showBackgroundLocation = false }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }

    if (showUnbind) {
        AlertDialog(
            onDismissRequest = { showUnbind = false },
            title = { Text(stringResource(R.string.settings_unbind)) },
            text = { Text(stringResource(R.string.settings_unbind_message)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showUnbind = false
                        runCatching {
                            context.startActivity(Intent(AndroidSettings.ACTION_BLUETOOTH_SETTINGS))
                        }
                    },
                ) { Text(stringResource(R.string.settings_open_settings)) }
            },
            dismissButton = {
                TextButton(onClick = { showUnbind = false }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
}

/** グラス録画 1 本の長さ（0x02）。選ぶとすぐ送る。 */
@Composable
private fun RecordLengthItem(sec: Int?, enabled: Boolean, onSelect: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    ListItem(
        headlineContent = { Text(stringResource(R.string.settings_record_length)) },
        supportingContent = { Text(stringResource(R.string.settings_record_length_hint)) },
        trailingContent = {
            androidx.compose.foundation.layout.Box {
                TextButton(onClick = { open = true }, enabled = enabled) {
                    Text(sec?.let { recordLengthLabel(it) } ?: stringResource(R.string.settings_value_none))
                }
                androidx.compose.material3.DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                    RECORD_LENGTHS.forEach { s ->
                        androidx.compose.material3.DropdownMenuItem(
                            text = { Text(recordLengthLabel(s)) },
                            onClick = { open = false; onSelect(s) },
                        )
                    }
                }
            }
        },
    )
}

private val RECORD_LENGTHS = listOf(60, 180, 300, 600, 1800)

@Composable
private fun recordLengthLabel(sec: Int): String =
    if (sec % 60 == 0) stringResource(R.string.settings_minutes, sec / 60) else stringResource(R.string.settings_seconds, sec)

/** スイッチ 1 行（行全体で切り替える）。 */
@Composable
private fun SwitchItem(@StringRes title: Int, @StringRes hint: Int, checked: Boolean, onChange: (Boolean) -> Unit) {
    ListItem(
        headlineContent = { Text(stringResource(title)) },
        supportingContent = { Text(stringResource(hint)) },
        trailingContent = { Switch(checked = checked, onCheckedChange = null) },
        modifier = Modifier.toggleable(value = checked, role = Role.Switch, onValueChange = onChange),
    )
}

/** ツリー URI の表示名（例: primary:Pictures/G5 → Pictures/G5）。 */
private fun folderLabel(uri: String): String? {
    if (uri.isEmpty()) return null
    val id = runCatching { android.provider.DocumentsContract.getTreeDocumentId(android.net.Uri.parse(uri)) }.getOrNull() ?: return uri
    return id.substringAfter(':').ifEmpty { id }
}

@Composable
private fun dash(): String = stringResource(R.string.settings_value_none)

@Composable
private fun seriesLabel(caps: Capabilities): String = stringResource(
    when (caps.series) {
        DeviceSeries.S -> R.string.settings_series_s
        DeviceSeries.SK -> R.string.settings_series_sk
        DeviceSeries.T -> R.string.settings_series_t
        DeviceSeries.UNKNOWN -> R.string.settings_series_unknown
    },
)

/** 能力チップ。label は表示名、info はタップで出す説明。 */
private data class CapInfo(@StringRes val label: Int, @StringRes val info: Int)

private fun capabilityChips(caps: Capabilities): List<CapInfo> = buildList {
    if (caps.hasCamera) add(CapInfo(R.string.settings_cap_camera, R.string.settings_cap_camera_info))
    if (caps.hasVideo) add(CapInfo(R.string.settings_cap_video, R.string.settings_cap_video_info))
    if (caps.hasAudioRecord) add(CapInfo(R.string.settings_cap_audio, R.string.settings_cap_audio_info))
    if (caps.hasLive) add(CapInfo(R.string.settings_cap_live, R.string.settings_cap_live_info))
    if (caps.hasWearDetect) add(CapInfo(R.string.settings_cap_wear, R.string.settings_cap_wear_info))
    if (caps.hasImuGestures) add(CapInfo(R.string.settings_cap_gesture, R.string.settings_cap_gesture_info))
    if (caps.hasWakeWordOpus) add(CapInfo(R.string.settings_cap_wake_word, R.string.settings_cap_wake_word_info))
    when (caps.wifiMode) {
        WifiTransportMode.P2P -> add(CapInfo(R.string.settings_cap_wifi_p2p, R.string.settings_cap_wifi_p2p_info))
        WifiTransportMode.AP -> add(CapInfo(R.string.settings_cap_wifi_ap, R.string.settings_cap_wifi_ap_info))
        WifiTransportMode.NONE -> Unit
    }
}

@Composable
private fun CapChip(text: String, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.secondaryContainer,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSecondaryContainer,
            modifier = Modifier.padding(horizontal = Spacing.md, vertical = Spacing.xs),
        )
    }
}
