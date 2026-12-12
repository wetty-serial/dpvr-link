// SPDX-License-Identifier: Apache-2.0
package io.github.wettyserial.g5.state

import io.github.wettyserial.g5.ble.G5BleTransport
import io.github.wettyserial.g5.ble.G5BleTransport.LinkState
import io.github.wettyserial.g5.proto.Frame
import io.github.wettyserial.g5.proto.G5Commands
import io.github.wettyserial.g5.proto.VolumeTarget
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

enum class ConnectionState { DISCONNECTED, CONNECTING, READY }
enum class WearState { UNKNOWN, NOT_WORN, WORN }

/** 電池残量と充電中フラグ。 */
data class Battery(val percent: Int, val charging: Boolean)

/** 0x45 の撮影/録画/録音フラグ。 */
data class CaptureState(val photo: Boolean = false, val video: Boolean = false, val audio: Boolean = false)

/**
 * 0x17 応答 [10 の位, 1 の位, 充電]。各桁は 0x30+n で ':'(0x3A)=10（100% は 3A 30）。
 * 1 の位は 0〜9 のみ、10 の位が 10 のときは 1 の位が 0 のときだけ許す（5A のような桁を 60% と誤読しない）。
 */
internal fun parseBattery(data: ByteArray): Battery? {
    if (data.size < 3) return null
    val tens = batteryDigit(data[0], 10) ?: return null
    val ones = batteryDigit(data[1], 9) ?: return null
    if (tens == 10 && ones != 0) return null
    val percent = tens * 10 + ones
    if (percent !in 0..100) return null
    return Battery(percent, (data[2].toInt() and 0xFF) != 0)
}

/** 0x53 自発通知 [充電(01/00), 残量(数値)]。残量は 0〜100 の生値。 */
internal fun parseBatteryStatus(data: ByteArray): Battery? {
    if (data.size < 2) return null
    val percent = data[1].toInt() and 0xFF
    if (percent !in 0..100) return null
    return Battery(percent, (data[0].toInt() and 0xFF) != 0)
}

private fun batteryDigit(b: Byte, max: Int): Int? {
    val digit = (b.toInt() and 0xFF) - 0x30
    return if (digit in 0..max) digit else null
}

/**
 * アプリ唯一の状態ストア。接続/電池/装着/撮影状態/ファイル数/能力を StateFlow で持つ。
 * READY ごとに §2.3 の読取シーケンスを実行して Capabilities を決め、"CAPS <caps>" を G5App に 1 行出す。
 * 前面画面は startPolling()/stopPolling() を呼び、0x45/0x40 を 3 秒周期で同期する。
 */
