package dev.dpvr.g5.edit

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * AGSL シェーダ（設計 §4.2.4）と同一の式を IntArray 上で実行する純 Kotlin 参照実装（設計 §4.2.5）。
 *
 * 用途:
 *  1. JVM 単体テストで実画像に適用し、画質改善を数値検証する
 *  2. GPU 書出（HardwareRenderer）が例外になったときの安全なフォールバック
 *
 * 処理順序はシェーダと同じ:
 *   ① YCbCr 5×5 エッジ保持バイラテラル（denoise > 0 のみ）
 *   ② WB・露出・シャドウ/ハイライト・S 字コントラスト・彩度・フィルタ
 *   ③ 閾値付き USM 3×3（sharpness > 0 のみ）
 *
 * メモリ: 全画素分の Float 平面（3000×4000 で 1 面 48MB）を確保せず、[STRIP_ROWS] 行ずつの
 * 水平ストリップで処理する（P0-07）。参照する上下 2px はストリップに含めて先に読む。
 *
 * 幾何変換（回転・反転・水平補正・切抜）はここでは行わない。書出側の Matrix が担当する。
 */
object CpuPhotoProcessor {

    private const val WB_TEMP = 0.25f      // 色温度 ±1 の R/B ゲイン
    private const val WB_TINT = 0.12f      // 色かぶり ±1 の R/B ゲイン
    private const val WB_GREEN = 0.22f     // マゼンタ側補正の G 減衰
    private const val SHADOW_GAIN = 0.35f
    private const val HIGHLIGHT_GAIN = 0.35f
    private const val CONTRAST_CURVE = 2.6f
    private const val CONTRAST_MAX = 0.95f
    private const val USM_THRESHOLD = 0.03f
    private const val USM_GAIN = 1.5f
    private const val DENOISE_SPATIAL_SIGMA = 1.5f

    private val SPATIAL_TABLE = spatialTable()

    /** 1 回に処理する出力行数。ピークメモリを 1/3 以下に抑える。 */
    internal const val STRIP_ROWS = 256

    /** 色調系のパラメータがすべて初期値なら何もしない。 */
    fun hasEffect(params: PhotoEditParams): Boolean =
        params.brightness != 0f || params.contrast != 0f || params.saturation != 0f ||
            params.temperature != 0f || params.tint != 0f || params.shadows != 0f ||
            params.highlights != 0f || params.sharpness > 0f || params.denoise > 0f ||
            params.filter != FilterPreset.NONE

    /**
     * [pixels]（ARGB_8888, row-major, 長さ [width]*[height]）に色調処理を適用して返す。
     * 効果が無いときは同じ配列をそのまま返す。
     */
    fun process(pixels: IntArray, width: Int, height: Int, params: PhotoEditParams): IntArray {
        require(width > 0 && height > 0) { "size must be positive: ${width}x$height" }
        require(pixels.size >= width * height) { "pixels.size=${pixels.size} < ${width * height}" }
        if (!hasEffect(params)) return pixels

        val denoise = params.denoise > 0f
        val strength = params.denoise.coerceIn(0f, 1f)
        val sharpness = if (params.sharpness > 0f) params.sharpness.coerceIn(0f, 1f) else 0f
        val tone = Tone(params)

        // ストリップ作業領域（最大行数で 1 回だけ確保して再利用する）
        val maxOrigRows = STRIP_ROWS + 6
        val maxOutRows = STRIP_ROWS + 2
        val yPlane = FloatArray(if (denoise) maxOrigRows * width else 0)
        val cbPlane = FloatArray(if (denoise) maxOrigRows * width else 0)
        val crPlane = FloatArray(if (denoise) maxOrigRows * width else 0)
        val r = FloatArray(maxOutRows * width)
        val g = FloatArray(maxOutRows * width)
        val b = FloatArray(maxOutRows * width)
        val spatial = SPATIAL_TABLE
        val rangeY = if (denoise) rangeTable(0.04f + 0.08f * strength) else FloatArray(0)
        val rangeC = if (denoise) rangeTable(0.12f + 0.20f * strength) else FloatArray(0)

        val out = IntArray(width * height)
        var y0 = 0
        while (y0 < height) {
            val y1 = minOf(y0 + STRIP_ROWS, height)
            applyStrip(
                pixels = pixels,
                out = out,
                width = width,
                height = height,
                y0 = y0,
                y1 = y1,
                denoise = denoise,
                denoiseStrength = strength,
                sharpness = sharpness,
                tone = tone,
                r = r,
                g = g,
                b = b,
                yPlane = yPlane,
                cbPlane = cbPlane,
                crPlane = crPlane,
                spatial = spatial,
                rangeY = rangeY,
                rangeC = rangeC,
            )
            y0 = y1
        }
        return out
    }

