package dev.dpvr.g5.ui.home

import dev.dpvr.g5.g5

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.SystemClock
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.dpvr.g5.R
import io.github.wettyserial.g5.state.Battery
import io.github.wettyserial.g5.state.Capabilities
import dev.dpvr.g5.core.AutoCaptureController
import dev.dpvr.g5.core.AutoCaptureMode
import dev.dpvr.g5.core.AutoCapturePhase
import dev.dpvr.g5.core.AutoCaptureState
import dev.dpvr.g5.core.CaptureController
import dev.dpvr.g5.core.SettingsRepository
import dev.dpvr.g5.core.VolumeGuard
import dev.dpvr.g5.core.autoCaptureElapsedSec
import dev.dpvr.g5.core.autoCaptureModeLabelRes
import io.github.wettyserial.g5.state.CaptureState
import io.github.wettyserial.g5.state.ConnectionState
import io.github.wettyserial.g5.state.DeviceSeries
import io.github.wettyserial.g5.state.WearState
import dev.dpvr.g5.ui.LocalSnackbarHostState
import dev.dpvr.g5.ui.MediaThumbnail
import dev.dpvr.g5.ui.findActivity
import dev.dpvr.g5.ui.rememberMediaImageLoader
import io.github.wettyserial.g5.wifi.G5WifiClient
import dev.dpvr.g5.wifi.LocalMedia
import dev.dpvr.g5.wifi.MediaLibrary
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import dev.dpvr.g5.ui.theme.Spacing

/** セットアップカードが要求する権限（§1.2-7 / U6）。RECORD_AUDIO は AI 音声利用時だけ要求する。 */
internal val SETUP_PERMISSIONS: List<String> = listOf(
    Manifest.permission.BLUETOOTH_SCAN,
    Manifest.permission.BLUETOOTH_CONNECT,
    Manifest.permission.POST_NOTIFICATIONS,
    // Wi-Fi Direct / AP の実行に必須（未付与だと P2P が SecurityException で落ちる）
    Manifest.permission.NEARBY_WIFI_DEVICES,
)

/** 関連付け・接続に必須の権限。POST_NOTIFICATIONS が無くても常駐は動くため含めない。 */
internal val BLE_PERMISSIONS: List<String> = listOf(
    Manifest.permission.BLUETOOTH_SCAN,
    Manifest.permission.BLUETOOTH_CONNECT,
)

internal fun Context.missingPermissions(permissions: List<String>): List<String> =
    permissions.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }

/** セットアップカードの表示条件（§1.2-7 / U6-②）: 未関連付け、または必須権限の不足。 */
internal fun needsSetup(associated: Boolean, missingPermissions: List<String>): Boolean =
    !associated || missingPermissions.isNotEmpty()

/** 接続カードの表示状態（§1.2-8 / U7-①）。CONNECTING は初回試行と再接続を区別する。 */
internal enum class ConnectionLabel { CONNECTED, CONNECTING, RECONNECTING, DISCONNECTED }

internal fun connectionLabel(connection: ConnectionState, everReady: Boolean): ConnectionLabel = when {
    connection == ConnectionState.READY -> ConnectionLabel.CONNECTED
    connection == ConnectionState.CONNECTING && everReady -> ConnectionLabel.RECONNECTING
    connection == ConnectionState.CONNECTING -> ConnectionLabel.CONNECTING
    else -> ConnectionLabel.DISCONNECTED
}

/** 電池アイコンの帯（§1.2-8 / U7-③）。20% 以下は充電中でも警告色。 */
internal enum class BatteryLevel { ALERT, CHARGING, LOW, MEDIUM, HIGH, FULL }

internal fun batteryLevel(percent: Int, charging: Boolean): BatteryLevel = when {
    percent <= 20 -> BatteryLevel.ALERT
    charging -> BatteryLevel.CHARGING
    percent <= 40 -> BatteryLevel.LOW
    percent <= 70 -> BatteryLevel.MEDIUM
    percent <= 90 -> BatteryLevel.HIGH
    else -> BatteryLevel.FULL
}

/** 能力判定前（未接続）はボタンを出し、無効表示で能力を示す（§1.2-9 / U7-④）。 */
private val Capabilities.photoAvailable: Boolean get() = hasCamera || series == DeviceSeries.UNKNOWN
private val Capabilities.videoAvailable: Boolean get() = hasVideo || series == DeviceSeries.UNKNOWN
private val Capabilities.audioAvailable: Boolean get() = hasAudioRecord || series == DeviceSeries.UNKNOWN

