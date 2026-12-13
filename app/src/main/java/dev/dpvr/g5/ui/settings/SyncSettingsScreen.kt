package dev.dpvr.g5.ui.settings

import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.dpvr.g5.R
import dev.dpvr.g5.core.SettingsRepository
import dev.dpvr.g5.ui.LocalSnackbarHostState
import dev.dpvr.g5.ui.theme.Spacing

/** 同期・保存: 写真／動画の自動取得・保存先・位置記録。 */
@Composable
fun SyncSettingsScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val repository = remember { SettingsRepository.get(context) }
    val settings by repository.settings.collectAsStateWithLifecycle()
    val snackbar = LocalSnackbarHostState.current
    val scope = rememberCoroutineScope()
    val permissionMessage = stringResource(R.string.setup_permission_grant)

    val pickExportFolder = rememberExportFolderPicker(repository, "exportTreeUri")
    val toggleLocationLog = rememberLocationLogToggle(repository, "locationLog") {
        scope.showPermissionDeniedSnackbar(context, snackbar, permissionMessage)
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
                                            Uri.parse(old),
                                            TREE_URI_FLAGS,
                                        )
                                    }
                                    repository.persist("exportTreeUri") { setExportTreeUri("") }
                                },
                            ) { Text(stringResource(R.string.settings_export_folder_clear)) }
                        }
                        FilledTonalButton(onClick = pickExportFolder) {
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
                onChange = toggleLocationLog,
            )
        }
    }
}
