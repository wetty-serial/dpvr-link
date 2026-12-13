package dev.dpvr.g5.ui.settings

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.Settings as AndroidSettings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import dev.dpvr.g5.R
import dev.dpvr.g5.core.AutoCaptureController
import dev.dpvr.g5.core.LocationLog
import dev.dpvr.g5.core.SettingsRepository
import dev.dpvr.g5.g5
import dev.dpvr.g5.ui.LocalSnackbarHostState
import dev.dpvr.g5.ui.findActivity
import dev.dpvr.g5.ui.home.PairingDialog
import dev.dpvr.g5.ui.theme.Spacing
import dev.dpvr.g5.wifi.MediaExport
import io.github.wettyserial.g5.state.Capabilities
import io.github.wettyserial.g5.state.ConnectionState
import io.github.wettyserial.g5.state.DeviceSeries
import io.github.wettyserial.g5.state.WifiTransportMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

internal const val TREE_URI_FLAGS =
    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION

/** 権限拒否の Snackbar から開くアプリ設定。 */
internal fun openAppSettings(context: Context) {
    runCatching {
        context.startActivity(
            Intent(
                AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", context.packageName, null),
            ),
        )
    }
}

/** 権限拒否時にアプリ設定への導線付き Snackbar を出す。 */
internal fun CoroutineScope.showPermissionDeniedSnackbar(
    context: Context,
    snackbar: SnackbarHostState,
    message: String,
) {
    launch {
        val result = snackbar.showSnackbar(
            message = message,
            actionLabel = context.getString(R.string.setup_app_settings),
        )
        if (result == SnackbarResult.ActionPerformed) openAppSettings(context)
    }
}

internal fun copyToClipboard(context: Context, text: String) {
    context.getSystemService(ClipboardManager::class.java)
        ?.setPrimaryClip(ClipData.newPlainText(context.getString(R.string.app_name), text))
}

/** スイッチ 1 行（行全体で切り替える）。 */
@Composable
internal fun SwitchItem(
    @StringRes title: Int,
    @StringRes hint: Int,
    checked: Boolean,
    onChange: (Boolean) -> Unit,
) {
    ListItem(
        headlineContent = { Text(stringResource(title)) },
        supportingContent = { Text(stringResource(hint)) },
        trailingContent = { Switch(checked = checked, onCheckedChange = null) },
        modifier = Modifier.toggleable(value = checked, role = Role.Switch, onValueChange = onChange),
    )
}

/** 状態 1 行（正常は primary、未達・未登録は error で出す）。 */
@Composable
internal fun StatusValueItem(
    @StringRes title: Int,
    ok: Boolean,
    @StringRes okText: Int,
    @StringRes ngText: Int,
) {
    ListItem(
        headlineContent = { Text(stringResource(title)) },
        trailingContent = {
            Text(
                text = stringResource(if (ok) okText else ngText),
                color = if (ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodyMedium,
            )
        },
    )
}

/** 秘密値（トークン・配信キー）の表示切替ボタン。 */
@Composable
internal fun PasswordVisibilityButton(
    visible: Boolean,
    onToggle: () -> Unit,
    enabled: Boolean = true,
    @StringRes showLabel: Int = R.string.password_show,
    @StringRes hideLabel: Int = R.string.password_hide,
) {
    IconButton(enabled = enabled, onClick = onToggle) {
        Icon(
            imageVector = if (visible) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
            contentDescription = stringResource(if (visible) hideLabel else showLabel),
        )
    }
}

/** 保存先フォルダ選択（SAF の永続権限取得と既存ライブラリ反映まで行う）。 */
@Composable
internal fun rememberExportFolderPicker(repository: SettingsRepository, label: String): () -> Unit {
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        runCatching { context.contentResolver.takePersistableUriPermission(uri, TREE_URI_FLAGS) }
        repository.persist(label) {
            setExportTreeUri(uri.toString())
            MediaExport.copyLibraryAsync(context, uri.toString())
        }
    }
    return { launcher.launch(null) }
}