/** ホームの表示状態。スクリーンショットと Preview のために Composable から状態を切り離す。 */
internal data class HomeUiState(
    val deviceName: String = "DPVR",
    val connection: ConnectionState = ConnectionState.DISCONNECTED,
    val everReady: Boolean = false,
    val battery: Battery? = null,
    val wear: WearState = WearState.UNKNOWN,
    val hasWearDetect: Boolean = true,
    val capture: CaptureState = CaptureState(),
    val caps: Capabilities = Capabilities(),
    val transferActive: Boolean = false,
    val transferDone: Int? = null,
    val transferTotal: Int? = null,
    val autoCapture: AutoCaptureState = AutoCaptureState(),
    val volumeMedia: Int = 8,
    val volumeMuted: Boolean = false,
    val recent: List<LocalMedia> = emptyList(),
    val permissionsMissing: Boolean = false,
    val blePermissionsMissing: Boolean = false,
    val permanentlyDenied: Boolean = false,
    val associated: Boolean = true,
    val firstRunResume: Boolean = false,
)

/**
 * ホーム。セットアップカード・接続状態カード・操作パネル・最新メディア。
 * 前面の間だけ GlassRepository のポーリングを回す。
 */
@Composable
// 権限はセットアップカードから要求する。端末専用アプリなので、画面側の実行時チェックはカードの表示条件に寄せる。
@SuppressLint("MissingPermission")
fun HomeScreen(
    onShowAll: () -> Unit,
    modifier: Modifier = Modifier,
    onFirstRunResume: () -> Unit = {},
) {
    val context = LocalContext.current
    val connection by g5.connection.collectAsStateWithLifecycle()
    val battery by g5.battery.collectAsStateWithLifecycle()
    val wear by g5.wear.collectAsStateWithLifecycle()
    val capture by g5.capture.collectAsStateWithLifecycle()
    val caps by g5.capabilities.collectAsStateWithLifecycle()
    val transferActive by g5.wifiTransferActive.collectAsStateWithLifecycle()
    val transfer by G5WifiClient.transfer.collectAsStateWithLifecycle()
    val autoCapture by AutoCaptureController.state.collectAsStateWithLifecycle()
    val glassVolume by g5.volume.collectAsStateWithLifecycle()
    val settingsRepo = remember(context) { SettingsRepository.get(context) }
    val appSettings by settingsRepo.settings.collectAsStateWithLifecycle()

    var associated by remember { mutableStateOf(g5.pairing.association() != null) }
    var everReady by remember { mutableStateOf(false) }
    var asked by rememberSaveable { mutableStateOf(false) }
    var showPairing by rememberSaveable { mutableStateOf(false) }
    var showAutoCapture by rememberSaveable { mutableStateOf(false) }
    var autoCaptureInitialMode by rememberSaveable { mutableStateOf(AutoCaptureMode.PHOTO_INTERVAL) }
    var lastAutoCaptureMode by rememberSaveable { mutableStateOf(AutoCaptureMode.PHOTO_INTERVAL) }
    // ON_RESUME のたびに進め、権限・機器名・関連付けを読み直す（§1.2-8 / U7-②）
    var resumeTick by remember { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()

    var recent by remember { mutableStateOf(emptyList<LocalMedia>()) }
    val doneKey = (transfer as? G5WifiClient.TransferState.Done)?.count

    val activity = context.findActivity()
    val missing = remember(resumeTick) { context.missingPermissions(SETUP_PERMISSIONS) }
    val permanentlyDenied = asked && activity != null &&
        missing.any { !activity.shouldShowRequestPermissionRationale(it) }
    val deviceName = remember(resumeTick, connection, associated) { g5.pairing.bondedDevice()?.name }
    val permissionLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            asked = true
            resumeTick++
            // 権限が揃ったらその場で常駐を起こす（許可したのに未接続のままにしない）
            startServiceIfReady(context)
        }
    val snackbar = LocalSnackbarHostState.current
    val photoSent = stringResource(R.string.home_capture_sent)
    val preparing = stringResource(R.string.common_preparing)

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        associated = g5.pairing.association() != null
        resumeTick++
    }
    LaunchedEffect(connection) {
        if (connection == ConnectionState.READY) everReady = true
    }
    LaunchedEffect(doneKey, resumeTick) {
        recent = withContext(Dispatchers.IO) { MediaLibrary.list(context).take(4) }
    }
    // 前面（STARTED）の間だけポーリングする。裏に回ったら止める
    LifecycleStartEffect(Unit) {
        g5.startPolling()
        onStopOrDispose { g5.stopPolling() }
    }

    HomeContent(
        state = HomeUiState(
            deviceName = deviceName ?: "DPVR",
            connection = connection,
            everReady = everReady,
            battery = battery,
            wear = wear,
            hasWearDetect = caps.hasWearDetect,
            capture = capture,
            caps = caps,
            transferActive = transferActive,
            transferDone = (transfer as? G5WifiClient.TransferState.Downloading)?.index,
            transferTotal = (transfer as? G5WifiClient.TransferState.Downloading)?.total,
            autoCapture = autoCapture,
            volumeMedia = if (appSettings.glassVolumeMuted) 0 else glassVolume?.media ?: appSettings.glassVolumeMedia,
            volumeMuted = appSettings.glassVolumeMuted,
            recent = recent,
            permissionsMissing = missing.isNotEmpty(),
            blePermissionsMissing = missing.any { it in BLE_PERMISSIONS },
            permanentlyDenied = permanentlyDenied,
            associated = associated,
            firstRunResume = appSettings.firstRunStarted && !appSettings.firstRunDone,
        ),
        onShowAll = onShowAll,
        onPermission = {
            if (permanentlyDenied) {
                context.startActivity(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", context.packageName, null),
                    ),
                )
            } else {
                asked = true
                permissionLauncher.launch(missing.toTypedArray())
            }
        },
        onAssociate = { showPairing = true },
        onTakePhoto = {
            // 能力未確定の間はグラスが黙って捨てるので「送信」を出さない
            if (caps.series == DeviceSeries.UNKNOWN) {
                scope.launch { snackbar.showSnackbar(preparing) }
            } else if (CaptureController.takePhoto()) {
                scope.launch { snackbar.showSnackbar(photoSent) }
            }
        },
        onToggleVideo = { CaptureController.toggleVideo() },
        onToggleAudio = { CaptureController.toggleAudioRec() },
        onOpenAutoCapture = { mode ->
            autoCaptureInitialMode = mode
            showAutoCapture = true
        },
        onStopAutoCapture = { AutoCaptureController.stop() },
        onVolumeChange = { value ->
            VolumeGuard.setMedia(value, muted = appSettings.glassVolumeMuted)
            scope.launch { settingsRepo.setGlassVolumeMedia(value) }
        },
        onVolumeMutedChange = { muted ->
            // 消音に入る直前の実値を覚える（グラス側のスワイプで変わった値を戻せるように）
            val keepMedia = glassVolume?.media ?: appSettings.glassVolumeMedia
            val keepNotify = glassVolume?.notification ?: appSettings.glassVolumeNotify
            if (muted) {
                scope.launch {
                    settingsRepo.setGlassVolumeMedia(keepMedia)
                    settingsRepo.setGlassVolumeNotify(keepNotify)
                }
            }
            VolumeGuard.setMuted(muted, keepMedia, keepNotify)
            scope.launch { settingsRepo.setGlassVolumeMuted(muted) }
        },
        onFirstRunResume = onFirstRunResume,
        modifier = modifier,
    )
    if (showPairing) {
        PairingDialog(
            onDismiss = { showPairing = false },
            onStart = {
                showPairing = false
                context.findActivity()?.let { g5.pairing.associate(it) }
            },
        )
    }
    if (showAutoCapture) {
        AutoCaptureDialog(
            state = autoCapture,
            initialMode = autoCaptureInitialMode,
            settings = appSettings,
            currentRecordSec = caps.recordSec,
            onDismiss = { showAutoCapture = false },
            onModeSelected = { lastAutoCaptureMode = it },
            onBatteryStopChange = { percent ->
                scope.launch { settingsRepo.setAutoCaptureMinBatteryPercent(percent) }
            },
            onStart = { mode, params, newRecordSec ->
                // 開始可否チェックを通ってから録画長（0x02）を送る
                val started = AutoCaptureController.start(mode, params) {
                    if (newRecordSec != null) {
                        g5.commands.dangerous.recordLength(newRecordSec)
                    }
                }
                lastAutoCaptureMode = mode
                showAutoCapture = false
                if (started) {
                    scope.launch {
                        when (mode) {
                            AutoCaptureMode.PHOTO_INTERVAL ->
                                settingsRepo.setAutoPhotoIntervalSec(params.intervalSec)
                            AutoCaptureMode.VIDEO_INTERVAL -> {
                                settingsRepo.setAutoVideoIntervalSec(params.intervalSec)
                                settingsRepo.setAutoVideoClipSec(params.clipSec)
                                settingsRepo.setAutoInfiniteTotalSec(params.totalSec)
                            }
                            // 連続動画は間隔を持たない（intervalSec=0 を保存すると次回の初期値が壊れる）
                            AutoCaptureMode.CONTINUOUS_VIDEO -> settingsRepo.setAutoVideoClipSec(params.clipSec)
                            AutoCaptureMode.INFINITE_VIDEO -> {
                                settingsRepo.setAutoVideoClipSec(params.clipSec)
                                settingsRepo.setAutoInfiniteTotalSec(params.totalSec)
                            }
                            AutoCaptureMode.INFINITE_AUDIO -> {
                                settingsRepo.setAutoAudioSegmentSec(params.segmentSec)
                                settingsRepo.setAutoInfiniteTotalSec(params.totalSec)
                            }
                        }
                    }
                } else {
                    val reason = autoCaptureRefusalMessage(context, AutoCaptureController.state.value)
                    scope.launch { snackbar.showSnackbar(reason) }
                }
            },
            onStop = {
                AutoCaptureController.stop()
                showAutoCapture = false
            },
        )
    }
}

