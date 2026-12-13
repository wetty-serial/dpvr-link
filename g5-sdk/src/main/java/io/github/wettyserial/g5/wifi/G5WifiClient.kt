// SPDX-License-Identifier: Apache-2.0
package io.github.wettyserial.g5.wifi

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.net.wifi.WpsInfo
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pManager
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import io.github.wettyserial.g5.ble.G5BleTransport
import io.github.wettyserial.g5.state.ConnectionState
import io.github.wettyserial.g5.state.GlassRepository
import io.github.wettyserial.g5.state.WifiTransportMode
import io.github.wettyserial.g5.proto.G5Commands
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.concurrent.thread

/**
 * グラスの Wi-Fi 転送。S/SK 系は Wi-Fi Direct（既存の P2P 手順そのまま）、T 系は AP（[G5ApConnector]）。
 * BLE 0x39(ファイル) / 0x67(ライブ) DATA 0x31|0x30 → 通知 0x25 = SSID → P2P は WPS PBC、
 * AP は WPA2 固定パスで接続 → HTTP。終わったら 0x44 30 01 を送って切断する（DL 後は必須）。
 * 画面オフ・裏だと省電力で数秒で切れるので、接続中は WifiLock と WakeLock を持つ。
 *
 * 状態遷移はすべて Main の [h] に寄せる（BLE の Binder スレッドから来る 0x25 も post する）。
 * 転送の進捗は [transfer] に出す。DL 完了時も 0x44 は必ず送る。
 */
object G5WifiClient {
    const val HOST = "192.168.49.207"
    const val BASE = "http://$HOST/"
    const val AP_HOST = "192.168.1.254"
    const val PHOTO_BASE = "${BASE}DCIM/100HUNTI/"
    const val RTSP_URL = "rtsp://$HOST/xxx.mov"
    private const val AP_PASSPHRASE = "12345678"
    private const val MAX_ROUNDS = 4
    /** これ以下で拒否されたら電池不足と表示する（実機は 13% 前後で拒否） */
    private const val LOW_BATTERY_PCT = 20
    private const val PROGRESS_MS = 250L
    /** discoverPeers が BUSY を返したときの投げ直し上限 */
    private const val DISCOVER_RETRY_MAX = 5
    /** connect を投げる上限（公式 SDK と同じ 8 回で打ち切る） */
    private const val MAX_ATTEMPTS = 8
    /** 1 回の connect の決着待ち。来なければ cancelConnect してやり直す。 */
    private const val CONNECT_TIMEOUT_MS = 25_000L
    /** 0x25（SSID）待ちの上限。実機は 3.7 秒前後で返す。 */
    private const val SSID_TIMEOUT_MS = 15_000L
    /** 要求した Range を返せないときの HTTP 416。 */
    private const val HTTP_RANGE_NOT_SATISFIABLE = 416
    /** 0x44 の応答待ち（来なければ 1 回だけ再送する）。 */
    private const val DONE_ACK_WAIT_MS = 2_000L
    /** 停止直後に遅れて届く 0x25（ISP が起動を完了した）を 0x44 再送で拾う窓。 */
    private const val LATE_SSID_WINDOW_MS = 10_000L
    /** 未終了セッションの印（0x44 を送れずに落ちたことを次回起動で知る）。 */
    private const val PREFS = "g5_wifi"
    private const val KEY_SESSION_OPEN = "session_open"

    enum class Mode { FILES, LIVE }

    /** 転送の進行。Downloading の bytes は現在ファイルの受信済みバイト数、size は総バイト数（不明は 0）。 */
    sealed interface TransferState {
        data object Idle : TransferState
        data object Connecting : TransferState
        data object Listing : TransferState
        data class Downloading(
            val file: String,
            val index: Int,
            val total: Int,
            val bytes: Long,
            val speed: Long,
            val size: Long,
        ) : TransferState

        data class Done(val count: Int) : TransferState
        data class Failed(val error: G5WifiError) : TransferState
    }

    private sealed interface Request {
        data object All : Request
        /** 自動同期。一覧のうち [kinds] だけを落とす */
        data class Kinds(val kinds: Set<GlassFile.Kind>) : Request
        data class One(val file: GlassFile) : Request
        data class DeleteMany(val paths: List<String>) : Request
    }

    /** 1 ファイル取得の結果。RANGE_MISMATCH は `.part` を捨てて最初から取り直す合図。 */
    private enum class FetchResult { OK, RANGE_MISMATCH, FAILED, CANCELLED }

    /** Wi-Fi 接続の段階（ライブ画面の「接続」行に出す）。 */
    sealed interface Link {
        /** 未接続 */
        data object Idle : Link
        /** BLE で Wi-Fi 起動を要求し、SSID（0x25）待ち */
        data object Requesting : Link
        /** SSID を受けて相手を探索中 */
        data object Searching : Link
        /** connect 中（attempt 回目 / [max]） */
        data class Connecting(val attempt: Int, val max: Int) : Link
        /** グループ成立（HTTP/RTSP が使える） */
        data object Linked : Link
        /** 成立後に切れた */
        data object Lost : Link
    }

    private val _link = MutableStateFlow<Link>(Link.Idle)
    val link: StateFlow<Link> = _link.asStateFlow()

    private val _transfer = MutableStateFlow<TransferState>(TransferState.Idle)
    val transfer: StateFlow<TransferState> = _transfer.asStateFlow()

    @Volatile private var mgr: WifiP2pManager? = null
    private var ch: WifiP2pManager.Channel? = null
    @Volatile private var ssid: String? = null
    @Volatile private var mode = Mode.FILES
    @Volatile private var connecting = false
    @Volatile var connected = false; private set
    private var registered = false
    private var attempts = 0
    private var round = 0
    private val h = android.os.Handler(Looper.getMainLooper())
    /** teardownLink で消えない遅延開始用 Handler */
    private val startHandler = android.os.Handler(Looper.getMainLooper())
    private var pendingStart: Runnable? = null
    @Volatile private var appRef: Context? = null
    private var lastPeer: String? = null
    @Volatile private var ap: G5ApConnector? = null
    /** stop() で切るための実行中 HTTP 接続。 */
    @Volatile private var activeConn: HttpURLConnection? = null

