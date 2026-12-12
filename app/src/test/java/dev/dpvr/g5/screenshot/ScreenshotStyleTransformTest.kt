package dev.dpvr.g5.screenshot

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.takahirom.roborazzi.captureRoboImage
import dev.dpvr.g5.ai.GeminiStylePreset
import dev.dpvr.g5.ui.gallery.StyleTransformSheetContent
import dev.dpvr.g5.ui.theme.DpvrLinkTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Gemini スタイル変換 Bottom Sheet のスクリーンショット（JVM のみ・端末不要）。
 * 既定の単体テストからは除外され、`-Pscreenshots` で実行する。
 * 記録: `./gradlew :app:recordRoborazziDebug -Pscreenshots`
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "ja-rJP-w412dp-h915dp-xhdpi")
class ScreenshotStyleTransformTest {

    @get:Rule
    val compose = createComposeRule()

    private fun shot(name: String, dark: Boolean, content: @Composable () -> Unit) {
        compose.setContent {
            DpvrLinkTheme(darkTheme = dark, dynamicColor = false) {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.BottomCenter,
                    ) {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            shape = MaterialTheme.shapes.extraLarge,
                        ) {
                            content()
                        }
                    }
                }
            }
        }
        compose.waitForIdle()
        val theme = if (dark) "dark" else "light"
        compose.onRoot().captureRoboImage("src/test/screenshots/$name-$theme.png")
    }

    @Test
    fun styleTransformInitialDark() = shot("style-transform-initial", dark = true) { InitialSheet() }

    @Test
    fun styleTransformInitialLight() = shot("style-transform-initial", dark = false) { InitialSheet() }

    @Test
    fun styleTransformRunningDark() = shot("style-transform-running", dark = true) { RunningSheet() }

    @Test
    fun styleTransformRunningLight() = shot("style-transform-running", dark = false) { RunningSheet() }

    @Composable
    private fun InitialSheet() {
        StyleTransformSheetContent(
            fileName = "IMAG0042.JPG",
            selectedPreset = GeminiStylePreset.ANIME,
            customPrompt = "",
            running = false,
            onSelectPreset = {},
            onCustomPromptChange = {},
            onDismiss = {},
            onTransform = {},
        )
    }

    @Composable
    private fun RunningSheet() {
        StyleTransformSheetContent(
            fileName = "IMAG0042.JPG",
            selectedPreset = GeminiStylePreset.WATERCOLOR,
            customPrompt = "夕暮れの柔らかい光",
            running = true,
            onSelectPreset = {},
            onCustomPromptChange = {},
            onDismiss = {},
            onTransform = {},
        )
    }
}