/** 状態を受け取るホーム本体（スクリーンショット用に状態と副作用を分離）。 */
@Composable
internal fun HomeContent(
    state: HomeUiState,
    onShowAll: () -> Unit,
    onPermission: () -> Unit,
    onAssociate: () -> Unit,
    onTakePhoto: () -> Unit,
    onToggleVideo: () -> Unit,
    onToggleAudio: () -> Unit,
    onOpenAutoCapture: (AutoCaptureMode) -> Unit = {},
    onStopAutoCapture: () -> Unit = {},
    onOpenAudioCapturePopup: () -> Unit = {},
    onVolumeChange: (Int) -> Unit = {},
    onVolumeMutedChange: (Boolean) -> Unit = {},
    onFirstRunResume: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val loader = rememberMediaImageLoader()
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = Spacing.lg),
        verticalArrangement = Arrangement.spacedBy(Spacing.sm),
    ) {
        if (state.firstRunResume) {
            item {
                Card(
                    onClick = onFirstRunResume,
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = Spacing.lg),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = Spacing.md, vertical = Spacing.sm),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.first_run_resume),
                                style = MaterialTheme.typography.titleSmall,
                            )
                            Text(
                                text = stringResource(R.string.first_run_resume_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                            )
                        }
                        Text(
                            text = stringResource(R.string.first_run_next),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }
        }
        if (!state.associated || state.permissionsMissing) {
            item {
                Box(modifier = Modifier.padding(horizontal = Spacing.lg)) {
                    SetupCard(
                        permissionsMissing = state.permissionsMissing,
                        permanentlyDenied = state.permanentlyDenied,
                        associated = state.associated,
                        canAssociate = !state.associated && !state.blePermissionsMissing,
                        onPermission = onPermission,
                        onAssociate = onAssociate,
                    )
                }
            }
        }
        item {
            StatusBlock(
                connection = state.connection,
                everReady = state.everReady,
                battery = state.battery,
                wear = state.wear,
                hasWearDetect = state.hasWearDetect,
            )
        }
        if (state.caps.photoAvailable || state.caps.videoAvailable || state.caps.audioAvailable) {
            item {
                CaptureGroup(
                    capture = state.capture,
                    caps = state.caps,
                    connected = state.connection == ConnectionState.READY,
                    transferActive = state.transferActive,
                    onTakePhoto = onTakePhoto,
                    onToggleVideo = onToggleVideo,
                    onToggleAudio = onToggleAudio,
                    onOpenAutoCapture = onOpenAutoCapture,
                )
            }
            item {
                AutoCaptureRow(
                    autoCapture = state.autoCapture,
                    onOpenAutoCapture = onOpenAutoCapture,
                    onStopAutoCapture = onStopAutoCapture,
                )
            }
        }
        item {
            VolumeCard(
                media = state.volumeMedia,
                muted = state.volumeMuted,
                connected = state.connection == ConnectionState.READY,
                onMediaChange = onVolumeChange,
                onMutedChange = onVolumeMutedChange,
            )
        }
        if (state.caps.hasCamera || state.caps.series == DeviceSeries.UNKNOWN) {
            item {
                RecentMedia(
                    recent = state.recent,
                    loader = loader,
                    onShowAll = onShowAll,
                    transferDone = state.transferDone,
                    transferTotal = state.transferTotal,
                )
            }
        }
    }
}

