package dev.dpvr.g5.ui.firstrun

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.dpvr.g5.R
import dev.dpvr.g5.core.LocationLog
import dev.dpvr.g5.core.SettingsRepository
import dev.dpvr.g5.g5
import dev.dpvr.g5.ui.LocalSnackbarHostState
import dev.dpvr.g5.ui.findActivity
import dev.dpvr.g5.ui.home.BLE_PERMISSIONS
import dev.dpvr.g5.ui.home.PairingDialog
import dev.dpvr.g5.ui.home.SETUP_PERMISSIONS
import dev.dpvr.g5.ui.home.missingPermissions
import dev.dpvr.g5.ui.settings.SwitchItem
import dev.dpvr.g5.ui.settings.folderLabel
import dev.dpvr.g5.ui.settings.openAppSettings
import dev.dpvr.g5.ui.settings.persist
import dev.dpvr.g5.ui.theme.Spacing
import dev.dpvr.g5.wifi.MediaExport
import io.github.wettyserial.g5.state.ConnectionState
import kotlinx.coroutines.launch

/** 初回設定の画面ルート。未登録の初回起動だけ自動で開く。 */
object FirstRunRoutes {
    const val ROOT = "firstrun"
}

private const val STEP_COUNT = 6
private const val STEP_START = 0
private const val STEP_PERMISSION = 1
private const val STEP_PAIR = 2
private const val STEP_STORAGE = 3
private const val STEP_SYNC = 4
private const val STEP_DONE = 5

/**
 * 初回設定（6 段階）。未登録かつ初回完了フラグ未設定のときだけ自動で開き、
 * 途中離脱はホーム上部のバナーから再開する。
 */
