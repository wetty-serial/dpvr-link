package dev.dpvr.g5.edit

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 縮小画像（ARGB_8888）1 枚の統計（設計 §4.2.2）。
 * 輝度は `Y = 0.299R + 0.587G + 0.114B`（0..255）。
 */
data class PhotoAnalysis(
    val p2: Float,
    val p5: Float,
    val p50: Float,
    val p95: Float,
    val p98: Float,
    val avgR: Float,
    val avgG: Float,
    val avgB: Float,
    /** 3×3 ラプラシアン絶対値の中央値から求めたノイズ量（0..255 スケール）。 */
    val noiseSigma: Float,
)

/**
 * ヒストグラム・色平均・ノイズ推定（設計 §4.2.2）。Android 非依存の純 Kotlin。
 */
object PhotoAnalyzer {

    fun analyze(pixels: IntArray, width: Int, height: Int): PhotoAnalysis {
        require(width > 0 && height > 0) { "size must be positive: ${width}x$height" }
        require(pixels.size >= width * height) { "pixels.size=${pixels.size} < ${width * height}" }

        val n = width * height
        val hist = IntArray(256)
        var sumR = 0.0
        var sumG = 0.0
        var sumB = 0.0
        var count = 0

        for (i in 0 until n) {
            val argb = pixels[i]
            val r = (argb shr 16) and 0xFF
            val g = (argb shr 8) and 0xFF
            val b = argb and 0xFF
            val y = luma(r, g, b)
            hist[(y * 255f).roundToInt().coerceIn(0, 255)]++
            // 色かぶり推定は極端な暗部・白飛びを除外（Gray World クリップ版）
            if (y in 20f / 255f..235f / 255f) {
                sumR += r
                sumG += g
                sumB += b
                count++
            }
        }

        val avgR: Float
        val avgG: Float
        val avgB: Float
        if (count > 0) {
            avgR = (sumR / count).toFloat()
            avgG = (sumG / count).toFloat()
            avgB = (sumB / count).toFloat()
        } else {
            // 真っ黒／真っ白しか無い画像は色情報なしとして中立値
            avgR = 128f
            avgG = 128f
            avgB = 128f
        }

        return PhotoAnalysis(
            p2 = percentile(hist, n, 2f),
            p5 = percentile(hist, n, 5f),
            p50 = percentile(hist, n, 50f),
            p95 = percentile(hist, n, 95f),
            p98 = percentile(hist, n, 98f),
            avgR = avgR,
            avgG = avgG,
            avgB = avgB,
            noiseSigma = noiseSigma(pixels, width, height),
        )
    }

    private fun luma(r: Int, g: Int, b: Int): Float =
        (0.299f * r + 0.587f * g + 0.114f * b) / 255f

    /** 累積ヒストグラムから [pct] パーセンタイル（0..255）を返す。 */
    private fun percentile(hist: IntArray, n: Int, pct: Float): Float {
        if (n <= 0) return 0f
        val target = pct / 100f * (n - 1)
        var cum = 0L
        for (i in 0..255) {
            cum += hist[i]
            if (cum > target) return i.toFloat()
        }
        return 255f
    }

    /**
     * Immerkaer 簡易推定: 3×3 ラプラシアン絶対値の中央値 × 0.85。
     * 画素ごとの配列を確保せず 0..1020 のヒストグラムで中央値を求める。
     */
    private fun noiseSigma(pixels: IntArray, width: Int, height: Int): Float {
        if (width < 3 || height < 3) return 0f
        val lapHist = IntArray(4 * 255 + 1)
        var samples = 0
        for (y in 1 until height - 1) {
            val row = y * width
            val up = row - width
            val down = row + width
            for (x in 1 until width - 1) {
                val c = lumaAt(pixels, row + x)
                val lap = abs(4f * c - lumaAt(pixels, up + x) - lumaAt(pixels, down + x) -
                    lumaAt(pixels, row + x - 1) - lumaAt(pixels, row + x + 1))
                lapHist[(lap * 255f).roundToInt().coerceIn(0, 1020)]++
                samples++
            }
        }
        if (samples == 0) return 0f
        val target = samples / 2
        var cum = 0
        var median = 0
        for (i in lapHist.indices) {
            cum += lapHist[i]
            if (cum > target) {
                median = i
                break
            }
        }
        return median * 0.85f
    }

    private fun lumaAt(pixels: IntArray, index: Int): Float {
        val argb = pixels[index]
        return luma((argb shr 16) and 0xFF, (argb shr 8) and 0xFF, argb and 0xFF)
    }
}