internal object GlassRepository {
    /** 待機中の定期同期。公式アプリは待機時送信ゼロのため、長めの 10 秒にする */
    private const val POLL_MS = 10_000L
    private const val CAPTURE_POLL_MS = 1_000L
    private const val RESPONSE_TIMEOUT_MS = 2_000L
    /** 0x48 の応答（項目ごとに別 CMD）を集める時間 */
    private const val SWITCH_COLLECT_MS = 500L

    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, e ->
            G5BleTransport.log("ERR repo ${e.javaClass.simpleName}: ${e.message}")
        },
    )
    private val probeMutex = Mutex()
    /** pending / pendingCmd / pollUsers を触るロック（BLE スレッドと画面スレッドが共有する） */
    private val lock = Any()

    private val _connection = MutableStateFlow(ConnectionState.DISCONNECTED)
    val connection: StateFlow<ConnectionState> = _connection.asStateFlow()
    private val _battery = MutableStateFlow<Battery?>(null)
    val battery: StateFlow<Battery?> = _battery.asStateFlow()
    private val _wear = MutableStateFlow(WearState.UNKNOWN)
    val wear: StateFlow<WearState> = _wear.asStateFlow()
    private val _capture = MutableStateFlow(CaptureState())
    val capture: StateFlow<CaptureState> = _capture.asStateFlow()
    private val _fileCount = MutableStateFlow(0)
    val fileCount: StateFlow<Int> = _fileCount.asStateFlow()
    private val _capabilities = MutableStateFlow(Capabilities())
    val capabilities: StateFlow<Capabilities> = _capabilities.asStateFlow()
    /** グラス本体の音量（0x69）。まだ届いていなければ null。 */
    private val _volume = MutableStateFlow<VolumeState?>(null)
    val volume: StateFlow<VolumeState?> = _volume.asStateFlow()
    /** Wi-Fi 転送中は録画・録音をブロックする */
    private val _wifiTransferActive = MutableStateFlow(false)
    val wifiTransferActive: StateFlow<Boolean> = _wifiTransferActive.asStateFlow()

    @Volatile private var pollJob: Job? = null
    /** 前面画面の数。複数画面の start/stop が前後しても止まらないよう数える。 */
    private var pollUsers = 0
    /** アプリ全体が前面（ON_START〜ON_STOP）か。画面を開いたまま裏に回したときの無限ポーリングを止める */
    @Volatile private var appForeground = true
    /** 自発通知（0x45/0x42）で状態が届いた時刻。直後に問い合わせを重ねない */
    @Volatile private var lastSyncAt = 0L
    @Volatile private var probeJob: Job? = null
    @Volatile private var pendingCmd = -1
    @Volatile private var pending: CompletableDeferred<Frame>? = null
    @Volatile private var probe: ProbeBuilder? = null

    init {
        scope.launch { G5BleTransport.frames.collect { apply(it) } }
        scope.launch { G5BleTransport.link.collect { onLink(it) } }
    }

    /** 画面が前面の間 0x45/0x40 を 3 秒周期で問い合わせる（アプリ全体が前面のときだけ）。 */
    fun startPolling() {
        synchronized(lock) {
            pollUsers++
            restartPolling()
        }
    }

    fun stopPolling() {
        synchronized(lock) {
            if (pollUsers > 0) pollUsers--
            restartPolling()
        }
    }

    private fun restartPolling() {
        synchronized(lock) {
            if (!shouldPoll(pollUsers, appForeground)) {
                pollJob?.cancel()
                pollJob = null
                return
            }
            if (pollJob?.isActive == true) return
            pollJob = scope.launch {
                while (isActive) {
                    // 自発通知で状態が来た直後は送らない（グラスの BLE を起こし続けない）
                    if (nowMs() - lastSyncAt >= POLL_MS) pollOnce()
                    delay(POLL_MS)
                }
            }
        }
    }

    /**
     * アプリ全体の前面/背面。画面を開いたままアプリを裏に回したときのポーリングを止めるため、
     * 利用側が ProcessLifecycleOwner などから呼ぶ（既定は前面扱い）。
     */
    fun setAppForeground(foreground: Boolean) {
        appForeground = foreground
        restartPolling()
    }

    fun pollOnce() {
        if (_connection.value != ConnectionState.READY) return
        G5BleTransport.send(G5Commands.query(G5Commands.ACTION_SYNC_QUERY))
        G5BleTransport.send(G5Commands.query(G5Commands.FILE_COUNT_QUERY))
    }

    /** 撮影コマンド送信の 1 秒後に 1 回だけ状態を読む。 */
    fun pollAfterCapture() {
        scope.launch {
            delay(CAPTURE_POLL_MS)
            pollOnce()
        }
    }

    /** グラス録画 1 本の長さを設定する（0x02、利用者が設定画面で選んだときだけ）。 */
    fun setRecordLength(sec: Int) {
        if (_connection.value != ConnectionState.READY) return
        G5BleTransport.send(G5Commands.recordLength(sec))
        _capabilities.update { it.copy(recordSec = sec) }
    }

    /** グラス本体の音量を設定する（0x70）。値は対象ごとの上限に丸める。 */
    fun setVolume(target: VolumeTarget, value: Int) {
        if (_connection.value != ConnectionState.READY) return
        G5BleTransport.send(G5Commands.volumeSet(target, value.coerceIn(0, target.max)))
        _volume.update { current ->
            when (target) {
                VolumeTarget.NOTIFY -> current?.copy(notification = value.coerceIn(0, target.max))
                    ?: VolumeState(value.coerceIn(0, target.max), 0, 0)
                VolumeTarget.MEDIA -> current?.withMedia(value) ?: VolumeState(0, value.coerceIn(0, target.max), 0)
                VolumeTarget.CALL -> current?.copy(call = value.coerceIn(0, target.max))
                    ?: VolumeState(0, 0, value.coerceIn(0, target.max))
            }
        }
    }

    fun setWifiTransferActive(active: Boolean) {
        _wifiTransferActive.value = active
    }

    fun onPhotoSent() = pollAfterCapture()

    fun onVideoSent(start: Boolean) {
        _capture.update { it.copy(video = start) }
        pollAfterCapture()
    }

    fun onAudioSent(start: Boolean) {
        _capture.update { it.copy(audio = start) }
        pollAfterCapture()
    }

    private fun onLink(state: LinkState) {
        _connection.value = when (state) {
            LinkState.DISCONNECTED -> ConnectionState.DISCONNECTED
            LinkState.CONNECTING -> ConnectionState.CONNECTING
            LinkState.READY -> ConnectionState.READY
        }
        when (state) {
            LinkState.READY -> {
                probeJob?.cancel()
                probeJob = scope.launch { probeDevice() }
            }
            LinkState.DISCONNECTED -> {
                // 進行中のプローブを止めて probeMutex を解放し、撮影/装着の差分を捨てる
                probeJob?.cancel()
                probeJob = null
                synchronized(lock) { pending = null; pendingCmd = -1 }
                _capture.value = CaptureState()
                _wear.value = WearState.UNKNOWN
            }
            LinkState.CONNECTING -> Unit
        }
    }

    private fun apply(frame: Frame) {
        when (frame.cmd) {
            G5Commands.BATTERY -> parseBattery(frame.data)?.let { _battery.value = it }
            // 0x53 は接続中に自発で届く充電・残量の変化
            G5Commands.BATTERY_STATUS -> parseBatteryStatus(frame.data)?.let { _battery.value = it }
            G5Commands.ACTION_SYNC -> {
                lastSyncAt = nowMs()
                ActionState.parse(frame.data)?.let { s ->
                    _capture.value = CaptureState(s.photo, s.video, s.audio)
                    _wear.value = if (s.wear) WearState.WORN else WearState.NOT_WORN
                }
            }
            G5Commands.FILE_COUNT -> if (frame.data.size >= 2) {
                lastSyncAt = nowMs()
                _fileCount.value = ((frame.data[0].toInt() and 0xFF) shl 8) or (frame.data[1].toInt() and 0xFF)
            }
            // 0x69 は問い合わせの応答と、グラスのスワイプで音量が変わったときの自発通知の両方で来る
            G5Commands.VOLUME -> VolumeState.parse(frame.data)?.let { _volume.value = it }
        }
        probe?.accept(frame)
        val waiter = synchronized(lock) {
            val w = pending
            if (w != null && frame.cmd == pendingCmd) {
                pending = null
                pendingCmd = -1
                w
            } else null
        }
        waiter?.complete(frame)
    }

    /** §2.3: 0x55, 0x64, 0x48, 0x40, 0x45, 0x71, 0x17 を順に送り、各応答を最大 2 秒待つ。 */
    private suspend fun probeDevice() = probeMutex.withLock {
        val builder = ProbeBuilder()
        probe = builder
        try {
            // グラスの時計は再起動で 2025/12/01 に戻る（実機 2026-12-08）。写真・動画の日時のため毎回合わせる
            G5BleTransport.send(G5Commands.timeSync(java.time.LocalDateTime.now()))
            for (cmd in PROBE_ORDER) {
                if (cmd == G5Commands.SWITCH_QUERY) {
                    // 0x48 の応答は 0x48 ではなく項目ごとの CMD（0x01…0x61）で連続して届く。
                    // 1 フレームを待つと毎回 2 秒無駄になるので、一定時間だけ集める。
                    G5BleTransport.send(G5Commands.query(G5Commands.SWITCH_QUERY))
                    delay(SWITCH_COLLECT_MS)
                } else {
                    request(cmd)
                }
            }
        } finally {
            probe = null
        }
        val caps = buildCapabilities(builder.build())
        _capabilities.value = caps
        G5BleTransport.log("CAPS $caps")
    }

    private suspend fun request(cmd: Int): Frame? {
        val waiter = CompletableDeferred<Frame>()
        synchronized(lock) {
            pendingCmd = responseCmd(cmd)
            pending = waiter
        }
        G5BleTransport.send(frameFor(cmd))
        val frame = withTimeoutOrNull(RESPONSE_TIMEOUT_MS) { waiter.await() }
        synchronized(lock) {
            if (pending === waiter) {
                pending = null
                pendingCmd = -1
            }
        }
        return frame
    }

    /** 0x40 の応答は 0x42、それ以外は同じ CMD で返る。 */
    private fun responseCmd(cmd: Int): Int = if (cmd == G5Commands.FILE_COUNT_QUERY) G5Commands.FILE_COUNT else cmd

    private fun frameFor(cmd: Int): ByteArray = when (cmd) {
        G5Commands.VERSION -> G5Commands.version()
        G5Commands.PROJECT -> G5Commands.project()
        G5Commands.BATTERY -> G5Commands.battery()
        else -> G5Commands.query(cmd)
    }

    private val PROBE_ORDER = listOf(
        G5Commands.VERSION,
        G5Commands.PROJECT,
        G5Commands.SWITCH_QUERY,
        G5Commands.FILE_COUNT_QUERY,
        G5Commands.ACTION_SYNC_QUERY,
        G5Commands.VOICE_CMD_QUERY,
        G5Commands.VOLUME,
        G5Commands.BATTERY,
    )

    private class ProbeBuilder {
        private var version: VersionInfo? = null
        private var project: ProjectInfo? = null
        private val switches = SwitchCollector()
        private var sawFileCount = false
        private var action: ActionState? = null
        private var voiceCmdDisable: Int? = null

        fun accept(frame: Frame) {
            when (frame.cmd) {
                G5Commands.VERSION -> version = parseVersion(frame.data)
                G5Commands.PROJECT -> project = parseProject(frame.data)
                G5Commands.FILE_COUNT -> sawFileCount = true
                G5Commands.ACTION_SYNC -> ActionState.parse(frame.data)?.let { action = it }
                G5Commands.VOICE_CMD_DISABLE -> voiceCmdDisable = frame.data.firstOrNull()?.toInt()?.and(0xFF)
            }
            // 0x48 の項目（0x01…0x61）は専用の CMD で届く
            switches.accept(frame)
        }

        fun build() = CapabilitiesProbe(
            version = version,
            project = project,
            switchIds = switches.ids(),
            sawFileCount = sawFileCount,
            action = action,
            voiceCmdDisable = voiceCmdDisable,
            portraitShot = switches.portraitShot,
            recordSec = switches.recordSec,
        )
    }
}

/** 画面が 1 つ以上あり、かつアプリ全体が前面のときだけポーリングする（単体テスト対象）。 */
internal fun shouldPoll(activeScreens: Int, appForeground: Boolean): Boolean =
    activeScreens > 0 && appForeground

/** 単調時計（ミリ秒）。自発通知とポーリングの間隔判定に使う。 */
private fun nowMs(): Long = System.nanoTime() / 1_000_000
