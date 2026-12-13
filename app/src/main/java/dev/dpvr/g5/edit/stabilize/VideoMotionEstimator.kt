package dev.dpvr.g5.edit.stabilize

import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import dev.dpvr.g5.edit.VideoEditRequest
import java.io.File
import java.nio.ByteBuffer
import kotlin.math.max

/**
 * Pass 1: 動画のモーション抽出（設計 §4.3 の Pass 1 全体）。
 *
 * - `MediaExtractor` + `MediaCodec` で YUV420 を Surface 無しでデコードし、Y プレーンだけを
 *   [DECIMATION]×[DECIMATION] 間引きして `w/8 × h/8`（G5 `1508×2016` なら 188×252）の解析画像にする。
 * - 隣接フレームを [RigidRansac.estimateMotion]（Shi-Tomasi + LK + RANSAC）で剛体推定し、
 *   [TrajectorySmoother] で平滑化して [StabilizationTrack] を返す。
 * - 設計 §4.3.2 の推奨どおり **トリム範囲 `[trimStartUs, trimEndUs]` のみ**を解析し、
 *   ptsUs は `pts - trimStartUs` をキーにする（Pass 2 の Effect 時刻と一致させる）。
 * - 解析解像度と本編解像度は違うため、並進は解析 px から本編 px へ尺度変換してから平滑化する。
 *
 * 例外・暗転・特徴点 0 件は [RigidRansac] 側で `(0,0,0)` にフォールバックする（例外は投げない）。
 */
object VideoMotionEstimator {

    /** Y プレーンの間引き率（設計 §4.3: 8×8）。 */
    const val DECIMATION = 8

    private const val TIMEOUT_US = 10_000L

    /** 入力 EOS 後、出力が来ないままこの回数空振りしたら打ち切る。 */
    private const val MAX_EOS_SPINS = 200

    /** 解析結果。 */
    data class Analysis(
        /** 表示向きの解像度 [px]（`StabilizeNdcMatrix` の入力サイズ・16px 整列の基準）。 */
        val width: Int,
        val height: Int,
        /** 解析に使ったフレーム数（= [StabilizationTrack.frameTransforms] の数）。 */
        val frameCount: Int,
        val track: StabilizationTrack,
    )

    /** 回転メタデータ適用後の表示サイズ（90°/270° で縦横が入れ替わる）。0 は不明として 0 のまま返す。 */
    fun displaySize(width: Int, height: Int, rotationDegrees: Int): Pair<Int, Int> {
        if (width <= 0 || height <= 0) return 0 to 0
        return if (VideoEditRequest.normalizeRotation(rotationDegrees) % 180 == 90) {
            height to width
        } else {
            width to height
        }
    }

    /**
     * 符号化向きの並進 [dxPx],[dyPx] を、時計回り [rotationDegrees] 回転後の表示向きへ変換する。
     *
     * 画像座標（Y 下向き）で `R_cw(θ)`: 90° → `(-dy, dx)`、180° → `(-dx, -dy)`、270° → `(dy, -dx)`。
     */
    fun rotateMotionToDisplay(dxPx: Float, dyPx: Float, rotationDegrees: Int): Pair<Float, Float> =
        when (VideoEditRequest.normalizeRotation(rotationDegrees)) {
            90 -> -dyPx to dxPx
            180 -> -dxPx to -dyPx
            270 -> dyPx to -dxPx
            else -> dxPx to dyPx
        }

    /** `w × h` から解析画像サイズ（`/ 8`、最低 3px）。3px 未満だと [OpticalFlowLk] の窓が収まらない。 */
    fun analysisSize(width: Int, height: Int): Pair<Int, Int> =
        max(3, width / DECIMATION) to max(3, height / DECIMATION)

    /**
     * 隣接フレームの PTS キーを単調非減少に丸める（P0-09）。
     * B フレームや不整 MP4 で PTS が逆行しても [StabilizeNdcMatrix] の `require(sorted)` を破らない。
     */
    fun monotonicKey(candidateUs: Long, lastUs: Long?): Long =
        if (lastUs == null) candidateUs else maxOf(candidateUs, lastUs)

