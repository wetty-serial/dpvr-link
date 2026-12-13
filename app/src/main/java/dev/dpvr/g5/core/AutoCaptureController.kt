package dev.dpvr.g5.core

import android.content.Context
import dev.dpvr.g5.input.InputEvents
import dev.dpvr.g5.stream.LiveController
import dev.dpvr.g5.stream.LiveRecorder
import dev.dpvr.g5.stream.LiveStreamer
import io.github.wettyserial.g5.G5
import io.github.wettyserial.g5.G5Client
import io.github.wettyserial.g5.G5Event
import io.github.wettyserial.g5.G5Log
import io.github.wettyserial.g5.proto.G5Commands
import io.github.wettyserial.g5.rtsp.G5RtspClient
import io.github.wettyserial.g5.state.Battery
import io.github.wettyserial.g5.state.Capabilities
import io.github.wettyserial.g5.state.CaptureState
import io.github.wettyserial.g5.state.ConnectionState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** 自動撮影の 5 モード（排他）。 */
enum class AutoCaptureMode {
    PHOTO_INTERVAL,
    VIDEO_INTERVAL,
    CONTINUOUS_VIDEO,
    INFINITE_VIDEO,
    INFINITE_AUDIO,
}

/** 自動撮影のフェーズ。UI や通知はこの状態を読むだけにする。 */
enum class AutoCapturePhase {
    /** 停止中（初期状態または手動停止後）。 */
    IDLE,
    /** 実行中。 */
    RUNNING,
    /** Wi-Fi 転送中のため一時停止中（転送終了で自動再開）。 */
    PAUSED_TRANSFER,
    /** BLE 切断のため待機中（5 分以内に READY 復帰で自動再開）。 */
    WAITING_RECONNECT,
    /** 終了理由付きで自動停止した状態。 */
    STOPPED,
}

/** 自動撮影が停止した理由。 */
enum class AutoCaptureStopReason {
    USER,
    BATTERY_LOW,
    STORAGE_FULL,
    RECONNECT_TIMEOUT,
    VIDEO_START_FAILED,
    LIVE_ACTIVE,
    TOTAL_DURATION_REACHED,
    UNSUPPORTED,
}

/** モードごとのパラメータ。 */
data class AutoCaptureParams(
    /** 間隔写真・間隔動画の間隔（秒）。 */
    val intervalSec: Int = 60,
    /** 間隔動画・連続動画のクリップ長（秒）。タイムアウト（clipSec + 30 秒）の基準に使う。 */
    val clipSec: Int = 60,
    /** 間隔動画・無限録画・無限録音の合計時間（秒、0 = 無制限）。 */
    val totalSec: Int = 0,
    /** 無限録音の区切り長（秒）。 */
    val segmentSec: Int = 1800,
) {
    internal fun sanitized(): AutoCaptureParams = copy(
        intervalSec = intervalSec.coerceAtLeast(1),
        clipSec = clipSec.coerceAtLeast(1),
        totalSec = totalSec.coerceAtLeast(0),
        segmentSec = segmentSec.coerceAtLeast(1),
    )
}

/** 自動撮影の公開状態（UI・通知向け読み取り専用スナップショット）。 */
data class AutoCaptureState(
    val mode: AutoCaptureMode? = null,
    val phase: AutoCapturePhase = AutoCapturePhase.IDLE,
    val params: AutoCaptureParams = AutoCaptureParams(),
    val startedAtMs: Long = 0L,
    /** 間隔写真: ショット数 / 動画系: 完了したクリップ本数 / 無限録音: 完了した区切り本数。 */
    val count: Int = 0,
    val stopReason: AutoCaptureStopReason? = null,
    val lastError: String? = null,
) {
    val isActive: Boolean
        get() = phase == AutoCapturePhase.RUNNING ||
            phase == AutoCapturePhase.PAUSED_TRANSFER ||
            phase == AutoCapturePhase.WAITING_RECONNECT
}

/**
 * [AutoCaptureEngine] がグラス状態・コマンド送信・ライブ状態にアクセスするための抽象口。
 * Android 非依存に保つことで、単体テストで fake に差し替えられる。
 */
interface AutoCaptureGateway {
    val connection: StateFlow<ConnectionState>
    val capabilities: StateFlow<Capabilities>
    val battery: StateFlow<Battery?>
    val capture: StateFlow<CaptureState>
    /** グラスの保存ファイル件数（0x42）。未取得（null）のときは容量不足判定を行わない。 */
    val fileCount: StateFlow<Int?>
    val wifiTransferActive: StateFlow<Boolean>
    val liveActive: StateFlow<Boolean>
    val events: SharedFlow<G5Event>

    /**
     * SDK の `commands.video(true)` が送信直後に楽観的に `capture.video = true` を立てる場合 true。
     * true のとき、録画開始確認は 0x45 応答（[G5Event.Action]）で `video == true` が返ることを待つ。
     */
    val optimisticVideoState: Boolean get() = false

    /**
     * 電池停止しきい値（%）。この値未満で自動撮影を停止する。0 は解除。
     * 解除しても [AutoCaptureEngine.HARD_MIN_BATTERY_PERCENT] 以下では常に停止する（安全弁）。
     * 実装は設定を購読して電池チェック時点の最新値を返す。
     */
    val minBatteryPercent: Int get() = AutoCaptureEngine.DEFAULT_MIN_BATTERY_PERCENT

    fun sendPhoto(): Boolean
    fun sendVideo(start: Boolean): Boolean
    fun sendAudio(start: Boolean): Boolean
    fun pollOnce()
}

/**
 * 電池残量 [percent]（%）で自動撮影を停止すべきか。開始拒否と実行中停止の共通判定。
 *
 * [thresholdPercent] 未満で停止する。0 は解除だが、電池が切れるとグラスが落ちて
 * クリップが壊れるため、[AutoCaptureEngine.HARD_MIN_BATTERY_PERCENT] 以下では常に停止する。
 */
internal fun isBatteryStopRequired(percent: Int, thresholdPercent: Int): Boolean =
    (thresholdPercent > 0 && percent < thresholdPercent) ||
        percent <= AutoCaptureEngine.HARD_MIN_BATTERY_PERCENT

/**
 * 自動撮影スケジューラの状態機械本体（Android 非依存）。
 *
 * - 間隔写真: READY かつカメラあり・非転送中の間、[AutoCaptureParams.intervalSec] ごとに 0x22 0x30 を送る。
 * - 間隔動画: 録画開始 → 終了検知 → [AutoCaptureParams.intervalSec] 待機 → 反復。[AutoCaptureParams.totalSec]（0=無制限）到達で停止。
 * - 連続動画: 録画開始 → 終了検知（capture.video=false / 0x45・0x24 / clipSec+30 秒タイムアウト）→ [CLIP_GAP_MS] 待機 → 反復。
 * - 無限録画: 録画開始 → 終了検知 → 即座に次の録画開始を反復。[AutoCaptureParams.totalSec]（0=無制限）到達で停止。
 * - 無限録音: 録音開始 → 区切り長経過で 0x34 00 → 停止確認 → [CLIP_GAP_MS] 待機 → 反復。[AutoCaptureParams.totalSec] 到達で停止。
 * - ガード: 電池が [AutoCaptureGateway.minBatteryPercent] 未満（既定 20%・0 は解除）で停止 /
 *   1% 以下は設定に関係なく停止 / Wi-Fi 転送中は一時停止・終了で再開 / 切断時は保持して 5 分で断念 /
 *   録画開始拒否は 10 秒間隔で最大 3 回再試行→停止 / ライブ中は開始拒否・開始されたら停止 / 5 モード排他。
 */
