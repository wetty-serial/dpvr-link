package dev.dpvr.g5.screenshot

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.takahirom.roborazzi.captureRoboImage
import dev.dpvr.g5.core.AutoCaptureMode
import dev.dpvr.g5.core.AutoCaptureParams
import dev.dpvr.g5.core.AutoCapturePhase
import dev.dpvr.g5.core.AutoCaptureState
import dev.dpvr.g5.ui.home.AUTO_CAPTURE_BATTERY_STEPS
import dev.dpvr.g5.ui.home.AUTO_CAPTURE_CLIP_STEPS
import dev.dpvr.g5.ui.home.AUTO_CAPTURE_INTERVAL_STEPS
import dev.dpvr.g5.ui.home.AUTO_CAPTURE_TOTAL_STEPS
import dev.dpvr.g5.ui.home.AutoCaptureDialogCard
import dev.dpvr.g5.ui.home.nearestStepIndex
import dev.dpvr.g5.ui.theme.DpvrLinkTheme
import dev.dpvr.g5.ui.theme.Spacing
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 自動撮影ダイアログのスクリーンショット（JVM のみ・端末不要）。
 * 既定の単体テストからは除外され、`-Pscreenshots` で実行する。
 * 記録: `./gradlew :app:recordRoborazziDebug -Pscreenshots`
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "ja-rJP-w412dp-h915dp-xhdpi")
class ScreenshotAutoCaptureTest {

    @get:Rule
    val compose = createComposeRule()

    private fun shot(name: String, dark: Boolean, content: @Composable () -> Unit) {
        compose.setContent {
            DpvrLinkTheme(darkTheme = dark, dynamicColor = false) {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    Box(
                        modifier = Modifier.fillMaxSize().padding(Spacing.lg),
                        contentAlignment = Alignment.Center,
                    ) {
                        content()
                    }
                }
            }
        }
        compose.waitForIdle()
        val theme = if (dark) "dark" else "light"
        compose.onRoot().captureRoboImage("src/test/screenshots/$name-$theme.png")
    }

    @Test
    fun autoCapturePhotoDark() = shot("auto-capture-photo", dark = true) { PhotoDialog() }

    @Test
    fun autoCapturePhotoLight() = shot("auto-capture-photo", dark = false) { PhotoDialog() }

    @Test
    fun autoCaptureRunningDark() = shot("auto-capture-running", dark = true) { RunningDialog() }

    @Test
    fun autoCaptureRunningLight() = shot("auto-capture-running", dark = false) { RunningDialog() }

    @Composable
    private fun PhotoDialog() {
        AutoCaptureDialogCard(
            state = AutoCaptureState(),
            selectedMode = AutoCaptureMode.PHOTO_INTERVAL,
            photoIntervalIdx = nearestStepIndex(AUTO_CAPTURE_INTERVAL_STEPS, 60),
            videoIntervalIdx = nearestStepIndex(AUTO_CAPTURE_INTERVAL_STEPS, 300),
            videoClipIdx = nearestStepIndex(AUTO_CAPTURE_CLIP_STEPS, 60),
            infiniteTotalIdx = nearestStepIndex(AUTO_CAPTURE_TOTAL_STEPS, 0),
            batteryStopIdx = nearestStepIndex(AUTO_CAPTURE_BATTERY_STEPS, 20),
            onSelectMode = {},
            onPhotoIntervalChange = {},
            onVideoIntervalChange = {},
            onVideoClipChange = {},
            onInfiniteTotalChange = {},
            onBatteryStopChange = {},
            onDismiss = {},
            onStartClick = {},
            onStopClick = {},
        )
    }

    @Composable
    private fun RunningDialog() {
        AutoCaptureDialogCard(
            state = AutoCaptureState(
                mode = AutoCaptureMode.PHOTO_INTERVAL,
                phase = AutoCapturePhase.RUNNING,
                params = AutoCaptureParams(intervalSec = 60),
                startedAtMs = 1_000L,
                count = 12,
            ),
            selectedMode = AutoCaptureMode.PHOTO_INTERVAL,
            photoIntervalIdx = nearestStepIndex(AUTO_CAPTURE_INTERVAL_STEPS, 60),
            videoIntervalIdx = nearestStepIndex(AUTO_CAPTURE_INTERVAL_STEPS, 300),
            videoClipIdx = nearestStepIndex(AUTO_CAPTURE_CLIP_STEPS, 60),
            infiniteTotalIdx = nearestStepIndex(AUTO_CAPTURE_TOTAL_STEPS, 0),
            batteryStopIdx = nearestStepIndex(AUTO_CAPTURE_BATTERY_STEPS, 20),
            onSelectMode = {},
            onPhotoIntervalChange = {},
            onVideoIntervalChange = {},
            onVideoClipChange = {},
            onInfiniteTotalChange = {},
            onBatteryStopChange = {},
            onDismiss = {},
            onStartClick = {},
            onStopClick = {},
            fixedElapsedSec = 745,
        )
    }
}
