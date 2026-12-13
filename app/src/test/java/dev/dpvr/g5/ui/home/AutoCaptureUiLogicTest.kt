package dev.dpvr.g5.ui.home

import dev.dpvr.g5.R
import dev.dpvr.g5.core.AutoCaptureMode
import dev.dpvr.g5.core.AutoCaptureStopReason
import dev.dpvr.g5.core.autoCaptureElapsedSec
import dev.dpvr.g5.core.autoCaptureModeLabelRes
import dev.dpvr.g5.core.autoCaptureStopReasonLabelRes
import dev.dpvr.g5.core.formatAutoCaptureElapsed
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 自動撮影 UI・通知の純粋関数（段階値丸め・録画長変更判定・経過時間整形）の単体テスト。 */
class AutoCaptureUiLogicTest {

    @Test
    fun nearestStepIndex_matchesExactAndRoundsNearest() {
        assertEquals(0, nearestStepIndex(AUTO_CAPTURE_INTERVAL_STEPS, 10))
        assertEquals(4, nearestStepIndex(AUTO_CAPTURE_INTERVAL_STEPS, 60))
        assertEquals(AUTO_CAPTURE_INTERVAL_STEPS.lastIndex, nearestStepIndex(AUTO_CAPTURE_INTERVAL_STEPS, 1800))
        // 段階に無い値は最近傍へ丸める
        assertEquals(2, nearestStepIndex(AUTO_CAPTURE_INTERVAL_STEPS, 28)) // 30 秒
        assertEquals(0, nearestStepIndex(AUTO_CAPTURE_INTERVAL_STEPS, 5))  // 10 秒
        assertEquals(AUTO_CAPTURE_INTERVAL_STEPS.lastIndex, nearestStepIndex(AUTO_CAPTURE_INTERVAL_STEPS, 3600))
    }

    @Test
    fun nearestStepIndex_totalStepsTreatsZeroAsUnlimited() {
        val unlimitedIdx = AUTO_CAPTURE_TOTAL_STEPS.lastIndex
        assertEquals(0, AUTO_CAPTURE_TOTAL_STEPS[unlimitedIdx])
        assertEquals(unlimitedIdx, nearestStepIndex(AUTO_CAPTURE_TOTAL_STEPS, 0))
        assertEquals(unlimitedIdx, nearestStepIndex(AUTO_CAPTURE_TOTAL_STEPS, -1))
        // 正の小さい値は無制限(0)ではなく最短有限値(900秒=15分)へ丸める
        assertEquals(0, nearestStepIndex(AUTO_CAPTURE_TOTAL_STEPS, 600))
        assertEquals(2, nearestStepIndex(AUTO_CAPTURE_TOTAL_STEPS, 3600))
    }

    @Test
    fun requiredRecordLengthSec_setsClipLengthWheneverItDiffers() {
        // 間隔動画・連続動画のクリップ長はグラス側の 0x02 で決まるので、短くするときも送る（実機 2026-12-12）
        assertEquals(30, requiredRecordLengthSec(AutoCaptureMode.VIDEO_INTERVAL, clipSec = 30, currentRecordSec = 60))
        assertEquals(180, requiredRecordLengthSec(AutoCaptureMode.VIDEO_INTERVAL, clipSec = 180, currentRecordSec = 60))
        assertNull(requiredRecordLengthSec(AutoCaptureMode.VIDEO_INTERVAL, clipSec = 60, currentRecordSec = 60))
        assertEquals(180, requiredRecordLengthSec(AutoCaptureMode.VIDEO_INTERVAL, clipSec = 180, currentRecordSec = null))
        assertEquals(30, requiredRecordLengthSec(AutoCaptureMode.CONTINUOUS_VIDEO, clipSec = 30, currentRecordSec = 60))
        assertEquals(180, requiredRecordLengthSec(AutoCaptureMode.CONTINUOUS_VIDEO, clipSec = 180, currentRecordSec = 60))
        assertNull(requiredRecordLengthSec(AutoCaptureMode.CONTINUOUS_VIDEO, clipSec = 60, currentRecordSec = 60))
        assertEquals(180, requiredRecordLengthSec(AutoCaptureMode.CONTINUOUS_VIDEO, clipSec = 180, currentRecordSec = null))
        assertNull(requiredRecordLengthSec(AutoCaptureMode.PHOTO_INTERVAL, clipSec = 180, currentRecordSec = 60))
        assertEquals(180, requiredRecordLengthSec(AutoCaptureMode.INFINITE_VIDEO, clipSec = 180, currentRecordSec = 60))
        assertNull(requiredRecordLengthSec(AutoCaptureMode.INFINITE_AUDIO, clipSec = 180, currentRecordSec = 60))
    }

