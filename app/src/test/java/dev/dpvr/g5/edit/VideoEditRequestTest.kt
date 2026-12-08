package dev.dpvr.g5.edit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 設計 §6 P4-①「`VideoEditRequest` JSON 直列化/復号、16px 整列計算、時刻補間二分探索」のうち P4 受持分。 */
class VideoEditRequestTest {

    // ---------------------------------------------------------------- 16px 整列（設計 §0.1-②・§4.3.2）

    @Test
    fun alignmentFixesG5Width1508() {
        // G5 動画 1508×2016 → 1504×2016（1508 % 16 == 4）
        assertEquals(1504 to 2016, VideoAlignment.alignedSize(1508, 2016))
        assertTrue(VideoAlignment.isAligned(1504, 2016))
        assertFalse(VideoAlignment.isAligned(1508, 2016))
    }

    @Test
    fun alignmentRoundsDownToMultipleOf16() {
        assertEquals(2992 to 4000, VideoAlignment.alignedSize(3000, 4000)) // 3000 → 2992
        assertEquals(1920 to 1072, VideoAlignment.alignedSize(1920, 1080)) // 1080 → 1072
        assertEquals(1504, VideoAlignment.align(1504))
        assertEquals(16, VideoAlignment.align(0))
        assertEquals(16, VideoAlignment.align(5))
    }

    // ---------------------------------------------------------------- JSON 直列化/復号

    @Test
    fun jsonRoundTripKeepsEveryParameter() {
        val request = VideoEditRequest(
            sourceName = "IMAG0007.MP4",
            stabilize = VideoStabilize.STRONG,
            trimStartMs = 1_200L,
            trimEndMs = 4_800L,
            levelDegrees = -2.5f,
            rotate90 = 270,
            brightness = 0.2f,
            contrast = -0.1f,
            saturation = 0.3f,
            temperature = -0.4f,
            filter = VideoFilter.CINEMA,
        )
        assertEquals(request, VideoEditRequest.fromJson(request.toJson()))
    }

    @Test
    fun jsonDecodeRejectsGarbageAndAcceptsMissingFields() {
        assertNull(VideoEditRequest.fromJson(null))
        assertNull(VideoEditRequest.fromJson(""))
        assertNull(VideoEditRequest.fromJson("not json"))
        assertNull(VideoEditRequest.fromJson("""{"sourceName":42}"""))
        // 未知キーは無視、欠けた値は既定値
        val decoded = VideoEditRequest.fromJson("""{"sourceName":"A.MP4","unknown":1}""")
        assertEquals("A.MP4", decoded?.sourceName)
        assertEquals(VideoStabilize.OFF, decoded?.stabilize)
    }

    @Test
    fun jsonDecodeSanitizesOutOfRangeValues() {
        val decoded = VideoEditRequest.fromJson(
            """{"sourceName":"A.MP4","levelDegrees":40.0,"rotate90":450,"brightness":9.0,"trimStartMs":-5}""",
        )
        assertEquals(15f, decoded!!.levelDegrees, 0f)
        assertEquals(90, decoded.rotate90)
        assertEquals(1f, decoded.brightness, 0f)
        assertEquals(0L, decoded.trimStartMs)
    }

    // ---------------------------------------------------------------- トリム範囲クランプ（設計 §3.3）

    @Test
    fun trimRangeClampsToDuration() {
        val duration = 6_000L
        assertEquals(0L to 6_000L, VideoEditRequest().trimRangeMs(duration))
        assertEquals(1_000L to 6_000L, VideoEditRequest(trimStartMs = 1_000L).trimRangeMs(duration))
        assertEquals(5_000L to 6_000L, VideoEditRequest(trimStartMs = 5_000L, trimEndMs = 9_000L).trimRangeMs(duration))
        assertEquals(0L to 4_000L, VideoEditRequest(trimEndMs = 4_000L).trimRangeMs(duration))
    }

    @Test
    fun trimRangeKeepsMinimumOneSecond() {
        val duration = 6_000L
        // 0.5 秒指定でも最小 1.0 秒へ広げる
        assertEquals(0L to 1_000L, VideoEditRequest(trimEndMs = 500L).trimRangeMs(duration))
        // 末尾ぎりぎりは開始側を手前にずらす
        assertEquals(5_000L to 6_000L, VideoEditRequest(trimStartMs = 5_900L, trimEndMs = 5_950L).trimRangeMs(duration))
        // 尺が 1 秒未満なら全体
        assertEquals(0L to 500L, VideoEditRequest().trimRangeMs(500L))
        // 尺不明はそのまま（開始だけ 0 以上へ）
        assertEquals(1_000L to 0L, VideoEditRequest(trimStartMs = 1_000L).trimRangeMs(0L))
    }

