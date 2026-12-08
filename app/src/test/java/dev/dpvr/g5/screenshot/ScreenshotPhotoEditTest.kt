package dev.dpvr.g5.screenshot

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Color as AndroidColor
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.takahirom.roborazzi.captureRoboImage
import dev.dpvr.g5.ui.edit.PhotoEditScreen
import dev.dpvr.g5.ui.theme.DpvrLinkTheme
import dev.dpvr.g5.wifi.MediaLibrary
import java.io.File
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 写真編集画面のスクリーンショット（JVM のみ）。ダミー JPEG を files/media に置き、実ファイルから
 * デコードさせて撮る（実 Bitmap が要る唯一の画面なので [ScreenshotTest] から分けている）。
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "ja-rJP-w412dp-h915dp-xhdpi")
class ScreenshotPhotoEditTest {

    @get:Rule
    val compose = createComposeRule()

    private val fileName = "IMG_9001.jpg"

    @Before
    fun preparePhoto() {
        val dir = MediaLibrary.dir(RuntimeEnvironment.getApplication()).apply { mkdirs() }
        val file = File(dir, fileName)
        if (file.length() > 0) return
        val bitmap = Bitmap.createBitmap(1200, 900, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(AndroidColor.rgb(70, 110, 160))
        canvas.drawCircle(600f, 450f, 200f, Paint().apply { color = AndroidColor.rgb(240, 240, 240) })
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        bitmap.recycle()
    }

    private fun shot(dark: Boolean) {
        compose.setContent {
            DpvrLinkTheme(darkTheme = dark, dynamicColor = false) {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    PhotoEditScreen(fileName = fileName, onExit = {})
                }
            }
        }
        compose.waitForIdle()
        // デコードは IO スレッド。プレビューが出るまで待ってから撮る。
        Thread.sleep(1500)
        compose.waitForIdle()
        compose.onRoot().captureRoboImage("src/test/screenshots/photo-edit-${if (dark) "dark" else "light"}.png")
    }

    @Test
    fun photoEditDark() = shot(dark = true)

    @Test
    fun photoEditLight() = shot(dark = false)
}
