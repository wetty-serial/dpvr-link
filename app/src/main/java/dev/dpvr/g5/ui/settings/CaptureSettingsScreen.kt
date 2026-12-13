package dev.dpvr.g5.ui.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.dpvr.g5.R
import dev.dpvr.g5.core.SettingsRepository
import dev.dpvr.g5.core.VolumeGuard
import dev.dpvr.g5.g5
import dev.dpvr.g5.ui.home.AUTO_CAPTURE_BATTERY_STEPS
import dev.dpvr.g5.ui.home.VolumeCard
import dev.dpvr.g5.ui.theme.Spacing
import io.github.wettyserial.g5.state.ConnectionState

/** 撮影設定: 録画長・自動撮影の電池停止・音量既定値。 */
@Composable
fun CaptureSettingsScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val repository = remember { SettingsRepository.get(context) }
    val settings by repository.settings.collectAsStateWithLifecycle()
    val caps by g5.capabilities.collectAsStateWithLifecycle()
    val connection by g5.connection.collectAsStateWithLifecycle()
    val glassVolume by g5.volume.collectAsStateWithLifecycle()

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = Spacing.xl),
    ) {
        if (caps.hasVideo) {
            item {
                RecordLengthItem(
                    sec = caps.recordSec,
                    enabled = connection == ConnectionState.READY,
                    onSelect = { g5.commands.dangerous.recordLength(it) },
                )
                HorizontalDivider()
            }
        }
        item {
            BatteryStopItem(
                percent = settings.autoCaptureMinBatteryPercent,
                onChange = { repository.persist("autoCaptureMinBattery") { setAutoCaptureMinBatteryPercent(it) } },
            )
            HorizontalDivider()
        }
        item {
            VolumeCard(
                media = if (settings.glassVolumeMuted) 0 else glassVolume?.media ?: settings.glassVolumeMedia,
                muted = settings.glassVolumeMuted,
                connected = connection == ConnectionState.READY,
                onMediaChange = { value ->
                    repository.persist("glassVolumeMedia") { setGlassVolumeMedia(value) }
                    VolumeGuard.setMedia(value, muted = settings.glassVolumeMuted)
                },
                onMutedChange = { muted ->
                    repository.persist("glassVolumeMuted") { setGlassVolumeMuted(muted) }
                    val keepMedia = glassVolume?.media ?: settings.glassVolumeMedia
                    val keepNotify = glassVolume?.notification ?: settings.glassVolumeNotify
                    VolumeGuard.setMuted(muted, keepMedia, keepNotify)
                },
            )
        }
    }
}

@Composable
private fun BatteryStopItem(percent: Int, onChange: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val current = AUTO_CAPTURE_BATTERY_STEPS.minByOrNull { kotlin.math.abs(it - percent) } ?: 0
    ListItem(
        headlineContent = { Text(stringResource(R.string.auto_capture_battery_stop)) },
        supportingContent = { Text(stringResource(R.string.auto_capture_battery_caution)) },
        trailingContent = {
            Box {
                TextButton(onClick = { open = true }) { Text(batteryLabel(current)) }
                DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                    AUTO_CAPTURE_BATTERY_STEPS.forEach { step ->
                        DropdownMenuItem(
                            text = { Text(batteryLabel(step)) },
                            onClick = { open = false; onChange(step) },
                        )
                    }
                }
            }
        },
    )
}

@Composable
private fun batteryLabel(percent: Int): String =
    if (percent <= 0) stringResource(R.string.auto_capture_battery_off)
    else stringResource(R.string.auto_capture_battery_percent, percent)
