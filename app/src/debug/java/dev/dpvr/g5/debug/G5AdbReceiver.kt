package dev.dpvr.g5.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.MediaRouter2
import android.os.Handler
import android.os.Looper
import dev.dpvr.g5.ai.AiRuntime
import dev.dpvr.g5.core.AiProvider
import dev.dpvr.g5.core.AutoCaptureController
import dev.dpvr.g5.core.AutoCaptureMode
import dev.dpvr.g5.core.AutoCaptureParams
import dev.dpvr.g5.core.SettingsRepository
import dev.dpvr.g5.core.VolumeGuard
import dev.dpvr.g5.g5
import dev.dpvr.g5.input.InputEvents
import dev.dpvr.g5.service.G5ConnectionService
import dev.dpvr.g5.stream.LiveController
import dev.dpvr.g5.stream.LiveRecorder
import dev.dpvr.g5.stream.LiveStabilizer
import io.github.wettyserial.g5.G5Log
import io.github.wettyserial.g5.proto.G5Commands
import io.github.wettyserial.g5.proto.VolumeTarget
import io.github.wettyserial.g5.rtsp.G5RtspClient
import io.github.wettyserial.g5.wifi.G5WifiClient
import java.io.File
import kotlin.concurrent.thread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/**
 * adb 検証口（debug ビルド専用。release には含まれない）:
 * `adb shell am broadcast -a dev.dpvr.g5.DEBUG -p dev.dpvr.g5 --es op <connect|status|disconnect>`
 * 手順と op 一覧は docs/VERIFY.md。release のバックドアにしないため src/debug にだけ置く。
 */