class AutoCaptureEngine(
    private val scope: CoroutineScope,
    private val gateway: AutoCaptureGateway,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val log: (String) -> Unit = { G5Log.i("AUTOCAP $it") },
) {
    private val lock = Any()
    private val _state = MutableStateFlow(AutoCaptureState())
    val state: StateFlow<AutoCaptureState> = _state.asStateFlow()

    private var sessionJob: Job? = null
    private var sessionToken: Long = 0L
    private var recordingActive: Boolean = false
    private var audioActive: Boolean = false

    /**
     * 自動撮影を開始する。実行中の他モードがある・ライブ中・未接続・能力不足・
     * 電池が停止水準（設定しきい値未満、または 1% 以下）なら拒否して false。
     */
    fun start(
        mode: AutoCaptureMode,
        params: AutoCaptureParams = AutoCaptureParams(),
        onAccepted: () -> Unit = {},
    ): Boolean {
        synchronized(lock) {
            if (_state.value.isActive) {
                log("start refused: already active mode=${_state.value.mode} requested=$mode")
                return false
            }
            if (gateway.liveActive.value) {
                log("start refused: live active")
                _state.value = _state.value.copy(lastError = "live_active")
                return false
            }
            if (gateway.connection.value != ConnectionState.READY) {
                log("start refused: connection=${gateway.connection.value}")
                _state.value = _state.value.copy(lastError = "not_ready")
                return false
            }
            val caps = gateway.capabilities.value
            val supported = when (mode) {
                AutoCaptureMode.PHOTO_INTERVAL -> caps.hasCamera
                AutoCaptureMode.VIDEO_INTERVAL,
                AutoCaptureMode.CONTINUOUS_VIDEO,
                AutoCaptureMode.INFINITE_VIDEO,
                -> caps.hasVideo
                AutoCaptureMode.INFINITE_AUDIO -> caps.hasAudioRecord
            }
            if (!supported) {
                log("start refused: unsupported mode=$mode")
                _state.value = AutoCaptureState(
                    mode = mode,
                    phase = AutoCapturePhase.STOPPED,
                    params = params.sanitized(),
                    stopReason = AutoCaptureStopReason.UNSUPPORTED,
                    lastError = "unsupported",
                )
                return false
            }
            val bat = gateway.battery.value
            if (bat != null && isBatteryStopRequired(bat.percent, gateway.minBatteryPercent)) {
                log("start refused: battery ${bat.percent}%")
                _state.value = AutoCaptureState(
                    mode = mode,
                    phase = AutoCapturePhase.STOPPED,
                    params = params.sanitized(),
                    stopReason = AutoCaptureStopReason.BATTERY_LOW,
                    lastError = "battery_${bat.percent}%",
                )
                return false
            }

            val sanitized = params.sanitized()
            val token = ++sessionToken
            recordingActive = false
            audioActive = false
            val initialPhase = if (gateway.wifiTransferActive.value) {
                AutoCapturePhase.PAUSED_TRANSFER
            } else {
                AutoCapturePhase.RUNNING
            }
            val startedAt = nowMs()
            _state.value = AutoCaptureState(
                mode = mode,
                phase = initialPhase,
                params = sanitized,
                startedAtMs = startedAt,
                count = 0,
                stopReason = null,
                lastError = null,
            )
            // 開始受理の副作用（0x02 送信など）の失敗で開始状態を壊さない
            runCatching { onAccepted() }.onFailure { log("onAccepted ERR ${it.javaClass.simpleName}") }
            log("start mode=$mode interval=${sanitized.intervalSec}s clip=${sanitized.clipSec}s segment=${sanitized.segmentSec}s total=${sanitized.totalSec}s")
            sessionJob = scope.launch {
                runSession(token, mode, sanitized, startedAt)
            }
            return true
        }
    }

    /** 実行中の自動撮影を手動停止する。録画・録音中であれば安全に停止コマンドを送る。 */
    fun stop() {
        val job: Job?
        val wasRecording: Boolean
        val wasAudio: Boolean
        synchronized(lock) {
            if (!_state.value.isActive) return
            sessionToken++
            job = sessionJob
            sessionJob = null
            wasRecording = recordingActive
            recordingActive = false
            wasAudio = audioActive
            audioActive = false
            _state.value = _state.value.copy(
                phase = AutoCapturePhase.IDLE,
                stopReason = AutoCaptureStopReason.USER,
            )
        }
        if (wasRecording) {
            trySendVideoStop("user_stop")
        }
        if (wasAudio) {
            trySendAudioStop("user_stop")
        }
        job?.cancel()
        log("stop reason=USER")
    }

    private suspend fun runSession(
        token: Long,
        mode: AutoCaptureMode,
        params: AutoCaptureParams,
        startedAtMs: Long,
    ) = coroutineScope {
        // 電池停止ガード（設定しきい値未満・解除時も 1% 以下で停止）
        launch {
            gateway.battery.collect { b ->
                if (b != null && isBatteryStopRequired(b.percent, gateway.minBatteryPercent)) {
                    stopWithReason(
                        token = token,
                        reason = AutoCaptureStopReason.BATTERY_LOW,
                        error = "battery_${b.percent}%",
                        stopVideo = true,
                    )
                }
            }
        }

        // ライブ開始ガード（ライブに譲って停止。録画中なら 0x24 で止める）
        launch {
            gateway.liveActive.collect { live ->
                if (live) {
                    stopWithReason(
                        token = token,
                        reason = AutoCaptureStopReason.LIVE_ACTIVE,
                        error = "live_active",
                        stopVideo = true,
                    )
                }
            }
        }

        // 切断待機（5 分で断念）と Wi-Fi 転送中の一時停止・再開
        launch {
            var reconnectTimer: Job? = null
            combine(gateway.connection, gateway.wifiTransferActive) { conn, transfer ->
                conn to transfer
            }.distinctUntilChanged().collect { (conn, transfer) ->
                if (conn != ConnectionState.READY) {
                    setPhaseIfActive(token, AutoCapturePhase.WAITING_RECONNECT)
                    if (reconnectTimer?.isActive != true) {
                        log("disconnected: waiting reconnect up to ${RECONNECT_TIMEOUT_MS / 1_000}s")
                        reconnectTimer = launch {
                            delay(RECONNECT_TIMEOUT_MS)
                            stopWithReason(
                                token = token,
                                reason = AutoCaptureStopReason.RECONNECT_TIMEOUT,
                                error = "reconnect_timeout",
                                stopVideo = false,
                            )
                        }
                    }
                } else {
                    if (reconnectTimer != null) {
                        reconnectTimer?.cancel()
                        reconnectTimer = null
                        log("reconnected: resuming")
                    }
                    setPhaseIfActive(
                        token,
                        if (transfer) AutoCapturePhase.PAUSED_TRANSFER else AutoCapturePhase.RUNNING,
                    )
                }
            }
        }

        // メインループ
        when (mode) {
            AutoCaptureMode.PHOTO_INTERVAL -> runPhotoInterval(token, params)
            AutoCaptureMode.VIDEO_INTERVAL ->
                runContinuousVideo(token, params, startedAtMs, gapMs = params.intervalSec * 1_000L)
            AutoCaptureMode.CONTINUOUS_VIDEO ->
                runContinuousVideo(token, params, startedAtMs, gapMs = AutoCaptureEngine.CLIP_GAP_MS)
            AutoCaptureMode.INFINITE_VIDEO -> runInfiniteVideo(token, params, startedAtMs)
            AutoCaptureMode.INFINITE_AUDIO -> runInfiniteAudio(token, params, startedAtMs)
        }
    }

    private suspend fun runPhotoInterval(token: Long, params: AutoCaptureParams) {
        val intervalMs = params.intervalSec * 1_000L
        var baselineFileCount: Int? = null
        var shotsWithoutIncrease = 0
        while (isSessionCurrent(token)) {
            waitUntilReady()
            if (!isSessionCurrent(token)) return
            if (!gateway.capabilities.value.hasCamera) {
                stopWithReason(token, AutoCaptureStopReason.UNSUPPORTED, "no_camera")
                return
            }
            val currentFileCount = gateway.fileCount.value
            if (currentFileCount == null) {
                baselineFileCount = null
                shotsWithoutIncrease = 0
            } else if (baselineFileCount == null || currentFileCount != baselineFileCount) {
                baselineFileCount = currentFileCount
                shotsWithoutIncrease = 0
            }

            var waitedMs = 0L
            if (canSendPhoto() && gateway.sendPhoto()) {
                val n = incrementCount(token)
                log("photo #$n")
                if (baselineFileCount != null) {
                    shotsWithoutIncrease++
                    if (shotsWithoutIncrease >= STORAGE_FULL_PHOTO_SHOTS) {
                        val checkStart = nowMs()
                        // 撮影 3 回で件数未増加なら 0x40 で最終確認して容量不足停止
                        delay(STORAGE_FULL_FILE_COUNT_WAIT_MS)
                        if (!isSessionCurrent(token)) return
                        if (gateway.connection.value == ConnectionState.READY && !gateway.wifiTransferActive.value) {
                            gateway.pollOnce()
                            delay(STORAGE_FULL_POLL_SETTLE_MS)
                            if (!isSessionCurrent(token)) return
                            val after = gateway.fileCount.value
                            if (after != null && after == baselineFileCount) {
                                log("photo storage full: $shotsWithoutIncrease shots without file count increase")
                                stopWithReason(token, AutoCaptureStopReason.STORAGE_FULL, "storage_full")
                                return
                            } else if (after != null) {
                                baselineFileCount = after
                                shotsWithoutIncrease = 0
                            }
                        }
                        waitedMs = (nowMs() - checkStart).coerceAtLeast(0L)
                    }
                }
            } else {
                log("photo skipped: gate closed")
            }
            delay((intervalMs - waitedMs).coerceAtLeast(0L))
        }
    }

    /** 連続動画・間隔動画の共通ループ。[gapMs] でクリップ間の待ち時間を切り替える。 */
    private suspend fun runContinuousVideo(
        token: Long,
        params: AutoCaptureParams,
        startedAtMs: Long,
        gapMs: Long,
    ) {
        val totalMs = if (params.totalSec > 0) params.totalSec * 1_000L else null
        var consecutiveShortNoFile = 0
        while (isSessionCurrent(token)) {
            if (totalMs != null && nowMs() - startedAtMs >= totalMs) {
                stopWithReason(token, AutoCaptureStopReason.TOTAL_DURATION_REACHED)
                return
            }
            waitUntilReady()
            if (!isSessionCurrent(token)) return
            if (totalMs != null && nowMs() - startedAtMs >= totalMs) {
                stopWithReason(token, AutoCaptureStopReason.TOTAL_DURATION_REACHED)
                return
            }
            if (!gateway.capabilities.value.hasVideo) {
                stopWithReason(token, AutoCaptureStopReason.UNSUPPORTED, "no_video")
                return
            }
            val fileCountBefore = gateway.fileCount.value
            if (!startRecordingWithRetry(token)) {
                stopWithReason(token, AutoCaptureStopReason.VIDEO_START_FAILED, "video_start_rejected")
                return
            }
            val confirmedAtMs = nowMs()
            val remainingMs = totalMs?.let { (it - (nowMs() - startedAtMs)).coerceAtLeast(0L) }
            val endedByTotal = awaitRecordingEnd(token, clipSec = params.clipSec, maxDurationMs = remainingMs)
            val clipDurationMs = nowMs() - confirmedAtMs
            val configuredClipSec = minOf(
                params.clipSec,
                gateway.capabilities.value.recordSec?.takeIf { it > 0 } ?: params.clipSec,
            )
            if (!endedByTotal && isShortClipWithoutFileIncrease(token, configuredClipSec, clipDurationMs, fileCountBefore)) {
                consecutiveShortNoFile++
                log("video short clip without new file ($consecutiveShortNoFile/$STORAGE_FULL_CONSECUTIVE_CLIPS)")
                if (consecutiveShortNoFile >= STORAGE_FULL_CONSECUTIVE_CLIPS) {
                    stopWithReason(token, AutoCaptureStopReason.STORAGE_FULL, "storage_full")
                    return
                }
            } else {
                consecutiveShortNoFile = 0
            }
            val n = incrementCount(token)
            log("video clip #$n finished gap=${gapMs}ms endedByTotal=$endedByTotal")
            if (endedByTotal || (totalMs != null && nowMs() - startedAtMs >= totalMs)) {
                stopWithReason(token, AutoCaptureStopReason.TOTAL_DURATION_REACHED)
                return
            }
            // 連続動画は CLIP_GAP_MS（ファイル閉じ待ち）、間隔動画は intervalSec
            val waitMs = totalMs?.let { (it - (nowMs() - startedAtMs)).coerceAtLeast(0L).coerceAtMost(gapMs) } ?: gapMs
            delay(waitMs)
        }
    }

    private suspend fun runInfiniteVideo(token: Long, params: AutoCaptureParams, startedAtMs: Long) {
        val totalMs = if (params.totalSec > 0) params.totalSec * 1_000L else null
        var consecutiveShortNoFile = 0
        while (isSessionCurrent(token)) {
            if (totalMs != null && nowMs() - startedAtMs >= totalMs) {
                stopWithReason(token, AutoCaptureStopReason.TOTAL_DURATION_REACHED)
                return
            }
            waitUntilReady()
            if (!isSessionCurrent(token)) return
            // 残りが僅かなら次の 1 本を始めない（始めてすぐ止めると中身のないファイルができる。実機 2026-12-13）
            if (totalMs != null && nowMs() - startedAtMs >= totalMs - MIN_CLIP_REMAINING_MS) {
                stopWithReason(token, AutoCaptureStopReason.TOTAL_DURATION_REACHED)
                return
            }
            if (!gateway.capabilities.value.hasVideo) {
                stopWithReason(token, AutoCaptureStopReason.UNSUPPORTED, "no_video")
                return
            }
            val fileCountBefore = gateway.fileCount.value
            if (!startRecordingWithRetry(token)) {
                stopWithReason(token, AutoCaptureStopReason.VIDEO_START_FAILED, "video_start_rejected")
                return
            }
            val confirmedAtMs = nowMs()
            val effectiveClipSec = gateway.capabilities.value.recordSec?.takeIf { it > 0 } ?: params.clipSec
            val remainingMs = totalMs?.let { (it - (nowMs() - startedAtMs)).coerceAtLeast(0L) }
            val endedByTotal = awaitRecordingEnd(token, clipSec = effectiveClipSec, maxDurationMs = remainingMs)
            val clipDurationMs = nowMs() - confirmedAtMs
            if (!endedByTotal && isShortClipWithoutFileIncrease(token, effectiveClipSec, clipDurationMs, fileCountBefore)) {
                consecutiveShortNoFile++
                log("infinite video short clip without new file ($consecutiveShortNoFile/$STORAGE_FULL_CONSECUTIVE_CLIPS)")
                if (consecutiveShortNoFile >= STORAGE_FULL_CONSECUTIVE_CLIPS) {
                    stopWithReason(token, AutoCaptureStopReason.STORAGE_FULL, "storage_full")
                    return
                }
            } else {
                consecutiveShortNoFile = 0
            }
            val n = incrementCount(token)
            log("infinite clip #$n finished endedByTotal=$endedByTotal")
            if (!endedByTotal) delay(AutoCaptureEngine.CLIP_GAP_MS)
            if (endedByTotal || (totalMs != null && nowMs() - startedAtMs >= totalMs)) {
                stopWithReason(token, AutoCaptureStopReason.TOTAL_DURATION_REACHED)
                return
            }
        }
    }

    /** 無限録音: 区切り長ごとに 0x34 00 で止めて次区切りを開始する。グラス側で止まった場合も再開する。 */
    private suspend fun runInfiniteAudio(token: Long, params: AutoCaptureParams, startedAtMs: Long) {
        val totalMs = if (params.totalSec > 0) params.totalSec * 1_000L else null
        val segmentMs = params.segmentSec * 1_000L
        var consecutiveShortNoFile = 0
        while (isSessionCurrent(token)) {
            if (totalMs != null && nowMs() - startedAtMs >= totalMs) {
                stopWithReason(token, AutoCaptureStopReason.TOTAL_DURATION_REACHED)
                return
            }
            waitUntilReady()
            if (!isSessionCurrent(token)) return
            if (totalMs != null && nowMs() - startedAtMs >= totalMs) {
                stopWithReason(token, AutoCaptureStopReason.TOTAL_DURATION_REACHED)
                return
            }
            if (!gateway.capabilities.value.hasAudioRecord) {
                stopWithReason(token, AutoCaptureStopReason.UNSUPPORTED, "no_audio")
                return
            }
            val fileCountBefore = gateway.fileCount.value
            if (!startAudioWithRetry(token)) {
                stopWithReason(token, AutoCaptureStopReason.VIDEO_START_FAILED, "audio_start_rejected")
                return
            }
            val confirmedAtMs = nowMs()
            val remainingMs = totalMs?.let { (it - (nowMs() - startedAtMs)).coerceAtLeast(0L) }
            val hitTotalLimit = remainingMs != null && remainingMs <= segmentMs
            val effectiveDurationMs = if (hitTotalLimit) remainingMs!! else segmentMs
            val stoppedExternally = awaitAudioSegmentEnd(effectiveDurationMs)
            val clipDurationMs = nowMs() - confirmedAtMs

            synchronized(lock) {
                if (token == sessionToken) audioActive = false
            }

            if (!stoppedExternally) {
                val why = if (hitTotalLimit) "total_duration_reached" else "segment_${params.segmentSec}s"
                stopAudioAndAwaitEnd(why)
            }

            if (stoppedExternally && isShortClipWithoutFileIncrease(token, params.segmentSec, clipDurationMs, fileCountBefore)) {
                consecutiveShortNoFile++
                log("infinite audio short segment without new file ($consecutiveShortNoFile/$STORAGE_FULL_CONSECUTIVE_CLIPS)")
                if (consecutiveShortNoFile >= STORAGE_FULL_CONSECUTIVE_CLIPS) {
                    stopWithReason(token, AutoCaptureStopReason.STORAGE_FULL, "storage_full")
                    return
                }
            } else {
                consecutiveShortNoFile = 0
            }

            val n = incrementCount(token)
            log("infinite audio segment #$n finished externalStop=$stoppedExternally hitTotalLimit=$hitTotalLimit")
            if ((!stoppedExternally && hitTotalLimit) || (totalMs != null && nowMs() - startedAtMs >= totalMs)) {
                stopWithReason(token, AutoCaptureStopReason.TOTAL_DURATION_REACHED)
                return
            }
            delay(AutoCaptureEngine.CLIP_GAP_MS)
        }
    }

    /** 5 秒未満終了かつ終了 3 秒後の 0x40 問い合わせで件数未増加なら true（clipSec < 5 や未取得は除外）。 */
    private suspend fun isShortClipWithoutFileIncrease(
        token: Long,
        configuredClipSec: Int,
        clipDurationMs: Long,
        fileCountBefore: Int?,
    ): Boolean {
        if (configuredClipSec < STORAGE_FULL_MIN_CLIP_SEC) return false
        if (fileCountBefore == null) return false
        if (clipDurationMs >= STORAGE_FULL_SHORT_CLIP_MS) return false
        delay(STORAGE_FULL_FILE_COUNT_WAIT_MS)
        if (!isSessionCurrent(token)) return false
        if (gateway.connection.value != ConnectionState.READY || gateway.wifiTransferActive.value) return false
        gateway.pollOnce()
        delay(STORAGE_FULL_POLL_SETTLE_MS)
        if (!isSessionCurrent(token)) return false
        val fileCountAfter = gateway.fileCount.value ?: return false
        return fileCountAfter <= fileCountBefore
    }

    /** 録音開始を送り、audio=true を観測して確認する。失敗時は動画と同じ回数・間隔で再試行する。 */
    private suspend fun startAudioWithRetry(token: Long): Boolean {
        for (attempt in 0..MAX_VIDEO_START_RETRIES) {
            waitUntilReady()
            if (!isSessionCurrent(token)) return false
            if (attempt > 0) {
                log("audio start retry $attempt/$MAX_VIDEO_START_RETRIES")
            }
            if (attemptStartAudio(token)) {
                return true
            }
            log("audio start rejected (${attempt + 1}/${MAX_VIDEO_START_RETRIES + 1})")
            if (attempt < MAX_VIDEO_START_RETRIES) {
                delay(VIDEO_START_RETRY_DELAY_MS)
            }
        }
        return false
    }

    private suspend fun attemptStartAudio(token: Long): Boolean = coroutineScope {
        val confirmed = CompletableDeferred<Boolean>()
        val eventWatcher = launch(start = CoroutineStart.UNDISPATCHED) {
            gateway.events.collect { ev ->
                if (ev is G5Event.Action && ev.state.audio) {
                    confirmed.complete(true)
                }
            }
        }
        val captureWatcher = if (!gateway.optimisticVideoState) {
            launch(start = CoroutineStart.UNDISPATCHED) {
                gateway.capture.collect { c ->
                    if (c.audio && gateway.connection.value == ConnectionState.READY) {
                        confirmed.complete(true)
                    }
                }
            }
        } else {
            null
        }

        val sent = if (canSendAudio()) gateway.sendAudio(true) else false
        if (!sent) {
            eventWatcher.cancel()
            captureWatcher?.cancel()
            return@coroutineScope false
        }
        // 送信成功時点で録音中扱いにしておき、開始確認前の stop / 電池停止でも 0x34 00 を送れるようにする
        synchronized(lock) {
            if (token == sessionToken) audioActive = true
        }

        val poller = launch {
            delay(START_CONFIRM_POLL_MS)
            while (isActive && !confirmed.isCompleted) {
                if (gateway.connection.value == ConnectionState.READY && !gateway.wifiTransferActive.value) {
                    gateway.pollOnce()
                }
                delay(START_CONFIRM_POLL_MS)
            }
        }

        val ok = withTimeoutOrNull(VIDEO_START_TIMEOUT_MS) { confirmed.await() } == true
        eventWatcher.cancel()
        captureWatcher?.cancel()
        poller.cancel()
        if (!ok) {
            synchronized(lock) {
                if (token == sessionToken) audioActive = false
            }
        }
        ok
    }

    /**
     * 録音区切りの終了を待つ。
     * グラス側で勝手に止まった（audio=false）場合は true、区切り長（または合計上限）到達なら false。
     */
    private suspend fun awaitAudioSegmentEnd(durationMs: Long): Boolean = coroutineScope {
        val stoppedExternally = CompletableDeferred<Unit>()
        val seenAudioFlag = java.util.concurrent.atomic.AtomicBoolean(false)
        val audioStartedAt = nowMs()
        fun endIfLongEnough() {
            if (nowMs() - audioStartedAt >= AutoCaptureEngine.MIN_RECORDING_MS) {
                stoppedExternally.complete(Unit)
            }
        }

        val captureJob = launch(start = CoroutineStart.UNDISPATCHED) {
            var seenAudio = gateway.capture.value.audio
            gateway.capture.collect { c ->
                if (c.audio) {
                    seenAudio = true
                    seenAudioFlag.set(true)
                } else if (seenAudio && gateway.connection.value == ConnectionState.READY) {
                    endIfLongEnough()
                }
            }
        }

        val eventJob = launch(start = CoroutineStart.UNDISPATCHED) {
            gateway.events.collect { ev ->
                when (ev) {
                    is G5Event.Action -> if (ev.state.audio) {
                        seenAudioFlag.set(true)
                    } else if (seenAudioFlag.get()) {
                        endIfLongEnough()
                    }
                    is G5Event.Other -> if (ev.cmd == G5Commands.AUDIO_REC && ev.data.firstOrNull()?.toInt() == 0) {
                        endIfLongEnough()
                    }
                    else -> Unit
                }
            }
        }

        val pollJob = launch {
            while (isActive && !stoppedExternally.isCompleted) {
                delay(RECORD_POLL_MS)
                if (gateway.connection.value == ConnectionState.READY && !gateway.wifiTransferActive.value) {
                    gateway.pollOnce()
                }
            }
        }

        val reconnectPollJob = launch {
            var wasReady = gateway.connection.value == ConnectionState.READY
            gateway.connection.collect { conn ->
                val isReady = conn == ConnectionState.READY
                if (isReady && !wasReady && !gateway.wifiTransferActive.value) {
                    gateway.pollOnce()
                }
                wasReady = isReady
            }
        }

        val endedEarly = withTimeoutOrNull(durationMs) {
            stoppedExternally.await()
            true
        } == true

        captureJob.cancel()
        eventJob.cancel()
        pollJob.cancel()
        reconnectPollJob.cancel()
        endedEarly
    }

    /** 0x34 00 を送り、audio=false になるのをタイムアウト付きで待つ。 */
    private suspend fun stopAudioAndAwaitEnd(why: String) = coroutineScope {
        val stopped = CompletableDeferred<Unit>()
        val eventWatcher = launch(start = CoroutineStart.UNDISPATCHED) {
            gateway.events.collect { ev ->
                when (ev) {
                    is G5Event.Action -> if (!ev.state.audio) stopped.complete(Unit)
                    is G5Event.Other -> if (ev.cmd == G5Commands.AUDIO_REC && ev.data.firstOrNull()?.toInt() == 0) {
                        stopped.complete(Unit)
                    }
                    else -> Unit
                }
            }
        }
        val captureWatcher = if (!gateway.optimisticVideoState) {
            launch(start = CoroutineStart.UNDISPATCHED) {
                gateway.capture.collect { c ->
                    if (!c.audio && gateway.connection.value == ConnectionState.READY) {
                        stopped.complete(Unit)
                    }
                }
            }
        } else {
            null
        }

        val sent = trySendAudioStop(why)
        if (sent && !stopped.isCompleted) {
            val poller = launch {
                delay(START_CONFIRM_POLL_MS)
                while (isActive && !stopped.isCompleted) {
                    if (gateway.connection.value == ConnectionState.READY && !gateway.wifiTransferActive.value) {
                        gateway.pollOnce()
                    }
                    delay(START_CONFIRM_POLL_MS)
                }
            }
            withTimeoutOrNull(AUDIO_STOP_TIMEOUT_MS) { stopped.await() }
            poller.cancel()
        }
        eventWatcher.cancel()
        captureWatcher?.cancel()
    }

    /**
     * 録画開始を送り、10 秒以内に録画状態になったことを確認する。
     * 拒否（0x45 で video=false または 10 秒タイムアウト）は 10 秒間隔で最大 [MAX_VIDEO_START_RETRIES] 回再試行する。
     */
    private suspend fun startRecordingWithRetry(token: Long): Boolean {
        for (attempt in 0..MAX_VIDEO_START_RETRIES) {
            waitUntilReady()
            if (!isSessionCurrent(token)) return false
            if (attempt > 0) {
                log("video start retry $attempt/$MAX_VIDEO_START_RETRIES")
            }
            if (attemptStartVideo(token)) {
                return true
            }
            log("video start rejected (${attempt + 1}/${MAX_VIDEO_START_RETRIES + 1})")
            if (attempt < MAX_VIDEO_START_RETRIES) {
                delay(VIDEO_START_RETRY_DELAY_MS)
            }
        }
        return false
    }

    private suspend fun attemptStartVideo(token: Long): Boolean = coroutineScope {
        val confirmed = CompletableDeferred<Boolean>()
        // 送信直後の 0x45 は録画が始まる前の値（video=false）で届くことがある。実機 2026-12-12:
        // 0x23 の応答 01（受理）の直後に届いた古い Action で「拒否」と誤判定し、連続動画が 1 本も回らなかった。
        // 受理の判定は video=true の観測だけにし、失敗はタイムアウトに任せる。
        val eventWatcher = launch(start = CoroutineStart.UNDISPATCHED) {
            gateway.events.collect { ev ->
                if (ev is G5Event.Action && ev.state.video) {
                    confirmed.complete(true)
                }
            }
        }
        val captureWatcher = if (!gateway.optimisticVideoState) {
            launch(start = CoroutineStart.UNDISPATCHED) {
                gateway.capture.collect { c ->
                    if (c.video && gateway.connection.value == ConnectionState.READY) {
                        confirmed.complete(true)
                    }
                }
            }
        } else {
            null
        }

        val sent = if (canSendVideo()) gateway.sendVideo(true) else false
        if (!sent) {
            eventWatcher.cancel()
            captureWatcher?.cancel()
            return@coroutineScope false
        }
        // 送信成功時点で録画中扱いにしておき、開始確認前の stop / 電池停止でも 0x24 を送れるようにする
        synchronized(lock) {
            if (token == sessionToken) recordingActive = true
        }

        val poller = launch {
            delay(START_CONFIRM_POLL_MS)
            while (isActive && !confirmed.isCompleted) {
                if (gateway.connection.value == ConnectionState.READY && !gateway.wifiTransferActive.value) {
                    gateway.pollOnce()
                }
                delay(START_CONFIRM_POLL_MS)
            }
        }

        val ok = withTimeoutOrNull(VIDEO_START_TIMEOUT_MS) { confirmed.await() } == true
        eventWatcher.cancel()
        captureWatcher?.cancel()
        poller.cancel()
        if (!ok) {
            synchronized(lock) {
                if (token == sessionToken) recordingActive = false
            }
        }
        ok
    }

    /**
     * 録画終了を 3 系統で待つ:
     * 1. `capture.video` が false になる（切断リセットは無視）
     * 2. 0x45 応答（[G5Event.Action] の video=false）または 0x24 通知（[G5Commands.VIDEO_STOP]）
     * 3. クリップ長 + 30 秒のタイムアウト（または無限録画の合計上限）→ 安全に `video(false)` を送る
     *
     * @return 無限録画の合計時間上限で打ち切った場合 true
     */
    private suspend fun awaitRecordingEnd(
        token: Long,
        clipSec: Int,
        maxDurationMs: Long?,
    ): Boolean = coroutineScope {
        val clipTimeoutMs = (clipSec.coerceAtLeast(1) + VIDEO_END_GRACE_SEC) * 1_000L
        val hitTotalLimit = maxDurationMs != null && maxDurationMs <= clipTimeoutMs
        val effectiveTimeoutMs = if (hitTotalLimit) maxDurationMs!! else clipTimeoutMs

        val ended = CompletableDeferred<Unit>()
        /** 録画中の状態を一度でも観測したか。届いた古い Action(video=false) で即終了しないための門。 */
        val seenRecordingFlag = java.util.concurrent.atomic.AtomicBoolean(false)
        /** 録画開始からの経過。開始直後に届く古い 0x45 で「終了」と誤認しないための下限に使う。 */
        val recordStartedAt = nowMs()
        fun endIfLongEnough() {
            if (nowMs() - recordStartedAt >= AutoCaptureEngine.MIN_RECORDING_MS) ended.complete(Unit)
        }

        // 系統 1: capture.video が true → false に落ちる（切断時のリセットは除外）
        val captureJob = launch(start = CoroutineStart.UNDISPATCHED) {
            var seenRecording = gateway.capture.value.video
            gateway.capture.collect { c ->
                if (c.video) {
                    seenRecording = true
                    seenRecordingFlag.set(true)
                } else if (seenRecording && gateway.connection.value == ConnectionState.READY) {
                    endIfLongEnough()
                }
            }
        }

        // 系統 2: 0x45 の状態変化（video=false）または 0x24 通知
        val eventJob = launch(start = CoroutineStart.UNDISPATCHED) {
            gateway.events.collect { ev ->
                when (ev) {
                    is G5Event.Action -> if (ev.state.video) {
                        seenRecordingFlag.set(true)
                    } else if (seenRecordingFlag.get()) {
                        endIfLongEnough()
                    }
                    is G5Event.Other -> if (ev.cmd == G5Commands.VIDEO_STOP) endIfLongEnough()
                    else -> Unit
                }
            }
        }

        // 自発通知に頼らず 0x45 を定期ポーリング
        val pollJob = launch {
            while (isActive && !ended.isCompleted) {
                delay(RECORD_POLL_MS)
                if (gateway.connection.value == ConnectionState.READY && !gateway.wifiTransferActive.value) {
                    gateway.pollOnce()
                }
            }
        }

        // 切断から READY 復帰したら即 0x45 を問い合わせて録画継続有無を確かめる
        val reconnectPollJob = launch {
            var wasReady = gateway.connection.value == ConnectionState.READY
            gateway.connection.collect { conn ->
                val isReady = conn == ConnectionState.READY
                if (isReady && !wasReady && !gateway.wifiTransferActive.value) {
                    gateway.pollOnce()
                }
                wasReady = isReady
            }
        }

        // 系統 3: タイムアウト / 合計時間上限
        val finishedNormally = withTimeoutOrNull(effectiveTimeoutMs) {
            ended.await()
            true
        } == true

        captureJob.cancel()
        eventJob.cancel()
        pollJob.cancel()
        reconnectPollJob.cancel()

        synchronized(lock) {
            if (token == sessionToken) recordingActive = false
        }

        if (!finishedNormally) {
            val why = if (hitTotalLimit) "total_duration_reached" else "timeout_${clipTimeoutMs / 1_000}s"
            log("video end $why: send video(false)")
            trySendVideoStop(why)
            return@coroutineScope hitTotalLimit
        }
        false
    }

    /**
     * 接続が READY かつ Wi-Fi 転送が終わるまで上限なしで待つ（転送は AutoSync の 15 分見切りや手動停止で終わる）。
     * stop() のキャンセルではそのまま抜ける。
     */
    private suspend fun waitUntilReady() {
        combine(gateway.connection, gateway.wifiTransferActive) { conn, transfer ->
            conn == ConnectionState.READY && !transfer
        }.first { it }
    }

    private fun canSendPhoto(): Boolean =
        gateway.connection.value == ConnectionState.READY &&
            gateway.capabilities.value.hasCamera &&
            !gateway.wifiTransferActive.value

    private fun canSendVideo(): Boolean =
        gateway.connection.value == ConnectionState.READY &&
            gateway.capabilities.value.hasVideo &&
            !gateway.wifiTransferActive.value

    private fun canSendAudio(): Boolean =
        gateway.connection.value == ConnectionState.READY &&
            gateway.capabilities.value.hasAudioRecord &&
            !gateway.wifiTransferActive.value

    private fun trySendVideoStop(why: String) {
        if (canSendVideo()) {
            gateway.sendVideo(false)
            log("video(false) sent why=$why")
        } else {
            log("video(false) skipped why=$why conn=${gateway.connection.value} transfer=${gateway.wifiTransferActive.value}")
        }
    }

    private fun trySendAudioStop(why: String): Boolean {
        if (canSendAudio()) {
            val sent = gateway.sendAudio(false)
            log("audio(false) sent=$sent why=$why")
            return sent
        }
        log("audio(false) skipped why=$why conn=${gateway.connection.value} transfer=${gateway.wifiTransferActive.value}")
        return false
    }

    private fun isSessionCurrent(token: Long): Boolean = synchronized(lock) {
        token == sessionToken && _state.value.isActive
    }

    private fun setPhaseIfActive(token: Long, phase: AutoCapturePhase) {
        synchronized(lock) {
            if (token == sessionToken && _state.value.isActive && _state.value.phase != phase) {
                _state.value = _state.value.copy(phase = phase)
            }
        }
    }

    private fun incrementCount(token: Long): Int = synchronized(lock) {
        if (token != sessionToken) return _state.value.count
        val next = _state.value.count + 1
        _state.value = _state.value.copy(count = next)
        next
    }

    private fun stopWithReason(
        token: Long,
        reason: AutoCaptureStopReason,
        error: String? = null,
        stopVideo: Boolean = false,
    ) {
        val job: Job?
        val shouldStopVideo: Boolean
        val shouldStopAudio: Boolean
        synchronized(lock) {
            if (token != sessionToken || !_state.value.isActive) return
            sessionToken++
            job = sessionJob
            sessionJob = null
            shouldStopVideo = stopVideo && recordingActive
            recordingActive = false
            shouldStopAudio = stopVideo && audioActive
            audioActive = false
            _state.value = _state.value.copy(
                phase = AutoCapturePhase.STOPPED,
                stopReason = reason,
                lastError = error ?: _state.value.lastError,
            )
        }
        if (shouldStopVideo) {
            trySendVideoStop(reason.name.lowercase())
        }
        if (shouldStopAudio) {
            trySendAudioStop(reason.name.lowercase())
        }
        log("stop reason=$reason error=$error")
        job?.cancel()
    }

    companion object {
        /** 電池停止しきい値の既定値（%）。 */
        const val DEFAULT_MIN_BATTERY_PERCENT = 20

        /** しきい値の設定に関係なく停止する電池残量（%、安全弁）。 */
        const val HARD_MIN_BATTERY_PERCENT = 1
        const val RECONNECT_TIMEOUT_MS = 5 * 60_000L
        const val VIDEO_START_TIMEOUT_MS = 10_000L
        const val VIDEO_START_RETRY_DELAY_MS = 4_000L
        const val MAX_VIDEO_START_RETRIES = 3
        const val VIDEO_END_GRACE_SEC = 30
        const val START_CONFIRM_POLL_MS = 3_000L
        const val RECORD_POLL_MS = 5_000L
        /** 録画開始直後の古い 0x45（video=false）で終了と誤認しないための最短録画時間。 */
        const val MIN_RECORDING_MS = 3_000L
        /** クリップの切れ目。グラスがファイルを閉じるのを待ってから次の 0x23 を送る。 */
        const val CLIP_GAP_MS = 1_500L
        /** 合計時間の残りがこれ未満なら次のクリップを始めない。 */
        const val MIN_CLIP_REMAINING_MS = 3_000L
        /** 録音停止（0x34 00）送信後に audio=false を待つ上限。 */
        const val AUDIO_STOP_TIMEOUT_MS = 10_000L
        /** 容量不足疑いとみなす短時間クリップの上限。 */
        const val STORAGE_FULL_SHORT_CLIP_MS = 5_000L
        /** 容量不足判定の対象とする最小クリップ長（秒）。 */
        const val STORAGE_FULL_MIN_CLIP_SEC = 5
        /** 短時間終了後に 0x40 を問い合わせるまでの待ち時間。 */
        const val STORAGE_FULL_FILE_COUNT_WAIT_MS = 3_000L
        /** 0x40 問い合わせ後に 0x42 応答を待つ猶予時間。 */
        const val STORAGE_FULL_POLL_SETTLE_MS = 500L
        /** 録画・録音で短時間＋件数未増加がこの回数連続したら容量不足停止。 */
        const val STORAGE_FULL_CONSECUTIVE_CLIPS = 2
        /** 間隔写真で件数未増加のままこの回数撮影したら容量不足停止。 */
        const val STORAGE_FULL_PHOTO_SHOTS = 3
    }
}