/** 未関連付け・権限不足のときだけ最上部に出るインラインセットアップ（§1.2-7 / U6-②）。 */
@Composable
private fun SetupCard(
    permissionsMissing: Boolean,
    permanentlyDenied: Boolean,
    associated: Boolean,
    canAssociate: Boolean,
    onPermission: () -> Unit,
    onAssociate: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        ),
    ) {
        Column(modifier = Modifier.padding(Spacing.lg), verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            Text(stringResource(R.string.setup_title), style = MaterialTheme.typography.titleSmall)
            if (permissionsMissing) {
                Button(onClick = onPermission) {
                    Text(
                        stringResource(
                            if (permanentlyDenied) R.string.setup_app_settings else R.string.setup_permission_grant,
                        ),
                    )
                }
            }
            if (!associated) {
                Button(onClick = onAssociate, enabled = canAssociate) {
                    Text(stringResource(R.string.associate))
                }
            }
        }
    }
}

/** 関連付け前の確認。5 秒長押しの手順を明記する（§1.2-7 / U6-②）。 */
@Composable
internal fun PairingDialog(onDismiss: () -> Unit, onStart: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.associate)) },
        text = { Text(stringResource(R.string.setup_pairing_hint)) },
        confirmButton = {
            TextButton(onClick = onStart) { Text(stringResource(R.string.setup_pairing_start)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}

@Composable
private fun StatusBlock(
    connection: ConnectionState,
    everReady: Boolean,
    battery: Battery?,
    wear: WearState,
    hasWearDetect: Boolean,
) {
    val label = connectionLabel(connection, everReady)
    val connected = label == ConnectionLabel.CONNECTED
    val status = stringResource(
        when (label) {
            ConnectionLabel.CONNECTED -> R.string.status_connected
            ConnectionLabel.CONNECTING -> R.string.status_connecting
            ConnectionLabel.RECONNECTING -> R.string.status_reconnecting
            ConnectionLabel.DISCONNECTED -> R.string.status_disconnected
        },
    )
    // 未接続の電池・装着は古い値なので出さない
    val shown = battery.takeIf { connected }
    val percent = shown?.percent?.coerceIn(0, 100)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Spacing.lg)
            .height(72.dp)
            .clip(RoundedCornerShape(28.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh),
    ) {
        if (percent != null && percent > 0) {
            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .fillMaxWidth(percent / 100f)
                    .background(MaterialTheme.colorScheme.primaryContainer),
            )
        }
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = Spacing.lg),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = status,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (hasWearDetect) {
                    Text(
                        text = wearLabel(wear, connected),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (label == ConnectionLabel.CONNECTING || label == ConnectionLabel.RECONNECTING) {
                CircularProgressIndicator(
                    modifier = Modifier.size(20.dp),
                    strokeWidth = Spacing.stroke,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                )
                Spacer(Modifier.width(Spacing.sm))
            }
            BatteryPercent(percent)
        }
    }
}