    /**
     * Y プレーン [src]（`rowStride`/`pixelStride` 付き）を [DECIMATION] 間引きで [out] へ入れる。
     *
     * [src] の現在位置（`position()`）を先頭として読む（`cropRect` 付き Image では位置が進んでいる）。
     * [out] は [analysisSize] の長さ。サンプル位置がバッファ外なら false（呼び出し側は前フレームを使い回す）。
     */
    fun downscaleY(
        src: ByteBuffer,
        rowStride: Int,
        pixelStride: Int,
        width: Int,
        height: Int,
        out: FloatArray,
        cropLeft: Int = 0,
        cropTop: Int = 0,
    ): Boolean {
        if (width <= 0 || height <= 0 || rowStride <= 0 || pixelStride <= 0 || cropLeft < 0 || cropTop < 0) return false
        val (aw, ah) = analysisSize(width, height)
        if (out.size < aw * ah) return false
        // Image.cropRect の left/top オフセットを加算して有効領域から読む
        val base = src.position().toLong() + cropTop.toLong() * rowStride + cropLeft.toLong() * pixelStride
        val offset = DECIMATION / 2
        val limit = src.limit()
        var o = 0
        for (ay in 0 until ah) {
            val sy = (ay * DECIMATION + offset).coerceAtMost(height - 1)
            val row = sy.toLong() * rowStride
            for (ax in 0 until aw) {
                val sx = (ax * DECIMATION + offset).coerceAtMost(width - 1)
                val index = base + row + sx.toLong() * pixelStride
                if (index < 0L || index >= limit) return false
                out[o++] = (src.get(index.toInt()).toInt() and 0xFF).toFloat()
            }
        }
        return true
    }

