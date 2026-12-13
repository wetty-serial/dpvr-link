package dev.dpvr.g5.stream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.TimeZone

class LiveRecordLogicTest {

    @Test
    fun dropsVideoUntilFirstKeyFrame() {
        val clock = RecorderClock()
        assertNull(clock.videoPts(1_000, keyFrame = false))
        assertFalse(clock.started)
        // 最初のキーフレームが原点（0）
        assertEquals(0L, clock.videoPts(5_000, keyFrame = true))
        assertTrue(clock.started)
    }

    @Test
    fun rebasesVideoToFirstKeyFrame() {
        val clock = RecorderClock()
        clock.videoPts(5_000, keyFrame = true)
        assertEquals(33_000L, clock.videoPts(38_000, keyFrame = false))
        // 2 本目のキーフレームでも原点は動かない
        assertEquals(2_000_000L, clock.videoPts(2_005_000, keyFrame = true))
    }

    @Test
    fun dropsAudioBeforeVideo() {
        val clock = RecorderClock()
        assertNull(clock.audioPts(1_000))
        clock.videoPts(5_000, keyFrame = true)
        assertNull(clock.audioPts(4_000)) // 原点より前
        assertEquals(1_000L, clock.audioPts(6_000))
    }

    @Test
    fun resetStartsOver() {
        val clock = RecorderClock()
        clock.videoPts(5_000, keyFrame = true)
        clock.reset()
        assertFalse(clock.started)
        assertNull(clock.videoPts(9_000, keyFrame = false))
    }

    /**
     * 映像と音声は別の RTP クロックで、どちらも「最初のパケット = 0」になる。
     * そのまま並べると到着時刻差だけ音がずれるので、到着時刻で補正する。
     */
    @Test
    fun audioIsShiftedByArrivalTimeDifference() {
        val clock = RecorderClock()
        // 映像タイムラインの 0 が 1.0s に到着、音声タイムラインの 0 は 1.2s に到着（音声が 200ms 遅れ）
        clock.noteVideoArrival(1_000_000_000L)
        clock.noteAudioArrival(1_200_000_000L)
        // キーフレームは映像タイムラインの 50ms 地点 → 録画の 0 は映像の 50ms 地点
        assertEquals(0L, clock.videoPts(50_000, keyFrame = true))
        // 音声タイムライン 0 は録画では 200ms - 50ms = 150ms に来るべき
        assertEquals(150_000L, clock.audioPts(0))
        assertEquals(250_000L, clock.audioPts(100_000))
        assertEquals(200_000L, clock.avOffsetUs())
    }

    @Test
    fun midStreamStartUsesPtsAndArrivalPerTrack() {
        val clock = RecorderClock()
        // 録画開始時点で映像は pts 30.0s が到着 100.0s、音声は pts 29.9s が到着 100.05s
        clock.noteVideoArrival(100_000_000_000L, 30_000_000L)
        clock.noteAudioArrival(100_050_000_000L, 29_900_000L)
        // 音声は映像より 150ms 遅れて届く系列 → 同じ pts なら音声を 150ms 後ろに置く
        assertEquals(150_000L, clock.avOffsetUs())
        assertEquals(0L, clock.videoPts(30_000_000L, keyFrame = true))
        assertEquals(50_000L, clock.audioPts(29_900_000L))
    }

    @Test
    fun withoutArrivalTimesAudioKeepsTheOldBehaviour() {
        val clock = RecorderClock()
        clock.videoPts(5_000, keyFrame = true)
        assertEquals(0L, clock.avOffsetUs())
        assertEquals(1_000L, clock.audioPts(6_000))
    }

    @Test
    fun resetClearsArrivalTimes() {
        val clock = RecorderClock()
        clock.noteVideoArrival(10L)
        clock.noteAudioArrival(20L)
        clock.reset()
        assertEquals(0L, clock.avOffsetUs())
        clock.videoPts(0, keyFrame = true)
        // 新しいセッションでは補正しない（前のセッションの到着差を持ち越さない）
        assertEquals(0L, clock.audioPts(0))
    }

    @Test
    fun uniqueNameAvoidsOverwritingARecordingFromTheSameSecond() {
        val taken = setOf("LIVE_20240101_000000.mp4", "LIVE_20240101_000000-1.mp4")
        val zone = TimeZone.getTimeZone("UTC")
        assertEquals(
            "LIVE_20240101_000000.mp4",
            uniqueLiveFileName(1_704_067_200_000L, zone) { false },
        )
        assertEquals(
            "LIVE_20240101_000000-2.mp4",
            uniqueLiveFileName(1_704_067_200_000L, zone) { it in taken },
        )
    }

    @Test
    fun outputNameIsGalleryVideoInUtc() {
        // 2024-01-01T00:00:00Z
        assertEquals(
            "LIVE_20240101_000000.mp4",
            liveFileName(1_704_067_200_000L, TimeZone.getTimeZone("UTC")),
        )
    }
}
