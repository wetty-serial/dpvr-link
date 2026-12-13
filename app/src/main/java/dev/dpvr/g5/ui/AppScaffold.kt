package dev.dpvr.g5.ui

import dev.dpvr.g5.g5

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.BluetoothSearching
import androidx.compose.material.icons.filled.AutoAwesome as FilledAutoAwesome
import androidx.compose.material.icons.filled.BluetoothConnected
import androidx.compose.material.icons.filled.BluetoothDisabled
import androidx.compose.material.icons.filled.Home as FilledHome
import androidx.compose.material.icons.filled.PhotoLibrary as FilledPhotoLibrary
import androidx.compose.material.icons.filled.Videocam as FilledVideocam
import androidx.compose.material.icons.outlined.AutoAwesome as OutlinedAutoAwesome
import androidx.compose.material.icons.outlined.Home as OutlinedHome
import androidx.compose.material.icons.outlined.PhotoLibrary as OutlinedPhotoLibrary
import androidx.compose.material.icons.outlined.Settings as OutlinedSettings
import androidx.compose.material.icons.outlined.Videocam as OutlinedVideocam
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.NavigationRailDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ScaffoldDefaults
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.io.File
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import dev.dpvr.g5.R
import dev.dpvr.g5.core.SettingsRepository
import io.github.wettyserial.g5.state.ConnectionState
import io.github.wettyserial.g5.state.DeviceSeries
import dev.dpvr.g5.ui.ai.AiScreen
import dev.dpvr.g5.ui.edit.EditRoutes
import dev.dpvr.g5.ui.edit.PhotoEditScreen
import dev.dpvr.g5.ui.edit.VideoEditScreen
import dev.dpvr.g5.ui.firstrun.FirstRunRoutes
import dev.dpvr.g5.ui.firstrun.FirstRunScreen
import dev.dpvr.g5.ui.gallery.GalleryScreen
import dev.dpvr.g5.ui.gallery.HermesSendSheet
import dev.dpvr.g5.wifi.LocalMedia
import kotlinx.coroutines.launch
import dev.dpvr.g5.ui.home.HomeScreen
import dev.dpvr.g5.ui.live.LiveScreen
import dev.dpvr.g5.ui.settings.ActionSettingsScreen
import dev.dpvr.g5.ui.settings.AiSettingsScreen
import dev.dpvr.g5.ui.settings.CaptureSettingsScreen
import dev.dpvr.g5.ui.settings.DetailSettingsScreen
import dev.dpvr.g5.ui.settings.DeviceSettingsScreen
import dev.dpvr.g5.ui.settings.InfoSettingsScreen
import dev.dpvr.g5.ui.settings.InputTestScreen
import dev.dpvr.g5.ui.settings.DiagnosticLogScreen
import dev.dpvr.g5.ui.settings.McpSettingsScreen
import dev.dpvr.g5.ui.settings.SettingsRoutes
import dev.dpvr.g5.ui.settings.SettingsScreen
import dev.dpvr.g5.ui.settings.StreamSettingsScreen
import dev.dpvr.g5.ui.settings.SyncSettingsScreen

/**
 * 画面ごとの FAB の置き場。AppScaffold の Scaffold スロットに置くので、Snackbar と重ならない。
 * 画面は DisposableEffect(Unit) で設定し、離れるときに null へ戻す。
 */
val LocalAppFab = staticCompositionLocalOf<MutableState<(@Composable () -> Unit)?>> { mutableStateOf(null) }

/** ワイド画面で NavigationRail に切り替える幅（§1.4-15 / §3 U4-③）。 */
private val WIDE_LAYOUT_MIN_WIDTH = 600.dp

/** 大画面で間延びしないようメインコンテンツを中央寄せする最大幅。 */
private val CONTENT_MAX_WIDTH = 840.dp

private enum class Tab(
    val route: String,
    @StringRes val label: Int,
    val selectedIcon: ImageVector,
    val icon: ImageVector,
) {
    Home("home", R.string.tab_home, Icons.Filled.FilledHome, Icons.Outlined.OutlinedHome),
    Live("live", R.string.tab_live, Icons.Filled.FilledVideocam, Icons.Outlined.OutlinedVideocam),
    Gallery("gallery", R.string.tab_gallery, Icons.Filled.FilledPhotoLibrary, Icons.Outlined.OutlinedPhotoLibrary),
    Ai("ai", R.string.tab_ai, Icons.Filled.FilledAutoAwesome, Icons.Outlined.OutlinedAutoAwesome),
}