@Composable
fun FirstRunScreen(onFinished: () -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val repository = remember { SettingsRepository.get(context) }
    val settings by repository.settings.collectAsStateWithLifecycle()
    val connection by g5.connection.collectAsStateWithLifecycle()
    val snackbar = LocalSnackbarHostState.current
    val scope = rememberCoroutineScope()
    var step by rememberSaveable { mutableIntStateOf(STEP_START) }
    var permissionTick by remember { mutableIntStateOf(0) }
    var associated by remember { mutableStateOf(g5.pairing.association() != null) }
    var showPairing by rememberSaveable { mutableStateOf(false) }
    var showBackgroundLocation by rememberSaveable { mutableStateOf(false) }

    // 途中離脱しても再開できるよう、開いた時点で開始済みにする
    LaunchedEffect(Unit) { repository.setFirstRunStarted(true) }

    val denied = stringResource(R.string.first_run_permission_denied)
    fun requireSettings() {
        scope.launch {
            val result = snackbar.showSnackbar(
                message = denied,
                actionLabel = context.getString(R.string.setup_app_settings),
            )
            if (result == SnackbarResult.ActionPerformed) openAppSettings(context)
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { granted ->
        permissionTick++
        if (!granted.values.all { it }) requireSettings()
    }
    val folderLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        runCatching { context.contentResolver.takePersistableUriPermission(uri, flags) }
        repository.persist("firstRunExportTreeUri") {
            setExportTreeUri(uri.toString())
            MediaExport.copyLibraryAsync(context, uri.toString())
        }
    }
    val backgroundLocationLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        repository.persist("firstRunLocation") { setLocationLog(granted) }
        if (!granted) requireSettings()
    }
    val locationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { granted ->
        val fineOrCoarse = granted[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
            granted[Manifest.permission.ACCESS_COARSE_LOCATION] == true
        if (!fineOrCoarse) {
            repository.persist("firstRunLocation") { setLocationLog(false) }
            requireSettings()
        } else if (LocationLog.hasBackgroundPermission(context)) {
            repository.persist("firstRunLocation") { setLocationLog(true) }
        } else {
            showBackgroundLocation = true
        }
    }
    fun toggleLocationLog(on: Boolean) {
        if (!on) {
            repository.persist("firstRunLocation") { setLocationLog(false) }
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
            else -> repository.persist("firstRunLocation") { setLocationLog(true) }
        }
    }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        associated = g5.pairing.association() != null
        permissionTick++
    }

    BackHandler {
        if (step > STEP_START) step-- else onFinished()
    }

    val permissions = remember(permissionTick) {
        listOf(
            R.string.first_run_permission_bt to Manifest.permission.BLUETOOTH_CONNECT,
            R.string.first_run_permission_wifi to Manifest.permission.NEARBY_WIFI_DEVICES,
            R.string.first_run_permission_notify to Manifest.permission.POST_NOTIFICATIONS,
        ).map { (label, permission) ->
            label to (context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED)
        }
    }

    Column(modifier = modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = Spacing.lg, end = Spacing.sm, top = Spacing.md),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(R.string.first_run_title),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = stringResource(R.string.first_run_step, step + 1),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            TextButton(
                onClick = {
                    repository.persist("firstRunDone") { setFirstRunDone(true) }
                    onFinished()
                },
            ) { Text(stringResource(R.string.first_run_skip)) }
        }
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Spacing.lg),
        ) {
            when (step) {
                STEP_START -> StartStep()
                STEP_PERMISSION -> PermissionStep(
                    permissions = permissions,
                    onGrant = { permissionLauncher.launch(SETUP_PERMISSIONS.toTypedArray()) },
                )
                STEP_PAIR -> PairStep(
                    associated = associated,
                    connection = connection,
                    onRegister = {
                        val missing = context.missingPermissions(BLE_PERMISSIONS)
                        if (missing.isNotEmpty()) {
                            permissionLauncher.launch(missing.toTypedArray())
                        } else {
                            showPairing = true
                        }
                    },
                )
                STEP_STORAGE -> StorageStep(
                    folder = folderLabel(settings.exportTreeUri),
                    onPick = { folderLauncher.launch(null) },
                    onUseAppOnly = { step = STEP_SYNC },
                )
                STEP_SYNC -> SyncStep(
                    photos = settings.autoSyncPhotos,
                    videos = settings.autoSyncVideos,
                    location = settings.locationLog,
                    onPhotos = { repository.persist("firstRunSync") { setAutoSyncPhotos(it) } },
                    onVideos = { repository.persist("firstRunSync") { setAutoSyncVideos(it) } },
                    onLocation = { toggleLocationLog(it) },
                )
                else -> DoneStep()
            }
        }
        HorizontalDivider()
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Spacing.lg, vertical = Spacing.md),
            horizontalArrangement = Arrangement.spacedBy(Spacing.md),
        ) {
            if (step > STEP_START) {
                TextButton(onClick = { step-- }) {
                    Text(stringResource(R.string.first_run_back))
                }
            }
            Spacer(Modifier.weight(1f))
            Button(
                onClick = {
                    if (step < STEP_DONE) {
                        step++
                    } else {
                        repository.persist("firstRunDone") { setFirstRunDone(true) }
                        onFinished()
                    }
                },
            ) {
                Text(
                    stringResource(
                        when (step) {
                            STEP_START -> R.string.first_run_start
                            STEP_DONE -> R.string.first_run_done_home
                            else -> R.string.first_run_next
                        },
                    ),
                )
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

@Composable
private fun StepTitle(@androidx.annotation.StringRes title: Int, @androidx.annotation.StringRes body: Int) {
    Text(
        text = stringResource(title),
        style = MaterialTheme.typography.headlineSmall,
        modifier = Modifier.padding(top = Spacing.xl, bottom = Spacing.sm),
    )
    Text(
        text = stringResource(body),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(bottom = Spacing.lg),
    )
}

@Composable
private fun StartStep() {
    StepTitle(R.string.first_run_start_title, R.string.first_run_start_body)
}

@Composable
private fun PermissionStep(
    permissions: List<Pair<Int, Boolean>>,
    onGrant: () -> Unit,
) {
    StepTitle(R.string.first_run_permission_title, R.string.first_run_permission_body)
    permissions.forEach { (label, granted) ->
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
    Row(modifier = Modifier.padding(top = Spacing.md)) {
        FilledTonalButton(onClick = onGrant) {
            Text(stringResource(R.string.setup_permission_grant))
        }
    }
}

@Composable
private fun PairStep(
    associated: Boolean,
    connection: ConnectionState,
    onRegister: () -> Unit,
) {
    StepTitle(R.string.first_run_pair_title, R.string.first_run_pair_body)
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
    ListItem(
        headlineContent = { Text(stringResource(R.string.first_run_pair_connection)) },
        trailingContent = {
            Text(
                text = stringResource(
                    when (connection) {
                        ConnectionState.READY -> R.string.status_connected
                        ConnectionState.CONNECTING -> R.string.status_connecting
                        ConnectionState.DISCONNECTED -> R.string.status_disconnected
                    },
                ),
                style = MaterialTheme.typography.bodyMedium,
            )
        },
    )
    Row(modifier = Modifier.padding(top = Spacing.md)) {
        FilledTonalButton(onClick = onRegister) {
            Text(stringResource(R.string.settings_association))
        }
    }
}

@Composable
private fun StorageStep(
    folder: String?,
    onPick: () -> Unit,
    onUseAppOnly: () -> Unit,
) {
    StepTitle(R.string.first_run_storage_title, R.string.first_run_storage_body)
    if (folder != null) {
        Text(
            text = stringResource(R.string.first_run_storage_selected, folder),
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(bottom = Spacing.md),
        )
    }
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
        FilledTonalButton(onClick = onPick) {
            Text(stringResource(R.string.first_run_storage_pick))
        }
        TextButton(onClick = onUseAppOnly) {
            Text(stringResource(R.string.first_run_storage_app))
        }
    }
}

@Composable
private fun SyncStep(
    photos: Boolean,
    videos: Boolean,
    location: Boolean,
    onPhotos: (Boolean) -> Unit,
    onVideos: (Boolean) -> Unit,
    onLocation: (Boolean) -> Unit,
) {
    StepTitle(R.string.first_run_sync_title, R.string.settings_section_sync_save)
    SwitchItem(R.string.settings_sync_photos, R.string.settings_sync_photos_hint, photos, onPhotos)
    SwitchItem(R.string.settings_sync_videos, R.string.settings_sync_videos_hint, videos, onVideos)
    SwitchItem(R.string.settings_location_log, R.string.first_run_location_hint, location, onLocation)
}

@Composable
private fun DoneStep() {
    StepTitle(R.string.first_run_done_title, R.string.first_run_done_body)
}
