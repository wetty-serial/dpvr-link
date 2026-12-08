package dev.dpvr.g5.input

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** キーコード正規化（MediaKeyMap）とタップ family（MediaButton.event）の対応。 */
class MediaKeyMapTest {

    // android.view.KeyEvent の定数値。実機ではこの値で届く。
    private val playPauseKey = 85 // KEYCODE_MEDIA_PLAY_PAUSE
    private val playKey = 126 // KEYCODE_MEDIA_PLAY
    private val pauseKey = 127 // KEYCODE_MEDIA_PAUSE
    private val headsetHookKey = 79 // KEYCODE_HEADSETHOOK
    private val nextKey = 87 // KEYCODE_MEDIA_NEXT
    private val previousKey = 88 // KEYCODE_MEDIA_PREVIOUS
    private val unknownKey = 0 // KEYCODE_UNKNOWN

    @Test
    fun playPauseFamilyAndHeadsetHookAreOneTapButton() {
        assertEquals(MediaButton.PLAY_PAUSE, MediaKeyMap.buttonOf(playPauseKey))
        assertEquals(MediaButton.PLAY_PAUSE, MediaKeyMap.buttonOf(playKey))
        assertEquals(MediaButton.PLAY_PAUSE, MediaKeyMap.buttonOf(pauseKey))
        assertEquals(MediaButton.PLAY_PAUSE, MediaKeyMap.buttonOf(headsetHookKey))
    }

    @Test
    fun skipKeysStaySeparate() {
        assertEquals(MediaButton.NEXT, MediaKeyMap.buttonOf(nextKey))
        assertEquals(MediaButton.PREVIOUS, MediaKeyMap.buttonOf(previousKey))
    }

    @Test
    fun unknownKeyIsIgnored() {
        assertNull(MediaKeyMap.buttonOf(unknownKey))
        assertNull(MediaKeyMap.buttonOf(-1))
    }

    @Test
    fun everyKeyOfTheTapFamilyYieldsMediaPlayPauseIds() {
        for (key in listOf(playPauseKey, playKey, pauseKey, headsetHookKey)) {
            val button = MediaKeyMap.buttonOf(key)!!
            assertEquals(InputEvent.MEDIA_PLAY_PAUSE_SINGLE, button.event(TapPattern.SINGLE))
            assertEquals(InputEvent.MEDIA_PLAY_PAUSE_DOUBLE, button.event(TapPattern.DOUBLE))
            assertEquals(InputEvent.MEDIA_PLAY_PAUSE_TRIPLE, button.event(TapPattern.TRIPLE))
            assertEquals(InputEvent.MEDIA_PLAY_PAUSE_LONG, button.event(TapPattern.LONG))
        }
    }

    @Test
    fun tapFamilyIdsAreTheExistingEnumIds() {
        assertEquals(
            listOf(
                InputEvent.MEDIA_PLAY_PAUSE_SINGLE,
                InputEvent.MEDIA_PLAY_PAUSE_DOUBLE,
                InputEvent.MEDIA_PLAY_PAUSE_TRIPLE,
                InputEvent.MEDIA_PLAY_PAUSE_LONG,
            ),
            listOf(
                MediaButton.PLAY_PAUSE.event(TapPattern.SINGLE),
                MediaButton.PLAY_PAUSE.event(TapPattern.DOUBLE),
                MediaButton.PLAY_PAUSE.event(TapPattern.TRIPLE),
                MediaButton.PLAY_PAUSE.event(TapPattern.LONG),
            ),
        )
        assertEquals("MEDIA_PLAY_PAUSE_SINGLE", InputEvent.MEDIA_PLAY_PAUSE_SINGLE.id)
        // 旧 HEADSETHOOK_* / NEXT / PREVIOUS の enum id は残す（保存キーを壊さない）
        assertNotNull(InputEvent.of("HEADSETHOOK_SINGLE"))
        assertNotNull(InputEvent.of("MEDIA_NEXT_SINGLE"))
    }
}
