package dev.dpvr.g5.screenshot

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.takahirom.roborazzi.captureRoboImage
import dev.dpvr.g5.R
import dev.dpvr.g5.ai.ChatMessage
import dev.dpvr.g5.ai.ChatRole
import dev.dpvr.g5.ai.LiveTranscriptFragment
import dev.dpvr.g5.core.AiMode
import dev.dpvr.g5.core.AuthMode
import io.github.wettyserial.g5.state.Battery
import io.github.wettyserial.g5.state.Capabilities
import io.github.wettyserial.g5.state.CaptureState
import io.github.wettyserial.g5.state.ConnectionState
import io.github.wettyserial.g5.state.DeviceSeries
import dev.dpvr.g5.core.GlassAction
import dev.dpvr.g5.core.Settings
import dev.dpvr.g5.core.StreamProfile
import dev.dpvr.g5.core.StreamProtocol
import io.github.wettyserial.g5.state.WearState
import dev.dpvr.g5.input.InputEvent
import io.github.wettyserial.g5.rtsp.G5RtspClient
import dev.dpvr.g5.stream.LiveRecorder
import dev.dpvr.g5.stream.LiveStreamer
import dev.dpvr.g5.ui.ai.AiActions
import dev.dpvr.g5.ui.ai.AiScreenContent
import dev.dpvr.g5.ui.ai.AiUiState
import dev.dpvr.g5.ui.gallery.Filter
import dev.dpvr.g5.ui.gallery.GalleryContent
import dev.dpvr.g5.ui.gallery.GalleryUiState
import dev.dpvr.g5.ui.home.HomeContent
import dev.dpvr.g5.ui.home.HomeUiState
import dev.dpvr.g5.ui.live.LiveScreenContent
import dev.dpvr.g5.ui.live.LiveUiState
import dev.dpvr.g5.ui.settings.ActionSettingsContent
import dev.dpvr.g5.ui.settings.AiSettingsActions
import dev.dpvr.g5.ui.settings.AiSettingsContent
import dev.dpvr.g5.ui.settings.AiSettingsUiState
import dev.dpvr.g5.ui.settings.SettingsContent
import dev.dpvr.g5.ui.settings.SettingsSummaries
import dev.dpvr.g5.ui.settings.StreamSettingsContent
import dev.dpvr.g5.ui.theme.DpvrLinkTheme
import io.github.wettyserial.g5.wifi.G5WifiClient
import io.github.wettyserial.g5.wifi.GlassFile
import dev.dpvr.g5.wifi.LocalMedia
import java.io.File
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color as AndroidColor
import android.graphics.Paint

