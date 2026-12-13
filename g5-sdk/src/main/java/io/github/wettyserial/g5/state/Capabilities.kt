// SPDX-License-Identifier: Apache-2.0
package io.github.wettyserial.g5.state

import io.github.wettyserial.g5.proto.Frame

/** 機種の Wi-Fi 方式。NONE は Wi-Fi 転送・ライブを行わない（カメラ無しなど）。 */
enum class WifiTransportMode { NONE, P2P, AP }

/**
 * SDK DeviceSeries 準拠。S = G5 などの S 系（P2P）、SK = SK 系（P2P）、T = T 系（AP）。
 * UNKNOWN は 0x64 に応答がない場合。
 */
enum class DeviceSeries { S, SK, T, UNKNOWN }

/**
 * 接続時に読んだ 0x55/0x64/0x48/0x40/0x45/0x71 の解析結果。
 * 応答が無かった項目は null / 空のまま。Capabilities はここから純粋に決まる。
 */
internal data class CapabilitiesProbe(
    val version: VersionInfo? = null,
    val project: ProjectInfo? = null,
    val switchIds: Set<Int> = emptySet(),
    val sawFileCount: Boolean = false,
    val action: ActionState? = null,
    val voiceCmdDisable: Int? = null,
    /** 0x48 の項目 0x61（縦横撮影）の値。0x30 = 縦撮り / 0x31 = 横撮り、応答なしは null。 */
    val portraitShot: Int? = null,
    /** 0x48 の項目 0x02（グラス録画 1 本の長さ, 秒）。応答なしは null。 */
    val recordSec: Int? = null,
)

/** 0x55 応答: BT 版(3B) ISP 版(3B) HW(1B)。例 01 03 06 01 03 05 02 = BT 1.3.6 / ISP 1.3.5 / HW 2 */
internal data class VersionInfo(val btVersion: String, val ispVersion: String, val hwVersion: Int)

/** 0x64 応答: 先頭 4B 案件名 + 後半 4B 顧客名（NUL 終端の UTF-8） */
internal data class ProjectInfo(val project: String, val customer: String)

/** 0x45 応答 9B: [撮影, 録音, 録画, 音量+, 音量-, 頷き, 首振り, 再生, 装着]（実機: 録音=byte1・録画=byte2 で文書と逆） */
data class ActionState(
    val photo: Boolean,
    val video: Boolean,
    val audio: Boolean,
    val volumeUp: Boolean,
    val volumeDown: Boolean,
    val nod: Boolean,
    val shake: Boolean,
    val play: Boolean,
    val wear: Boolean,
) {
    companion object {
        fun parse(data: ByteArray): ActionState? {
            if (data.size < 9) return null
            fun on(i: Int) = data[i].toInt() != 0
            return ActionState(photo = on(0), video = on(2), audio = on(1), volumeUp = on(3), volumeDown = on(4), nod = on(5), shake = on(6), play = on(7), wear = on(8))
        }
    }
}

data class Capabilities(
    val series: DeviceSeries = DeviceSeries.UNKNOWN,
    val project: String = "",
    val customer: String = "",
    val btVersion: String = "",
    val ispVersion: String = "",
    val hwVersion: Int = 0,
    val hasCamera: Boolean = false,
    val hasVideo: Boolean = false,
    val hasAudioRecord: Boolean = false,
    val wifiMode: WifiTransportMode = WifiTransportMode.NONE,
    val hasLive: Boolean = false,
    val hasWakeWordOpus: Boolean = false,
    val hasWearDetect: Boolean = false,
    val hasImuGestures: Boolean = false,
    /** 縦撮り設定なら true（ライブの表示回転の初期値に使う）。不明は null。 */
    val isPortraitShot: Boolean? = null,
    /** グラス録画 1 本の長さ（秒）。不明は null。 */
    val recordSec: Int? = null,
)

internal fun parseVersion(data: ByteArray): VersionInfo? {
    if (data.size < 6) return null
    fun v(i: Int) = data[i].toInt() and 0xFF
    val hw = if (data.size >= 7) data[6].toInt() and 0xFF else 0
    return VersionInfo("${v(0)}.${v(1)}.${v(2)}", "${v(3)}.${v(4)}.${v(5)}", hw)
}