    @Volatile private var request: Request = Request.All
    @Volatile private var ending = false
    /** begin から teardown までの間だけ true。停止後の古い通知で勝手に再接続しないための番人。 */
    @Volatile private var sessionActive = false
    /** 段階。RUNNING の間だけ lock / P2P / 遅延再接続を持つ（[WifiSessionPhase]）。 */
    private var phase = WifiSessionPhase.IDLE
    /** 世代。停止後に遅延していた再接続が動き出さないようにする。 */
    @Volatile private var generation = 0
    private var prevOnFrame: ((Int, ByteArray) -> Unit)? = null
    private var ourOnFrame: ((Int, ByteArray) -> Unit)? = null
    private var ssidTimeout: Runnable? = null

    /** connect 失敗の後退方針（reason=0/2 だけ 3 秒待って探索し直す） */
    private val policy = P2pRetryPolicy()
    /** 後退待ちの間は PEERS_CHANGED からの即 connect を止める */
    @Volatile private var backoffPending = false
    private var backoff: Runnable? = null

    private fun connectTo(addr: String) {
        if (connecting || connected || backoffPending) return
        if (attempts >= MAX_ATTEMPTS) {
            log("give up after $attempts")
            fail(G5WifiError.Connect)
            return
        }
        connecting = true; attempts++
        _link.value = Link.Connecting(attempts, MAX_ATTEMPTS)
        h.removeCallbacks(retry); h.postDelayed(retry, CONNECT_TIMEOUT_MS)
        log("connect#$attempts $addr")
        val cfg = WifiP2pConfig().apply { deviceAddress = addr; wps.setup = WpsInfo.PBC }
        val m = mgr
        if (m == null) {
            connecting = false
            log("connect without manager")
            fail(G5WifiError.Connect)
            return
        }
        m.connect(ch, cfg, object : WifiP2pManager.ActionListener {
            override fun onSuccess() { log("connect#$attempts ok") }
            override fun onFailure(reason: Int) { onConnectFailed(reason) }
        })
    }

    /**
     * connect の失敗。reason=0(ERROR)/2(BUSY) はすぐ投げ直さず 3 秒待ってから探索し直し、
     * 3 連続ならグループとチャネルを作り直す。それ以外は今までどおり 25 秒のタイムアウトに任せる。
     * 上限 [MAX_ATTEMPTS] に達したら打ち切る（後退待ちがタイマーを消すため、ここで判定する）。
     */
    private fun onConnectFailed(reason: Int) {
        if (attempts >= MAX_ATTEMPTS) {
            connecting = false
            log("give up after $attempts (fail reason=$reason)")
            fail(G5WifiError.Connect)
            return
        }
        val step = policy.onFailure(reason) ?: run {
            log("connect fail reason=$reason (25 秒のタイムアウト待ち)")
            return
        }
        connecting = false
        backoffPending = true
        h.removeCallbacks(retry)
        backoff?.let { h.removeCallbacks(it) }
        val gen = generation
        val r = Runnable {
            backoffPending = false
            if (gen != generation || connected) return@Runnable
            if (step == P2pRetryPolicy.Step.FULL_RESET) resetLink() else rediscoverAndRetry()
        }
        backoff = r
        log("connect fail reason=$reason streak=${policy.streak} -> $step ${P2pRetryPolicy.BACKOFF_MS}ms 後")
        h.postDelayed(r, P2pRetryPolicy.BACKOFF_MS)
    }

    /** 探索し直して、覚えている相手がいれば直接つなぎ直す（PEERS_CHANGED が来ない端末がある）。 */
    private fun rediscoverAndRetry() {
        if (ending) return
        mgr?.discoverPeers(ch, listener("rediscover"))
        lastPeer?.let { connectTo(it) } ?: h.postDelayed(retry, CONNECT_TIMEOUT_MS)
    }

    /** 3 連続失敗。グループ削除とチャネル初期化を挟んでから探索をやり直す。 */
    private fun resetLink() {
        val m = mgr ?: return
        log("3 連続失敗 -> stopPeerDiscovery + removeGroup + channel 再初期化")
        m.stopPeerDiscovery(ch, null)
        m.cancelConnect(ch, null)
        m.removeGroup(ch, object : WifiP2pManager.ActionListener {
            override fun onSuccess() = reinitAndRetry()

            // グループが無いときも ERROR が返るので、どちらでも続行する
            override fun onFailure(reason: Int) = reinitAndRetry()
        })
    }

    private fun reinitAndRetry() {
        val m = mgr ?: return
        val c = appRef ?: return
        // 古いチャネルは解放してから作り直す（放置するとチャネルが積み上がる）
        runCatching { ch?.close() }
        ch = m.initialize(c, Looper.getMainLooper(), null)
        rediscoverAndRetry()
    }

    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null

    /** ライブ等で接続後に呼ばれる（ワーカースレッド）。null ならファイル取得 */
    var onReady: ((Mode) -> Unit)? = null
    /** 取得先ディレクトリ。既定は `filesDir/media`。 */
    @Volatile var downloadDir: (Context) -> File = { File(it.filesDir, "media") }
    /** 1 ファイルの取得完了（保存先への複製などに使う）。 */
    @Volatile var onDownloaded: ((File) -> Unit)? = null

    private fun log(s: String) = G5BleTransport.log("WIFI $s")

    /** 公式と同じく、25 秒で決着しなければ取り消して探索からやり直す（最大 [MAX_ATTEMPTS] 回） */
    private val retry: Runnable = Runnable {
        if (connected) return@Runnable
        if (attempts >= MAX_ATTEMPTS) { log("give up after $attempts"); fail(G5WifiError.Connect); return@Runnable }
        log("attempt $attempts timeout -> retry")
        connecting = false
        if (isAp()) { ap?.close(); ap = null; ssid?.let { connectAp(it) }; return@Runnable }
        mgr?.cancelConnect(ch, listener("cancelConnect"))
        // 同じ端末は PEERS_CHANGED が来ないことがあるので、覚えている相手へ直接つなぎ直す
        val gen = generation
        h.postDelayed({
            if (gen != generation) return@postDelayed
            mgr?.discoverPeers(ch, listener("rediscover"))
            lastPeer?.let { connectTo(it) } ?: h.postDelayed(retry, CONNECT_TIMEOUT_MS)
        }, 1500)
    }

    /** 既存の入口（adb `op files` 互換）。 */
    fun start(ctx: Context, m: Mode) {
        if (ending) { log("busy: transfer stopping"); return }
        if (m == Mode.FILES) {
            enqueue(ctx, m, Request.All)
            return
        }
        // 自動同期の転送はライブを優先して止め、畳み終わってから始める
        if (isRunning() && request is Request.Kinds) {
            log("live preempts auto sync")
            stop()
            scheduleLiveStart(ctx.applicationContext, m)
            return
        }
        // ライブ開始も排他（ファイル転送・ライブ中に割り込むと 0x44 と P2P グループが壊れる）
        if (isRunning() || sessionActive) { log("busy: session in progress"); return }
        request = Request.All
        round = 0
        begin(ctx, m)
    }