/**
 * 自動撮影スケジューラのプロセス内 singleton facade。
 * [G5ConnectionService] の scope で [start] を 1 回呼んで配線し、UI・通知からは
 * [start] / [stop] / [state] を通じて操作・購読する。
 */
object AutoCaptureController {
    /**
     * グラス録画 1 本の長さ（0x02）の既定＝最大。グラスのボタンやアプリのワンタップ録画は止めるまで続く。
     * 動画の自動撮影中だけ 1 本の長さを書き、終わったらこの値へ戻す。
     */
    const val GLASS_MAX_RECORD_SEC = 0xFFFF
    private val lock = Any()
    private var recordKeeperJob: Job? = null
    @Volatile private var attachedContext: Context? = null
    private val _state = MutableStateFlow(AutoCaptureState())
    val state: StateFlow<AutoCaptureState> = _state.asStateFlow()

    @Volatile private var engine: AutoCaptureEngine? = null
    private var attachedScope: CoroutineScope? = null
    private var locationTickerJob: Job? = null
    private const val LOCATION_INTERVAL_MS = 5L * 60L * 1_000L

    /** 常駐サービスの scope で 1 回だけ呼ぶ（同一 scope に対して冪等）。 */
    fun start(ctx: Context, scope: CoroutineScope) {
        synchronized(lock) {
            if (attachedScope === scope && engine != null) return
            val appCtx = ctx.applicationContext
            attachedContext = appCtx
            val client = G5.get(appCtx)
            val gateway = G5AutoCaptureGateway(appCtx, client, scope)
            val newEngine = AutoCaptureEngine(scope = scope, gateway = gateway)
            engine = newEngine
            attachedScope = scope
            startRecordLengthKeeper(client, scope)
            scope.launch {
                newEngine.state.collect {
                    _state.value = it
                    // 画面消灯・スリープ中も delay と BLE 送信を進める（実機 2026-12-12: 無いと止まる）
                    if (it.isActive) {
                        acquireWakeLock(appCtx)
                        startLocationTicker(appCtx, scope)
                    } else {
                        stopLocationTicker()
                        releaseWakeLock()
                    }
                }
            }
            G5Log.i("AUTOCAP controller attached")
        }
    }

