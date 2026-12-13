package dev.dpvr.g5.ui.settings

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings as AndroidSettings
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import dev.dpvr.g5.R
import dev.dpvr.g5.ui.theme.Spacing
import io.github.wettyserial.g5.state.Capabilities
import io.github.wettyserial.g5.state.DeviceSeries
import io.github.wettyserial.g5.state.WifiTransportMode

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

@Composable
internal fun recordLengthLabel(sec: Int): String =
    if (sec >= dev.dpvr.g5.core.AutoCaptureController.GLASS_MAX_RECORD_SEC) {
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
        android.provider.DocumentsContract.getTreeDocumentId(Uri.parse(uri))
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
