package dev.dpvr.g5.core

import io.github.wettyserial.g5.G5Event
import io.github.wettyserial.g5.proto.G5Commands
import io.github.wettyserial.g5.state.ActionState
import io.github.wettyserial.g5.state.Battery
import io.github.wettyserial.g5.state.Capabilities
import io.github.wettyserial.g5.state.CaptureState
import io.github.wettyserial.g5.state.ConnectionState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AutoCaptureControllerTest {

    private class FakeGateway(
        initialBattery: Battery? = Battery(percent = 80, charging = false),
        initialCaps: Capabilities = Capabilities(hasCamera = true, hasVideo = true, hasAudioRecord = true, recordSec = 60),
        override val optimisticVideoState: Boolean = false,
        override var minBatteryPercent: Int = 20,
        initialFileCount: Int? = null,
    ) : AutoCaptureGateway {
        override val connection = MutableStateFlow(ConnectionState.READY)
        override val capabilities = MutableStateFlow(initialCaps)
        override val battery = MutableStateFlow(initialBattery)
        override val capture = MutableStateFlow(CaptureState())
        override val fileCount = MutableStateFlow(initialFileCount)
        override val wifiTransferActive = MutableStateFlow(false)
        override val liveActive = MutableStateFlow(false)
        override val events = MutableSharedFlow<G5Event>(
            extraBufferCapacity = 32,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )

        var photoCount = 0
        val videoCommands = mutableListOf<Boolean>()
        val audioCommands = mutableListOf<Boolean>()
        var pollCount = 0

        /** true のとき sendVideo(true) が呼ばれたら自動で capture.video = true にする。 */
        var autoConfirmVideoStart: Boolean = true
        var onVideoStart: ((attemptIndex: Int) -> Unit)? = null
        private var videoStartAttempts = 0

        /** true のとき sendAudio(true) が呼ばれたら自動で capture.audio = true にする。 */
        var autoConfirmAudioStart: Boolean = true
        var onAudioStart: ((attemptIndex: Int) -> Unit)? = null
        private var audioStartAttempts = 0

        override fun sendPhoto(): Boolean {
            photoCount++
            return true
        }

        override fun sendVideo(start: Boolean): Boolean {
            videoCommands += start
            if (start) {
                val idx = videoStartAttempts++
                val hook = onVideoStart
                if (hook != null) {
                    hook(idx)
                } else if (autoConfirmVideoStart) {
                    capture.value = capture.value.copy(video = true)
                }
            } else {
                capture.value = capture.value.copy(video = false)
            }
            return true
        }

        override fun sendAudio(start: Boolean): Boolean {
            audioCommands += start
            if (start) {
                val idx = audioStartAttempts++
                val hook = onAudioStart
                if (hook != null) {
                    hook(idx)
                } else if (autoConfirmAudioStart) {
                    capture.value = capture.value.copy(audio = true)
                }
            } else {
                capture.value = capture.value.copy(audio = false)
            }
            return true
        }

        override fun pollOnce() {
            pollCount++
        }
    }

    private fun actionState(video: Boolean) = ActionState(
        photo = false,
        video = video,
        audio = false,
        volumeUp = false,
        volumeDown = false,
        nod = false,
        shake = false,
        play = false,
        wear = true,
    )

    private fun TestScope.engine(gateway: FakeGateway): AutoCaptureEngine = AutoCaptureEngine(
        scope = backgroundScope,
        gateway = gateway,
        nowMs = { currentTime },
        log = {},
    )

    @Test
    fun photoIntervalTakesPhotosAtIntervalAndCounts() = runTest {
        val gw = FakeGateway()
        val eng = engine(gw)

        assertTrue(eng.start(AutoCaptureMode.PHOTO_INTERVAL, AutoCaptureParams(intervalSec = 30)))
        runCurrent()
        assertEquals(1, gw.photoCount)
        assertEquals(1, eng.state.value.count)
        assertEquals(AutoCapturePhase.RUNNING, eng.state.value.phase)

        advanceTimeBy(29_000)
        runCurrent()
        assertEquals(1, gw.photoCount)

        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(2, gw.photoCount)
        assertEquals(2, eng.state.value.count)

        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(4, gw.photoCount)
        assertEquals(4, eng.state.value.count)

        eng.stop()
        assertEquals(AutoCapturePhase.IDLE, eng.state.value.phase)
        assertEquals(AutoCaptureStopReason.USER, eng.state.value.stopReason)
    }

    @Test
    fun continuousVideoCycleViaCaptureState() = runTest {
        val gw = FakeGateway()
        val eng = engine(gw)

        assertTrue(eng.start(AutoCaptureMode.CONTINUOUS_VIDEO, AutoCaptureParams(intervalSec = 0, clipSec = 60)))
        runCurrent()
        assertEquals(listOf(true), gw.videoCommands)
        assertEquals(0, eng.state.value.count)

        // 60 秒後に capture.video = false で録画終了を検知
        advanceTimeBy(60_000)
        gw.capture.value = CaptureState(video = false)
        runCurrent()
        assertEquals(1, eng.state.value.count)
        // 連続動画: 間隔なし。ただしグラスがファイルを閉じるまで CLIP_GAP_MS だけ置いて次クリップ
        advanceTimeBy(AutoCaptureEngine.CLIP_GAP_MS + 100)
        runCurrent()
        assertEquals(listOf(true, true), gw.videoCommands)

        eng.stop()
        // 録画中だったため停止コマンドが送られる
        assertEquals(listOf(true, true, false), gw.videoCommands)
    }

    @Test
    fun videoIntervalWaitsIntervalBetweenClips() = runTest {
        val gw = FakeGateway()
        val eng = engine(gw)

        assertTrue(eng.start(AutoCaptureMode.VIDEO_INTERVAL, AutoCaptureParams(intervalSec = 120, clipSec = 60)))
        runCurrent()
        assertEquals(listOf(true), gw.videoCommands)
        assertEquals(0, eng.state.value.count)

        // 1 本目終了
        advanceTimeBy(60_000)
        gw.capture.value = CaptureState(video = false)
        runCurrent()
        assertEquals(1, eng.state.value.count)
        assertEquals(listOf(true), gw.videoCommands)

        // 間隔待ち中は次の録画を開始しない
        advanceTimeBy(119_000)
        runCurrent()
        assertEquals(listOf(true), gw.videoCommands)

        // 120 秒経過で 2 本目を開始
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(listOf(true, true), gw.videoCommands)
    }

    @Test
    fun videoIntervalStopDuringRecordingSendsVideoStop() = runTest {
        val gw = FakeGateway()
        val eng = engine(gw)

        assertTrue(eng.start(AutoCaptureMode.VIDEO_INTERVAL, AutoCaptureParams(intervalSec = 60, clipSec = 60)))
        runCurrent()
        assertEquals(listOf(true), gw.videoCommands)

        // 録画中の手動停止で 0x24（video=false）を送る
        advanceTimeBy(10_000)
        eng.stop()
        assertEquals(listOf(true, false), gw.videoCommands)
        assertEquals(AutoCapturePhase.IDLE, eng.state.value.phase)
        assertEquals(AutoCaptureStopReason.USER, eng.state.value.stopReason)
    }

    @Test
    fun videoIntervalEndsOnActionSyncAndVideoStopEvents() = runTest {
        val gw = FakeGateway(optimisticVideoState = true)
        gw.onVideoStart = {
            gw.capture.value = CaptureState(video = true)
            gw.events.tryEmit(G5Event.Action(actionState(video = true)))
        }
        val eng = engine(gw)

        assertTrue(eng.start(AutoCaptureMode.CONTINUOUS_VIDEO, AutoCaptureParams(intervalSec = 0, clipSec = 60)))
        runCurrent()
        assertEquals(listOf(true), gw.videoCommands)

        // 1 本目: 0x45 Action(video=false) で終了検知 → すぐ次クリップ開始
        advanceTimeBy(30_000)
        gw.events.tryEmit(G5Event.Action(actionState(video = false)))
        runCurrent()
        assertEquals(1, eng.state.value.count)
        advanceTimeBy(AutoCaptureEngine.CLIP_GAP_MS + 100)
        runCurrent()
        assertEquals(listOf(true, true), gw.videoCommands)

        // 2 本目: 0x24 通知（VIDEO_STOP）で終了検知 → すぐ次クリップ開始
        advanceTimeBy(20_000)
        gw.events.tryEmit(G5Event.Other(G5Commands.VIDEO_STOP, byteArrayOf(0x00)))
        runCurrent()
        assertEquals(2, eng.state.value.count)
    }

    @Test
    fun continuousVideoTimeoutSendsVideoStopSafely() = runTest {
        val gw = FakeGateway()
        val eng = engine(gw)

        assertTrue(eng.start(AutoCaptureMode.CONTINUOUS_VIDEO, AutoCaptureParams(intervalSec = 0, clipSec = 60)))
        runCurrent()
        assertEquals(listOf(true), gw.videoCommands)

        // クリップ長 60s + 猶予 30s = 90s 未満では停止コマンドを送らない
        advanceTimeBy(89_000)
        runCurrent()
        assertEquals(listOf(true), gw.videoCommands)

        // 90s 到達で安全のため video(false) を送って 1 本完了 → すぐ次クリップ開始
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(1, eng.state.value.count)
        advanceTimeBy(AutoCaptureEngine.CLIP_GAP_MS + 100)
        runCurrent()
        assertEquals(listOf(true, false, true), gw.videoCommands)
        assertEquals(1, eng.state.value.count)
    }

    @Test
    fun infiniteVideoChainsImmediatelyAndStopsAtTotalSec() = runTest {
        val gw = FakeGateway(initialCaps = Capabilities(hasCamera = true, hasVideo = true, recordSec = 60))
        val eng = engine(gw)

        assertTrue(eng.start(AutoCaptureMode.INFINITE_VIDEO, AutoCaptureParams(clipSec = 60, totalSec = 180)))
        runCurrent()
        assertEquals(listOf(true), gw.videoCommands)

        // 1 本目終了（60s）→ 即座に 2 本目開始
        advanceTimeBy(60_000)
        gw.capture.value = CaptureState(video = false)
        runCurrent()
        assertEquals(1, eng.state.value.count)
        advanceTimeBy(AutoCaptureEngine.CLIP_GAP_MS + 100)
        runCurrent()
        assertEquals(listOf(true, true), gw.videoCommands)

        // 2 本目終了（120s）→ 即座に 3 本目開始
        advanceTimeBy(60_000)
        gw.capture.value = CaptureState(video = false)
        runCurrent()
        assertEquals(2, eng.state.value.count)
        advanceTimeBy(AutoCaptureEngine.CLIP_GAP_MS + 100)
        runCurrent()
        assertEquals(listOf(true, true, true), gw.videoCommands)

        // 3 本目は合計時間（180s）でタイムアウト打ち切り: 安全停止として video(false) を送って停止し、4 本目は開始しない
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(3, eng.state.value.count)
        assertEquals(listOf(true, true, true, false), gw.videoCommands)
        assertEquals(AutoCapturePhase.STOPPED, eng.state.value.phase)
        assertEquals(AutoCaptureStopReason.TOTAL_DURATION_REACHED, eng.state.value.stopReason)
    }

    @Test
    fun infiniteVideoUnlimitedContinuesUntilManualStop() = runTest {
        val gw = FakeGateway(initialCaps = Capabilities(hasCamera = true, hasVideo = true, recordSec = 60))
        val eng = engine(gw)

        assertTrue(eng.start(AutoCaptureMode.INFINITE_VIDEO, AutoCaptureParams(clipSec = 60, totalSec = 0)))
        runCurrent()
        assertEquals(1, gw.videoCommands.count { it })

        repeat(4) {
            advanceTimeBy(60_000)
            gw.capture.value = CaptureState(video = false)
            runCurrent()
            advanceTimeBy(AutoCaptureEngine.CLIP_GAP_MS + 100)
            runCurrent()
        }

        assertEquals(4, eng.state.value.count)
        assertEquals(5, gw.videoCommands.count { it })
        assertEquals(AutoCapturePhase.RUNNING, eng.state.value.phase)

        eng.stop()
        assertEquals(AutoCapturePhase.IDLE, eng.state.value.phase)
    }

    @Test
    fun batteryBelow20StopsActiveSessionAndVideo() = runTest {
        val gw = FakeGateway(initialBattery = Battery(percent = 25, charging = false))
        val eng = engine(gw)

        assertTrue(eng.start(AutoCaptureMode.CONTINUOUS_VIDEO, AutoCaptureParams(intervalSec = 60, clipSec = 60)))
        runCurrent()
        assertEquals(listOf(true), gw.videoCommands)

        // 20% ちょうどは継続
        gw.battery.value = Battery(percent = 20, charging = false)
        runCurrent()
        assertEquals(AutoCapturePhase.RUNNING, eng.state.value.phase)

        // 19% で即停止し、録画中なので video(false) を送る
        gw.battery.value = Battery(percent = 19, charging = false)
        runCurrent()
        assertEquals(AutoCapturePhase.STOPPED, eng.state.value.phase)
        assertEquals(AutoCaptureStopReason.BATTERY_LOW, eng.state.value.stopReason)
        assertEquals(listOf(true, false), gw.videoCommands)
    }

    @Test
    fun batteryBelow20RefusesStart() = runTest {
        val gw = FakeGateway(initialBattery = Battery(percent = 19, charging = false))
        val eng = engine(gw)

        assertFalse(eng.start(AutoCaptureMode.PHOTO_INTERVAL, AutoCaptureParams(intervalSec = 30)))
        assertEquals(AutoCapturePhase.STOPPED, eng.state.value.phase)
        assertEquals(AutoCaptureStopReason.BATTERY_LOW, eng.state.value.stopReason)
        assertEquals(0, gw.photoCount)
    }

    @Test
    fun batteryStopRuleUsesThresholdAndHardMin() {
        // 既定 20%: 19 で停止・20 は継続
        assertTrue(isBatteryStopRequired(percent = 19, thresholdPercent = 20))
        assertFalse(isBatteryStopRequired(percent = 20, thresholdPercent = 20))

        // しきい値 10%: 9 で停止・10 は継続
        assertTrue(isBatteryStopRequired(percent = 9, thresholdPercent = 10))
        assertFalse(isBatteryStopRequired(percent = 10, thresholdPercent = 10))

        // 解除（0）: 2 は継続・1 以下は常に停止
        assertFalse(isBatteryStopRequired(percent = 2, thresholdPercent = 0))
        assertTrue(isBatteryStopRequired(percent = 1, thresholdPercent = 0))
        assertTrue(isBatteryStopRequired(percent = 0, thresholdPercent = 0))
    }

    @Test
    fun batteryThresholdTenStopsBelowTen() = runTest {
        val gw = FakeGateway(initialBattery = Battery(percent = 15, charging = false), minBatteryPercent = 10)
        val eng = engine(gw)

        // しきい値 10% なら 15% で開始できる
        assertTrue(eng.start(AutoCaptureMode.PHOTO_INTERVAL, AutoCaptureParams(intervalSec = 60)))
        runCurrent()
        assertEquals(AutoCapturePhase.RUNNING, eng.state.value.phase)

        // 10% ちょうどは継続
        gw.battery.value = Battery(percent = 10, charging = false)
        runCurrent()
        assertEquals(AutoCapturePhase.RUNNING, eng.state.value.phase)

        // 10% 未満で停止
        gw.battery.value = Battery(percent = 9, charging = false)
        runCurrent()
        assertEquals(AutoCapturePhase.STOPPED, eng.state.value.phase)
        assertEquals(AutoCaptureStopReason.BATTERY_LOW, eng.state.value.stopReason)
    }

    @Test
    fun batteryThresholdZeroKeepsRunningAt2PercentAndStopsAt1Percent() = runTest {
        val gw = FakeGateway(initialBattery = Battery(percent = 50, charging = false), minBatteryPercent = 0)
        val eng = engine(gw)

        assertTrue(eng.start(AutoCaptureMode.PHOTO_INTERVAL, AutoCaptureParams(intervalSec = 60)))
        runCurrent()
        assertEquals(AutoCapturePhase.RUNNING, eng.state.value.phase)

        // 解除中は 2% でも継続する
        gw.battery.value = Battery(percent = 2, charging = false)
        runCurrent()
        assertEquals(AutoCapturePhase.RUNNING, eng.state.value.phase)

        // 解除中でも 1% は安全弁で停止する
        gw.battery.value = Battery(percent = 1, charging = false)
        runCurrent()
        assertEquals(AutoCapturePhase.STOPPED, eng.state.value.phase)
        assertEquals(AutoCaptureStopReason.BATTERY_LOW, eng.state.value.stopReason)
    }

    @Test
    fun batteryThresholdZeroStillRefusesStartAt1Percent() = runTest {
        val gw = FakeGateway(initialBattery = Battery(percent = 1, charging = false), minBatteryPercent = 0)
        val eng = engine(gw)

        assertFalse(eng.start(AutoCaptureMode.PHOTO_INTERVAL, AutoCaptureParams(intervalSec = 60)))
        assertEquals(AutoCapturePhase.STOPPED, eng.state.value.phase)
        assertEquals(AutoCaptureStopReason.BATTERY_LOW, eng.state.value.stopReason)
        assertEquals(0, gw.photoCount)
    }

    @Test
    fun wifiTransferPausesAndResumes() = runTest {
        val gw = FakeGateway()
        val eng = engine(gw)

        assertTrue(eng.start(AutoCaptureMode.PHOTO_INTERVAL, AutoCaptureParams(intervalSec = 30)))
        runCurrent()
        assertEquals(1, gw.photoCount)

        // 10 秒後に転送開始 → PAUSED_TRANSFER
        advanceTimeBy(10_000)
        gw.wifiTransferActive.value = true
        runCurrent()
        assertEquals(AutoCapturePhase.PAUSED_TRANSFER, eng.state.value.phase)

        // 間隔 30 秒を過ぎても転送中は撮らない
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(1, gw.photoCount)

        // 転送終了で RUNNING へ復帰し、即座に次の撮影が走る
        gw.wifiTransferActive.value = false
        runCurrent()
        assertEquals(AutoCapturePhase.RUNNING, eng.state.value.phase)
        assertEquals(2, gw.photoCount)
    }

    @Test
    fun disconnectPreservesSessionAndResumesOnReconnect() = runTest {
        val gw = FakeGateway()
        val eng = engine(gw)

        assertTrue(eng.start(AutoCaptureMode.PHOTO_INTERVAL, AutoCaptureParams(intervalSec = 30)))
        runCurrent()
        assertEquals(1, gw.photoCount)

        // 切断 → セッションとカウントを保持して WAITING_RECONNECT
        gw.connection.value = ConnectionState.DISCONNECTED
        runCurrent()
        assertEquals(AutoCapturePhase.WAITING_RECONNECT, eng.state.value.phase)
        assertEquals(1, eng.state.value.count)

        // 4 分経過してもまだ断念しない・送信もしない
        advanceTimeBy(4 * 60_000L)
        runCurrent()
        assertEquals(AutoCapturePhase.WAITING_RECONNECT, eng.state.value.phase)
        assertEquals(1, gw.photoCount)

        // 5 分以内に READY 復帰 → 自動再開
        gw.connection.value = ConnectionState.READY
        runCurrent()
        assertEquals(AutoCapturePhase.RUNNING, eng.state.value.phase)
        assertEquals(2, gw.photoCount)
        assertEquals(2, eng.state.value.count)
    }

    @Test
    fun disconnectStopsAfterFiveMinutes() = runTest {
        val gw = FakeGateway()
        val eng = engine(gw)

        assertTrue(eng.start(AutoCaptureMode.PHOTO_INTERVAL, AutoCaptureParams(intervalSec = 30)))
        runCurrent()
        assertEquals(1, gw.photoCount)

        gw.connection.value = ConnectionState.DISCONNECTED
        runCurrent()
        assertEquals(AutoCapturePhase.WAITING_RECONNECT, eng.state.value.phase)

        advanceTimeBy(AutoCaptureEngine.RECONNECT_TIMEOUT_MS - 1_000L)
        runCurrent()
        assertEquals(AutoCapturePhase.WAITING_RECONNECT, eng.state.value.phase)

        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(AutoCapturePhase.STOPPED, eng.state.value.phase)
        assertEquals(AutoCaptureStopReason.RECONNECT_TIMEOUT, eng.state.value.stopReason)
        assertEquals(1, gw.photoCount)
    }

    @Test
    fun videoStartRejectionRetriesThreeTimesThenStops() = runTest {
        val gw = FakeGateway()
        gw.autoConfirmVideoStart = false
        val eng = engine(gw)

        assertTrue(eng.start(AutoCaptureMode.CONTINUOUS_VIDEO, AutoCaptureParams(intervalSec = 60, clipSec = 60)))
        runCurrent()
        // 初回送信
        assertEquals(1, gw.videoCommands.size)

        // 10s 確認タイムアウト + 10s 待機 = 20s で再試行 1 回目
        advanceTimeBy(20_000)
        runCurrent()
        assertEquals(2, gw.videoCommands.size)

        // さらに 20s で再試行 2 回目
        advanceTimeBy(20_000)
        runCurrent()
        assertEquals(3, gw.videoCommands.size)

        // さらに 20s で再試行 3 回目
        advanceTimeBy(20_000)
        runCurrent()
        assertEquals(4, gw.videoCommands.size)

        // 3 回目の再試行も 10s タイムアウト → 停止
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(AutoCapturePhase.STOPPED, eng.state.value.phase)
        assertEquals(AutoCaptureStopReason.VIDEO_START_FAILED, eng.state.value.stopReason)
    }

    @Test
    fun videoStartRetrySucceedsOnSecondAttempt() = runTest {
        val gw = FakeGateway()
        gw.onVideoStart = { attempt ->
            // 1 回目は拒否（録画状態にならない）、2 回目で成功
            if (attempt >= 1) {
                gw.capture.value = CaptureState(video = true)
            }
        }
        val eng = engine(gw)

        assertTrue(eng.start(AutoCaptureMode.CONTINUOUS_VIDEO, AutoCaptureParams(intervalSec = 60, clipSec = 60)))
        runCurrent()
        assertEquals(1, gw.videoCommands.size)

        // 10s タイムアウト + 10s 待機で再試行 1 回目が成功
        advanceTimeBy(20_000)
        runCurrent()
        assertEquals(2, gw.videoCommands.size)
        assertEquals(AutoCapturePhase.RUNNING, eng.state.value.phase)

        // 録画終了を検知してカウントが増える
        advanceTimeBy(30_000)
        gw.capture.value = CaptureState(video = false)
        runCurrent()
        assertEquals(1, eng.state.value.count)
    }

    @Test
    fun liveActiveRefusesStartAndLiveStartingStopsSession() = runTest {
        val gw = FakeGateway()
        val eng = engine(gw)

        // ライブ配信中は開始を拒否
        gw.liveActive.value = true
        assertFalse(eng.start(AutoCaptureMode.PHOTO_INTERVAL, AutoCaptureParams(intervalSec = 30)))
        assertEquals(AutoCapturePhase.IDLE, eng.state.value.phase)
        assertEquals(0, gw.photoCount)

        // ライブ終了後は開始できる
        gw.liveActive.value = false
        assertTrue(eng.start(AutoCaptureMode.PHOTO_INTERVAL, AutoCaptureParams(intervalSec = 30)))
        runCurrent()
        assertEquals(AutoCapturePhase.RUNNING, eng.state.value.phase)
        assertEquals(1, gw.photoCount)

        // 実行中にライブが始まったら停止
        gw.liveActive.value = true
        runCurrent()
        assertEquals(AutoCapturePhase.STOPPED, eng.state.value.phase)
        assertEquals(AutoCaptureStopReason.LIVE_ACTIVE, eng.state.value.stopReason)
    }

    @Test
    fun modeExclusivityRefusesOtherModesWhileActive() = runTest {
        val gw = FakeGateway()
        val eng = engine(gw)

        assertTrue(eng.start(AutoCaptureMode.PHOTO_INTERVAL, AutoCaptureParams(intervalSec = 60)))
        runCurrent()

        // 実行中の他モード・同モードはいずれも上書きせず拒否
        assertFalse(eng.start(AutoCaptureMode.CONTINUOUS_VIDEO, AutoCaptureParams(intervalSec = 300, clipSec = 60)))
        assertFalse(eng.start(AutoCaptureMode.INFINITE_VIDEO, AutoCaptureParams(totalSec = 600)))
        assertFalse(eng.start(AutoCaptureMode.PHOTO_INTERVAL, AutoCaptureParams(intervalSec = 10)))

        assertEquals(AutoCaptureMode.PHOTO_INTERVAL, eng.state.value.mode)
        assertEquals(60, eng.state.value.params.intervalSec)
        assertEquals(AutoCapturePhase.RUNNING, eng.state.value.phase)
    }

    @Test
    fun infiniteAudioStopsAtSegmentAndRestarts() = runTest {
        val gw = FakeGateway()
        val eng = engine(gw)

        assertTrue(eng.start(AutoCaptureMode.INFINITE_AUDIO, AutoCaptureParams(segmentSec = 300)))
        runCurrent()
        assertEquals(listOf(true), gw.audioCommands)
        assertEquals(0, eng.state.value.count)

        // 区切り長未満では停止しない
        advanceTimeBy(299_000)
        runCurrent()
        assertEquals(listOf(true), gw.audioCommands)

        // 300 秒経過で 0x34 00 を送り、CLIP_GAP_MS 後に次区切りを開始
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(1, eng.state.value.count)
        assertEquals(listOf(true, false), gw.audioCommands)

        advanceTimeBy(AutoCaptureEngine.CLIP_GAP_MS + 100)
        runCurrent()
        assertEquals(listOf(true, false, true), gw.audioCommands)
    }

    @Test
    fun infiniteAudioRestartsWhenStoppedExternally() = runTest {
        val gw = FakeGateway()
        val eng = engine(gw)

        assertTrue(eng.start(AutoCaptureMode.INFINITE_AUDIO, AutoCaptureParams(segmentSec = 300)))
        runCurrent()
        assertEquals(listOf(true), gw.audioCommands)

        // グラス側で録音が止まったら次区切りを始める
        advanceTimeBy(60_000)
        gw.capture.value = CaptureState(audio = false)
        runCurrent()
        assertEquals(1, eng.state.value.count)
        assertEquals(listOf(true), gw.audioCommands)

        advanceTimeBy(AutoCaptureEngine.CLIP_GAP_MS + 100)
        runCurrent()
        assertEquals(listOf(true, true), gw.audioCommands)
    }

    @Test
    fun infiniteAudioManualStopSendsAudioStop() = runTest {
        val gw = FakeGateway()
        val eng = engine(gw)

        assertTrue(eng.start(AutoCaptureMode.INFINITE_AUDIO, AutoCaptureParams(segmentSec = 300)))
        runCurrent()
        assertEquals(listOf(true), gw.audioCommands)

        // 録音中の手動停止で 0x34 00 を送る
        advanceTimeBy(10_000)
        eng.stop()
        assertEquals(listOf(true, false), gw.audioCommands)
        assertEquals(AutoCapturePhase.IDLE, eng.state.value.phase)
        assertEquals(AutoCaptureStopReason.USER, eng.state.value.stopReason)
    }

    @Test
    fun videoTwoConsecutiveShortClipsWithoutNewFileStopsStorageFull() = runTest {
        val gw = FakeGateway(initialFileCount = 122)
        val eng = engine(gw)

        assertTrue(eng.start(AutoCaptureMode.CONTINUOUS_VIDEO, AutoCaptureParams(intervalSec = 0, clipSec = 60)))
        runCurrent()
        assertEquals(listOf(true), gw.videoCommands)

        // 1 本目: 5 秒未満で終了かつ FILE_COUNT 据え置き → まだ継続
        advanceTimeBy(4_000)
        gw.capture.value = CaptureState(video = false)
        runCurrent()
        advanceTimeBy(
            AutoCaptureEngine.STORAGE_FULL_FILE_COUNT_WAIT_MS +
                AutoCaptureEngine.STORAGE_FULL_POLL_SETTLE_MS +
                AutoCaptureEngine.CLIP_GAP_MS,
        )
        runCurrent()
        assertEquals(AutoCapturePhase.RUNNING, eng.state.value.phase)
        assertEquals(listOf(true, true), gw.videoCommands)
        assertTrue(gw.pollCount >= 1)

        // 2 本目: 連続で 5 秒未満終了かつ FILE_COUNT 据え置き → STORAGE_FULL で停止
        advanceTimeBy(4_000)
        gw.capture.value = CaptureState(video = false)
        runCurrent()
        advanceTimeBy(
            AutoCaptureEngine.STORAGE_FULL_FILE_COUNT_WAIT_MS +
                AutoCaptureEngine.STORAGE_FULL_POLL_SETTLE_MS +
                100,
        )
        runCurrent()
        assertEquals(AutoCapturePhase.STOPPED, eng.state.value.phase)
        assertEquals(AutoCaptureStopReason.STORAGE_FULL, eng.state.value.stopReason)
        assertEquals(listOf(true, true), gw.videoCommands)
    }

    @Test
    fun videoSingleShortClipWithoutNewFileContinues() = runTest {
        val gw = FakeGateway(initialFileCount = 122)
        val eng = engine(gw)

        assertTrue(eng.start(AutoCaptureMode.CONTINUOUS_VIDEO, AutoCaptureParams(intervalSec = 0, clipSec = 60)))
        runCurrent()

        // 1 本目: 短時間終了かつ件数据え置き（1 回だけなら継続）
        advanceTimeBy(4_000)
        gw.capture.value = CaptureState(video = false)
        runCurrent()
        advanceTimeBy(
            AutoCaptureEngine.STORAGE_FULL_FILE_COUNT_WAIT_MS +
                AutoCaptureEngine.STORAGE_FULL_POLL_SETTLE_MS +
                AutoCaptureEngine.CLIP_GAP_MS,
        )
        runCurrent()
        assertEquals(AutoCapturePhase.RUNNING, eng.state.value.phase)
        assertEquals(listOf(true, true), gw.videoCommands)

        // 2 本目: 通常録画で件数が増えれば連続カウントがリセットされる
        advanceTimeBy(30_000)
        gw.fileCount.value = 123
        gw.capture.value = CaptureState(video = false)
        runCurrent()
        advanceTimeBy(AutoCaptureEngine.CLIP_GAP_MS + 100)
        runCurrent()
        assertEquals(AutoCapturePhase.RUNNING, eng.state.value.phase)
        assertEquals(listOf(true, true, true), gw.videoCommands)

        // 3 本目: 再び 1 回だけ短時間＋件数据え置きでも停止しない
        advanceTimeBy(4_000)
        gw.capture.value = CaptureState(video = false)
        runCurrent()
        advanceTimeBy(
            AutoCaptureEngine.STORAGE_FULL_FILE_COUNT_WAIT_MS +
                AutoCaptureEngine.STORAGE_FULL_POLL_SETTLE_MS +
                AutoCaptureEngine.CLIP_GAP_MS,
        )
        runCurrent()
        assertEquals(AutoCapturePhase.RUNNING, eng.state.value.phase)
        assertEquals(listOf(true, true, true, true), gw.videoCommands)
    }

    @Test
    fun photoIntervalThreeShotsWithoutNewFileStopsStorageFull() = runTest {
        val gw = FakeGateway(initialFileCount = 122)
        val eng = engine(gw)

        assertTrue(eng.start(AutoCaptureMode.PHOTO_INTERVAL, AutoCaptureParams(intervalSec = 30)))
        runCurrent()
        assertEquals(1, gw.photoCount)
        assertEquals(AutoCapturePhase.RUNNING, eng.state.value.phase)

        // 2 回目: まだ継続
        advanceTimeBy(30_000)
        runCurrent()
        assertEquals(2, gw.photoCount)
        assertEquals(AutoCapturePhase.RUNNING, eng.state.value.phase)

        // 3 回目: 3 回送って FILE_COUNT が増えなければ STORAGE_FULL で停止
        advanceTimeBy(30_000)
        runCurrent()
        assertEquals(3, gw.photoCount)
        advanceTimeBy(
            AutoCaptureEngine.STORAGE_FULL_FILE_COUNT_WAIT_MS +
                AutoCaptureEngine.STORAGE_FULL_POLL_SETTLE_MS +
                100,
        )
        runCurrent()
        assertEquals(AutoCapturePhase.STOPPED, eng.state.value.phase)
        assertEquals(AutoCaptureStopReason.STORAGE_FULL, eng.state.value.stopReason)
        assertEquals(3, gw.photoCount)
        assertTrue(gw.pollCount >= 1)
    }
}