    /** 常駐サービスの破棄時に呼ぶ。古い scope の engine を残すと start しても何も動かない。 */
    fun detach(scope: CoroutineScope) {
        synchronized(lock) {
            if (attachedScope !== scope) return
            engine?.stop()
            engine = null
            attachedScope = null
            _state.value = AutoCaptureState()
            stopLocationTicker()
            releaseWakeLock()
            G5Log.i("AUTOCAP controller detached")
        }
    }

    /** 今あるべき録画長。動画の自動撮影中は 1 本の長さ、それ以外は最大。 */
    internal fun desiredRecordSec(state: AutoCaptureState): Int {
        val video = state.mode == AutoCaptureMode.VIDEO_INTERVAL ||
            state.mode == AutoCaptureMode.CONTINUOUS_VIDEO ||
            state.mode == AutoCaptureMode.INFINITE_VIDEO
        return if (state.isActive && video) state.params.clipSec.coerceIn(1, GLASS_MAX_RECORD_SEC) else GLASS_MAX_RECORD_SEC
    }

    /** 接続中はグラスの録画長を [desiredRecordSec] に合わせ続ける（接続直後・自動撮影の開始と終了）。 */
    private fun startRecordLengthKeeper(client: G5Client, scope: CoroutineScope) {
        recordKeeperJob?.cancel()
        recordKeeperJob = scope.launch {
            combine(client.connection, client.capabilities, _state) { conn, caps, st ->
                Triple(conn == ConnectionState.READY, caps.recordSec, desiredRecordSec(st))
            }.distinctUntilChanged().collect { (ready, current, desired) ->
                if (ready && current != desired) {
                    G5Log.i("AUTOCAP record length $current -> $desired")
                    runCatching { client.commands.dangerous.recordLength(desired) }
                }
            }
        }
    }