internal fun parseProject(data: ByteArray): ProjectInfo? {
    if (data.size < 8) return null
    fun field(from: Int) = String(data, from, 4, Charsets.UTF_8).trimEnd('\u0000').trim()
    return ProjectInfo(field(0), field(4))
}

/**
 * §2.2–2.3 の能力判定。
 * 0x66(LIVE_SUPPORT) は G5 でも無応答なので使わない。
 */
internal fun buildCapabilities(probe: CapabilitiesProbe): Capabilities {
    val project = probe.project?.project.orEmpty()
    val series = when {
        project.isBlank() -> DeviceSeries.UNKNOWN
        project.uppercase().startsWith("SK") -> DeviceSeries.SK
        // §9: 案件名が "T" で始まる機種だけ AP。途中に T を含む S 系（"ST" 等）を巻き込まない
        project.uppercase().startsWith("T") -> DeviceSeries.T
        else -> DeviceSeries.S
    }
    val isp = probe.version?.ispVersion.orEmpty()
    val hasCamera = (isp.isNotEmpty() && isp != "0.0.0") || probe.sawFileCount
    val wifiMode = if (!hasCamera) WifiTransportMode.NONE else when (series) {
        DeviceSeries.T -> WifiTransportMode.AP
        else -> WifiTransportMode.P2P
    }
    // 0x48 に応答があれば item 0x02（録画 60 秒）で判定。応答が無い機種は hasCamera に従い既定 true
    val hasVideo = hasCamera && (probe.switchIds.isEmpty() || 0x02 in probe.switchIds)
    val hasAudioRecord = probe.action != null
    return Capabilities(
        series = series,
        project = project,
        customer = probe.project?.customer.orEmpty(),
        btVersion = probe.version?.btVersion.orEmpty(),
        ispVersion = isp,
        hwVersion = probe.version?.hwVersion ?: 0,
        hasCamera = hasCamera,
        hasVideo = hasVideo,
        hasAudioRecord = hasAudioRecord,
        wifiMode = wifiMode,
        hasLive = hasCamera && wifiMode != WifiTransportMode.NONE,
        hasWakeWordOpus = probe.voiceCmdDisable?.let { it and 0x02 == 0 } == true,
        hasWearDetect = probe.action != null,
        hasImuGestures = probe.action != null,
        isPortraitShot = when (probe.portraitShot) {
            0x30 -> true
            0x31 -> false
            else -> null
        },
        recordSec = probe.recordSec,
    )
}

/**
 * 0x48 スイッチ状態の応答（SPEC §7）。実機は項目ごとに別 CMD のフレームを連続で返すため、
 * 届いたフレームから項目 id と縦横撮影（項目 0x61）を集める。応答として受けるだけで送信はしない。
 */
internal class SwitchCollector {
    private val ids = linkedSetOf<Int>()
    var portraitShot: Int? = null
        private set
    var recordSec: Int? = null
        private set

    fun accept(frame: Frame) {
        val cmd = frame.cmd
        if (cmd !in SWITCH_ITEM_CMDS) return
        ids += cmd
        if (cmd == SWITCH_PORTRAIT) portraitShot = frame.data.firstOrNull()?.toInt()?.and(0xFF) ?: portraitShot
        if (cmd == SWITCH_RECORD_LENGTH && frame.data.size >= 2) {
            recordSec = ((frame.data[0].toInt() and 0xFF) shl 8) or (frame.data[1].toInt() and 0xFF)
        }
    }

    fun ids(): Set<Int> = ids

    private companion object {
        /** 0x48 の応答として届く項目 CMD（送信しない。0x06〜0x11 は SPEC §7 の推定）。 */
        val SWITCH_ITEM_CMDS = setOf(0x01, 0x02, 0x04, 0x06, 0x07, 0x08, 0x09, 0x10, 0x11, 0x61)
        const val SWITCH_PORTRAIT = 0x61
        const val SWITCH_RECORD_LENGTH = 0x02
    }
}
