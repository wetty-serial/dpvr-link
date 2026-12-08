package dev.dpvr.g5.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.github.wettyserial.g5.ble.G5BleTransport
import io.github.wettyserial.g5.ble.G5Pairing
import io.github.wettyserial.g5.proto.G5Commands

/**
 * adb 検証口（debug ビルド専用。release には含まれない）:
 * `adb shell am broadcast -a dev.dpvr.g5.DEBUG -p dev.dpvr.g5 --es op <connect|status|disconnect>`
 * 手順と op 一覧は docs/VERIFY.md。release のバックドアにしないため src/debug にだけ置く。
 */
class G5AdbReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        // am broadcast は明示 Intent でも届くため、action を検証してから動かす
        if (i.action != ACTION) { G5BleTransport.log("ADB ignore action=${i.action}"); return }
        val op = i.getStringExtra("op")
        G5BleTransport.log("ADB op=$op")
        when (op) {
            "connect" -> G5Pairing.connectOrPair(c)
            "pair" -> G5Pairing.start(c)
            "bond" -> G5Pairing.association(c)?.let { G5Pairing.onAssociated(c, it) } ?: G5BleTransport.log("ADB no association")
            "status" -> { G5Commands.statusFrames().forEach { G5BleTransport.send(it) }; G5BleTransport.readBattery() }
            // 読み取り専用の問い合わせだけ許可: --ei cmd 0x45 等
            "query" -> {
                val cmd = i.getIntExtra("cmd", -1)
                if (cmd in G5Commands.QUERY_SAFE) G5BleTransport.send(G5Commands.query(cmd))
                else G5BleTransport.log("ADB query refused cmd=$cmd")
            }
            // 操作系: 撮影。--ei mode 0x30|0x31（利用者に予告してから使う）
            "photo" -> {
                val mode = i.getIntExtra("mode", G5Commands.PHOTO_SAVE)
                if (mode != G5Commands.PHOTO_SAVE && mode != G5Commands.PHOTO_SEND) {
                    G5BleTransport.log("ADB photo refused mode=0x%02X".format(mode))
                } else {
                    G5BleTransport.send(G5Commands.photo(mode))
                }
            }
            // 操作系: Wi-Fi Direct でファイル一覧+全 DL / ライブ開始 / 終了(0x44 30 01 + 切断)
            "files" -> io.github.wettyserial.g5.wifi.G5WifiClient.start(c, io.github.wettyserial.g5.wifi.G5WifiClient.Mode.FILES)
            // ライブ: 0x67 0x31 → P2P → cmd=3001&par=1 → RTSP を --ei sec 秒受けて .h264 と JPEG を保存 → 切断
            "live" -> {
                val sec = i.getIntExtra("sec", 15).coerceIn(1, 300)
                val w = io.github.wettyserial.g5.wifi.G5WifiClient
                // --es pre "cmd=2014&par=..." : 3001（配信開始）の前に送る HTTP（許可済みの設定試験用）
                val pre = i.getStringExtra("pre")?.split(';')?.filter { it.startsWith("cmd=") }.orEmpty()
                w.onReady = { _ ->
                    pre.forEach { q ->
                        val body = w.get("${w.BASE}?custom=1&$q")
                        G5BleTransport.log("ADB pre q=$q body=${body?.replace(Regex("\\s+"), " ")?.take(300)}")
                    }
                    w.get("${w.BASE}?custom=1&cmd=3001&par=1")
                    val dir = java.io.File(c.applicationContext.getExternalFilesDir(null), "live").apply { mkdirs() }
                    try { io.github.wettyserial.g5.rtsp.G5RtspClient(w.RTSP_URL, dir).run(sec) }
                    catch (e: Exception) { G5BleTransport.log("RTSP ERR ${e.javaClass.simpleName}: ${e.message}") }
                    w.onReady = null; w.stop()
                }
                w.start(c, io.github.wettyserial.g5.wifi.G5WifiClient.Mode.LIVE)
            }
            "wifistop" -> io.github.wettyserial.g5.wifi.G5WifiClient.stop()
            // 画面と同じ経路（LiveController）でライブ録画を --ei sec 秒。filesDir/media/LIVE_*.mp4
            "liverec" -> {
                val sec = i.getIntExtra("sec", 20).coerceIn(1, 300)
                val lc = dev.dpvr.g5.stream.LiveController.get(c)
                lc.startRecording()
                // P2P は数回やり直すことがあるので、録画が始まってから sec 秒数える（最大 120 秒待つ）
                val h = android.os.Handler(android.os.Looper.getMainLooper())
                val finish = Runnable {
                    lc.stopRecording()
                    lc.stopPreview()
                    G5BleTransport.log("ADB liverec done")
                }
                var waited = 0
                val poll = object : Runnable {
                    override fun run() {
                        if (lc.recording.value is dev.dpvr.g5.stream.LiveRecorder.State.Recording) {
                            G5BleTransport.log("ADB liverec recording, stop in ${sec}s")
                            h.postDelayed(finish, sec * 1000L)
                        } else if (++waited >= 120) finish.run() else h.postDelayed(this, 1000L)
                    }
                }
                h.post(poll)
            }
            // 再起動 0x60 0x00（BT 再起動・ISP は電源断）。禁止 CMD: 利用者の明示があるときだけ使う
            "reboot" -> G5BleTransport.send(G5Commands.reboot())
            // グラス本体の録画を N 秒（0x23 → 0x24）: --ei sec 75
            "glassrec" -> {
                val sec = i.getIntExtra("sec", 10).coerceIn(1, 900)
                G5BleTransport.send(G5Commands.videoStart())
                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ G5BleTransport.send(G5Commands.videoStop()) }, sec * 1000L)
            }
            // 既存ファイルに手振れ補正をかける（速度確認用）: --es path /data/.../x.mp4
            "stab" -> dev.dpvr.g5.stream.LiveStabilizer.processAsync(c, java.io.File(i.getStringExtra("path").orEmpty()))
            "timesync" -> G5BleTransport.send(G5Commands.timeSync(java.time.LocalDateTime.now()))
            // グラス録画 1 本の長さ: --ei sec 600
            "reclen" -> G5BleTransport.send(G5Commands.recordLength(i.getIntExtra("sec", 60)))
            // ライブ中（P2P 接続中）にグラスの HTTP コマンドを 1 つ送る: --es q "cmd=3014"。
            // 設定変更（2014 等）は利用者の許可を得てから。3007/3010/3011/3013/5001 は拒否
            "http" -> {
                val q = i.getStringExtra("q").orEmpty()
                val cmd = Regex("cmd=(\\d+)").find(q)?.groupValues?.get(1)?.toIntOrNull()
                if (cmd == null || cmd in setOf(3007, 3010, 3011, 3013, 4004, 5001)) {
                    G5BleTransport.log("ADB http refused q=$q")
                } else {
                    val w = io.github.wettyserial.g5.wifi.G5WifiClient
                    kotlin.concurrent.thread(name = "g5-adb-http") {
                        val body = w.get("${w.BASE}?custom=1&$q")
                        // logcat の 1 行上限を超えないよう 600 文字ずつ出す（3014 の全項目を読むため）
                        val flat = body?.replace(Regex("\\s+"), " ")
                        if (flat == null) G5BleTransport.log("ADB http q=$q body=null")
                        else flat.chunked(600).forEachIndexed { n, part -> G5BleTransport.log("ADB http q=$q #$n $part") }
                    }
                }
            }
            // グラスのマイクを SCO で録る（BLE コマンドは送らない）: --ei sec 5
            "mic" -> dev.dpvr.g5.service.G5ConnectionService.mic(c, i.getIntExtra("sec", 5).coerceIn(1, 300))
            // 入力プローブ（設計書 §5.4）: N 秒間（既定 60）PROBE ログを出す
            "inputprobe" -> dev.dpvr.g5.input.InputEvents.startProbe(c, i.getIntExtra("sec", 60).coerceIn(1, 600))
            "disconnect" -> G5BleTransport.disconnect()
            else -> G5BleTransport.log("ADB unknown op")
        }
    }

    private companion object {
        const val ACTION = "dev.dpvr.g5.DEBUG"
    }
}
