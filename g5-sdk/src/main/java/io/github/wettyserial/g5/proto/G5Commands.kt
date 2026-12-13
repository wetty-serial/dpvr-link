// SPDX-License-Identifier: Apache-2.0
package io.github.wettyserial.g5.proto

import java.time.LocalDateTime

/**
 * 安全なコマンドのみ定義する。docs/SPEC.md §5 の禁止 CMD（設定変更・工場出荷・再起動・OTA）は
 * ここに置かない。G5CommandsSafetyTest が定数とソースの両方を検査する。
 */
object G5Commands {
    // 読取
    const val BATTERY = 0x17        // DATA 00 / 応答 0x17 [10 の位, 1 の位, 充電]
    const val VERSION = 0x55        // DATA なし
    const val PROJECT = 0x64        // DATA なし（案件名+顧客名）
    const val LIVE_SUPPORT = 0x66   // DATA なし（G5 でも無応答。能力判定に使わない）
    const val FILE_COUNT_QUERY = 0x40
    const val ACTION_SYNC_QUERY = 0x45
    const val VOLUME = 0x69          // 音量取得（読取）/ 音量変化の通知
    const val SWITCH_QUERY = 0x48
    const val VOICE_CMD_QUERY = 0x71

    // 操作（送る前に利用者へ予告する）
    const val PHOTO = 0x22          // 0x30 保存 / 0x31 保存せず aa15 で送信
    const val VIDEO_START = 0x23    // DATA 00
    const val VIDEO_STOP = 0x24     // DATA 00
    const val AUDIO_REC = 0x34      // 01 開始 / 00 停止
    const val WIFI = 0x39           // 0x30 AP / 0x31 P2P
    const val LIVE = 0x67           // 0x30 AP / 0x31 P2P
    const val DOWNLOAD_DONE = 0x44  // 30 00 / 30 01 / 31 n
    const val TIME_SYNC = 0x59      // [年-2000, 月, 日, 時, 分, 秒]（接続時に送る）
    const val LED_BRIGHTNESS = 0x01 // 0x30 低 / 0x31 中 / 0x32 高（消灯の値は仕様に無い。利用者許可 2026-12-13）
    const val RECORD_LENGTH = 0x02  // [秒 上位, 下位]（グラス録画 1 本の長さ。利用者許可 2026-12-08）
    const val REBOOT = 0x60         // DATA 00。BT 再起動・ISP は電源断（設定画面の「再起動」からだけ送る）
    const val VOLUME_SET = 0x70     // [対象, 値]（グラス本体の音量。利用者許可 2026-12-12）

    // 通知・応答
    const val WIFI_SSID = 0x25
    const val FILE_COUNT = 0x42     // [2B]
    const val ACTION_SYNC = 0x45    // [9B]
    const val SWITCHES = 0x48
    const val VOICE_CMD_DISABLE = 0x71
    const val BATTERY_STATUS = 0x53 // [充電, 残量]

    /** 応答・通知で来る CMD の名前。未知は UNKNOWN。 */
    fun name(cmd: Int): String = when (cmd) {
        BATTERY -> "BATTERY"
        BATTERY_STATUS -> "BATTERY_STATUS"
        VERSION -> "VERSION"
        PROJECT -> "PROJECT"
        LIVE_SUPPORT -> "LIVE_SUPPORT"
        WIFI_SSID -> "WIFI_SSID"
        PHOTO -> "PHOTO"              // グラス操作での撮影通知 data 01
        AUDIO_REC -> "AUDIO_REC"      // 録音 01 開始 / 00 停止
        FILE_COUNT -> "FILE_COUNT"    // ファイル数 2B
        ACTION_SYNC -> "ACTION_SYNC"  // [撮影,録音,録画,音量+,音量-,頷き,首振り,再生,装着,(転送中)]
        SWITCHES -> "SWITCHES"
        VOICE_CMD_DISABLE -> "VOICE_CMD_DISABLE"
        // 実機で観測した通知・応答（操作の応答も同じ CMD で返る）
        VIDEO_START -> "VIDEO_START"
        VIDEO_STOP -> "VIDEO_STOP"
        WIFI -> "WIFI"
        DOWNLOAD_DONE -> "DOWNLOAD_DONE"
        LIVE -> "LIVE"
        0x46 -> "VOICE_DATA"
        0x97 -> "VOICE_START"
        0x99 -> "VOICE_END"
        VOLUME -> "VOLUME"
        0x09, 0x0A -> "NOTIFY_CANDIDATE"
        else -> "UNKNOWN"
    }