    /** 全件取得。一覧 → 未取得/途中のものを順に落とす。 */
    fun fetchAll(ctx: Context) = enqueue(ctx, Mode.FILES, Request.All)

    /** 指定種別だけ取得（自動同期）。転送中・停止処理中なら false（何もしない）。 */
    fun fetchKinds(ctx: Context, kinds: Set<GlassFile.Kind>): Boolean {
        if (isRunning() || ending || sessionActive) return false
        enqueue(ctx, Mode.FILES, Request.Kinds(kinds))
        return true
    }

    /** 1 件だけ取得。 */
    fun fetchOne(ctx: Context, file: GlassFile) = enqueue(ctx, Mode.FILES, Request.One(file))

    /** グラス側の単発削除（cmd=4003）。明示的に呼ばれたときだけ実行する。 */
    fun deleteOnGlasses(ctx: Context, path: String) = deleteOnGlasses(ctx, listOf(path))

    /** グラス側の一括削除（cmd=4003 を 1 回の Wi-Fi セッションで順に送る）。 */
    fun deleteOnGlasses(ctx: Context, paths: List<String>) {
        if (paths.isEmpty()) return
        enqueue(ctx, Mode.FILES, Request.DeleteMany(paths))
    }

    /** 予約済みのライブ開始を取り消す（停止・別セッション開始時に古い予約で Wi-Fi を立て直さない）。 */
    private fun cancelPendingStart() {
        pendingStart?.let { startHandler.removeCallbacks(it) }
        pendingStart = null
    }

    /** teardownLink で消されない別 Handler でライブ開始を遅延実行する（ending 中は少し待って再試行）。 */
    private fun scheduleLiveStart(c: Context, m: Mode, retries: Int = 5) {
        pendingStart?.let { startHandler.removeCallbacks(it) }
        val r = Runnable {
            pendingStart = null
            if (ending && retries > 0) {
                scheduleLiveStart(c, m, retries - 1)
            } else {
                start(c, m)
            }
        }
        pendingStart = r
        startHandler.postDelayed(r, if (retries == 5) 2_000L else 500L)
    }

    private fun enqueue(ctx: Context, m: Mode, r: Request) {
        if (isRunning() || ending || sessionActive) { log("busy: session in progress"); return }
        request = r
        round = 0
        begin(ctx, m)
    }

    private fun isRunning() = when (_transfer.value) {
        is TransferState.Connecting, is TransferState.Listing, is TransferState.Downloading -> true
        else -> false
    }

    private fun begin(ctx: Context, m: Mode) {
        cancelPendingStart()
        unhook()
        generation++
        sessionActive = true
        phase = phase.next(WifiSessionEvent.START)
        val c = ctx.applicationContext
        appRef = c
        mode = m; ssid = null; connecting = false; connected = false; attempts = 0; lastPeer = null
        backoffPending = false; backoff = null
        policy.onConnected()
        h.removeCallbacks(retry)
        cancelSsidTimeout()
        cancelDoneResend()
        if (m == Mode.FILES) {
            _transfer.value = TransferState.Connecting
            GlassRepository.setWifiTransferActive(true)
        } else {
            // 前回のライブ失敗表示を消す（同じ理由の Failed が続くと StateFlow が再通知しないため）
            _transfer.value = TransferState.Idle
        }
        if (!hasWifiPermission(c)) {
            log("no NEARBY_WIFI_DEVICES permission")
            fail(G5WifiError.Permission)
            return
        }
        acquireLocks()
        hook()
        val gen = generation
        ssidTimeout = Runnable {
            if (gen == generation && ssid == null) {
                log("0x25 timeout")
                fail(G5WifiError.Ssid)
            }
        }.also { h.postDelayed(it, SSID_TIMEOUT_MS) }
        log("begin mode=$m ap=${isAp()} request=$request")
        markSessionOpen(c)
        _link.value = Link.Requesting
        G5BleTransport.send(command())
        // グラスが Wi-Fi を立てる約 4.5 秒（0x67 → 0x25）の間に掃除と探索を済ませておく。
        // 0x25 の後から探索すると相手が見つかるまでさらに 6〜12 秒かかっていた（実機 2026-12-07）
        if (!isAp()) discover()
    }

    private fun command(): ByteArray {
        val apMode = isAp()
        return when {
            mode == Mode.FILES && apMode -> G5Commands.wifiStart(G5Commands.MODE_AP)
            mode == Mode.FILES -> G5Commands.wifiOpenP2p()
            apMode -> G5Commands.liveStart(G5Commands.MODE_AP)
            else -> G5Commands.liveStartP2p()
        }
    }

    private fun hook() {
        val prev = G5BleTransport.onFrame
        prevOnFrame = prev
        val ours: (Int, ByteArray) -> Unit = { cmd, data ->
            prev?.invoke(cmd, data)
            // BLE の Binder スレッドから来るので、状態遷移は Main へ渡す
            h.post { handleFrame(cmd, data) }
        }
        ourOnFrame = ours
        G5BleTransport.onFrame = ours
    }

    private fun unhook() {
        val ours = ourOnFrame ?: return
        if (G5BleTransport.onFrame === ours) G5BleTransport.onFrame = prevOnFrame
        ourOnFrame = null
        prevOnFrame = null
    }

    private fun handleFrame(cmd: Int, data: ByteArray) {
        // 0x39 / 0x67 の応答 00 = 拒否（電池残量が少ないときなど）。待たずに終わる
        if ((cmd == 0x39 || cmd == 0x67) && data.firstOrNull()?.toInt() == 0 && ssid == null) {
            val pct = GlassRepository.battery.value?.percent
            log("refused cmd=0x%02X battery=%s (電池残量不足などで拒否)".format(cmd, pct))
            // 拒否は電池だけが理由ではない（67% でも直前のセッションの後始末中などで拒否された: 実機 2026-12-08）
            fail(G5WifiError.Refused(pct, lowBattery = pct != null && pct <= LOW_BATTERY_PCT))
            return
        }
        if (cmd == 0x25 && ssid == null) {
            val s = String(data, Charsets.UTF_8).trim('\u0000', ' ')
            log("ssid=$s"); ssid = s; unhook(); cancelSsidTimeout()
            _link.value = Link.Searching
            if (isAp()) connectAp(s) else onSsidP2p()
        }
    }