    // ------------------------------------------------------------------ strip

    private fun applyStrip(
        pixels: IntArray,
        out: IntArray,
        width: Int,
        height: Int,
        y0: Int,
        y1: Int,
        denoise: Boolean,
        denoiseStrength: Float,
        sharpness: Float,
        tone: Tone,
        r: FloatArray,
        g: FloatArray,
        b: FloatArray,
        yPlane: FloatArray,
        cbPlane: FloatArray,
        crPlane: FloatArray,
        spatial: FloatArray,
        rangeY: FloatArray,
        rangeC: FloatArray,
    ) {
        // 出力行 y0..y1-1 の USM は tone 行 y0-1..y1 を参照する
        val d0 = maxOf(0, y0 - 1)
        val d1 = minOf(height - 1, y1)
        val halo = if (denoise) 2 else 0
        val a0 = maxOf(0, d0 - halo)
        val a1 = minOf(height - 1, d1 + halo)
        val outRows = d1 - d0 + 1

        if (denoise) {
            // ① 原画から YCbCr 平面を作る（デノイズは原画の近傍だけを読む）
            val origRows = a1 - a0 + 1
            for (row in 0 until origRows) {
                val src = (a0 + row) * width
                val dst = row * width
                for (x in 0 until width) {
                    val argb = pixels[src + x]
                    val rv = ((argb shr 16) and 0xFF) / 255f
                    val gv = ((argb shr 8) and 0xFF) / 255f
                    val bv = (argb and 0xFF) / 255f
                    val y = 0.299f * rv + 0.587f * gv + 0.114f * bv
                    val i = dst + x
                    yPlane[i] = y
                    cbPlane[i] = (bv - y) * 0.5643f
                    crPlane[i] = (rv - y) * 0.7133f
                }
            }
            // ① YCbCr 5×5 バイラテラル → RGB で作業配列へ
            for (yd in d0..d1) {
                val orow = yd - a0
                val centerRow = orow * width
                val outRow = (yd - d0) * width
                for (x in 0 until width) {
                    val ci = centerRow + x
                    val yc = yPlane[ci]
                    val cbc = cbPlane[ci]
                    val crc = crPlane[ci]
                    var sumY = 0f
                    var wsumY = 0f
                    var sumCb = 0f
                    var sumCr = 0f
                    var wsumC = 0f
                    for (dy in -2..2) {
                        val sy = (yd + dy).coerceIn(0, height - 1)
                        val base = (sy - a0) * width
                        val srow = (dy + 2) * 5 + 2
                        for (dx in -2..2) {
                            val j = base + (x + dx).coerceIn(0, width - 1)
                            val ny = yPlane[j]
                            val lut = ((abs(ny - yc) * 255f).toInt()).coerceIn(0, 255)
                            val ws = spatial[srow + dx]
                            val wy = ws * rangeY[lut]
                            val wc = ws * rangeC[lut]
                            sumY += ny * wy
                            wsumY += wy
                            sumCb += cbPlane[j] * wc
                            sumCr += crPlane[j] * wc
                            wsumC += wc
                        }
                    }
                    val y2 = yc + (sumY / wsumY - yc) * denoiseStrength
                    val cb2 = cbc + (sumCb / wsumC - cbc) * denoiseStrength
                    val cr2 = crc + (sumCr / wsumC - crc) * denoiseStrength
                    val i = outRow + x
                    r[i] = y2 + 1.402f * cr2
                    g[i] = y2 - 0.344136f * cb2 - 0.714136f * cr2
                    b[i] = y2 + 1.772f * cb2
                }
            }
        } else {
            // デノイズ無しは tone 行だけをそのまま RGB 平面へ
            for (row in 0 until outRows) {
                val src = (d0 + row) * width
                val dst = row * width
                for (x in 0 until width) {
                    val argb = pixels[src + x]
                    val i = dst + x
                    r[i] = ((argb shr 16) and 0xFF) / 255f
                    g[i] = ((argb shr 8) and 0xFF) / 255f
                    b[i] = (argb and 0xFF) / 255f
                }
            }
        }

        // ② WB・露出・トーン・彩度・フィルタ（点演算）
        for (i in 0 until outRows * width) {
            tone.apply(r, g, b, i)
        }

        // ③ USM（閾値付き 3×3）またはそのまま 8bit へ
        if (sharpness > 0f) {
            val amount = sharpness * USM_GAIN
            for (y in y0 until y1) {
                val row = y * width
                val orow = y - d0
                for (x in 0 until width) {
                    val i = row + x
                    val o = orow * width + x
                    out[i] = 0xFF000000.toInt() or
                        (to8(sharpenChannel(r, width, outRows, x, orow, o, amount)) shl 16) or
                        (to8(sharpenChannel(g, width, outRows, x, orow, o, amount)) shl 8) or
                        to8(sharpenChannel(b, width, outRows, x, orow, o, amount))
                }
            }
        } else {
            for (y in y0 until y1) {
                val row = y * width
                val orow = y - d0
                for (x in 0 until width) {
                    val i = row + x
                    val o = orow * width + x
                    out[i] = 0xFF000000.toInt() or (to8(r[o]) shl 16) or (to8(g[o]) shl 8) or to8(b[o])
                }
            }
        }
    }