/** 位置記録トグル（前面→背景の位置権限要求と説明ダイアログをまとめて扱う）。 */
@Composable
internal fun rememberLocationLogToggle(
    repository: SettingsRepository,
    label: String,
    onPermissionDenied: () -> Unit,
): (Boolean) -> Unit {
    val context = LocalContext.current
    var showBackgroundLocation by rememberSaveable { mutableStateOf(false) }
    val backgroundLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        repository.persist(label) { setLocationLog(granted) }
        if (!granted) onPermissionDenied()
    }
    val foregroundLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { granted ->
        val fineOrCoarse = granted[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
            granted[Manifest.permission.ACCESS_COARSE_LOCATION] == true
        when {
            !fineOrCoarse -> {
                repository.persist(label) { setLocationLog(false) }
                onPermissionDenied()
            }
            LocationLog.hasBackgroundPermission(context) -> repository.persist(label) { setLocationLog(true) }
            else -> showBackgroundLocation = true
        }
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
                        backgroundLauncher.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
                    },
                ) { Text(stringResource(R.string.settings_location_bg_confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { showBackgroundLocation = false }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
    return { on ->
        if (!on) {
            repository.persist(label) { setLocationLog(false) }
        } else {
            when {
                !LocationLog.hasPermission(context) -> foregroundLauncher.launch(
                    arrayOf(
                        Manifest.permission.ACCESS_FINE_LOCATION,
                        Manifest.permission.ACCESS_COARSE_LOCATION,
                    ),
                )
                !LocationLog.hasBackgroundPermission(context) -> showBackgroundLocation = true
                else -> repository.persist(label) { setLocationLog(true) }
            }
        }
    }
}

/** 機器登録ダイアログ。開始で CDM の関連付けを起動し、失敗時は Snackbar で知らせる。 */
@Composable
internal fun PairingConfirmDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val snackbar = LocalSnackbarHostState.current
    val scope = rememberCoroutineScope()
    PairingDialog(
        onDismiss = onDismiss,
        onStart = {
            onDismiss()
            runCatching { context.findActivity()?.let { g5.pairing.associate(it) } }
                .onFailure { scope.launch { snackbar.showSnackbar(context.getString(R.string.failed)) } }
        },
    )
}

@Composable
internal fun batteryStopLabel(percent: Int): String =
    if (percent <= 0) {
        stringResource(R.string.auto_capture_battery_off)
    } else {
        stringResource(R.string.auto_capture_battery_percent, percent)
    }

@Composable
internal fun connectionLabel(state: ConnectionState): String = stringResource(
    when (state) {
        ConnectionState.READY -> R.string.status_connected
        ConnectionState.CONNECTING -> R.string.status_connecting
        ConnectionState.DISCONNECTED -> R.string.status_disconnected
    },
)

@Composable
internal fun recordLengthLabel(sec: Int): String =
    if (sec >= AutoCaptureController.GLASS_MAX_RECORD_SEC) {
        // 既定の最大（止めるまで録る）
        stringResource(R.string.record_length_until_stop)
    } else if (sec % 60 == 0) {
        stringResource(R.string.settings_minutes, sec / 60)
    } else {
        stringResource(R.string.settings_seconds, sec)
    }

/** ツリー URI の表示名（例: primary:Pictures/G5 → Pictures/G5）。 */
internal fun folderLabel(uri: String): String? {
    if (uri.isEmpty()) return null
    val id = runCatching {
        DocumentsContract.getTreeDocumentId(Uri.parse(uri))
    }.getOrNull() ?: return uri
    return id.substringAfter(':').ifEmpty { id }
}

@Composable
internal fun dash(): String = stringResource(R.string.settings_value_none)

@Composable
internal fun seriesLabel(caps: Capabilities): String = stringResource(
    when (caps.series) {
        DeviceSeries.S -> R.string.settings_series_s
        DeviceSeries.SK -> R.string.settings_series_sk
        DeviceSeries.T -> R.string.settings_series_t
        DeviceSeries.UNKNOWN -> R.string.settings_series_unknown
    },
)

/** 能力チップ。label は表示名、info はタップで出す説明。 */
internal data class CapInfo(@StringRes val label: Int, @StringRes val info: Int)

internal fun capabilityChips(caps: Capabilities): List<CapInfo> = buildList {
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
internal fun CapChip(text: String, onClick: () -> Unit) {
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