    /** T 系 AP。0x25 の SSID へ WifiNetworkSpecifier で入り、以後の HTTP はその Network に束縛する。 */
    private fun connectAp(s: String) {
        if (connected) return
        val c = appRef ?: return
        connecting = true
        log("ap connect ssid=$s")
        val connector = G5ApConnector(c)
        ap = connector
        // 接続後に AP が落ちたら、転送を失敗として畳む（connected を残さない）
        connector.onLost = { h.post { onLinkLost() } }
        connector.connect(
            s, AP_PASSPHRASE,
            onAvailable = { h.post { onLinked() } },
            onFailed = { h.post { fail(G5WifiError.Ap) } },
        )
    }

    /**
     * アプリ起動時に 1 回だけ呼ぶ。前回のセッションが 0x44 を送れずに残っていたら畳み、
     * 未捕捉例外で落ちる直前にも 0x44 を試すフックを入れる。
     */
    fun attach(context: Context) {
        val c = context.applicationContext
        appRef = c
        installCrashHook(c)
        if (linkWatcher == null) {
            linkWatcher = scope.launch {
                G5BleTransport.link.collect { state ->
                    if (state == G5BleTransport.LinkState.READY) cleanupOrphan()
                }
            }
        }
        if (GlassRepository.connection.value == ConnectionState.READY) cleanupOrphan()
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var linkWatcher: Job? = null
    private var crashHookInstalled = false
    private var doneAckInstalled = false
    /** 0x44 30 xx の応答が来たか（再送の判定）。 */
    @Volatile private var doneAcked = false
    private var doneResendTask: Runnable? = null
    private var doneLogTask: Runnable? = null
    /** 最後にセッションを畳んだ時刻（遅れて来る 0x25 の判定）。 */
    @Volatile private var tornDownAt = 0L

    /**
     * 前回の Wi-Fi セッションが 0x44 を送れずに落ちていたら、接続が戻った時点で畳む。
     * これをしないとグラスの Wi-Fi と ISP（カメラ）が点いたままになり、発熱・電池減になる。
     */
    private fun cleanupOrphan() {
        val c = appRef ?: return
        if (sessionActive || isRunning()) return
        if (!sessionOpen(c)) return
        if (GlassRepository.connection.value != ConnectionState.READY) return
        log("orphan cleanup: 前回の Wi-Fi セッションを畳む")
        closeIdleSession(c)
    }

    /**
     * セッションが無い状態で 0x44 → removeGroup → 未終了フラグ消去を行う（孤児の後始末と [powerDownCamera] の共通部）。
     * P2P グループを消してから印を消す（0x44 → removeGroup の順は普段の終了と同じ）。
     */
    private fun closeIdleSession(c: Context) {
        runCatching { sendDownloadDone() }
        runCatching {
            val m = c.getSystemService(WifiP2pManager::class.java)
            val channel = ch ?: m.initialize(c, Looper.getMainLooper(), null).also { ch = it }
            ch = channel
            m.removeGroup(channel, listener("orphanRemoveGroup"))
        }
        clearSessionOpen(c)
    }

    /**
     * 利用者の手動停止（発熱時の逃げ道）。セッションの有無に関係なくグラスのカメラ(ISP)と Wi-Fi の電源を落とす。
     * 進行中の転送・ライブがあれば [stop]（teardown が 0x44 → removeGroup → 印消去まで行う）、
     * 無ければ 0x44 30 01 を送って P2P グループを消し、未終了フラグを消す。
     * 直前の停止が畳み終わるのを待つため main ループの最後尾で判定する。
     */
    fun powerDownCamera() {
        cancelPendingStart()
        h.post {
            val c = appRef ?: return@post
            if (sessionActive || ending || isRunning()) {
                log("powerDownCamera: session -> stop")
                stop()
            } else {
                log("powerDownCamera: idle -> 0x44 + removeGroup")
                closeIdleSession(c)
            }
        }
    }

    /**
     * 0x44 を送り、応答（`0x44 30 01`）が来なければ 1 回だけ再送する。
     * 応答が無いまま終わるとグラスの Wi-Fi/ISP が残るので、送りっぱなしにしない。
     */
    private fun sendDownloadDone() {
        installDoneAckListener()
        cancelDoneResend()
        doneAcked = false
        G5BleTransport.send(G5Commands.downloadDone(0x30, 0x01))
        val resend = Runnable {
            doneResendTask = null
            if (doneAcked || sessionActive) return@Runnable
            log("0x44 no ack -> resend")
            G5BleTransport.send(G5Commands.downloadDone(0x30, 0x01))
            val check = Runnable {
                doneLogTask = null
                if (!doneAcked && !sessionActive) log("0x44 no ack after resend")
            }
            doneLogTask = check
            h.postDelayed(check, DONE_ACK_WAIT_MS)
        }
        doneResendTask = resend
        h.postDelayed(resend, DONE_ACK_WAIT_MS)
    }

    private fun cancelDoneResend() {
        doneResendTask?.let { h.removeCallbacks(it) }
        doneResendTask = null
        doneLogTask?.let { h.removeCallbacks(it) }
        doneLogTask = null
    }

    /**
     * 0x44 の応答と「停止直後に遅れて来た 0x25」を拾う常設リスナ（1 回だけ登録。他の onFrame は奪わない）。
     * 0x39/0x67 の直後に停止すると、0x25 が来る前に 0x44 を送ってしまう。ISP はその後起動を完了して
     * 0x25 を吐くので、その 0x25 を見たら 0x44 を送り直す（グラスの電源を残さない）。
     */
    private fun installDoneAckListener() {
        if (doneAckInstalled) return
        doneAckInstalled = true
        G5BleTransport.addFrameListener { cmd, data ->
            when (cmd) {
                G5Commands.DOWNLOAD_DONE ->
                    if (data.size >= 2 && data[0] == 0x30.toByte()) {
                        doneAcked = true
                        log("0x44 ack")
                    }
                G5Commands.WIFI_SSID -> {
                    val since = SystemClock.elapsedRealtime() - tornDownAt
                    if (!sessionActive && tornDownAt > 0L && since in 0..LATE_SSID_WINDOW_MS) {
                        log("late 0x25 after teardown -> 0x44 resend")
                        G5BleTransport.send(G5Commands.downloadDone(0x30, 0x01))
                    }
                }
            }
        }
    }

    /** 未捕捉例外で落ちる直前に、セッション中なら 0x44 を送る（ベストエフォート。既存ハンドラは必ず呼ぶ）。 */
    private fun installCrashHook(c: Context) {
        if (crashHookInstalled) return
        crashHookInstalled = true
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching {
                if (sessionOpen(c)) {
                    log("crash hook: 0x44 を送ってから落ちる")
                    G5BleTransport.send(G5Commands.downloadDone(0x30, 0x01))
                    clearSessionOpen(c)
                }
            }
            previous?.uncaughtException(thread, error)
        }
    }