    // --------------------------------------------------------------- ② tone/filter

    /** ② の点演算係数（[PhotoEditParams] から 1 回だけ計算する）。 */
    private class Tone(p: PhotoEditParams) {
        private val temp = p.temperature.coerceIn(-1f, 1f)
        private val tint = p.tint.coerceIn(-1f, 1f)
        private val rGain = 1f + WB_TEMP * temp + WB_TINT * tint
        private val gGain = 1f - WB_GREEN * tint
        private val bGain = 1f - WB_TEMP * temp + WB_TINT * tint
        private val exposure = 2f.pow(p.brightness.coerceIn(-1f, 1f) * 0.35f)
        private val shadows = p.shadows.coerceIn(-1f, 1f)
        private val highlights = p.highlights.coerceIn(-1f, 1f)
        private val contrast = p.contrast.coerceIn(-1f, 1f)
        private val saturation = (1f + p.saturation.coerceIn(-1f, 1f)).coerceIn(0f, 1.8f)
        private val filterStrength = p.filterStrength.coerceIn(0f, 1f)
        private val applyFilterActive = p.filter != FilterPreset.NONE && filterStrength > 0f
        private val filterRGain: Float
        private val filterGGain: Float
        private val filterBGain: Float
        private val filterSat: Float
        private val filterAmt: Float

        init {
            val spec = filterSpec(p.filter)
            filterRGain = 1f + (spec.rGain - 1f) * filterStrength
            filterGGain = 1f + (spec.gGain - 1f) * filterStrength
            filterBGain = 1f + (spec.bGain - 1f) * filterStrength
            filterSat = 1f + (spec.saturation - 1f) * filterStrength
            filterAmt = (spec.contrast * filterStrength).coerceAtMost(0.9f)
        }

