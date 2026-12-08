package dev.dpvr.g5.edit.stabilize

import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * 特徴点選択（6×8 格子 Shi-Tomasi）と 3 階層ピラミッド Lucas-Kanade（設計 §4.3.1-1, -2）。
 *
 * Android API 非依存の純 Kotlin。入力はグレイスケール [FloatArray]（`w * h`、値域 0..255）。
 * Pass 1 では Y プレーンを 8×8 間引きした `w ≈ 188, h ≈ 252` を渡す想定。
 */
object OpticalFlowLk {

    /** 格子分割（列）。 */
    const val GRID_COLS = 6

    /** 格子分割（行）。 */
    const val GRID_ROWS = 8

    /** セルあたりの最大特徴点数（6×8×2 = 最大 96 点）。 */
    const val MAX_FEATURES_PER_CELL = 2

    /** 画像端から特徴点を除外する割合。 */
    const val MARGIN_RATIO = 0.10f

    /** 構造テンソルの窓半径（3×3）。 */
    private const val TENSOR_RADIUS = 1

    /** Shi-Tomasi 最小固有値の絶対下限（暗転・平坦部を除外する）。 */
    const val MIN_LAMBDA = 1.0f

    /** ピラミッド段数。 */
    const val PYRAMID_LEVELS = 3

    /** LK 窓半径（7×7）。 */
    const val LK_WINDOW_RADIUS = 3

    /** 層あたりの最大反復回数。 */
    const val LK_MAX_ITERATIONS = 10

    /** 1 反復の更新量がこの値未満になったら収束とみなす [px]。 */
    const val LK_CONVERGENCE_PX = 0.05

    /** Forward-Backward チェックの許容誤差 [px]。 */
    const val FB_TOLERANCE_PX = 1.5f

    /** これ未満の辺はピラミッドを作らない。 */
    private const val MIN_PYRAMID_SIDE = 8

    /** 追跡元フレーム上の特徴点。 */
    data class Feature(val x: Float, val y: Float, val lambdaMin: Float)

    /** 対応点ペア（[px],[py] が前フレーム、[qx],[qy] が次フレーム）。 */
    data class Flow(val px: Float, val py: Float, val qx: Float, val qy: Float) {
        val dx: Float get() = qx - px
        val dy: Float get() = qy - py
    }

    /**
     * グレイスケール画像 [gray] から Shi-Tomasi 特徴点を最大
     * `GRID_COLS * GRID_ROWS * maxPerCell` 点抽出する（設計 §4.3.1-1）。
     *
     * 画像端 [MARGIN_RATIO] を除外した内側を 6×8 セルに分け、各セルで
     * 構造テンソル 3×3 窓の最小固有値 λmin が局所極大かつ [MIN_LAMBDA] 以上の点を
     * 固有値の大きい順に [maxPerCell] 点だけ採用する。暗転・平坦フレームでは空リストを返す。
     */
    fun selectFeatures(
        gray: FloatArray,
        width: Int,
        height: Int,
        maxPerCell: Int = MAX_FEATURES_PER_CELL,
    ): List<Feature> {
        require(width > 2 && height > 2) { "image too small: ${width}x$height" }
        require(gray.size >= width * height) { "gray size ${gray.size} < ${width * height}" }
        if (maxPerCell <= 0) return emptyList()

        val lambda = lambdaMinMap(gray, width, height)

        val marginX = (width * MARGIN_RATIO).toInt().coerceAtLeast(1)
        val marginY = (height * MARGIN_RATIO).toInt().coerceAtLeast(1)
        val x0 = marginX
        val x1 = width - marginX
        val y0 = marginY
        val y1 = height - marginY
        if (x1 - x0 < GRID_COLS * 2 || y1 - y0 < GRID_ROWS * 2) return emptyList()

        val result = ArrayList<Feature>(GRID_COLS * GRID_ROWS * maxPerCell)
        val cellW = (x1 - x0).toDouble() / GRID_COLS
        val cellH = (y1 - y0).toDouble() / GRID_ROWS

        for (row in 0 until GRID_ROWS) {
            val cy0 = (y0 + row * cellH).toInt()
            val cy1 = if (row == GRID_ROWS - 1) y1 else (y0 + (row + 1) * cellH).toInt()
            for (col in 0 until GRID_COLS) {
                val cx0 = (x0 + col * cellW).toInt()
                val cx1 = if (col == GRID_COLS - 1) x1 else (x0 + (col + 1) * cellW).toInt()

                // セル内の上位 maxPerCell 点を逐次選択（全点ソートを避ける）。
                val bestX = IntArray(maxPerCell) { -1 }
                val bestY = IntArray(maxPerCell) { -1 }
                val bestV = FloatArray(maxPerCell) { -1f }
                var found = 0

                for (y in cy0 until cy1) {
                    for (x in cx0 until cx1) {
                        val v = lambda[y * width + x]
                        if (v <= MIN_LAMBDA) continue
                        if (!isLocalMax(lambda, width, height, x, y, v)) continue
                        // 挿入ソート（降順、最大 maxPerCell 件だけ保持）
                        var k = (if (found < maxPerCell) found else maxPerCell - 1)
                        if (found < maxPerCell) found++
                        while (k > 0 && bestV[k - 1] < v) {
                            bestV[k] = bestV[k - 1]
                            bestX[k] = bestX[k - 1]
                            bestY[k] = bestY[k - 1]
                            k--
                        }
                        if (v > bestV[k]) {
                            bestV[k] = v
                            bestX[k] = x
                            bestY[k] = y
                        }
                    }
                }
                for (k in 0 until found) {
                    result += Feature(bestX[k].toFloat(), bestY[k].toFloat(), bestV[k])
                }
            }
        }
        return result
    }