    /**
     * [file] の `[trimStartUs, trimEndUs]` を解析して補正トラックを作る。
     *
     * @param onProgress 0..1（解析対象区間の消費割合）
     * @param shouldContinue false を返すと [java.util.concurrent.CancellationException] で中断
     */
    fun analyze(
        file: File,
        trimStartUs: Long,
        trimEndUs: Long,
        preset: TrajectorySmoother.Preset,
        onProgress: (Float) -> Unit = {},
        shouldContinue: () -> Boolean = { true },
    ): Analysis {
        val startUs = trimStartUs.coerceAtLeast(0L)
        val endUs = if (trimEndUs > startUs) trimEndUs else Long.MAX_VALUE
        val span = if (endUs == Long.MAX_VALUE) 0L else endUs - startUs

        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(file.absolutePath)
            var trackIndex = -1
            var format: MediaFormat? = null
            var trackMime: String? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/")) {
                    trackIndex = i
                    format = f
                    trackMime = mime
                    break
                }
            }
            val trackFormat = requireNotNull(format) { "no video track: ${file.name}" }
            extractor.selectTrack(trackIndex)
            val trackW = trackFormat.intOr(MediaFormat.KEY_WIDTH, 0)
            val trackH = trackFormat.intOr(MediaFormat.KEY_HEIGHT, 0)
            if (trackW <= 0 || trackH <= 0) {
                throw IllegalStateException("invalid video size: ${trackW}x$trackH (${file.name})")
            }
            // 回転メタデータ（"rotation-degrees"）があれば、解析は符号化向き・補正は表示向きで行う。
            val rotation = trackFormat.intOr("rotation-degrees", 0)
            if (startUs > 0L) extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

            val decoder = MediaCodec.createDecoderByType(requireNotNull(trackMime))
            codec = decoder
            // YUV プレーンを読むため COLOR_FormatYUV420Flexible を要求する（受け付けない端末は元フォーマットで再試行）。
            val flexible = runCatching {
                MediaFormat(trackFormat).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
                }
            }.getOrNull()
            val configured = flexible != null && runCatching { decoder.configure(flexible, null, null, 0) }.isSuccess
            if (!configured) decoder.configure(trackFormat, null, null, 0)
            decoder.start()

            val motions = ArrayList<RigidRansac.FrameMotion>()
            val pts = ArrayList<Long>()
            var prev: FloatArray? = null
            var scratch: FloatArray? = null
            var analysisW = 0
            var analysisH = 0
            var decodedW = trackW
            var decodedH = trackH
            var outFormat: MediaFormat = format

            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var eosSpins = 0

            while (!outputDone) {
                if (!shouldContinue()) throw java.util.concurrent.CancellationException("video analysis cancelled")
                if (!inputDone) {
                    val inIndex = decoder.dequeueInputBuffer(TIMEOUT_US)
                    if (inIndex >= 0) {
                        val input = decoder.getInputBuffer(inIndex)
                        val samplePts = extractor.sampleTime
                        if (input == null || samplePts < 0L || samplePts > endUs) {
                            decoder.queueInputBuffer(
                                inIndex, 0, 0, samplePts.coerceAtLeast(0L),
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                            )
                            inputDone = true
                        } else {
                            val size = extractor.readSampleData(input, 0)
                            if (size < 0) {
                                decoder.queueInputBuffer(inIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                decoder.queueInputBuffer(inIndex, 0, size, samplePts, 0)
                                extractor.advance()
                            }
                        }
                    }
                }

                val outIndex = decoder.dequeueOutputBuffer(info, TIMEOUT_US)
                when {
                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        outFormat = decoder.outputFormat
                        decodedW = outFormat.intOr(MediaFormat.KEY_WIDTH, decodedW)
                        decodedH = outFormat.intOr(MediaFormat.KEY_HEIGHT, decodedH)
                        val (aw, ah) = analysisSize(decodedW, decodedH)
                        analysisW = aw
                        analysisH = ah
                        prev = null
                        scratch = null
                    }

                    outIndex >= 0 -> {
                        eosSpins = 0
                        val samplePts = info.presentationTimeUs
                        val wanted = info.size > 0 && samplePts >= startUs && samplePts <= endUs
                        if (wanted) {
                            // 解析サイズは実際に読むプレーンの大きさ（cropRect 適用後）から決める。
                            val image: Image? = runCatching { decoder.getOutputImage(outIndex) }.getOrNull()
                            var planeW = decodedW
                            var planeH = decodedH
                            var gray: FloatArray? = null
                            val read = if (image != null) {
                                try {
                                    val plane = image.planes[0]
                                    val crop = image.cropRect
                                    var cropLeft = 0
                                    var cropTop = 0
                                    if (crop.width() > 0 && crop.height() > 0) {
                                        planeW = crop.width()
                                        planeH = crop.height()
                                        cropLeft = crop.left.coerceAtLeast(0)
                                        cropTop = crop.top.coerceAtLeast(0)
                                    }
                                    val (aw, ah) = analysisSize(planeW, planeH)
                                    analysisW = aw
                                    analysisH = ah
                                    val need = aw * ah
                                    var buf = scratch
                                    if (buf == null || buf.size < need) buf = FloatArray(need)
                                    gray = buf
                                    downscaleY(plane.buffer, plane.rowStride, plane.pixelStride, planeW, planeH, buf, cropLeft, cropTop)
                                } finally {
                                    image.close()
                                }
                            } else {
                                val buffer = decoder.getOutputBuffer(outIndex)
                                if (buffer == null) {
                                    false
                                } else {
                                    if (analysisW <= 0 || analysisH <= 0) {
                                        val (aw, ah) = analysisSize(decodedW, decodedH)
                                        analysisW = aw
                                        analysisH = ah
                                    }
                                    val need = analysisW * analysisH
                                    var buf = scratch
                                    if (buf == null || buf.size < need) buf = FloatArray(need)
                                    gray = buf
                                    val bufferFormat = runCatching { decoder.outputFormat }.getOrNull() ?: outFormat
                                    val rowStride = bufferFormat.intOr("stride", decodedW)
                                    downscaleY(buffer, rowStride, 1, decodedW, decodedH, buf)
                                }
                            }
                            decoder.releaseOutputBuffer(outIndex, false)
                            if (read && gray != null) {
                                val previous = prev
                                val need = analysisW * analysisH
                                val key = monotonicKey((samplePts - startUs).coerceAtLeast(0L), pts.lastOrNull())
                                // 前フレームが同サイズで使えるときだけ剛体推定する（解像度変更・先頭は 0 補正）。
                                if (previous != null && previous.size >= need) {
                                    val motion = RigidRansac.estimateMotion(previous, gray, analysisW, analysisH)
                                    // 解析 px → 本編 px（解析は /8 縮小なので尺度差は trackW / analysisW）
                                    val dxCoded = motion.dxPx * (trackW.toFloat() / analysisW)
                                    val dyCoded = motion.dyPx * (trackH.toFloat() / analysisH)
                                    val (dxDisplay, dyDisplay) = rotateMotionToDisplay(dxCoded, dyCoded, rotation)
                                    motions += RigidRansac.FrameMotion(
                                        dxPx = dxDisplay,
                                        dyPx = dyDisplay,
                                        dThetaRad = motion.dThetaRad,
                                        inlierCount = motion.inlierCount,
                                    )
                                } else {
                                    motions += RigidRansac.FrameMotion.ZERO
                                }
                                pts += key
                                // 1 枚前のバッファを次フレームの作業領域として回す（毎フレーム確保しない）。
                                scratch = prev
                                prev = gray
                                if (span > 0L) {
                                    onProgress(((key.toFloat() / span).coerceIn(0f, 1f)))
                                }
                            }
                        } else {
                            decoder.releaseOutputBuffer(outIndex, false)
                        }
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                    }

                    else -> {
                        if (inputDone) {
                            eosSpins++
                            if (eosSpins > MAX_EOS_SPINS) outputDone = true
                        }
                    }
                }
            }

            onProgress(1f)
            val (displayW, displayH) = displaySize(trackW, trackH, rotation)
            val track = TrajectorySmoother.buildTrack(
                motions = motions,
                ptsUs = LongArray(pts.size) { pts[it] },
                width = displayW,
                height = displayH,
                preset = preset,
            )
            return Analysis(width = displayW, height = displayH, frameCount = pts.size, track = track)
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }

    /** `MediaFormat` の隠しキー（`stride` 等の文字列）を安全に読む。 */
    private fun MediaFormat.intOr(key: String, default: Int): Int =
        if (containsKey(key)) runCatching { getInteger(key) }.getOrDefault(default) else default
}