/** 残量は数字だけを大きく、% を小さく添える（等幅数字で桁揺れを防ぐ）。 */
@Composable
private fun BatteryPercent(percent: Int?) {
    val style = MaterialTheme.typography.displaySmall.copy(
        fontSize = 36.sp,
        lineHeight = 44.sp,
        fontWeight = FontWeight.Normal,
        fontFeatureSettings = "tnum",
    )
    Text(
        text = buildAnnotatedString {
            append(percent?.toString() ?: "—")
            if (percent != null) {
                withStyle(SpanStyle(fontSize = 20.sp)) { append("%") }
            }
        },
        style = style,
        color = MaterialTheme.colorScheme.onPrimaryContainer,
        maxLines = 1,
    )
}

@Composable
private fun CaptureGroup(
    capture: CaptureState,
    caps: Capabilities,
    connected: Boolean,
    transferActive: Boolean,
    onTakePhoto: () -> Unit,
    onToggleVideo: () -> Unit,
    onToggleAudio: () -> Unit,
    onOpenAutoCapture: (AutoCaptureMode) -> Unit,
) {
    val haptics = LocalHapticFeedback.current
    val enabled = connected && !transferActive
    fun tap(action: () -> Unit) {
        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
        action()
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Spacing.lg)
            .height(360.dp),
        horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
    ) {
        if (caps.photoAvailable) {
            ShootKey(
                label = stringResource(R.string.capture_photo),
                enabled = enabled,
                onClick = { tap(onTakePhoto) },
                onLongClick = { tap { onOpenAutoCapture(AutoCaptureMode.PHOTO_INTERVAL) } },
                modifier = Modifier.weight(1.3f),
            )
        } else {
            Spacer(Modifier.weight(1.3f))
        }
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight(),
            verticalArrangement = Arrangement.spacedBy(Spacing.xs),
        ) {
            if (caps.videoAvailable) {
                VideoKey(
                    label = stringResource(if (capture.video) R.string.capture_video_stop else R.string.capture_video),
                    active = capture.video,
                    enabled = enabled,
                    onClick = { tap(onToggleVideo) },
                    onLongClick = { tap { onOpenAutoCapture(AutoCaptureMode.INFINITE_VIDEO) } },
                    modifier = Modifier.weight(1f),
                )
            } else {
                Spacer(Modifier.weight(1f))
            }
            if (caps.audioAvailable) {
                AudioKey(
                    label = stringResource(if (capture.audio) R.string.capture_audio_stop else R.string.capture_audio),
                    active = capture.audio,
                    enabled = enabled,
                    onClick = { tap(onToggleAudio) },
                    onLongClick = { tap { onOpenAutoCapture(AutoCaptureMode.INFINITE_AUDIO) } },
                    modifier = Modifier.weight(1f),
                )
            } else {
                Spacer(Modifier.weight(1f))
            }
        }
    }
}