    /**
     * [features] を [prev] から [next] へ 3 階層ピラミッド LK で追跡し、
     * Forward-Backward チェック（誤差 > [FB_TOLERANCE_PX] を棄却）を通過した対応点を返す。
     */
    fun track(
        prev: FloatArray,
        next: FloatArray,
        width: Int,
        height: Int,
        features: List<Feature>,
    ): List<Flow> {
        if (features.isEmpty()) return emptyList()
        require(prev.size >= width * height && next.size >= width * height)

        val prevPyr = buildPyramid(prev, width, height)
        val nextPyr = buildPyramid(next, width, height)

        val out = ArrayList<Flow>(features.size)
        for (f in features) {
            val d = trackPoint(prevPyr, nextPyr, f.x.toDouble(), f.y.toDouble())
            val qx = f.x + d[0].toFloat()
            val qy = f.y + d[1].toFloat()
            if (qx < 0f || qy < 0f || qx > width - 1f || qy > height - 1f) continue

            val back = trackPoint(nextPyr, prevPyr, qx.toDouble(), qy.toDouble())
            val err = hypot((qx + back[0].toFloat() - f.x).toDouble(), (qy + back[1].toFloat() - f.y).toDouble())
            if (err > FB_TOLERANCE_PX) continue

            out += Flow(f.x, f.y, qx, qy)
        }
        return out
    }

    // ---------------------------------------------------------------- internals

    private fun lambdaMinMap(gray: FloatArray, width: Int, height: Int): FloatArray {
        val gx = FloatArray(width * height)
        val gy = FloatArray(width * height)
        for (y in 0 until height) {
            val row = y * width
            for (x in 0 until width) {
                val xm = max(x - 1, 0)
                val xp = min(x + 1, width - 1)
                val ym = max(y - 1, 0)
                val yp = min(y + 1, height - 1)
                gx[row + x] = (gray[row + xp] - gray[row + xm]) / (xp - xm)
                gy[row + x] = (gray[yp * width + x] - gray[ym * width + x]) / (yp - ym)
            }
        }

        val lambda = FloatArray(width * height)
        for (y in 1 until height - 1) {
            for (x in 1 until width - 1) {
                var sxx = 0f
                var syy = 0f
                var sxy = 0f
                for (dy in -TENSOR_RADIUS..TENSOR_RADIUS) {
                    for (dx in -TENSOR_RADIUS..TENSOR_RADIUS) {
                        val i = (y + dy) * width + (x + dx)
                        val ax = gx[i]
                        val ay = gy[i]
                        sxx += ax * ax
                        syy += ay * ay
                        sxy += ax * ay
                    }
                }
                val diff = sxx - syy
                lambda[y * width + x] =
                    (sxx + syy - sqrt(diff * diff + 4f * sxy * sxy)) * 0.5f
            }
        }
        return lambda
    }

    private fun isLocalMax(lambda: FloatArray, width: Int, height: Int, x: Int, y: Int, v: Float): Boolean {
        if (x <= 0 || y <= 0 || x >= width - 1 || y >= height - 1) return false
        for (dy in -1..1) {
            for (dx in -1..1) {
                if (dx == 0 && dy == 0) continue
                if (lambda[(y + dy) * width + (x + dx)] > v) return false
            }
        }
        return true
    }

    private class Level(
        val data: FloatArray,
        val gradX: FloatArray,
        val gradY: FloatArray,
        val width: Int,
        val height: Int,
    )