    /** セッション開始。0x39/0x67 を送る前に印を残す（落ちても次回起動で 0x44 を送れるように）。 */
    private fun markSessionOpen(c: Context) {
        runCatching { prefs(c).edit().putBoolean(KEY_SESSION_OPEN, true).apply() }
    }

    /** 正常終了（0x44 送信後）。 */
    private fun clearSessionOpen(c: Context?) {
        runCatching { c?.let { prefs(it).edit().remove(KEY_SESSION_OPEN).apply() } }
    }

    private fun sessionOpen(c: Context): Boolean =
        runCatching { prefs(c).getBoolean(KEY_SESSION_OPEN, false) }.getOrDefault(false)

    private fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** lock の取得はこの 1 か所だけ。解放は必ず [releaseLocks]（タイムアウト任せにしない）。 */
    @SuppressLint("WakelockTimeout")
    private fun acquireLocks() {
        val c = appRef ?: return
        if (wifiLock == null) {
            val wm = c.getSystemService(WifiManager::class.java)
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "g5:p2p").apply { setReferenceCounted(false) }
        }
        if (wakeLock == null) wakeLock = c.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "g5:p2p").apply { setReferenceCounted(false) }
        if (wifiLock?.isHeld != true) wifiLock?.acquire()
        if (wakeLock?.isHeld != true) wakeLock?.acquire()
        log("locks held wifi=${wifiLock?.isHeld} wake=${wakeLock?.isHeld}")
    }

    /** lock の解放はこの 1 か所だけ（取得・解放を分散させない）。 */
    private fun releaseLocks() {
        wifiLock?.let { if (it.isHeld) runCatching { it.release() } }
        wakeLock?.let { if (it.isHeld) runCatching { it.release() } }
        log("locks released wifi=${wifiLock?.isHeld} wake=${wakeLock?.isHeld}")
    }

    /**
     * P2P の探索を始める。前のセッションのグループが残っていると connect が BUSY(2) で
     * 失敗するので、先に cancelConnect と removeGroup で掃除してから discoverPeers する。
     */
    private fun discover() {
        val c = appRef ?: return
        val m = c.getSystemService(WifiP2pManager::class.java); mgr = m
        if (ch == null) ch = m.initialize(c, Looper.getMainLooper(), null)
        if (!registered) {
            val f = IntentFilter().apply {
                addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION); addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
            }
            // システム保護ブロードキャストだけを受けるので NOT_EXPORTED（他アプリから送れない）
            runCatching { c.registerReceiver(rx, f, Context.RECEIVER_NOT_EXPORTED) }
            registered = true
        }
        val gen = generation
        val cleaned = object : WifiP2pManager.ActionListener {
            override fun onSuccess() = startDiscovery(gen)

            // グループが無いときも ERROR が返る。掃除済みとみなして探索へ進む
            override fun onFailure(reason: Int) = startDiscovery(gen)
        }
        m.cancelConnect(ch, null)
        m.removeGroup(ch, cleaned)
    }

    /** 探索は [begin] で始めてある。見えている相手を今すぐ調べ、探索も投げ直す（止まっていても拾えるように）。 */
    private fun onSsidP2p() {
        val m = mgr ?: return discover()
        startDiscovery(generation)
        m.requestPeers(ch) { list -> pickPeer(list) }
    }

    /** SSID を名前に含む相手が居れば接続する。PEERS_CHANGED と SSID 受信の両方から呼ぶ。 */
    private fun pickPeer(list: android.net.wifi.p2p.WifiP2pDeviceList) {
        val s = ssid ?: return
        val d = list.deviceList.firstOrNull { it.deviceName?.contains(s) == true } ?: return
        if (connecting || connected || backoffPending || d.status == 0) return
        log("peer ${d.deviceName} ${d.deviceAddress} go=${d.isGroupOwner} status=${d.status}")
        lastPeer = d.deviceAddress; connectTo(d.deviceAddress)
    }

    /** グループを消した直後は discoverPeers が BUSY を返すことがあるので、数回までは 2 秒おきに投げ直す。 */
    private fun startDiscovery(gen: Int, attempt: Int = 0) {
        if (gen != generation || connected) return
        val m = mgr ?: return
        m.discoverPeers(ch, object : WifiP2pManager.ActionListener {
            override fun onSuccess() { log("discoverPeers ok") }

            override fun onFailure(reason: Int) {
                log("discoverPeers fail reason=$reason (${attempt + 1} 回目)")
                if (gen != generation) return
                if (attempt >= DISCOVER_RETRY_MAX) { fail(G5WifiError.Discover); return }
                h.postDelayed({ startDiscovery(gen, attempt + 1) }, 2_000)
            }
        })
    }

    private fun listener(what: String) = object : WifiP2pManager.ActionListener {
        override fun onSuccess() { log("$what ok") }
        override fun onFailure(r: Int) { log("$what fail reason=$r") }
    }

    private val rx = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            // 停止後・未開始のセッションでは何もしない（古い通知で勝手に再接続しない）
            if (ending || !sessionActive || ch == null) return
            val m = mgr ?: return
            when (i.action) {
                WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> m.requestPeers(ch) { list -> pickPeer(list) }
                WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> m.requestConnectionInfo(ch) { info ->
                    if (info == null) return@requestConnectionInfo
                    // SPEC §9: グラスが GO。自分が GO のグループは HTTP の相手になれない
                    if (info.groupFormed && info.isGroupOwner) {
                        log("group formed but we are GO -> fail"); fail(G5WifiError.GroupOwner); return@requestConnectionInfo
                    }
                    if (info.groupFormed && !connected) {
                        log("connected go=${info.groupOwnerAddress?.hostAddress} isGO=${info.isGroupOwner}")
                        onLinked()
                    } else if (!info.groupFormed && connected) {
                        connected = false; _link.value = Link.Lost; log("group lost")
                        // FILES は切断をそのままにするとロックと転送中フラグが固着するため失敗で畳む
                        // BLE が一瞬切れるとグラスが Wi-Fi を落とす（実機 2026-12-13）。張り直して続きから取る
                        if (mode == Mode.FILES) appRef?.let { reround(it, G5WifiError.Transfer) } ?: fail(G5WifiError.Transfer)
                    }
                }
            }
        }
    }

    /** 接続確立。FILES は一覧・DL、LIVE は onReady（RTSP 等）へ。 */
    private fun onLinked() {
        if (connected || !sessionActive) return
        connected = true; connecting = false
        _link.value = Link.Linked
        backoffPending = false; backoff = null
        policy.onConnected()
        h.removeCallbacks(retry)
        cancelSsidTimeout()
        if (mode == Mode.FILES) _transfer.value = TransferState.Listing
        val gen = generation
        thread(name = "g5-wifi") {
            try {
                if (!waitHttp(gen)) return@thread
                if (!isCurrent(gen)) return@thread
                if (mode == Mode.LIVE) {
                    val handler = onReady
                    if (handler != null) handler(Mode.LIVE) else log("live ready without handler")
                } else {
                    runSession(gen)
                }
            } catch (e: Exception) {
                log("session ERR ${e.javaClass.simpleName}: ${e.message}")
                h.post { if (isCurrent(gen)) fail(G5WifiError.Transfer) }
            }
        }
    }

    /** 停止・切断で抜けられる疎通待ち。到達できなくても元の挙動どおり続行する。 */
    private fun waitHttp(gen: Int): Boolean {
        if (isAp()) return true // AP はソケットをその Network に束縛するので事前の疎通確認はしない
        for (n in 1..20) {
            if (!isCurrent(gen) || !connected) { log("http wait cancelled"); return false }
            try {
                java.net.Socket().use { it.connect(java.net.InetSocketAddress(HOST, 80), 1000) }
                log("http reachable"); return true
            } catch (_: Exception) {
                try { Thread.sleep(500) } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt(); return false
                }
            }
        }
        log("http not reachable")
        return true
    }

    /**
     * グラスの HTTP は接続を使い回さない前提で、毎回 `Connection: close` で張る。
     * それでも 3014/3019 などは空のまま閉じられることがある（実機 2026-12-08、原因未特定）。
     */
    private fun connection(url: String): HttpURLConnection {
        val a = ap
        val c = if (a != null) {
            a.connection(url)
        } else {
            if (appRef == null) throw java.io.IOException("app context 未初期化")
            URL(url).openConnection() as HttpURLConnection
        }
        c.setRequestProperty("Connection", "close")
        return c
    }
    /** グラスの HTTP は応答を返さずに閉じることがある（実機で 3 回に 1 回ほど）ので 1 回だけ取り直す。 */
    /**
     * Wi-Fi 接続中にグラスの HTTP コマンドを 1 つ送る（例 `"cmd=3014"`、`"cmd=3001&par=1"`）。応答本文か null。
     * 書き換え・初期化・ファーム更新に当たる cmd（[FORBIDDEN_HTTP_CMDS]）は送らずに null を返す。
     */
    fun httpCommand(query: String): String? {
        val cmd = Regex("cmd=(\\d+)").find(query)?.groupValues?.get(1)?.toIntOrNull()
        if (cmd == null || cmd in FORBIDDEN_HTTP_CMDS) { log("BLOCKED http q=$query"); return null }
        return get(base() + "?custom=1&" + query)
    }

    /** 送信不可の HTTP cmd: 3007/3010/3011/3013（設定・初期化系）、4004（全削除）、5001（ファーム書き込み）。 */
    val FORBIDDEN_HTTP_CMDS: Set<Int> = setOf(3007, 3010, 3011, 3013, 4004, 5001)

    internal fun get(url: String): String? = getOnce(url) ?: run {
        Thread.sleep(300)
        getOnce(url)
    }

    private fun getOnce(url: String): String? {
        val c = try {
            connection(url)
        } catch (e: Exception) {
            log("GET $url ERR ${e.javaClass.simpleName}: ${e.message}"); return null
        }
        return try {
            c.connectTimeout = 5000; c.readTimeout = 10000
            val code = c.responseCode
            if (code !in 200..299) { log("GET $url -> $code"); return null }
            val body = c.inputStream.bufferedReader().use { it.readText() }
            log("GET $url -> $code len=${body.length}")
            body
        } catch (e: Exception) {
            log("GET $url ERR ${e.javaClass.simpleName}: ${e.message}"); null
        } finally {
            runCatching { c.disconnect() }
        }
    }

    /** cmd=3015 の XML。通信できなければ null（空一覧と区別する）。 */
    fun listFiles(): List<GlassFile>? {
        val c = appRef ?: return null
        val xml = get(base() + "?custom=1&cmd=3015") ?: return null
        runCatching { File(c.filesDir, "filelist.xml").writeText(xml) }
        val files = FileListParser.parse(xml)
        log("files=${files.size}")
        return files
    }

    /** グラス側の削除（cmd=4003）。 */
    /**
     * 取り込み済み（端末に同じサイズで保存済み）のファイルをグラスから消す（利用者決定 2026-12-13: 取り込んだら必ず削除）。
     * グラスの保存領域が満杯になると録画・録音が作られないため。失敗しても転送は続ける。
     */
    private fun deleteImported(f: GlassFile) {
        if (!autoDeleteAfterImport || !connected) return
        if (!deleteRemote(f.path)) log("auto delete failed ${f.name}")
    }

    /** 取り込み後にグラスから消すか（SDK 利用側が切り替えられる。DPVR Link は常に true）。 */
    @Volatile var autoDeleteAfterImport: Boolean = true

    /** cmd=4003 を送り、応答 XML の Status が 0 なら成功。 */
    private fun deleteRemoteChecked(path: String): Boolean {
        val url = base() + "?custom=1&cmd=4003&str=" + URLEncoder.encode(path, "UTF-8")
        val res = get(url) ?: return false
        val status = Regex("<Status>\\s*(-?\\d+)\\s*</Status>", RegexOption.IGNORE_CASE).find(res)?.groupValues?.get(1)?.toIntOrNull()
        log("delete $path status=$status")
        return status == 0
    }

    /** グラスの本来のパス（A:\\DCIM\\…）で消し、だめなら URL 形式（/DCIM/…）で試す。 */
    private fun deleteRemote(path: String): Boolean =
        deleteRemoteChecked("A:" + path.replace('/', '\\')) || deleteRemoteChecked(path)

    private fun runSession(gen: Int) {
        if (!isCurrent(gen)) return
        when (val r = request) {
            is Request.DeleteMany -> {
                var ok = 0
                for (path in r.paths) {
                    if (!isCurrent(gen) || !connected) return
                    if (deleteRemote(path)) ok++
                }
                if (!isCurrent(gen)) return
                _transfer.value = if (ok == r.paths.size) {
                    TransferState.Done(ok)
                } else {
                    TransferState.Failed(G5WifiError.Delete)
                }
                finish()
            }
            is Request.One -> downloadFiles(listOf(r.file), gen)
            is Request.All, is Request.Kinds -> {
                _transfer.value = TransferState.Listing
                val files = listFiles()?.let { all ->
                    if (r is Request.Kinds) all.filter { it.kind in r.kinds } else all
                }
                if (files == null) {
                    if (isCurrent(gen)) fail(G5WifiError.List)
                } else {
                    downloadFiles(files, gen)
                }
            }
        }
    }

    /** 未取得・途中のものを順に落とす。済みは飛ばし、途中までのものは Range で続きから。 */
    private fun downloadFiles(files: List<GlassFile>, gen: Int) {
        val ctx = appRef ?: return
        val dir = downloadDir(ctx).apply { mkdirs() }
        var ok = 0
        var aborted = false
        for ((i, f) in files.withIndex()) {
            if (!isCurrent(gen) || !connected) { aborted = true; break }
            val base = safeLocal(dir, f.name)
            if (base == null) { log("skip unsafe name ${f.name}"); continue }
            // 取り込み後にグラスから消すので、グラスは番号を振り直す（同じ名前の別ファイルが来る）。
            // 名前だけで「取り込み済み」とみなすと上書き・誤削除になる（実機 2026-12-13）
            val local = localTarget(base, f.size)
            if (f.size > 0 && local.length() == f.size) { ok++; deleteImported(f); continue }
            if (download(f, dir, local, i + 1, files.size, gen)) { ok++; deleteImported(f) }
        }
        if (aborted || !isCurrent(gen)) return
        log("dl round=$round $ok/${files.size} dir=${dir.absolutePath}")
        if (ok == files.size) {
            _transfer.value = TransferState.Done(ok); log("dl done all"); finish(); return
        }
        reround(ctx, G5WifiError.Download)
    }

    /** P2P を張り直して続きから取る（Range で再開）。上限を超えたら [error] で畳む。 */
    private fun reround(ctx: Context, error: G5WifiError) {
        if (round + 1 >= MAX_ROUNDS) { fail(error); return }
        round++
        log("dl reconnect round=$round")
        _transfer.value = TransferState.Connecting
        val nextGen = generation
        // 再ラウンドも取り消せるよう h に載せる（teardownLink の removeCallbacksAndMessages で消える）
        h.post {
            teardownLink()
            h.postDelayed({ if (nextGen == generation) begin(ctx, Mode.FILES) }, 5000)
        }
    }

    /** 1 ファイル。`.part` に書いてサイズを確かめてから確定名へ rename する（DL 途中を一覧に出さない）。 */
    private fun download(f: GlassFile, dir: File, out: File, index: Int, total: Int, gen: Int): Boolean {
        val t0 = System.currentTimeMillis()
        // 途中ファイルは名前とサイズで結び付ける（同名の別ファイルの続きを足さない）
        val part = File(dir, ".${out.name}.${f.size}.part")
        // 途中までの長さが総量以上なら壊れている（そのまま Range を送ると 416 で永久に失敗する）
        if (f.size > 0 && part.length() >= f.size) part.delete()
        var from = if (part.length() > 0 && (f.size <= 0 || part.length() < f.size)) part.length() else 0L
        var result = fetch(f, part, from, index, total, t0, gen)
        if (result == FetchResult.RANGE_MISMATCH && from > 0) {
            // 416 / Content-Range 不一致。取り直せば直る
            part.delete(); from = 0
            result = fetch(f, part, from, index, total, t0, gen)
        }
        if (result == FetchResult.CANCELLED) { log("dl ${f.name} cancelled"); return false }
        if (result != FetchResult.OK) { log("dl ${f.name} failed have=${part.length()}/${f.size}"); return false }
        if (f.size > 0 && part.length() != f.size) {
            log("dl ${f.name} size mismatch ${part.length()}/${f.size}")
            return false
        }
        if (out.exists()) out.delete()
        if (!part.renameTo(out)) {
            log("dl ${f.name} rename failed"); return false
        }
        log("dl ${f.name} ok bytes=${out.length()} ms=${System.currentTimeMillis() - t0}")
        onDownloaded?.invoke(out)
        return true
    }

    /** Range 付き GET を `.part` へ書き足す。206 のときだけ追記する。 */
    private fun fetch(f: GlassFile, part: File, from: Long, index: Int, total: Int, t0: Long, gen: Int): FetchResult {
        val c = try {
            connection(fileUrl(f))
        } catch (e: Exception) {
            log("dl ${f.name} open ERR ${e.javaClass.simpleName}: ${e.message}")
            return FetchResult.FAILED
        }
        activeConn = c
        try {
            c.connectTimeout = 5000; c.readTimeout = 20000
            if (from > 0) c.setRequestProperty("Range", "bytes=$from-")
            val code = c.responseCode
            if (code == HTTP_RANGE_NOT_SATISFIABLE) { log("dl ${f.name} 416 from=$from"); return FetchResult.RANGE_MISMATCH }
            if (code != 200 && code != 206) { log("dl ${f.name} code=$code"); return FetchResult.FAILED }
            val append = from > 0 && code == 206
            if (append) {
                val range = c.getHeaderField("Content-Range").orEmpty()
                if (!range.startsWith("bytes $from-")) { log("dl ${f.name} range=$range from=$from"); return FetchResult.RANGE_MISMATCH }
            }
            var copied = if (append) from else 0L
            val startBytes = copied
            val copyStart = System.currentTimeMillis()
            var last = 0L
            c.inputStream.use { inp ->
                FileOutputStream(part, append).use { os ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        if (!isCurrent(gen)) return FetchResult.CANCELLED
                        val n = inp.read(buf); if (n < 0) break
                        os.write(buf, 0, n); copied += n
                        val now = System.currentTimeMillis()
                        if (now - last >= PROGRESS_MS) {
                            last = now
                            emitDownloading(gen, f, index, total, copied, bytesPerSecond(copied, startBytes, now - copyStart))
                        }
                    }
                }
            }
            log("dl ${f.name} code=$code from=$from bytes=${part.length()}/${f.size} ms=${System.currentTimeMillis() - t0}")
            emitDownloading(gen, f, index, total, copied, bytesPerSecond(copied, startBytes, System.currentTimeMillis() - copyStart))
            return if (isCurrent(gen)) FetchResult.OK else FetchResult.CANCELLED
        } catch (e: Exception) {
            log("dl ${f.name} ERR ${e.javaClass.simpleName}: ${e.message} have=${part.length()}/${f.size}")
            return if (isCurrent(gen)) FetchResult.FAILED else FetchResult.CANCELLED
        } finally {
            if (activeConn === c) activeConn = null
            runCatching { c.disconnect() }
        }
    }

    private fun emitDownloading(gen: Int, f: GlassFile, index: Int, total: Int, bytes: Long, speed: Long) {
        if (!isCurrent(gen)) return
        _transfer.value = TransferState.Downloading(f.name, index, total, bytes, speed, f.size)
    }

    /** 世代が変わっていない（停止・別セッション開始が挟まっていない）か。 */
    private fun isCurrent(gen: Int): Boolean = gen == generation && !ending

    /** 取得先のファイル。ディレクトリ外へ出る名前は null（`<NAME>` 由来のパストラバーサル対策）。 */
    /**
     * 保存先。同じ名前で同じサイズのものがあれば同じファイル（取り込み済み）、
     * 違うサイズの同名があれば `名前_2.拡張子` などへずらす（古い方を上書きしない）。
     */
    private fun localTarget(base: File, size: Long): File = localTargetFor(base, size)

    private fun safeLocal(dir: File, name: String): File? {
        val safe = safeFileName(name) ?: return null
        val f = File(dir, safe)
        return if (runCatching { f.canonicalFile.parentFile == dir.canonicalFile }.getOrDefault(false)) f else null
    }

    /** 取得 URL。FPATH を使い、各セグメントを URL エンコードする。 */
    private fun fileUrl(f: GlassFile): String {
        val path = f.path.ifBlank { "/DCIM/100HUNTI/${f.name}" }
        val encoded = path.trim('/').split('/').joinToString("/") { encodeSegment(it) }
        return base() + encoded
    }

    private fun encodeSegment(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    /**
     * セッションを畳む唯一の関数。成功・失敗・stop()・プレビュー停止・例外のどの経路も必ずここを通す。
     * ① 遅延再接続・再ラウンドを全部取り消す ② P2P グループを消す ③ lock を解放する、を保証する。
     * WakeLock の 15 分タイムアウトには頼らない。
     */
    private fun teardownLink() {
        // ① 自動再接続（retry / backoff / 探索の投げ直し / 再ラウンド）を全部止める
        h.removeCallbacksAndMessages(null)
        ssidTimeout = null
        backoff = null
        backoffPending = false
        doneResendTask = null
        doneLogTask = null
        // ② 0x44 → removeGroup の順（グラスの Wi-Fi/ISP を点けっぱなしにしない）。応答が無ければ 1 回再送
        tornDownAt = SystemClock.elapsedRealtime()
        sendDownloadDone()
        clearSessionOpen(appRef)
        mgr?.stopPeerDiscovery(ch, null); mgr?.cancelConnect(ch, null)
        mgr?.removeGroup(ch, listener("removeGroup"))
        ap?.close(); ap = null
        activeConn?.let { runCatching { it.disconnect() } }; activeConn = null
        if (registered) {
            appRef?.let { c -> runCatching { c.unregisterReceiver(rx) } }
            registered = false
        }
        unhook()
        // ③ lock は必ず解放する（保持していなければ何もしない）
        releaseLocks()
        phase = phase.next(WifiSessionEvent.FINISH)
        sessionActive = false
        connected = false; connecting = false
    }

    private fun cancelSsidTimeout() {
        ssidTimeout?.let { h.removeCallbacks(it) }
        ssidTimeout = null
    }

    private fun finish() {
        // 二重に呼ばれても teardown は 1 回（removeCallbacksAndMessages が自分の後続を消さないように）
        if (ending) return
        ending = true
        generation++
        _link.value = Link.Idle
        backoffPending = false
        backoff = null
        GlassRepository.setWifiTransferActive(false)
        h.post {
            teardownLink()
            phase = WifiSessionPhase.IDLE
            ending = false
            log("stopped")
        }
    }

    private fun fail(error: G5WifiError) {
        log("failed: $error")
        // LIVE も通信段の失敗を UI に伝える（ライブは「接続中」のまま固まらせない）
        if (_transfer.value !is TransferState.Done) _transfer.value = TransferState.Failed(error)
        finish()
    }

    /** AP が切断された（転送中なら失敗として畳む）。 */
    private fun onLinkLost() {
        if (!connected) return
        connected = false; connecting = false
        log("link lost")
        fail(G5WifiError.Ap)
    }

    /** 利用者の停止。進行中なら Idle に戻し、0x44 と P2P 切断、ロック解放を行う。 */
    fun stop() {
        cancelPendingStart()
        round = MAX_ROUNDS
        generation++
        activeConn?.let { runCatching { it.disconnect() } }
        if (isRunning()) _transfer.value = TransferState.Idle
        finish()
    }

    fun dir(): File? = appRef?.let { downloadDir(it) }

    private fun base(): String = if (isAp()) "http://$AP_HOST/" else BASE
    private fun isAp(): Boolean = GlassRepository.capabilities.value.wifiMode == WifiTransportMode.AP

    /** P2P の実行に必要な権限（未付与で SecurityException）。 */
    private fun hasWifiPermission(c: Context): Boolean =
        c.checkSelfPermission(Manifest.permission.NEARBY_WIFI_DEVICES) == PackageManager.PERMISSION_GRANTED
}

/** [G5WifiClient] の保存先決め（テスト用に外へ出す）。 */
internal fun localTargetFor(base: File, size: Long): File {
    val dir = base.parentFile ?: return base
    val stem = base.name.substringBeforeLast('.')
    val ext = base.name.substringAfterLast('.', "")
    var n = 1
    while (true) {
        val name = if (n == 1) base.name else if (ext.isEmpty()) "${stem}_$n" else "${stem}_$n.$ext"
        val candidate = File(dir, name)
        if (!candidate.exists() || (size > 0 && candidate.length() == size)) return candidate
        n++
    }
}