/** 左の撮影キー。primary 塗りに onPrimary の輪を置く。長押しで間隔写真の自動撮影。 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ShootKey(
    label: String,
    enabled: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val container = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHigh
    val content = if (enabled) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
    Surface(
        modifier = modifier.fillMaxHeight(),
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 8.dp, bottomEnd = 8.dp, bottomStart = 28.dp),
        color = container,
        contentColor = content,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .combinedClickable(
                    enabled = enabled,
                    role = Role.Button,
                    onClick = onClick,
                    onLongClick = onLongClick,
                )
                .padding(Spacing.md),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Box(modifier = Modifier.size(88.dp).border(6.dp, content, CircleShape))
            Spacer(Modifier.height(18.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.titleLarge.copy(
                    fontSize = 28.sp,
                    lineHeight = 34.sp,
                    fontWeight = FontWeight.Medium,
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** 右上の録画キー。録画中は error 塗り＋経過、待機は secondaryContainer に朱点。 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun VideoKey(
    label: String,
    active: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val container = when {
        !enabled -> MaterialTheme.colorScheme.surfaceContainerHigh
        active -> MaterialTheme.colorScheme.error
        else -> MaterialTheme.colorScheme.secondaryContainer
    }
    val content = when {
        !enabled -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
        active -> MaterialTheme.colorScheme.onError
        else -> MaterialTheme.colorScheme.onSecondaryContainer
    }
    val elapsed = elapsedLabel(active, "video")
    Surface(
        modifier = modifier.fillMaxHeight(),
        shape = RoundedCornerShape(topStart = 8.dp, topEnd = 28.dp, bottomEnd = 8.dp, bottomStart = 8.dp),
        color = container,
        contentColor = content,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .combinedClickable(
                    enabled = enabled,
                    role = Role.Button,
                    onClick = onClick,
                    onLongClick = onLongClick,
                )
                .padding(Spacing.sm),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            if (active) {
                Text(label, style = KeyLabelStyle(), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(elapsed, style = TimerTextStyle())
            } else {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Box(Modifier.size(8.dp).background(MaterialTheme.colorScheme.error, CircleShape))
                    Text(label, style = KeyLabelStyle(), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

/** 右下の録音キー。録音中は error 色（既存どおり本体の赤に合わせる）。 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun AudioKey(
    label: String,
    active: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val container = when {
        !enabled -> MaterialTheme.colorScheme.surfaceContainerHigh
        active -> MaterialTheme.colorScheme.error
        else -> MaterialTheme.colorScheme.secondaryContainer
    }
    val content = when {
        !enabled -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
        active -> MaterialTheme.colorScheme.onError
        else -> MaterialTheme.colorScheme.onSecondaryContainer
    }
    val elapsed = elapsedLabel(active, "audio")
    Surface(
        modifier = modifier.fillMaxHeight(),
        shape = RoundedCornerShape(topStart = 8.dp, topEnd = 8.dp, bottomEnd = 28.dp, bottomStart = 8.dp),
        color = container,
        contentColor = content,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .combinedClickable(
                    enabled = enabled,
                    role = Role.Button,
                    onClick = onClick,
                    onLongClick = onLongClick,
                )
                .padding(Spacing.sm),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Text(label, style = KeyLabelStyle(), maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (active) {
                Text(
                    text = elapsed,
                    style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                )
            }
        }
    }
}

@Composable
private fun KeyLabelStyle() = MaterialTheme.typography.titleLarge.copy(
    fontSize = 22.sp,
    lineHeight = 28.sp,
    fontWeight = FontWeight.Medium,
)

@Composable
private fun TimerTextStyle() = MaterialTheme.typography.headlineMedium.copy(
    fontSize = 32.sp,
    lineHeight = 38.sp,
    fontFeatureSettings = "tnum",
    fontWeight = FontWeight.Medium,
)

/**
 * ボタン下の自動撮影行。実行中はモード・間隔・残り時間、停止は行内のボタン。
 * 未実行は既存の入口（自動）をシェブロン付きで出し、押すとダイアログを開く。
 */
