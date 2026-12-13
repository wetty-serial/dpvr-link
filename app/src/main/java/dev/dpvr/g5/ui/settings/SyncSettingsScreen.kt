package dev.dpvr.g5.ui.settings

import android.Manifest
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.SnackbarResult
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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.dpvr.g5.R
import dev.dpvr.g5.core.LocationLog
import dev.dpvr.g5.core.SettingsRepository
import dev.dpvr.g5.ui.LocalSnackbarHostState
import dev.dpvr.g5.ui.theme.Spacing
import dev.dpvr.g5.wifi.MediaExport
import kotlinx.coroutines.launch

/** 同期・保存: 写真／動画の自動取得・保存先・位置記録。 */
@Composable
fun SyncSettingsScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val repository = remember { SettingsRepository.get(context) }
    val settings by repository.settings.collectAsStateWithLifecycle()
    val snackbar = LocalSnackbarHostState.current
    val scope = rememberCoroutineScope()
    var showBackgroundLocation by rememberSaveable { mutableStateOf(false) }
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

    val folderLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        runCatching { context.contentResolver.takePersistableUriPermission(uri, flags) }
        repository.persist("exportTreeUri") {
            setExportTreeUri(uri.toString())
            MediaExport.copyLibraryAsync(context, uri.toString())
        }
    }
    val backgroundLocationLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            repository.persist("locationLog") { setLocationLog(true) }
        } else {
            repository.persist("locationLog") { setLocationLog(false) }
            showPermissionDenied()
        }
    }
    val locationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { granted ->
        val fineOrCoarse = granted[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
            granted[Manifest.permission.ACCESS_COARSE_LOCATION] == true
        if (!fineOrCoarse) {
            repository.persist("locationLog") { setLocationLog(false) }
            showPermissionDenied()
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

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = Spacing.xl),
    ) {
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
                            TextButton(
                                onClick = {
                                    val old = settings.exportTreeUri
                                    runCatching {
                                        context.contentResolver.releasePersistableUriPermission(
                                            android.net.Uri.parse(old),
                                            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                                        )
                                    }
                                    repository.persist("exportTreeUri") { setExportTreeUri("") }
                                },
                            ) { Text(stringResource(R.string.settings_export_folder_clear)) }
                        }
                        FilledTonalButton(onClick = { folderLauncher.launch(null) }) {
                            Text(stringResource(R.string.settings_export_folder_pick))
                        }
                    }
                },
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
}
