package dev.dpvr.g5.input

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GlassInputTrackerTest {

    private val tracker = GlassInputTracker()

    /** 0x45 9B: [撮影, 録音, 録画, 音量+, 音量-, 頷き, 首振り, 再生, 装着] */
    private fun state45(
        volumeUp: Int = 0,
        volumeDown: Int = 0,
        nod: Int = 0,
        shake: Int = 0,
        wear: Int = 0,
    ): ByteArray = byteArrayOf(0, 0, 0, volumeUp.toByte(), volumeDown.toByte(), nod.toByte(), shake.toByte(), 0, wear.toByte())

    /** 0x69 3B: [通知音, メディア, 通話] */
    private fun volume(media: Int): ByteArray = byteArrayOf(10, media.toByte(), 15)

    @Test
    fun videoStartFrameEmitsGlassVideo() {
        assertEquals(
            listOf(InputEvent.GLASS_VIDEO),
            tracker.onFrame(0x23, byteArrayOf(1), now = 1_000L),
        )
        assertTrue(tracker.onFrame(0x23, byteArrayOf(0), now = 1_100L).isEmpty())
        assertTrue(tracker.onFrame(0x23, ByteArray(0), now = 1_200L).isEmpty())
    }

    @Test
    fun firstFrameIsBaselineOnly() {
        assertTrue(tracker.onFrame(0x45, state45(volumeUp = 1, wear = 1), now = 1_000L).isEmpty())
        assertTrue(tracker.onFrame(0x69, volume(8), now = 1_010L).isEmpty())
    }

    @Test
    fun volumeUpEdge45EmitsSwipeForwardOnce() {
        tracker.onFrame(0x45, state45(), now = 1_000L)
        assertEquals(listOf(InputEvent.SWIPE_FORWARD), tracker.onFrame(0x45, state45(volumeUp = 1), now = 1_100L))
        // 同じスワイプで立ったままの 01 は再度出さない
        assertTrue(tracker.onFrame(0x45, state45(volumeUp = 1), now = 1_150L).isEmpty())
        assertTrue(tracker.onFrame(0x45, state45(), now = 1_200L).isEmpty())
    }

    @Test
    fun volumeDownEdge45EmitsSwipeBack() {
        tracker.onFrame(0x45, state45(), now = 1_000L)
        assertEquals(listOf(InputEvent.SWIPE_BACK), tracker.onFrame(0x45, state45(volumeDown = 1), now = 1_100L))
    }

    @Test
    fun volume69IncreaseEmitsSwipeForward() {
        tracker.onFrame(0x69, volume(7), now = 1_000L)
        assertEquals(listOf(InputEvent.SWIPE_FORWARD), tracker.onFrame(0x69, volume(8), now = 1_100L))
        assertTrue(tracker.onFrame(0x69, volume(8), now = 1_150L).isEmpty())
    }

    @Test
    fun volume69DecreaseEmitsSwipeBack() {
        tracker.onFrame(0x69, volume(8), now = 1_000L)
        assertEquals(listOf(InputEvent.SWIPE_BACK), tracker.onFrame(0x69, volume(7), now = 1_100L))
    }

    @Test
    fun sameSwipeFromEdge45AndVolume69EmitsOnce() {
        tracker.onFrame(0x45, state45(), now = 1_000L)
        tracker.onFrame(0x69, volume(7), now = 1_010L)
        assertEquals(listOf(InputEvent.SWIPE_FORWARD), tracker.onFrame(0x45, state45(volumeUp = 1), now = 1_100L))
        // ファームは 0x45 の直後に 0x69 も出す。同じ向きは 400ms 以内なら 1 回にまとめる。
        assertTrue(tracker.onFrame(0x69, volume(8), now = 1_150L).isEmpty())
        assertEquals(
            listOf(InputEvent.SWIPE_FORWARD),
            tracker.onFrame(0x69, volume(9), now = 1_100L + GlassInputTracker.SWIPE_DEDUP_MS),
        )
    }

    @Test
    fun swipeDedupIsPerDirection() {
        tracker.onFrame(0x45, state45(), now = 1_000L)
        tracker.onFrame(0x69, volume(7), now = 1_010L)
        assertEquals(listOf(InputEvent.SWIPE_FORWARD), tracker.onFrame(0x45, state45(volumeUp = 1), now = 1_100L))
        // 直後に逆向きのスワイプが来たら別操作として出す
        assertEquals(listOf(InputEvent.SWIPE_BACK), tracker.onFrame(0x69, volume(6), now = 1_150L))
    }

    @Test
    fun wearEdgesEmitWearOnAndOff() {
        tracker.onFrame(0x45, state45(wear = 0), now = 1_000L)
        assertEquals(listOf(InputEvent.WEAR_ON), tracker.onFrame(0x45, state45(wear = 1), now = 1_100L))
        assertTrue(tracker.onFrame(0x45, state45(wear = 1), now = 1_200L).isEmpty())
        assertEquals(listOf(InputEvent.WEAR_OFF), tracker.onFrame(0x45, state45(wear = 0), now = 1_300L))
    }

    @Test
    fun nodAndShakeStillEdgeDetected() {
        tracker.onFrame(0x45, state45(), now = 1_000L)
        assertEquals(listOf(InputEvent.NOD), tracker.onFrame(0x45, state45(nod = 1), now = 1_100L))
        assertEquals(
            listOf(InputEvent.SHAKE),
            tracker.onFrame(0x45, state45(nod = 1, shake = 1), now = 1_200L),
        )
    }

    @Test
    fun shortFramesAreIgnoredWithoutCrash() {
        tracker.onFrame(0x45, byteArrayOf(0, 0), now = 1_000L)
        tracker.onFrame(0x69, byteArrayOf(0), now = 1_010L)
        assertTrue(tracker.onFrame(0x45, byteArrayOf(0, 0, 0, 1), now = 1_100L).isEmpty())
        assertTrue(tracker.onFrame(0x99, byteArrayOf(1), now = 1_200L).isEmpty())
    }

    @Test
    fun resetDropsBaseline() {
        tracker.onFrame(0x45, state45(), now = 1_000L)
        tracker.onFrame(0x69, volume(7), now = 1_010L)
        tracker.reset()
        assertTrue(tracker.onFrame(0x45, state45(volumeUp = 1, wear = 1), now = 1_100L).isEmpty())
        assertTrue(tracker.onFrame(0x69, volume(8), now = 1_110L).isEmpty())
    }
}
