package dev.dpvr.g5.stream

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * 録画の開始判定と pts の原点合わせ。最初のキーフレームまで映像は捨て、その pts を 0 にする。
 * 音声は映像開始（＝原点決定）より前のフレームを捨てる。
 *
 * 映像と音声は別々の RTP クロック（とも先頭パケットが 0）なので、そのまま並べると
 * 「最初の映像パケット到着」と「最初の音声パケット到着」の差だけ音がずれる。
 * 到着時刻（`elapsedRealtimeNanos`）を記録しておき、その差で音声側を補正する。
 * MediaMuxer を挟まずに単体で試せる純粋な部分。
 */
class RecorderClock {
    private var originUs: Long? = null
    /** 各トラックの「到着時刻(µs) − pts(µs)」。途中から録り始めても pts を到着時刻の軸へ写せる。 */
    private var videoArrivalMapUs: Long? = null
    private var audioArrivalMapUs: Long? = null

    /** 映像が始まったか（この時点で muxer.start してよい）。 */
    val started: Boolean get() = originUs != null

    /**
     * 映像 AU（pts = [ptsUs]）が受信口に届いた時刻。最初の 1 回だけ覚える。
     * 鮮明化（トランスコーダ経由）でも遅延の無い受信口で呼ぶこと（実機 2026-12-13: 変換遅延分だけ音が先行していた）。
     */
    fun noteVideoArrival(arrivalNs: Long, ptsUs: Long = 0L) {
        if (videoArrivalMapUs == null) videoArrivalMapUs = arrivalNs / 1_000L - ptsUs
    }

    /** 音声 AU（pts = [ptsUs]）が届いた時刻。最初の 1 回だけ覚える。 */
    fun noteAudioArrival(arrivalNs: Long, ptsUs: Long = 0L) {
        if (audioArrivalMapUs == null) audioArrivalMapUs = arrivalNs / 1_000L - ptsUs
    }

    /** リベース後の映像 pts。キーフレームが来るまでは null（捨てる）。 */
    fun videoPts(ptsUs: Long, keyFrame: Boolean): Long? {
        val origin = originUs
        if (origin == null) {
            if (!keyFrame) return null
            originUs = ptsUs
            return 0L
        }
        return (ptsUs - origin).coerceAtLeast(0L)
    }

    /** リベース後の音声 pts。映像開始前と原点より前は null（捨てる）。 */
    fun audioPts(ptsUs: Long): Long? {
        val origin = originUs ?: return null
        return (ptsUs - origin + avOffsetUs()).takeIf { it >= 0 }
    }

    /**
     * 音声タイムラインと映像タイムラインの 0 の到着時刻差（µs）。
     * 到着時刻が片方でも未記録なら補正しない（0）。
     */
    fun avOffsetUs(): Long {
        val v = videoArrivalMapUs ?: return 0L
        val a = audioArrivalMapUs ?: return 0L
        return a - v
    }

    fun reset() {
        originUs = null
        videoArrivalMapUs = null
        audioArrivalMapUs = null
    }
}

/** 出力名。`filesDir/media/LIVE_yyyyMMdd_HHmmss.mp4` でギャラリーの動画として並ぶ。 */
fun liveFileName(timeMs: Long, zone: TimeZone = TimeZone.getDefault()): String =
    "LIVE_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).apply { timeZone = zone }.format(Date(timeMs)) + ".mp4"

/**
 * 1 秒以内に録り直しても前のファイルを上書きしない名前。
 * [exists] は File の存在確認（テストでは偽の判定を渡せる）。
 */
fun uniqueLiveFileName(
    timeMs: Long,
    zone: TimeZone = TimeZone.getDefault(),
    exists: (String) -> Boolean,
): String {
    val base = liveFileName(timeMs, zone)
    if (!exists(base)) return base
    val stem = base.removeSuffix(".mp4")
    var i = 1
    while (true) {
        val candidate = "$stem-$i.mp4"
        if (!exists(candidate)) return candidate
        i++
    }
}
