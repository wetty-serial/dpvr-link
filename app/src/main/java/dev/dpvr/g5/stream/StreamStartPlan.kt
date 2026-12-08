package dev.dpvr.g5.stream

/**
 * [LiveStreamer.start] の分岐（即時接続 / 遅延接続）だけを純粋関数にしたもの。
 *
 * 回転配信（`deferVideo = true`）では、実際に送る SPS/PPS は回転トランスコーダの出力
 * （回転後の解像度）でなければならない。G5 の未回転 SPS/PPS で先に接続すると、
 * 後から別解像度のフレームが流れて配信が破綻する。
 */
data class StreamStartPlan(
    /** 映像情報が揃っているか（SPS/PPS が両方ある）。 */
    val video: Boolean,
    /** SPS/PPS が来たら（または今すぐ）接続するか。遅延時は false。 */
    val immediate: Boolean,
    /** 音声を送るか（SDP に AAC トラックがあったか）。 */
    val audio: Boolean,
) {
    /** 接続待ちのまま、トランスコーダの SPS/PPS を待つ状態か。 */
    val deferred: Boolean get() = video && !immediate
}

/** [LiveStreamer.start] の引数から計画を立てる。 */
fun planStreamStart(
    deferVideo: Boolean,
    sps: ByteArray?,
    pps: ByteArray?,
    audioSampleRate: Int,
): StreamStartPlan {
    val video = sps != null && pps != null
    return StreamStartPlan(
        video = video,
        immediate = !deferVideo && video,
        audio = audioSampleRate > 0,
    )
}