    // ------------------------------------------------- クリップ境界（P0-10: durationMs == 0）

    @Test
    fun unknownDurationSkipsClippingEntirely() {
        // 尺が取れない動画はトリム未指定なら ClippingConfiguration を付けない（0ms 出力の防止）
        val request = VideoEditRequest(sourceName = "A.MP4")
        assertFalse(request.needsClipping(0L))
        assertNull(request.clipEndMs(0L))
        // 開始だけ指定 → クリップは必要、終了は「末尾まで」
        val startOnly = VideoEditRequest(sourceName = "A.MP4", trimStartMs = 2_000L)
        assertTrue(startOnly.needsClipping(0L))
        assertNull(startOnly.clipEndMs(0L))
        // 終了を指定 → その値をそのまま使う（尺不明でも 0 は渡さない）
        val endSpecified = VideoEditRequest(sourceName = "A.MP4", trimEndMs = 3_000L)
        assertTrue(endSpecified.needsClipping(0L))
        assertEquals(3_000L, endSpecified.clipEndMs(0L))
    }

    @Test
    fun fullLengthRequestSkipsClipping() {
        val duration = 6_000L
        assertFalse(VideoEditRequest().needsClipping(duration))
        assertNull(VideoEditRequest().clipEndMs(duration))
        // 末尾まで指定もクリップ不要
        assertFalse(VideoEditRequest(trimEndMs = duration).needsClipping(duration))
        assertNull(VideoEditRequest(trimEndMs = duration).clipEndMs(duration))
    }

    @Test
    fun trimCreatesClippingWithNonZeroEnd() {
        val duration = 6_000L
        val request = VideoEditRequest(trimStartMs = 1_000L, trimEndMs = 4_000L)
        assertTrue(request.needsClipping(duration))
        assertEquals(4_000L, request.clipEndMs(duration))
        // 最小尺へ広げられた結果も 0 にはならない
        val tiny = VideoEditRequest(trimStartMs = 0L, trimEndMs = 500L)
        assertEquals(1_000L, tiny.clipEndMs(duration))
        assertTrue((tiny.clipEndMs(duration) ?: 0L) > 0L)
    }

    // ---------------------------------------------------------------- isNoOp（P5 の保存ボタン判定）

    @Test
    fun defaultRequestIsNoOp() {
        assertTrue(VideoEditRequest(sourceName = "IMAG0007.MP4").isNoOp(6_000L))
        assertTrue(VideoEditRequest(sourceName = "IMAG0007.MP4").isNoOp(0L))
        // フル尺トリム指定は無変更と同じ
        assertTrue(VideoEditRequest(trimStartMs = 0L, trimEndMs = 6_000L).isNoOp(6_000L))
    }

    @Test
    fun anyChangeIsNotNoOp() {
        assertFalse(VideoEditRequest(trimEndMs = 3_000L).isNoOp(6_000L))
        assertFalse(VideoEditRequest(stabilize = VideoStabilize.STANDARD).isNoOp(6_000L))
        assertFalse(VideoEditRequest(levelDegrees = 1.5f).isNoOp(6_000L))
        assertFalse(VideoEditRequest(rotate90 = 90).isNoOp(6_000L))
        assertFalse(VideoEditRequest(filter = VideoFilter.MONO).isNoOp(6_000L))
        assertFalse(VideoEditRequest(brightness = 0.1f).isNoOp(6_000L))
        assertFalse(VideoEditRequest(temperature = -0.1f).isNoOp(6_000L))
    }

    @Test
    fun rotationIsNormalizedToQuarterTurns() {
        assertEquals(270, VideoEditRequest.normalizeRotation(-90))
        assertEquals(90, VideoEditRequest.normalizeRotation(450))
        assertEquals(180, VideoEditRequest.normalizeRotation(180))
        assertEquals(0, VideoEditRequest.normalizeRotation(720))
        assertEquals(180, VideoEditRequest(rotate90 = -180).sanitized().rotate90)
    }

    @Test
    fun stabilizeZoomMatchesDesignPresets() {
        assertEquals(1.12f, VideoStabilize.STANDARD.zoom, 0f)
        assertEquals(1.22f, VideoStabilize.STRONG.zoom, 0f)
        assertEquals(1f, VideoStabilize.OFF.zoom, 0f)
    }
}