    private fun buildPyramid(src: FloatArray, width: Int, height: Int): List<Level> {
        val levels = ArrayList<Level>(PYRAMID_LEVELS)
        var cur = Level(src, gradient(src, width, height, horizontal = true),
            gradient(src, width, height, horizontal = false), width, height)
        levels += cur
        while (levels.size < PYRAMID_LEVELS) {
            val nw = cur.width / 2
            val nh = cur.height / 2
            if (nw < MIN_PYRAMID_SIDE || nh < MIN_PYRAMID_SIDE) break
            val down = FloatArray(nw * nh)
            for (y in 0 until nh) {
                for (x in 0 until nw) {
                    val ax = x * 2
                    val ay = y * 2
                    val i0 = ay * cur.width + ax
                    down[y * nw + x] = 0.25f * (
                        cur.data[i0] + cur.data[i0 + 1] +
                            cur.data[i0 + cur.width] + cur.data[i0 + cur.width + 1]
                        )
                }
            }
            cur = Level(down, gradient(down, nw, nh, true), gradient(down, nw, nh, false), nw, nh)
            levels += cur
        }
        return levels
    }

    private fun gradient(src: FloatArray, width: Int, height: Int, horizontal: Boolean): FloatArray {
        val out = FloatArray(width * height)
        if (horizontal) {
            for (y in 0 until height) {
                val row = y * width
                for (x in 0 until width) {
                    val xm = max(x - 1, 0)
                    val xp = min(x + 1, width - 1)
                    out[row + x] = (src[row + xp] - src[row + xm]) / (xp - xm)
                }
            }
        } else {
            for (y in 0 until height) {
                val ym = max(y - 1, 0)
                val yp = min(y + 1, height - 1)
                for (x in 0 until width) {
                    out[y * width + x] = (src[yp * width + x] - src[ym * width + x]) / (yp - ym)
                }
            }
        }
        return out
    }

    /**
     * 最粗層から最細層へ LK を適用して [x],[y]（レベル 0 座標）の変位を返す。
     * 各層の反復で得た変位は 2 倍して次の層の初期値にする。
     */
    private fun trackPoint(from: List<Level>, to: List<Level>, x: Double, y: Double): DoubleArray {
        val d = DoubleArray(2)
        for (l in from.indices.reversed()) {
            val scale = 1.0 / (1 shl l)
            val result = iterateLevel(from[l], to[l], x * scale, y * scale, d)
            d[0] = result[0]
            d[1] = result[1]
            if (l > 0) {
                // 1 段細かい層の初期値へ（倍解像度なので 2 倍）
                d[0] *= 2.0
                d[1] *= 2.0
            }
        }
        return d
    }

    private fun iterateLevel(
        from: Level,
        to: Level,
        x: Double,
        y: Double,
        initial: DoubleArray,
    ): DoubleArray {
        val d = doubleArrayOf(initial[0], initial[1])
        val r = LK_WINDOW_RADIUS
        repeat(LK_MAX_ITERATIONS) {
            var gxx = 0.0
            var gxy = 0.0
            var gyy = 0.0
            var bx = 0.0
            var by = 0.0
            for (oy in -r..r) {
                val sy = y + oy
                if (sy < 0.0 || sy > from.height - 1.0) continue
                for (ox in -r..r) {
                    val sx = x + ox
                    if (sx < 0.0 || sx > from.width - 1.0) continue
                    val ix = sample(from.gradX, from.width, from.height, sx, sy)
                    val iy = sample(from.gradY, from.width, from.height, sx, sy)
                    val p = sample(from.data, from.width, from.height, sx, sy)
                    val q = sample(to.data, to.width, to.height, sx + d[0], sy + d[1])
                    val it = q - p
                    gxx += ix * ix
                    gxy += ix * iy
                    gyy += iy * iy
                    bx += ix * it
                    by += iy * it
                }
            }
            val det = gxx * gyy - gxy * gxy
            if (det <= 1e-9) return d
            val stepX = (-bx * gyy + by * gxy) / det
            val stepY = (bx * gxy - by * gxx) / det
            if (!stepX.isFinite() || !stepY.isFinite()) return d
            d[0] += stepX
            d[1] += stepY
            if (hypot(stepX, stepY) < LK_CONVERGENCE_PX) return d
        }
        return d
    }

    private fun sample(img: FloatArray, width: Int, height: Int, x: Double, y: Double): Double {
        val cx = x.coerceIn(0.0, (width - 1).toDouble())
        val cy = y.coerceIn(0.0, (height - 1).toDouble())
        val x0 = floor(cx).toInt()
        val y0 = floor(cy).toInt()
        val x1 = min(x0 + 1, width - 1)
        val y1 = min(y0 + 1, height - 1)
        val fx = cx - x0
        val fy = cy - y0
        val v00 = img[y0 * width + x0]
        val v10 = img[y0 * width + x1]
        val v01 = img[y1 * width + x0]
        val v11 = img[y1 * width + x1]
        val top = v00 + (v10 - v00) * fx
        val bottom = v01 + (v11 - v01) * fx
        return top + (bottom - top) * fy
    }
}