        fun apply(r: FloatArray, g: FloatArray, b: FloatArray, i: Int) {
            var rv = r[i] * rGain * exposure
            var gv = g[i] * gGain * exposure
            var bv = b[i] * bGain * exposure

            val lum = (0.299f * rv + 0.587f * gv + 0.114f * bv).coerceIn(0f, 1f)
            var tone = lum +
                shadows * (1f - lum) * (1f - lum) * SHADOW_GAIN +
                highlights * lum * lum * HIGHLIGHT_GAIN
            tone = tone.coerceIn(0f, 1f)
            if (contrast >= 0f) {
                val amount = (contrast * CONTRAST_CURVE).coerceAtMost(CONTRAST_MAX)
                tone += (smoothStep(tone) - tone) * amount
            } else {
                tone += (0.5f - tone) * (-contrast).coerceAtMost(0.9f)
            }
            val scale = if (lum > 1e-4f) tone / lum else 1f
            rv *= scale
            gv *= scale
            bv *= scale

            // 彩度（輝度を保ったまま）
            rv = tone + (rv - tone) * saturation
            gv = tone + (gv - tone) * saturation
            bv = tone + (bv - tone) * saturation

            if (applyFilterActive) {
                val flum = (0.299f * rv + 0.587f * gv + 0.114f * bv).coerceIn(0f, 1f)
                rv = applyFilterChannel(rv, filterRGain, flum)
                gv = applyFilterChannel(gv, filterGGain, flum)
                bv = applyFilterChannel(bv, filterBGain, flum)
            }

            r[i] = rv.coerceIn(0f, 1f)
            g[i] = gv.coerceIn(0f, 1f)
            b[i] = bv.coerceIn(0f, 1f)
        }

        private fun applyFilterChannel(v0: Float, gain: Float, lum: Float): Float {
            var v = lum + ((v0 * gain).coerceIn(0f, 1f) - lum) * filterSat
            if (filterAmt > 0f) v += (smoothStep(v.coerceIn(0f, 1f)) - v) * filterAmt
            return v.coerceIn(0f, 1f)
        }
    }

    private class FilterSpec(
        val saturation: Float,
        val contrast: Float,
        val rGain: Float = 1f,
        val gGain: Float = 1f,
        val bGain: Float = 1f,
    )

    private fun filterSpec(filter: FilterPreset): FilterSpec = when (filter) {
        FilterPreset.NONE -> FilterSpec(1f, 0f)
        FilterPreset.VIVID -> FilterSpec(1.30f, 0.25f, 1.01f, 1f, 1f)
        FilterPreset.NATURAL -> FilterSpec(1.08f, 0.08f)
        FilterPreset.WARM -> FilterSpec(1.05f, 0.04f, 1.08f, 1f, 0.93f)
        FilterPreset.COOL -> FilterSpec(1.02f, 0.04f, 0.94f, 1f, 1.08f)
        FilterPreset.CINEMA -> FilterSpec(0.90f, 0.22f, 1.04f, 1f, 1.03f)
        FilterPreset.MONO -> FilterSpec(0f, 0.06f)
        FilterPreset.HIGH_CONTRAST -> FilterSpec(1.10f, 0.40f)
    }

    // -------------------------------------------------------------------- ③ USM

    /** ストリップ内の 3×3 平均との差でシャープ化する（端は同一行・同一列を複製）。 */
    private fun sharpenChannel(
        c: FloatArray,
        width: Int,
        rows: Int,
        x: Int,
        y: Int,
        center: Int,
        amount: Float,
    ): Float {
        var sum = 0f
        for (dy in -1..1) {
            val yy = (y + dy).coerceIn(0, rows - 1)
            for (dx in -1..1) {
                val xx = (x + dx).coerceIn(0, width - 1)
                sum += c[yy * width + xx]
            }
        }
        val blur = sum / 9f
        val v = c[center]
        val diff = v - blur
        val sharpened = if (abs(diff) > USM_THRESHOLD) v + diff * amount else v
        return sharpened.coerceIn(0f, 1f)
    }

    // ------------------------------------------------------------------ helpers

    /** 5×5 空間重み（σs = 1.5）。 */
    private fun spatialTable(): FloatArray {
        val spatial = FloatArray(25)
        for (dy in -2..2) {
            for (dx in -2..2) {
                val d2 = (dx * dx + dy * dy).toFloat()
                spatial[(dy + 2) * 5 + (dx + 2)] =
                    exp(-d2 / (2f * DENOISE_SPATIAL_SIGMA * DENOISE_SPATIAL_SIGMA))
            }
        }
        return spatial
    }

    private fun rangeTable(sigma: Float): FloatArray {
        val inv = 1f / (2f * sigma * sigma)
        return FloatArray(256) { i ->
            val d = i / 255f
            exp(-d * d * inv)
        }
    }

    private fun to8(v: Float): Int = (v.coerceIn(0f, 1f) * 255f).roundToInt()

    private fun smoothStep(x: Float): Float = x * x * (3f - 2f * x)
}
