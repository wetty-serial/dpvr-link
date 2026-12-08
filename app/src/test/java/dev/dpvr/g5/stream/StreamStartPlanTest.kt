package dev.dpvr.g5.stream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 配信開始の即時接続／遅延接続の判断（[LiveStreamer.start] の分岐）。
 *
 * 回転配信（`liveRotation != 0`）では、送る SPS/PPS は回転トランスコーダの出力でなければならない。
 * G5 の未回転 SPS/PPS で先に接続すると、後から 480x640 のフレームが流れて配信が破綻する。
 */
class StreamStartPlanTest {

    private val sps = byteArrayOf(0x67, 1)
    private val pps = byteArrayOf(0x68, 2)

    @Test
    fun deferVideoWaitsForEncoderSpsEvenWhenSdpHasThem() {
        // LiveController は回転時に sps/pps = null を渡すが、渡してしまっても遅延する
        val plan = planStreamStart(deferVideo = true, sps = sps, pps = pps, audioSampleRate = 16000)
        assertFalse(plan.immediate)
        assertTrue(plan.deferred)
        assertTrue(plan.video)
        assertTrue(plan.audio)
    }

    @Test
    fun deferVideoWithNoSdpParameterSetsIsStillDeferred() {
        val plan = planStreamStart(deferVideo = true, sps = null, pps = null, audioSampleRate = 0)
        assertFalse(plan.immediate)
        assertFalse(plan.video)
        assertFalse(plan.audio)
    }

    @Test
    fun passthroughConnectsImmediatelyWhenSpsAndPpsExist() {
        val plan = planStreamStart(deferVideo = false, sps = sps, pps = pps, audioSampleRate = 16000)
        assertTrue(plan.immediate)
        assertFalse(plan.deferred)
        assertTrue(plan.audio)
    }

    @Test
    fun missingParameterSetsWithoutDeferIsAFailure() {
        // 呼び出し側は plan.video == false && !deferVideo で Failed にする
        assertFalse(planStreamStart(false, null, pps, 16000).video)
        assertFalse(planStreamStart(false, sps, null, 16000).video)
        val plan = planStreamStart(deferVideo = false, sps = null, pps = null, audioSampleRate = 16000)
        assertFalse(plan.video)
        assertFalse(plan.immediate)
    }

    @Test
    fun audioIsOnlySentWhenTheSdpHasAnAudioTrack() {
        assertFalse(planStreamStart(false, sps, pps, audioSampleRate = 0).audio)
        assertTrue(planStreamStart(false, sps, pps, audioSampleRate = 16000).audio)
        // 音声が無い配信では setOnlyVideo(true) を呼ぶ（RootEncoder に偽の音声トラックを宣言させない）
        assertEquals(1, listOf(planStreamStart(false, sps, pps, 48000)).count { it.audio })
    }
}
