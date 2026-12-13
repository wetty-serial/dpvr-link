package dev.dpvr.g5.ui.settings

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings as AndroidSettings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import dev.dpvr.g5.R
import dev.dpvr.g5.g5
import dev.dpvr.g5.ui.LocalSnackbarHostState
import dev.dpvr.g5.ui.findActivity
import dev.dpvr.g5.ui.home.BLE_PERMISSIONS
import dev.dpvr.g5.ui.home.PairingDialog
import dev.dpvr.g5.ui.home.SETUP_PERMISSIONS
import dev.dpvr.g5.ui.home.missingPermissions
import dev.dpvr.g5.ui.theme.Spacing
import kotlinx.coroutines.launch

/** 機器接続: 登録状態・機種名・権限状態・登録／解除。 */
@Composable
// 権限は MainActivity の起動時に一括要求する。端末専用アプリなので実行時チェックは起動時の要求に寄せる。
@SuppressLint("MissingPermission")
fun DeviceSettingsScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    var associated by remember { mutableStateOf(g5.pairing.association() != null) }
    var deviceName by remember { mutableStateOf(g5.pairing.bondedDevice()?.name.orEmpty()) }
    var showUnbind by rememberSaveable { mutableStateOf(false) }
    var showPairing by rememberSaveable { mutableStateOf(false) }
    var permissionTick by remember { mutableIntStateOf(0) }
    val snackbar = LocalSnackbarHostState.current
    val scope = rememberCoroutineScope()
    val permissionMessage = stringResource(R.string.setup_permission_grant)

    fun showPermissionDenied() {
        scope.launch {
            val result = snackbar.showSnackbar(
                message = permissionMessage,
                actionLabel = context.getString(R.string.setup_app_settings),
            )
            if (result == SnackbarResult.ActionPerformed) openAppSettings(context)
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { granted ->
        permissionTick++
        if (granted.values.all { it }) {
            showPairing = true
        } else {
            showPermissionDenied()
        }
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
        permissionTick++
    }

    val permissions = remember(permissionTick) {
        listOf(
            R.string.settings_permission_bt to Manifest.permission.BLUETOOTH_CONNECT,
            R.string.settings_permission_wifi to Manifest.permission.NEARBY_WIFI_DEVICES,
            R.string.settings_permission_notify to Manifest.permission.POST_NOTIFICATIONS,
        ).map { (label, permission) ->
            label to (context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED)
        }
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
                // 未登録では解除できない（§3 U11-②）。
                TextButton(onClick = { showUnbind = true }, enabled = associated) {
                    Text(stringResource(R.string.settings_unbind))
                }
            }
        }
        item { HorizontalDivider() }
        item { SettingsSectionHeader(R.string.settings_permission) }
        permissions.forEach { (label, granted) ->
            item {
                ListItem(
                    headlineContent = { Text(stringResource(label)) },
                    trailingContent = {
                        Text(
                            text = stringResource(
                                if (granted) R.string.settings_permission_granted else R.string.settings_permission_missing,
                            ),
                            color = if (granted) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.error
                            },
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    },
                )
            }
        }
        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Spacing.lg, vertical = Spacing.md),
            ) {
                FilledTonalButton(
                    onClick = {
                        val missing = context.missingPermissions(SETUP_PERMISSIONS)
                        if (missing.isEmpty()) {
                            permissionTick++
                        } else {
                            permissionLauncher.launch(missing.toTypedArray())
                        }
                    },
                ) {
                    Text(stringResource(R.string.setup_permission_grant))
                }
            }
        }
    }

    if (showPairing) {
        PairingDialog(
            onDismiss = { showPairing = false },
            onStart = {
                showPairing = false
                runCatching { context.findActivity()?.let { g5.pairing.associate(it) } }
                    .onFailure { scope.launch { snackbar.showSnackbar(context.getString(R.string.failed)) } }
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