@Composable
private fun AutoCaptureRow(
    autoCapture: AutoCaptureState,
    onOpenAutoCapture: (AutoCaptureMode) -> Unit,
    onStopAutoCapture: () -> Unit,
) {
    val mode = autoCapture.mode ?: AutoCaptureMode.PHOTO_INTERVAL
    val active = autoCapture.isActive && autoCapture.mode != null
    val modeText = stringResource(autoCaptureModeLabelRes(mode))
    val paramText = formatAutoCaptureParam(mode, autoCapture)
    val phaseText = when (autoCapture.phase) {
        AutoCapturePhase.PAUSED_TRANSFER -> stringResource(R.string.auto_capture_paused_transfer)
        AutoCapturePhase.WAITING_RECONNECT -> stringResource(R.string.auto_capture_waiting_reconnect)
        else -> null
    }
    val remaining = if (active) rememberAutoCaptureRemainingText(autoCapture) else null
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 64.dp)
            .clickable(role = Role.Button) { onOpenAutoCapture(mode) }
            .padding(horizontal = Spacing.xl),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = stringResource(if (active) R.string.auto_capture_title else R.string.auto_capture_entry),
                style = MaterialTheme.typography.bodyLarge,
            )
            if (active) {
                Text(
                    text = listOfNotNull(modeText, paramText, phaseText).joinToString("・"),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (active) {
            if (remaining != null) {
                Text(
                    text = remaining,
                    style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            TextButton(onClick = onStopAutoCapture) {
                Text(stringResource(R.string.auto_capture_stop))
            }
        } else {
            Icon(
                Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun formatAutoCaptureParam(mode: AutoCaptureMode, state: AutoCaptureState): String = when (mode) {
    AutoCaptureMode.PHOTO_INTERVAL,
    AutoCaptureMode.VIDEO_INTERVAL -> formatAutoCaptureDuration(state.params.intervalSec)
    AutoCaptureMode.CONTINUOUS_VIDEO -> formatAutoCaptureDuration(state.params.clipSec)
    AutoCaptureMode.INFINITE_VIDEO -> formatAutoCaptureDuration(state.params.totalSec, zeroAsUnlimited = true)
    AutoCaptureMode.INFINITE_AUDIO -> formatAutoCaptureDuration(state.params.segmentSec)
}

/** 合計時間があるモードだけ残り時間を 1 秒周期で返す（無制限は null）。 */
@Composable
private fun rememberAutoCaptureRemainingText(state: AutoCaptureState): String? {
    val totalSec = state.params.totalSec
    if (totalSec <= 0) return null
    var remainingSec by remember(state.startedAtMs) {
        mutableIntStateOf((totalSec - autoCaptureElapsedSec(state.startedAtMs)).coerceAtLeast(0))
    }
    LaunchedEffect(state.isActive, state.startedAtMs, totalSec) {
        if (!state.isActive) return@LaunchedEffect
        while (true) {
            remainingSec = (totalSec - autoCaptureElapsedSec(state.startedAtMs)).coerceAtLeast(0)
            delay(1_000L)
        }
    }
    return stringResource(R.string.auto_capture_remaining, formatAutoCaptureDuration(remainingSec))
}

/**
 * 録画・録音の開始時刻（プロセス内）。タブを移動してホームを作り直しても経過時間を続ける。
 * 録画中かどうかの真実は `g5.capture` 側で、ここは開始時刻だけを持つ。
 */
internal object CaptureClock {
    private val starts = ConcurrentHashMap<String, Long>()

    fun start(key: String) {
        starts.putIfAbsent(key, SystemClock.elapsedRealtime())
    }

    fun stop(key: String) {
        starts.remove(key)
    }

    fun elapsedMs(key: String): Long = starts[key]?.let { (SystemClock.elapsedRealtime() - it).coerceAtLeast(0L) } ?: 0L
}

/** active の間だけ 1 秒周期で mm:ss を返す。非 active は 00:00。 */
@Composable
private fun elapsedLabel(active: Boolean, key: String): String {
    var seconds by remember { mutableIntStateOf((CaptureClock.elapsedMs(key) / 1000).toInt()) }
    LaunchedEffect(active, key) {
        if (!active) {
            CaptureClock.stop(key)
            seconds = 0
            return@LaunchedEffect
        }
        CaptureClock.start(key)
        while (true) {
            seconds = (CaptureClock.elapsedMs(key) / 1000).toInt()
            delay(1_000)
        }
    }
    return "%02d:%02d".format(seconds / 60, seconds % 60)
}

/** 装着の表示。未接続・不明は「—」（古い装着状態を出さない）。 */
@Composable
private fun wearLabel(wear: WearState, connected: Boolean): String = when {
    !connected -> "—"
    wear == WearState.WORN -> stringResource(R.string.wear_worn)
    wear == WearState.NOT_WORN -> stringResource(R.string.wear_not_worn)
    else -> "—"
}

/** ホームの「最新」に並べる枠数（3 列の正方形サムネイル）。 */
private const val RECENT_SLOTS = 3

/** 権限が揃っていれば常駐サービスを起こす（許可直後に未接続のままにしない）。 */
@SuppressLint("MissingPermission")
private fun startServiceIfReady(context: Context) {
    val association = g5.pairing.association() ?: return
    if (context.missingPermissions(BLE_PERMISSIONS).isNotEmpty()) return
    g5.pairing.onAssociated()
}

private val ThumbShape = RoundedCornerShape(12.dp)
private val FirstThumbShape = RoundedCornerShape(topStart = 28.dp, topEnd = 12.dp, bottomEnd = 12.dp, bottomStart = 28.dp)
private val MoreShape = RoundedCornerShape(topStart = 12.dp, topEnd = 28.dp, bottomEnd = 28.dp, bottomStart = 12.dp)

@Composable
private fun RecentMedia(
    recent: List<LocalMedia>,
    loader: coil3.ImageLoader,
    onShowAll: () -> Unit,
    transferDone: Int?,
    transferTotal: Int?,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Spacing.lg)
            .height(96.dp),
        horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
    ) {
        if (recent.isEmpty()) {
            Box(
                modifier = Modifier
                    .weight(RECENT_SLOTS.toFloat())
                    .fillMaxHeight(),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    stringResource(R.string.media_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            recent.take(RECENT_SLOTS).forEachIndexed { index, media ->
                Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
                    MediaThumbnail(
                        media = media,
                        loader = loader,
                        modifier = Modifier
                            .fillMaxSize()
                            .clip(if (index == 0) FirstThumbShape else ThumbShape)
                            .clickable(role = Role.Button, onClick = onShowAll),
                    )
                    if (index == 0 && transferDone != null && transferTotal != null) {
                        Surface(
                            color = MaterialTheme.colorScheme.inverseSurface,
                            contentColor = MaterialTheme.colorScheme.inverseOnSurface,
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier
                                .align(Alignment.BottomStart)
                                .padding(Spacing.sm),
                        ) {
                            Text(
                                text = stringResource(R.string.transferring_progress, transferDone, transferTotal),
                                style = MaterialTheme.typography.labelSmall,
                                modifier = Modifier.padding(horizontal = Spacing.sm, vertical = 2.dp),
                            )
                        }
                    }
                }
            }
            // 3 件未満のときに 1 枚が太らないよう、残りは空きとして 1/4 幅を保つ
            repeat((RECENT_SLOTS - recent.size).coerceAtLeast(0)) {
                Spacer(Modifier.weight(1f))
            }
        }
        Surface(
            shape = MoreShape,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            contentColor = MaterialTheme.colorScheme.primary,
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight(),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .clip(MoreShape)
                    .clickable(role = Role.Button, onClick = onShowAll),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    stringResource(R.string.media_all),
                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Medium),
                )
            }
        }
    }
}