    @Test
    fun formatAutoCaptureElapsed_formatsMinutesAndHours() {
        assertEquals("00:00", formatAutoCaptureElapsed(0))
        assertEquals("00:00", formatAutoCaptureElapsed(-5))
        assertEquals("00:09", formatAutoCaptureElapsed(9))
        assertEquals("12:25", formatAutoCaptureElapsed(745))
        assertEquals("1:00:00", formatAutoCaptureElapsed(3600))
        assertEquals("2:05:09", formatAutoCaptureElapsed(2 * 3600 + 5 * 60 + 9))
    }

    @Test
    fun autoCaptureElapsedSec_guardsUnstartedAndClockSkew() {
        assertEquals(0, autoCaptureElapsedSec(startedAtMs = 0L, nowMs = 10_000L))
        assertEquals(0, autoCaptureElapsedSec(startedAtMs = 20_000L, nowMs = 10_000L))
        assertEquals(15, autoCaptureElapsedSec(startedAtMs = 10_000L, nowMs = 25_500L))
    }

    @Test
    fun stopReasonAndModeLabels_coverAllEnumValues() {
        assertNull(autoCaptureStopReasonLabelRes(AutoCaptureStopReason.USER))
        assertEquals(R.string.auto_capture_stop_battery_low, autoCaptureStopReasonLabelRes(AutoCaptureStopReason.BATTERY_LOW))
        assertEquals(R.string.auto_capture_stop_storage_full, autoCaptureStopReasonLabelRes(AutoCaptureStopReason.STORAGE_FULL))
        assertEquals(R.string.auto_capture_stop_reconnect_timeout, autoCaptureStopReasonLabelRes(AutoCaptureStopReason.RECONNECT_TIMEOUT))
        assertEquals(R.string.auto_capture_stop_video_start_failed, autoCaptureStopReasonLabelRes(AutoCaptureStopReason.VIDEO_START_FAILED))
        assertEquals(R.string.auto_capture_stop_live_active, autoCaptureStopReasonLabelRes(AutoCaptureStopReason.LIVE_ACTIVE))
        assertEquals(R.string.auto_capture_stop_total_duration, autoCaptureStopReasonLabelRes(AutoCaptureStopReason.TOTAL_DURATION_REACHED))
        assertEquals(R.string.auto_capture_stop_unsupported, autoCaptureStopReasonLabelRes(AutoCaptureStopReason.UNSUPPORTED))

        assertEquals(R.string.auto_capture_mode_photo, autoCaptureModeLabelRes(AutoCaptureMode.PHOTO_INTERVAL))
        assertEquals(R.string.auto_capture_mode_video, autoCaptureModeLabelRes(AutoCaptureMode.VIDEO_INTERVAL))
        assertEquals(R.string.auto_capture_mode_continuous, autoCaptureModeLabelRes(AutoCaptureMode.CONTINUOUS_VIDEO))
        assertEquals(R.string.auto_capture_mode_infinite, autoCaptureModeLabelRes(AutoCaptureMode.INFINITE_VIDEO))
        assertEquals(R.string.auto_capture_mode_infinite_audio, autoCaptureModeLabelRes(AutoCaptureMode.INFINITE_AUDIO))
    }

    @Test
    fun audioPopupState_coversStoppedRecordingAndTransfer() {
        // 停止中: recording=false, elapsed=0
        val stopped = AudioCaptureSheetState(recording = false, elapsedSec = 0)
        assertEquals(false, stopped.recording)
        assertEquals(0, stopped.elapsedSec)

        // 録音中: recording=true, elapsed>0
        val recording = AudioCaptureSheetState(recording = true, elapsedSec = 125)
        assertEquals(true, recording.recording)
        assertEquals(125, recording.elapsedSec)
        // formatAutoCaptureElapsed で整形できること
        assertEquals("02:05", formatAutoCaptureElapsed(recording.elapsedSec))

        // 転送中も recording の値には影響しない（UI 側で transferActive を優先表示）
        val transferWhileRecording = AudioCaptureSheetState(recording = true, elapsedSec = 60)
        assertEquals(true, transferWhileRecording.recording)
    }
}