/**
 * 主要画面のスクリーンショット（JVM のみ・端末不要）。状態はすべてダミーで、BLE・ネットワークに触れない。
 * 記録: `./gradlew :app:recordRoborazziDebug` → app/src/test/screenshots 配下の PNG（light / dark の 2 枚ずつ）。
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "ja-rJP-w412dp-h915dp-xhdpi")
class ScreenshotTest {

    @get:Rule
    val compose = createComposeRule()

    /** サムネイル用のダミー画像を先に作る（画像の読み込みは非同期なので、撮影前にファイルが要る）。 */
    @org.junit.Before
    fun prepareMedia() {
        fakeMedia()
        recentMedia()
    }

    private fun shot(name: String, dark: Boolean, content: @Composable () -> Unit) {
        compose.setContent {
            DpvrLinkTheme(darkTheme = dark, dynamicColor = false) {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    content()
                }
            }
        }
        compose.waitForIdle()
        // Coil の読み込みは IO スレッド。撮影前に少し待って再度 idle にする。
        Thread.sleep(300)
        compose.waitForIdle()
        val theme = if (dark) "dark" else "light"
        compose.onRoot().captureRoboImage("src/test/screenshots/$name-$theme.png")
    }

    @Test
    fun homeConnectedDark() = shot("home-connected", dark = true) { Home() }

    @Test
    fun homeConnectedLight() = shot("home-connected", dark = false) { Home() }

    @Composable
    private fun Home(setup: Boolean = false) {
        HomeContent(
            state = HomeUiState(
                deviceName = "DPVR G5",
                connection = if (setup) ConnectionState.DISCONNECTED else ConnectionState.READY,
                everReady = !setup,
                battery = if (setup) null else Battery(73, charging = false),
                wear = WearState.NOT_WORN,
                hasWearDetect = true,
                capture = CaptureState(),
                caps = Capabilities(
                    series = DeviceSeries.T,
                    hasCamera = true,
                    hasVideo = true,
                    hasAudioRecord = true,
                    hasWearDetect = true,
                ),
                recent = if (setup) emptyList() else recentMedia(),
                permissionsMissing = setup,
                blePermissionsMissing = setup,
                associated = !setup,
            ),
            onShowAll = {},
            onPermission = {},
            onAssociate = {},
            onTakePhoto = {},
            onToggleVideo = {},
            onToggleAudio = {},
        )
    }

    @Test
    fun homeSetupDark() = shot("home-setup", dark = true) { Home(setup = true) }

    @Test
    fun homeSetupLight() = shot("home-setup", dark = false) { Home(setup = true) }

    @Test
    fun liveStoppedDark() = shot("live-stopped", dark = true) { Live(LiveUiState()) }

    @Test
    fun liveStoppedLight() = shot("live-stopped", dark = false) { Live(LiveUiState()) }

    @Test
    fun livePlayingDark() = shot("live-playing", dark = true) {
        Live(
            LiveUiState(
                preview = G5RtspClient.State.Playing(width = 480, height = 640, fps = 30),
                profiles = listOf(YouTube),
                selected = YouTube,
            ),
        )
    }

    @Test
    fun livePlayingLight() = shot("live-playing", dark = false) {
        Live(
            LiveUiState(
                preview = G5RtspClient.State.Playing(width = 480, height = 640, fps = 30),
                profiles = listOf(YouTube),
                selected = YouTube,
            ),
        )
    }

    @Composable
    private fun Live(state: LiveUiState) {
        LiveScreenContent(
            state = state,
            fullscreen = false,
            onFullscreen = {},
            onRetry = {},
            onTogglePreview = {},
            onToggleRecording = {},
            onRotate = {},
            onAudio = {},
            onLowLight = {},
            onEnhance = {},
            onStabilize = {},
            onStartStream = {},
            onStopStream = {},
            onSelectProfile = {},
            onOpenStreamSettings = {},
            // 実機では TextureView。ここでは映像面を黒で置き換える（Surface を作らない）。
            videoSurface = { m -> Box(m.background(Color.Black)) },
        )
    }

    @Test
    fun galleryEmptyDark() = shot("gallery-empty", dark = true) { Gallery(emptyList()) }

    @Test
    fun galleryEmptyLight() = shot("gallery-empty", dark = false) { Gallery(emptyList()) }

    @Test
    fun galleryItemsDark() = shot("gallery-items", dark = true) { Gallery(fakeMedia()) }

    @Test
    fun galleryItemsLight() = shot("gallery-items", dark = false) { Gallery(fakeMedia()) }

    @Composable
    private fun Gallery(media: List<LocalMedia>) {
        GalleryContent(
            state = GalleryUiState(
                connected = true,
                media = media,
                filter = Filter.ALL,
                transfer = G5WifiClient.TransferState.Idle,
                pending = media.size,
            ),
            onFetch = {},
            onStop = {},
            onFilter = {},
            onCancelExport = {},
            onOpen = {},
        )
    }

    @Test
    fun aiUnconfiguredDark() = shot("ai-unconfigured", dark = true) { Ai(configured = false) }

    @Test
    fun aiUnconfiguredLight() = shot("ai-unconfigured", dark = false) { Ai(configured = false) }

    @Test
    fun aiConversationDark() = shot("ai-conversation", dark = true) { Ai(configured = true) }

    @Test
    fun aiConversationLight() = shot("ai-conversation", dark = false) { Ai(configured = true) }

    @Composable
    private fun Ai(configured: Boolean) {
        AiScreenContent(
            state = AiUiState(
                title = if (configured) "今日の予定" else "",
                configured = configured,
                mode = AiMode.CHAINED,
                messages = if (configured) conversation() else emptyList(),
                captions = if (configured) emptyList<LiveTranscriptFragment>() else emptyList(),
            ),
            draft = "",
            actions = AiActions(),
        )
    }

    @Test
    fun settingsRootDark() = shot("settings-root", dark = true) { SettingsRoot() }

    @Test
    fun settingsRootLight() = shot("settings-root", dark = false) { SettingsRoot() }

    @Composable
    private fun SettingsRoot() {
        SettingsContent(
            summaries = SettingsSummaries(
                device = stringResource(
                    R.string.settings_summary_join,
                    stringResource(R.string.status_connected),
                    "DPVR G5",
                ),
                actions = stringResource(R.string.settings_summary_count, 3),
                sync = stringResource(R.string.settings_summary_count, 2),
                capture = stringResource(R.string.settings_summary_count, 1),
                detail = stringResource(R.string.settings_summary_count, 1),
                ai = stringResource(
                    R.string.settings_summary_join,
                    "hermes.example.com",
                    stringResource(R.string.settings_ai_mode_chained),
                ),
                version = "1.0.0",
            ),
            onNavigate = {},
        )
    }

    @Test
    fun settingsActionsDark() = shot("settings-actions", dark = true) { Actions() }

    @Test
    fun settingsActionsLight() = shot("settings-actions", dark = false) { Actions() }

    @Composable
    private fun Actions() {
        ActionSettingsContent(
            // 既定割当のまま（actionMap 空）＋タップ割当 ON
            settings = Settings(
                tapCapture = true,
                actionMap = mapOf(
                    InputEvent.GLASS_PHOTO.id to GlassAction.TAKE_PHOTO,
                    InputEvent.GLASS_AUDIO_REC.id to GlassAction.TOGGLE_AUDIO_REC,
                    InputEvent.GLASS_VIDEO.id to GlassAction.TOGGLE_VIDEO,
                    InputEvent.SWIPE_FORWARD.id to GlassAction.TOGGLE_LIVE_VIEW,
                    InputEvent.SWIPE_BACK.id to GlassAction.TOGGLE_STREAM,
                    InputEvent.WEAR_ON.id to GlassAction.TOGGLE_LIVE_RECORD,
                    InputEvent.WEAR_OFF.id to GlassAction.NONE,
                    InputEvent.WAKE_WORD.id to GlassAction.INVOKE_AI,
                    InputEvent.MEDIA_PLAY_PAUSE_SINGLE.id to GlassAction.INVOKE_AI,
                    InputEvent.MEDIA_PLAY_PAUSE_DOUBLE.id to GlassAction.TAKE_PHOTO,
                    InputEvent.MEDIA_PLAY_PAUSE_LONG.id to GlassAction.TOGGLE_AUDIO_REC,
                ),
            ),
            onInputTest = {},
            onTapCapture = {},
            onEdit = {},
        )
    }

    @Test
    fun settingsAiDark() = shot("settings-ai", dark = true) { AiSettings() }

    @Test
    fun settingsAiLight() = shot("settings-ai", dark = false) { AiSettings() }

    @Composable
    private fun AiSettings() {
        AiSettingsContent(
            state = AiSettingsUiState(
                url = "https://hermes.example.com",
                token = "sk-0123456789abcdef",
                authMode = AuthMode.SESSION_TOKEN,
                profile = "",
                aiMode = AiMode.CHAINED,
                dirty = false,
            ),
            actions = AiSettingsActions(),
        )
    }

    @Test
    fun settingsStreamsDark() = shot("settings-streams", dark = true) { Streams() }

    @Test
    fun settingsStreamsLight() = shot("settings-streams", dark = false) { Streams() }

    @Composable
    private fun Streams(list: List<StreamProfile> = listOf(YouTube, Twitch)) {
        StreamSettingsContent(profiles = list, onAdd = {}, onEdit = {})
    }

    private val YouTube = StreamProfile("YouTube", StreamProtocol.RTMP, "rtmp://a.rtmp.youtube.com/live2", "key")
    private val Twitch = StreamProfile("Twitch", StreamProtocol.SRT, "srt://live.twitch.tv:9001", "key")

    private fun conversation() = listOf(
        ChatMessage(1, ChatRole.USER, "今日の予定を教えて"),
        ChatMessage(
            2,
            ChatRole.ASSISTANT,
            "おはようございます。今日は 10 時に定例、14 時から設計レビューです。" +
                "資料はギャラリーの最新写真にまとめてあります。",
        ),
        ChatMessage(3, ChatRole.USER, "レビューの資料を開いて"),
    )

    /** ホームの「最新」3 件（写真 2 + 音声。動画サムネは Coil の動画デコーダが要るので外す）。 */
    private fun recentMedia(): List<LocalMedia> = listOf(
        media("IMG_0001.jpg", GlassFile.Kind.PHOTO),
        media("IMG_0004.jpg", GlassFile.Kind.PHOTO),
        media("REC_0003.m4a", GlassFile.Kind.AUDIO),
    )

    /** ギャラリーのダミー 3 件（写真・動画・音声）。 */
    private fun fakeMedia(): List<LocalMedia> = listOf(
        media("IMG_0001.jpg", GlassFile.Kind.PHOTO),
        media("VID_0002.mp4", GlassFile.Kind.VIDEO),
        media("REC_0003.m4a", GlassFile.Kind.AUDIO),
    )

    private fun media(name: String, kind: GlassFile.Kind): LocalMedia {
        val file = File(mediaDir(), name)
        if (kind == GlassFile.Kind.PHOTO) writeFakePhoto(file)
        return LocalMedia(file, kind)
    }

    private fun mediaDir(): File =
        File(RuntimeEnvironment.getApplication().cacheDir, "screenshot-media").apply { mkdirs() }

    private fun writeFakePhoto(file: File) {
        if (file.length() > 0) return
        val bitmap = Bitmap.createBitmap(320, 240, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(AndroidColor.rgb(70, 110, 160))
        canvas.drawRect(40f, 60f, 280f, 180f, Paint().apply { color = AndroidColor.rgb(230, 235, 240) })
        canvas.drawCircle(160f, 120f, 40f, Paint().apply { color = AndroidColor.rgb(40, 70, 110) })
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        bitmap.recycle()
    }
}