/**
 * 共通 Scaffold。共通 Snackbar・画面遷移の受け口・TopAppBar の常時接続表示・幅 600dp 以上の NavigationRail を持つ。
 * @param initialRoute 起動先のルート（null ならホーム）
 * @param pendingAction ショートカット等の起動アクション（[AppShortcut]）。AI のときは AI タブから始める
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppScaffold(
    initialRoute: String? = null,
    pendingAction: String? = null,
    onConsumePendingAction: () -> Unit = {},
) {
    val nav = rememberNavController()
    val scope = rememberCoroutineScope()
    val backStackEntry by nav.currentBackStackEntryAsState()
    val route = backStackEntry?.destination?.route
    val caps by g5.capabilities.collectAsStateWithLifecycle()
    val connection by g5.connection.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val appSettings by remember { SettingsRepository.get(context) }.settings.collectAsStateWithLifecycle()
    val advanced = appSettings.advancedEnabled
    val snackbarHostState = remember { SnackbarHostState() }
    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()
    val fab = remember { mutableStateOf<(@Composable () -> Unit)?>(null) }
    var hermesSendTargets by remember { mutableStateOf<List<LocalMedia>>(emptyList()) }
    // 能力判定前(UNKNOWN)は全タブ、カメラ無しと判定できたらライブ/ギャラリーを隠す（§2.3）
    // AI タブは上級者向け機能が ON のときだけ出す
    val tabs = Tab.entries.filter {
        it == Tab.Home || (it == Tab.Ai && advanced) || caps.hasCamera || caps.series == DeviceSeries.UNKNOWN
    }
    val isTab = tabs.any { it.route == route }
    val isSettings = SettingsRoutes.isSettings(route)
    // 初回設定は専用の全画面（バーを持たない）
    val isFirstRun = route == FirstRunRoutes.ROOT
    // 編集画面は専用 Scaffold（TopAppBar・NavigationBar）を持つため共通バーを隠す（設計 §3.1）
    val isEdit = EditRoutes.isEdit(route)
    // 消費後に startDestination が変わって NavHost が再構築されないよう初回値を固定する
    val startRoute = remember {
        initialRoute?.takeIf { it.isNotBlank() }
            ?: if (pendingAction == AppShortcut.AI && advanced) Tab.Ai.route else Tab.Home.route
    }
    val title = if (isSettings) {
        stringResource(SettingsRoutes.title(route))
    } else {
        stringResource(tabs.firstOrNull { it.route == route }?.label ?: R.string.tab_home)
    }

    // スクロール位置の残留（TopAppBar の色が残る）を防ぐ。画面が変わったらオフセットを戻す。
    LaunchedEffect(route) {
        scrollBehavior.state.heightOffset = 0f
        scrollBehavior.state.contentOffset = 0f
    }
    // 起動中に AI ショートカットが届いた場合も AI タブへ移して消費する
    LaunchedEffect(pendingAction) {
        val action = pendingAction ?: return@LaunchedEffect
        onConsumePendingAction()
        if (action == AppShortcut.AI && advanced && nav.currentDestination?.route != Tab.Ai.route) {
            nav.navigateTab(Tab.Ai)
        }
    }
    // 能力確定でタブが減ったとき、今いるタブが消えていたらホームへ戻す（脱出不能にしない）
    LaunchedEffect(tabs, route) {
        if (route != null && !isTab && !isSettings && !isEdit && !isFirstRun) nav.navigateTab(Tab.Home)
    }
    // 未登録かつ初回未完了なら専用の初回設定を一度だけ開く（登録済みの既存利用者には出さない）
    LaunchedEffect(Unit) {
        val saved = SettingsRepository.get(context).current()
        if (g5.pairing.association() == null && !saved.firstRunDone && !saved.firstRunStarted) {
            nav.navigate(FirstRunRoutes.ROOT) { launchSingleTop = true }
        }
    }
    // ショートカット（撮影・AI）の結果はどのタブでも取りこぼさないようここで出す
    val notice by ShortcutNotice.message.collectAsStateWithLifecycle()
    LaunchedEffect(notice) {
        val message = notice ?: return@LaunchedEffect
        ShortcutNotice.consume()
        snackbarHostState.showSnackbar(context.getString(message))
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth >= WIDE_LAYOUT_MIN_WIDTH
        Row(Modifier.fillMaxSize()) {
            if (isTab && wide) {
                // レールが開始端を占めるので、開始側のインセットはレールが持つ
                NavigationRail(windowInsets = NavigationRailDefaults.windowInsets) {
                    tabs.forEach { tab ->
                        NavigationRailItem(
                            selected = route == tab.route,
                            onClick = { nav.navigateTab(tab) },
                            icon = {
                                Icon(
                                    imageVector = if (route == tab.route) tab.selectedIcon else tab.icon,
                                    contentDescription = null,
                                )
                            },
                            label = { Text(stringResource(tab.label)) },
                        )
                    }
                }
            }
            Scaffold(
                modifier = Modifier
                    .weight(1f)
                    .nestedScroll(scrollBehavior.nestedScrollConnection),
                // 編集画面は内側の TopAppBar/NavigationBar が持つので、外側では余白を足さない（二重インセット防止）
                contentWindowInsets = when {
                    isEdit -> WindowInsets(0)
                    isTab && wide -> ScaffoldDefaults.contentWindowInsets
                        .only(WindowInsetsSides.Vertical + WindowInsetsSides.End)
                    else -> ScaffoldDefaults.contentWindowInsets
                },
                floatingActionButton = { fab.value?.invoke() },
                topBar = {
                    if (!isEdit && !isFirstRun) {
                        TopAppBar(
                            title = { Text(title) },
                            navigationIcon = {
                                if (isSettings) {
                                    IconButton(onClick = { nav.popBackStack() }) {
                                        Icon(
                                            Icons.AutoMirrored.Filled.ArrowBack,
                                            contentDescription = stringResource(R.string.common_back),
                                        )
                                    }
                                }
                            },
                            actions = {
                                if (isTab) {
                                    ConnectionIndicator(connection) {
                                        nav.navigate(SettingsRoutes.DEVICE) { launchSingleTop = true }
                                    }
                                    IconButton(onClick = {
                                        nav.navigate(SettingsRoutes.ROOT) { launchSingleTop = true }
                                    }) {
                                        Icon(
                                            Icons.Outlined.OutlinedSettings,
                                            contentDescription = stringResource(R.string.common_settings),
                                        )
                                    }
                                }
                            },
                            scrollBehavior = scrollBehavior,
                        )
                    }
                },
                bottomBar = {
                    if (isTab && !wide && !isFirstRun) {
                        NavigationBar {
                            tabs.forEach { tab ->
                                NavigationBarItem(
                                    selected = route == tab.route,
                                    onClick = { nav.navigateTab(tab) },
                                    icon = {
                                        Icon(
                                            imageVector = if (route == tab.route) tab.selectedIcon else tab.icon,
                                            contentDescription = null,
                                        )
                                    },
                                    label = { Text(stringResource(tab.label)) },
                                )
                            }
                        }
                    }
                },
                snackbarHost = { SnackbarHost(snackbarHostState) },
            ) { innerPadding ->
                CompositionLocalProvider(
                    LocalSnackbarHostState provides snackbarHostState,
                    LocalAppNavigate provides { target ->
                        nav.navigate(target) { launchSingleTop = true }
                    },
                    LocalAppFab provides fab,
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(innerPadding)
                            .consumeWindowInsets(innerPadding),
                        contentAlignment = Alignment.TopCenter,
                    ) {
                        NavHost(
                            navController = nav,
                            startDestination = startRoute,
                            modifier = Modifier
                                .widthIn(max = CONTENT_MAX_WIDTH)
                                .fillMaxSize(),
                        ) {
                            composable(Tab.Home.route) {
                                HomeScreen(
                                    onShowAll = { nav.navigateTab(Tab.Gallery) },
                                    onFirstRunResume = {
                                        nav.navigate(FirstRunRoutes.ROOT) { launchSingleTop = true }
                                    },
                                )
                            }
                            composable(FirstRunRoutes.ROOT) {
                                FirstRunScreen(onFinished = { nav.popBackStack() })
                            }
                            composable(Tab.Live.route) { LiveScreen() }
                            composable(Tab.Gallery.route) {
                                GalleryScreen(
                                    onEditPhoto = { media ->
                                        nav.navigate(EditRoutes.photo(media.file.name))
                                    },
                                    onEditVideo = { media ->
                                        nav.navigate(EditRoutes.video(media.file.name))
                                    },
                                    onSendToHermes = { selected ->
                                        scope.launch {
                                            val current = SettingsRepository.get(context).current()
                                            if (current.hermesBaseUrl.isBlank()) {
                                                val result = snackbarHostState.showSnackbar(
                                                    message = context.getString(R.string.ai_empty_unconfigured),
                                                    actionLabel = context.getString(R.string.common_settings),
                                                    duration = SnackbarDuration.Short,
                                                )
                                                if (result == SnackbarResult.ActionPerformed) {
                                                    nav.navigate(SettingsRoutes.AI) { launchSingleTop = true }
                                                }
                                            } else {
                                                hermesSendTargets = selected
                                            }
                                        }
                                    },
                                    showHermes = advanced,
                                )
                            }
                            composable(Tab.Ai.route) {
                                AiScreen(onOpenSettings = {
                                    nav.navigate(SettingsRoutes.ROOT) { launchSingleTop = true }
                                })
                            }
                            composable(SettingsRoutes.ROOT) {
                                // 連打で同じ画面が積み上がらないよう singleTop
                                SettingsScreen(onNavigate = { target ->
                                    nav.navigate(target) { launchSingleTop = true }
                                })
                            }
                            composable(SettingsRoutes.DEVICE) { DeviceSettingsScreen() }
                            composable(SettingsRoutes.SYNC) { SyncSettingsScreen() }
                            composable(SettingsRoutes.CAPTURE) { CaptureSettingsScreen() }
                            composable(SettingsRoutes.DETAIL) {
                                DetailSettingsScreen(onNavigate = { target ->
                                    nav.navigate(target) { launchSingleTop = true }
                                })
                            }
                            composable(SettingsRoutes.ACTIONS) {
                                ActionSettingsScreen(onInputTest = {
                                    nav.navigate(SettingsRoutes.INPUT_TEST) { launchSingleTop = true }
                                })
                            }
                            composable(SettingsRoutes.INPUT_TEST) { InputTestScreen() }
                            composable(SettingsRoutes.STREAMS) { StreamSettingsScreen() }
                            composable(SettingsRoutes.AI) { AiSettingsScreen() }
                            composable(SettingsRoutes.INFO) { InfoSettingsScreen() }
                            composable(SettingsRoutes.MCP) { McpSettingsScreen() }
                            composable(SettingsRoutes.DIAGNOSTIC) { DiagnosticLogScreen() }
                            composable(EditRoutes.PHOTO) { entry ->
                                PhotoEditScreen(
                                    fileName = entry.fileNameArg(),
                                    onExit = { nav.popBackStack() },
                                )
                            }
                            composable(EditRoutes.VIDEO) { entry ->
                                VideoEditScreen(
                                    fileName = entry.fileNameArg(),
                                    onExit = { nav.popBackStack() },
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (hermesSendTargets.isNotEmpty()) {
        HermesSendSheet(
            selected = hermesSendTargets,
            onDismiss = { hermesSendTargets = emptyList() },
            onSent = {
                hermesSendTargets = emptyList()
                scope.launch {
                    val result = snackbarHostState.showSnackbar(
                        message = context.getString(R.string.hermes_send_done),
                        actionLabel = context.getString(R.string.tab_ai),
                        duration = SnackbarDuration.Long,
                    )
                    if (result == SnackbarResult.ActionPerformed && advanced) {
                        nav.navigateTab(Tab.Ai)
                    }
                }
            },
        )
    }
}

/** TopAppBar 右の接続状態インジケータ。タップで機器設定へ（§1.2-8 / §3 U4-②）。 */
@Composable
private fun ConnectionIndicator(connection: ConnectionState, onClick: () -> Unit) {
    val icon = when (connection) {
        ConnectionState.READY -> Icons.Filled.BluetoothConnected
        ConnectionState.CONNECTING -> Icons.AutoMirrored.Filled.BluetoothSearching
        ConnectionState.DISCONNECTED -> Icons.Filled.BluetoothDisabled
    }
    val label = when (connection) {
        ConnectionState.READY -> R.string.status_connected
        ConnectionState.CONNECTING -> R.string.status_connecting
        ConnectionState.DISCONNECTED -> R.string.status_disconnected
    }
    val tint: Color = when (connection) {
        ConnectionState.READY -> MaterialTheme.colorScheme.primary
        ConnectionState.CONNECTING -> MaterialTheme.colorScheme.tertiary
        ConnectionState.DISCONNECTED -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    IconButton(onClick = onClick) {
        Icon(icon, contentDescription = stringResource(label), tint = tint)
    }
}

/**
 * 編集ルートの引数。Navigation が URL デコード済みなので再度 `Uri.decode()` しない
 * （`%` を含むファイル名が壊れる）。ディレクトリ区切りは落として素の名前だけ通す。
 */
private fun NavBackStackEntry.fileNameArg(): String =
    File(argumentFileName().orEmpty()).name

private fun NavBackStackEntry.argumentFileName(): String? =
    arguments?.getString(EditRoutes.ARG_NAME)

private fun NavHostController.navigateTab(tab: Tab) {
    navigate(tab.route) {
        popUpTo(graph.findStartDestination().id) { saveState = true }
        launchSingleTop = true
        restoreState = true
    }
}