    internal fun battery(): ByteArray = G5Frame.encode(BATTERY, byteArrayOf(0x00))
    internal fun version(): ByteArray = G5Frame.encode(VERSION)
    internal fun project(): ByteArray = G5Frame.encode(PROJECT)
    /** 0x66 は G5 でも無応答。能力判定には使わず、op status の互換のためだけに残す */
    internal fun liveSupport(): ByteArray = G5Frame.encode(LIVE_SUPPORT)

    /** 状態を読むだけの問い合わせ (DATA 00) */
    val QUERY_SAFE = setOf(FILE_COUNT_QUERY, ACTION_SYNC_QUERY, SWITCH_QUERY, VOICE_CMD_QUERY, VOLUME)
    internal fun query(cmd: Int): ByteArray { require(cmd in QUERY_SAFE); return G5Frame.encode(cmd, byteArrayOf(0x00)) }

    /** 操作系: 撮影。0x30 撮影のみ / 0x31 撮影+HD 画像を aa15 で送信（PDF 準拠） */
    internal fun photo(mode: Int): ByteArray = G5Frame.encode(PHOTO, byteArrayOf(modeByte(mode)))

    /** 操作系: 録画開始/停止（DATA 00） */
    internal fun videoStart(): ByteArray = G5Frame.encode(VIDEO_START, byteArrayOf(0x00))
    internal fun videoStop(): ByteArray = G5Frame.encode(VIDEO_STOP, byteArrayOf(0x00))

    /** 操作系: 録音 01 開始 / 00 停止 */
    internal fun audioRecStart(): ByteArray = G5Frame.encode(AUDIO_REC, byteArrayOf(0x01))
    internal fun audioRecStop(): ByteArray = G5Frame.encode(AUDIO_REC, byteArrayOf(0x00))

    /** 操作系: Wi-Fi 開始(0x39)。0x30 AP / 0x31 P2P。応答 0x25 で SSID */
    internal fun wifiStart(mode: Int): ByteArray = G5Frame.encode(WIFI, byteArrayOf(modeByte(mode)))
    /** 操作系: ライブ開始(0x67)。0x30 AP / 0x31 P2P。応答 0x25 で SSID */
    internal fun liveStart(mode: Int): ByteArray = G5Frame.encode(LIVE, byteArrayOf(modeByte(mode)))

    internal fun reboot(): ByteArray = G5Frame.encode(REBOOT, byteArrayOf(0x00))

    /** スマホの現在時刻をグラスへ（写真・動画のファイル日時をそろえる）。 */
    internal fun timeSync(t: LocalDateTime): ByteArray = G5Frame.encode(
        TIME_SYNC,
        byteArrayOf((t.year - 2000).toByte(), t.monthValue.toByte(), t.dayOfMonth.toByte(), t.hour.toByte(), t.minute.toByte(), t.second.toByte()),
    )

    /** グラス録画 1 本の長さ（秒, 1〜65535。65535 まで受理・保持を実機で確認 2026-12-13）。 */
    internal fun ledBrightness(level: Int): ByteArray {
        require(level in 0x30..0x32) { "led level 0x%02X out of 0x30..0x32".format(level) }
        return G5Frame.encode(LED_BRIGHTNESS, byteArrayOf(level.toByte()))
    }

    internal fun recordLength(sec: Int): ByteArray {
        require(sec in 1..0xFFFF)
        return G5Frame.encode(RECORD_LENGTH, byteArrayOf((sec shr 8).toByte(), (sec and 0xFF).toByte()))
    }

    /** 操作系: DL 完了(0x44)。30 00=ファイル数リセット+ISP 断 / 30 01=ファイル数そのまま+ISP 断 / 31 n=n 件減らす */
    internal fun downloadDone(a: Int, b: Int) = G5Frame.encode(DOWNLOAD_DONE, byteArrayOf(a.toByte(), b.toByte()))

    /** 操作系: 音量設定（0x70）。通知・通話は 0〜15、メディアだけ 0〜16。 */
    internal fun volumeSet(target: VolumeTarget, value: Int): ByteArray {
        require(value in 0..target.max) { "volume $value out of 0..${target.max} for $target" }
        return G5Frame.encode(VOLUME_SET, byteArrayOf(target.code.toByte(), value.toByte()))
    }

    const val MODE_AP = 0x30
    const val MODE_P2P = 0x31
    const val PHOTO_SAVE = 0x30
    const val PHOTO_SEND = 0x31

    private fun modeByte(mode: Int): Byte = when (mode) {
        MODE_AP, MODE_P2P -> mode.toByte()
        else -> throw IllegalArgumentException("unknown mode 0x%02X".format(mode))
    }

    /** status オペレーションで送る順序。 */
    internal fun statusFrames(): List<ByteArray> = listOf(battery(), version(), project(), liveSupport())
}