    /** 自動撮影の実行中は 5 分ごとにも位置を記録する。 */
    private fun startLocationTicker(ctx: Context, scope: CoroutineScope) {
        synchronized(lock) {
            if (locationTickerJob?.isActive == true) return
            locationTickerJob = scope.launch {
                while (isActive) {
                    delay(LOCATION_INTERVAL_MS)
                    LocationLog.recordAsync(ctx, "auto_periodic")
                }
            }
        }
    }

    private fun stopLocationTicker() {
        synchronized(lock) {
            locationTickerJob?.cancel()
            locationTickerJob = null
        }
    }

    fun start(
        mode: AutoCaptureMode,
        params: AutoCaptureParams = AutoCaptureParams(),
        onAccepted: () -> Unit = {},
    ): Boolean {
        val eng = engine ?: run {
            G5Log.i("AUTOCAP start refused: controller not started")
            return false
        }
        if (attachedScope?.isActive != true) {
            G5Log.i("AUTOCAP start refused: scope inactive")
            detach(attachedScope ?: return false)
            return false
        }
        // 1 本目の 0x23 より前に録画長を書く（監視側は非同期なので間に合わない）
        val client = attachedContext?.let { G5.get(it) }
        val ok = eng.start(mode, params) {
            val desired = desiredRecordSec(eng.state.value)
            if (client != null && client.capabilities.value.recordSec != desired) {
                G5Log.i("AUTOCAP record length (start) -> $desired")
                client.commands.dangerous.recordLength(desired)
            }
            onAccepted()
        }
        _state.value = eng.state.value
        return ok
    }

