package dev.dpvr.g5.stream

import dev.dpvr.g5.core.StreamProfile
import dev.dpvr.g5.core.StreamProtocol

/**
 * 保存済みの配信先プロファイル（core/SettingsRepository の [StreamProfile]）から
 * 実際に接続する URL を組み立てる。URL とキーの分解は配信先ごとに揺れるため、
 * URL に完全な配信先を書いた場合はキーを空にしておけばそのまま使われる。
 */
fun StreamProfile.endpoint(): String = when (protocol) {
    // RTMP(S): rtmp://host/app + "/" + ストリームキー
    StreamProtocol.RTMP -> if (key.isBlank()) url.trimEnd('/') else url.trimEnd('/') + "/" + key.trimStart('/')
    // RTSP(S) PUSH: 基本は URL そのもの。キーがあればパスの末尾に足す
    StreamProtocol.RTSP -> if (key.isBlank()) url.trimEnd('/') else url.trimEnd('/') + "/" + key.trimStart('/')
    // SRT: srt://host:port?streamid=<キー>
    StreamProtocol.SRT -> if (key.isBlank()) url.trimEnd('&') else {
        val base = url.trimEnd('&')
        base + (if (base.contains('?')) "&" else "?") + "streamid=" + key
    }
}