class G5AdbReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        // am broadcast は明示 Intent でも届くため、action を検証してから動かす
        if (i.action != ACTION) { G5Log.i("ADB ignore action=${i.action}"); return }
        val op = i.getStringExtra("op")
        G5Log.i("ADB op=$op")
        when (op) {
            "connect" -> if (g5.pairing.bondedDevice() != null) g5.connect() else g5.pairing.discoverAndBond()
            "pair" -> g5.pairing.discoverAndBond()
            "bond" -> if (g5.pairing.association() != null) g5.pairing.onAssociated() else G5Log.i("ADB no association")
            "status" -> g5.commands.status()
            // 読み取り専用の問い合わせだけ許可: --ei cmd 0x45 等
            "query" -> {
                val cmd = i.getIntExtra("cmd", -1)
                if (cmd in G5Commands.QUERY_SAFE) g5.commands.query(cmd)
                else G5Log.i("ADB query refused cmd=$cmd")
            }
            // 操作系: 撮影。--ei mode 0x30|0x31（利用者に予告してから使う）
            "photo" -> {
                val mode = i.getIntExtra("mode", G5Commands.PHOTO_SAVE)
                if (mode != G5Commands.PHOTO_SAVE && mode != G5Commands.PHOTO_SEND) {
                    G5Log.i("ADB photo refused mode=0x%02X".format(mode))
                } else {
                    g5.commands.photo(sendToPhone = mode == G5Commands.PHOTO_SEND)
                }
            }
            // 操作系: Wi-Fi Direct でファイル一覧+全 DL / ライブ開始 / 終了(0x44 30 01 + 切断)
            "files" -> G5WifiClient.start(c, G5WifiClient.Mode.FILES)
            // ライブ: 0x67 0x31 → P2P → cmd=3001&par=1 → RTSP を --ei sec 秒受けて .h264 と JPEG を保存 → 切断
            "live" -> {
                val sec = i.getIntExtra("sec", 15).coerceIn(1, 300)
                // --es pre "cmd=2014&par=..." : 3001（配信開始）の前に送る HTTP（許可済みの設定試験用）
                val pre = i.getStringExtra("pre")?.split(';')?.filter { it.startsWith("cmd=") }.orEmpty()
                G5WifiClient.onReady = { _ ->
                    pre.forEach { q ->
                        val body = G5WifiClient.httpCommand(q)
                        G5Log.i("ADB pre q=$q body=${body?.replace(Regex("\\s+"), " ")?.take(300)}")
                    }
                    G5WifiClient.httpCommand("cmd=3001&par=1")
                    val dir = File(c.applicationContext.getExternalFilesDir(null), "live").apply { mkdirs() }
                    try { G5RtspClient(G5WifiClient.RTSP_URL, dir).run(sec) }
                    catch (e: Exception) { G5Log.i("RTSP ERR ${e.javaClass.simpleName}: ${e.message}") }
                    G5WifiClient.onReady = null; G5WifiClient.stop()
                }
                G5WifiClient.start(c, G5WifiClient.Mode.LIVE)
            }
            "wifistop" -> G5WifiClient.stop()
            // 画面と同じ経路（LiveController）でライブ録画を --ei sec 秒。filesDir/media/LIVE_*.mp4
            "liverec" -> {
                val sec = i.getIntExtra("sec", 20).coerceIn(1, 300)
                val lc = LiveController.get(c)
                lc.startRecording()
                // P2P は数回やり直すことがあるので、録画が始まってから sec 秒数える（最大 120 秒待つ）
                val finish = Runnable {
                    lc.stopRecording()
                    lc.stopPreview()
                    G5Log.i("ADB liverec done")
                }
                var waited = 0
                val poll = object : Runnable {
                    override fun run() {
                        if (lc.recording.value is LiveRecorder.State.Recording) {
                            G5Log.i("ADB liverec recording, stop in ${sec}s")
                            mainHandler.postDelayed(finish, sec * 1000L)
                        } else if (++waited >= 120) finish.run() else mainHandler.postDelayed(this, 1000L)
                    }
                }
                mainHandler.post(poll)
            }
            // 再起動 0x60 0x00（BT 再起動・ISP は電源断）。禁止 CMD: 利用者の明示があるときだけ使う
            "reboot" -> g5.commands.dangerous.reboot()
            // グラス本体の録画を N 秒（0x23 → 0x24）: --ei sec 75
            "glassrec" -> {
                val sec = i.getIntExtra("sec", 10).coerceIn(1, 900)
                g5.commands.video(start = true)
                mainHandler.postDelayed({ g5.commands.video(start = false) }, sec * 1000L)
            }
            // 既存ファイルに手振れ補正をかける（速度確認用）: --es path /data/.../x.mp4
            "stab" -> LiveStabilizer.processAsync(c, File(i.getStringExtra("path").orEmpty()))
            // 録音 0x34 を 1 回送る（アプリからの停止の実機確認用）: --ei on 1|0
            "audiorec" -> g5.commands.audioRecord(i.getIntExtra("on", 1) == 1)
            // MCP 連携の ON/OFF（debug のみ）: --ei on 1|0。トークンは files/mcp-token.txt（run-as でだけ読める）へ書く
            "mcp" -> CoroutineScope(Dispatchers.IO).launch {
                val repo = SettingsRepository.get(c)
                repo.setMcpEnabled(i.getIntExtra("on", 1) == 1)
                delay(500)
                File(c.filesDir, "mcp-token.txt").writeText(repo.settings.value.mcpToken)
                G5Log.i("ADB mcp enabled=${repo.settings.value.mcpEnabled}")
            }
            "timesync" -> g5.commands.syncTime()
            // 音声入力の検証（debug のみ）: 16kHz mono WAV をグラスのウェイク音声として流す --es path /data/local/tmp/q.wav
            "aiwav" -> {
                val wav = File(i.getStringExtra("path").orEmpty()).readBytes()
                AiRuntime.wakeStarted()
                mainHandler.postDelayed({ AiRuntime.wakeAudio(wav) }, 300)
                G5Log.i("ADB aiwav bytes=${wav.size}")
            }
            // AI の接続先（debug のみ）: --es url http://127.0.0.1:8642/v1 --es key K --es model M [--es provider HERMES]
            "aiopenai" -> CoroutineScope(Dispatchers.IO).launch {
                val repo = SettingsRepository.get(c)
                repo.setOpenAi(i.getStringExtra("url").orEmpty(), i.getStringExtra("key").orEmpty(), i.getStringExtra("model").orEmpty(), i.getStringExtra("stt") ?: "whisper-1")
                repo.setAiProvider(AiProvider.valueOf(i.getStringExtra("provider") ?: "OPENAI"))
                G5Log.i("ADB aiopenai provider=${repo.settings.value.effectiveAiProvider} model=${repo.settings.value.openAiModel}")
            }
            // グラス録画 1 本の長さ: --ei sec 600
            // 設定: LED 明るさ --ei level 0x30|0x31|0x32（利用者許可 2026-12-13）
            "led" -> {
                val level = i.getIntExtra("level", -1)
                if (level in 0x30..0x32) g5.commands.dangerous.ledBrightness(level)
                else G5Log.i("ADB led refused level=$level")
            }
            "reclen" -> g5.commands.dangerous.recordLength(i.getIntExtra("sec", 60))
            // 自動撮影検証: 0x22 0x30（撮影・保存）を 1 回送る
            "shot30" -> g5.commands.photo(sendToPhone = false)
            // 自動撮影検証: 録画開始 → N 秒待つ → 録画停止（--ei sec N）
            "recloop" -> {
                val sec = i.getIntExtra("sec", 10).coerceIn(1, 3600)
                G5Log.i("ADB recloop start sec=$sec")
                g5.commands.video(start = true)
                mainHandler.postDelayed(
                    {
                        G5Log.i("ADB recloop stop")
                        g5.commands.video(start = false)
                    },
                    sec * 1000L,
                )
            }
            // 自動撮影検証: 録画長 0x02 に 3600 を送り、続けて 0x48（スイッチ状態）を問い合わせる
            "recmax" -> {
                g5.commands.dangerous.recordLength(3600)
                mainHandler.postDelayed({ g5.commands.query(G5Commands.SWITCH_QUERY) }, 500L)
            }
            // ライブ中（P2P 接続中）にグラスの HTTP コマンドを 1 つ送る: --es q "cmd=3014"。
            // 設定変更（2014 等）は利用者の許可を得てから。3007/3010/3011/3013/5001 は拒否
            "http" -> {
                val q = i.getStringExtra("q").orEmpty()
                val cmd = Regex("cmd=(\\d+)").find(q)?.groupValues?.get(1)?.toIntOrNull()
                if (cmd == null || cmd in G5WifiClient.FORBIDDEN_HTTP_CMDS) {
                    G5Log.i("ADB http refused q=$q")
                } else {
                    thread(name = "g5-adb-http") {
                        val body = G5WifiClient.httpCommand(q)
                        // logcat の 1 行上限を超えないよう 600 文字ずつ出す（3014 の全項目を読むため）
                        val flat = body?.replace(Regex("\\s+"), " ")
                        if (flat == null) G5Log.i("ADB http q=$q body=null")
                        else flat.chunked(600).forEachIndexed { n, part -> G5Log.i("ADB http q=$q #$n $part") }
                    }
                }
            }
            // グラスのマイクを SCO で録る（BLE コマンドは送らない）: --ei sec 5
            "mic" -> G5ConnectionService.mic(c, i.getIntExtra("sec", 5).coerceIn(1, 300))
            // 入力プローブ（設計書 §5.4）: N 秒間（既定 60）PROBE ログを出す
            "inputprobe" -> InputEvents.startProbe(c, i.getIntExtra("sec", 60).coerceIn(1, 600))
            // グラス本体の音量設定（0x70）: --ei target 1（0通知/1メディア/2通話） --ei value 0。直後に 0x69 で読み直す
            "volume" -> {
                val target = i.getIntExtra("target", 1)
                val value = i.getIntExtra("value", 0)
                val t = VolumeTarget.entries.firstOrNull { it.code == target }
                if (t == null) {
                    G5Log.i("ADB volume refused target=$target")
                } else {
                    G5Log.i("ADB volume target=$t value=$value")
                    g5.commands.volume(t, value)
                    mainHandler.postDelayed({ g5.commands.query(G5Commands.VOLUME) }, 1_000L)
                }
            }
            // 消音の切り替え（設定を保存し、その場で 0x70 を送る）: --ez on true
            "mute" -> {
                val on = i.getBooleanExtra("on", true)
                val repo = SettingsRepository.get(c)
                runBlocking {
                    repo.setGlassVolumeMuted(on)
                    val cur = repo.current()
                    VolumeGuard.setMuted(on, cur.glassVolumeMedia, cur.glassVolumeNotify)
                }
                G5Log.i("ADB mute on=$on")
                mainHandler.postDelayed({ g5.commands.query(G5Commands.VOLUME) }, 1_000L)
            }
            // 自動撮影の検証: --es mode photo|video_interval|video|infinite|audio|stop / --ei interval 10 / --ei clip 15 / --ei segment 1800 / --ei total 0
            "autocap" -> {
                val mode = i.getStringExtra("mode").orEmpty()
                when (mode) {
                    "stop" -> { AutoCaptureController.stop(); G5Log.i("ADB autocap stop") }
                    "photo" -> G5Log.i(
                        "ADB autocap photo=" + AutoCaptureController.start(
                            AutoCaptureMode.PHOTO_INTERVAL,
                            AutoCaptureParams(intervalSec = i.getIntExtra("interval", 10)),
                        ),
                    )
                    "video_interval" -> {
                        val clip = i.getIntExtra("clip", 15)
                        val interval = i.getIntExtra("interval", 10)
                        val total = i.getIntExtra("total", 0)
                        g5.commands.dangerous.recordLength(clip)
                        G5Log.i(
                            "ADB autocap video_interval=" + AutoCaptureController.start(
                                AutoCaptureMode.VIDEO_INTERVAL,
                                AutoCaptureParams(intervalSec = interval, clipSec = clip, totalSec = total),
                            ),
                        )
                    }
                    "video" -> {
                        // 実機の UI 経路に合わせて録画長 0x02 を先に送る
                        val clip = i.getIntExtra("clip", 15)
                        g5.commands.dangerous.recordLength(clip)
                        G5Log.i(
                            "ADB autocap video=" + AutoCaptureController.start(
                                AutoCaptureMode.CONTINUOUS_VIDEO,
                                AutoCaptureParams(intervalSec = 0, clipSec = clip),
                            ),
                        )
                    }
                    "infinite" -> G5Log.i(
                        "ADB autocap infinite=" + AutoCaptureController.start(
                            AutoCaptureMode.INFINITE_VIDEO,
                            AutoCaptureParams(clipSec = i.getIntExtra("clip", 15), totalSec = i.getIntExtra("total", 0)),
                        ),
                    )
                    "audio" -> G5Log.i(
                        "ADB autocap audio=" + AutoCaptureController.start(
                            AutoCaptureMode.INFINITE_AUDIO,
                            AutoCaptureParams(
                                segmentSec = i.getIntExtra("segment", 1800),
                                totalSec = i.getIntExtra("total", 0),
                            ),
                        ),
                    )
                    else -> G5Log.i("ADB autocap state=${AutoCaptureController.state.value}")
                }
            }
            // メディア出力先の切り替えが通常アプリから可能かを確かめる（MediaRouter2 のシステム経路）
            "routeprobe" -> {
                val sw = i.getStringExtra("to").orEmpty()
                thread(name = "g5-routeprobe") {
                    try {
                        val router = MediaRouter2.getInstance(c)
                        G5Log.i("ROUTE controller=${router.systemController}")
                        router.routes.forEach { G5Log.i("ROUTE route id=${it.id} name=${it.name}") }
                        G5Log.i("ROUTE selected=${router.systemController.selectedRoutes.map { it.id }}")
                        val target = router.routes.firstOrNull {
                            sw.isNotEmpty() && it.name.toString().contains(sw, ignoreCase = true)
                        }
                        if (target != null) {
                            val sc = router.systemController
                            val before = sc.selectedRoutes.map { it.id }
                            runCatching { sc.selectRoute(target) }
                                .onSuccess { G5Log.i("ROUTE select ${target.id} before=$before after=${sc.selectedRoutes.map { it.id }}") }
                                .onFailure { G5Log.i("ROUTE select failed ${it.javaClass.simpleName}: ${it.message}") }
                        }
                    } catch (e: Exception) {
                        G5Log.i("ROUTE err ${e.javaClass.simpleName}: ${e.message}")
                    }
                }
            }
            "disconnect" -> g5.disconnect()
            else -> G5Log.i("ADB unknown op")
        }
    }

    private companion object {
        const val ACTION = "dev.dpvr.g5.DEBUG"
        val mainHandler = Handler(Looper.getMainLooper())
    }
}