    fun stop() {
        val eng = engine ?: return
        eng.stop()
        _state.value = eng.state.value
        releaseWakeLock()
    }

    @Volatile private var wakeLock: android.os.PowerManager.WakeLock? = null

    /** 自動撮影の実行中だけ PARTIAL_WAKE_LOCK を取る（取りっぱなしにしない）。 */
    private fun acquireWakeLock(ctx: Context) {
        synchronized(lock) {
            if (wakeLock?.isHeld == true) return
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager ?: return
            val wl = pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "g5:autocapture")
            runCatching { wl.acquire(6 * 60 * 60 * 1000L) }
                .onSuccess { wakeLock = wl; G5Log.i("AUTOCAP wakelock on") }
                .onFailure { G5Log.i("ERR AUTOCAP wakelock ${it.javaClass.simpleName}") }
        }
    }

    private fun releaseWakeLock() {
        synchronized(lock) {
            val wl = wakeLock ?: return
            wakeLock = null
            runCatching { if (wl.isHeld) wl.release() }
            G5Log.i("AUTOCAP wakelock off")
        }
    }
}

/** 実機用 [AutoCaptureGateway]。送信は [CaptureController] と同じゲートを通す。 */
private class G5AutoCaptureGateway(
    context: Context,
    private val client: G5Client,
    scope: CoroutineScope,
) : AutoCaptureGateway {
    private val appContext = context.applicationContext
    private val liveController = LiveController.get(context)

    /**
     * 設定の電池停止しきい値のキャッシュ。[minBatteryPercent] は非 suspend のためその場では
     * DataStore を読めないので、[SettingsRepository.settings] を購読して最新値に保つ。
     */
    @Volatile private var cachedMinBatteryPercent: Int = AutoCaptureEngine.DEFAULT_MIN_BATTERY_PERCENT

    init {
        val settings = SettingsRepository.get(context).settings
        scope.launch {
            settings.collect { cachedMinBatteryPercent = it.autoCaptureMinBatteryPercent }
        }
    }

    override val minBatteryPercent: Int get() = cachedMinBatteryPercent

    override val connection: StateFlow<ConnectionState> get() = client.connection
    override val capabilities: StateFlow<Capabilities> get() = client.capabilities
    override val battery: StateFlow<Battery?> get() = client.battery
    override val capture: StateFlow<CaptureState> get() = client.capture
    override val fileCount: StateFlow<Int?> get() = client.fileCount
    override val wifiTransferActive: StateFlow<Boolean> get() = client.wifiTransferActive
    override val events: SharedFlow<G5Event> get() = client.events

    override val liveActive: StateFlow<Boolean> = combine(
        liveController.preview,
        liveController.stream,
        liveController.recording,
    ) { p, s, r ->
        isLiveActive(p, s, r)
    }.stateIn(
        scope = scope,
        started = SharingStarted.Eagerly,
        initialValue = isLiveActive(
            liveController.preview.value,
            liveController.stream.value,
            liveController.recording.value,
        ),
    )

    override val optimisticVideoState: Boolean = true

    override fun sendPhoto(): Boolean {
        if (client.connection.value != ConnectionState.READY) {
            G5Log.i("AUTOCAP photo blocked: ${client.connection.value}")
            return false
        }
        if (!client.capabilities.value.hasCamera) {
            G5Log.i("AUTOCAP photo blocked: no camera")
            return false
        }
        if (client.wifiTransferActive.value) {
            G5Log.i("AUTOCAP photo blocked: wifi transfer")
            return false
        }
        return CaptureController.takePhoto()
    }

    override fun sendVideo(start: Boolean): Boolean {
        if (client.connection.value != ConnectionState.READY) {
            G5Log.i("AUTOCAP video blocked: ${client.connection.value}")
            return false
        }
        if (!client.capabilities.value.hasVideo) {
            G5Log.i("AUTOCAP video blocked: no video")
            return false
        }
        if (client.wifiTransferActive.value) {
            G5Log.i("AUTOCAP video blocked: wifi transfer")
            return false
        }
        InputEvents.noteAppCommand(if (start) G5Commands.VIDEO_START else G5Commands.VIDEO_STOP)
        LocationLog.recordAsync(appContext, if (start) "auto_video_start" else "auto_video_stop")
        client.commands.video(start)
        return true
    }

    override fun sendAudio(start: Boolean): Boolean {
        if (client.connection.value != ConnectionState.READY) {
            G5Log.i("AUTOCAP audio blocked: ${client.connection.value}")
            return false
        }
        if (!client.capabilities.value.hasAudioRecord) {
            G5Log.i("AUTOCAP audio blocked: no audio record")
            return false
        }
        if (client.wifiTransferActive.value) {
            G5Log.i("AUTOCAP audio blocked: wifi transfer")
            return false
        }
        InputEvents.noteAppCommand(G5Commands.AUDIO_REC)
        if (start) LocationLog.recordAsync(appContext, "auto_audio_start")
        client.commands.audioRecord(start)
        return true
    }

    override fun pollOnce() = client.pollOnce()

    private fun isLiveActive(
        preview: G5RtspClient.State,
        stream: LiveStreamer.State,
        recording: LiveRecorder.State,
    ): Boolean =
        preview is G5RtspClient.State.Connecting ||
            preview is G5RtspClient.State.Playing ||
            stream is LiveStreamer.State.Connecting ||
            stream is LiveStreamer.State.Reconnecting ||
            stream is LiveStreamer.State.Live ||
            recording is LiveRecorder.State.Recording
}
