package dev.dpvr.g5.edit

import kotlin.math.abs
import kotlin.math.roundToInt

/** ピクセル寸法の組（`android.util.Size` を使わず JVM テスト可能にする）。 */
data class ImageSize(val width: Int, val height: Int)

/** 切抜枠のドラッグ対象の角（設計 §3.2）。 */
enum class CropCorner { TOP_LEFT, TOP_RIGHT, BOTTOM_LEFT, BOTTOM_RIGHT }

/**
 * 写真編集の幾何演算（設計 §3.2 / §4.2.3 / §4.2.4）。Android 非依存の純 Kotlin。
 *
 * プレビュー（Compose）と書出（`PhotoExporter` の Matrix）は同じ関数を通すため、
 * 回転の正規化・切抜のクランプ・出力寸法が両者でずれない。
 */
object PhotoEditGeometry {

    /** 切抜枠の最小辺（正規化）。これ以下には縮めない。 */
    const val MIN_CROP_SPAN = 0.05f

    /** 回転角を 0/90/180/270 へ正規化する（負値・360 以上も受ける）。 */
    fun normalizeRotate(degrees: Int): Int = ((degrees % 360) + 360) % 360

    /** 反時計回りに 90°（`左90°`）。 */
    fun rotateLeft(degrees: Int): Int = normalizeRotate(degrees - 90)

    /** 時計回りに 90°（`右90°`）。 */
    fun rotateRight(degrees: Int): Int = normalizeRotate(degrees + 90)

    /** 幾何変換（回転・反転・水平補正・切抜）が入っているか。false なら元の画素をそのまま使える。 */
    fun hasGeometryTransform(params: PhotoEditParams): Boolean =
        normalizeRotate(params.rotate90) != 0 ||
            params.flipH ||
            abs(params.levelDegrees) > 1e-4f ||
            !params.crop.isFull()

    /** 90°/270° のときだけ幅と高さが入れ替わる。 */
    fun rotatedSize(width: Int, height: Int, rotate90: Int): ImageSize {
        require(width > 0 && height > 0) { "size must be positive: ${width}x$height" }
        return if (normalizeRotate(rotate90) % 180 == 0) ImageSize(width, height) else ImageSize(height, width)
    }

    /** 切抜後の出力ピクセル寸法（設計 §4.2）。最低 1px を保証する。 */
    fun outputSize(width: Int, height: Int, rotate90: Int, crop: CropRect): ImageSize {
        val frame = rotatedSize(width, height, rotate90)
        val c = clampCrop(crop)
        return ImageSize(
            width = (frame.width * (c.right - c.left)).roundToInt().coerceAtLeast(1),
            height = (frame.height * (c.bottom - c.top)).roundToInt().coerceAtLeast(1),
        )
    }

    /**
     * 切抜矩形を 0..1 かつ最小辺以上にクランプする。
     * 左右・上下が反転していても正しい順序へ直し、画面外へはみ出した枠を内側へ寄せる。
     */
    fun clampCrop(crop: CropRect, minSpan: Float = MIN_CROP_SPAN): CropRect {
        require(minSpan > 0f && minSpan <= 0.5f) { "minSpan out of range: $minSpan" }
        var left = minOf(crop.left, crop.right)
        var right = maxOf(crop.left, crop.right)
        var top = minOf(crop.top, crop.bottom)
        var bottom = maxOf(crop.top, crop.bottom)

        left = left.coerceIn(0f, 1f - minSpan)
        right = right.coerceIn(minSpan, 1f)
        top = top.coerceIn(0f, 1f - minSpan)
        bottom = bottom.coerceIn(minSpan, 1f)

        if (right - left < minSpan) right = (left + minSpan).coerceAtMost(1f)
        if (right - left < minSpan) left = (right - minSpan).coerceAtLeast(0f)
        if (bottom - top < minSpan) bottom = (top + minSpan).coerceAtMost(1f)
        if (bottom - top < minSpan) top = (bottom - minSpan).coerceAtLeast(0f)

        return CropRect(left, top, right, bottom)
    }

    /**
     * 画素アスペクト [ratio]（幅/高さ）の最大内接矩形を中央に置く。null なら全枠。
     * @param imageAspect 切抜前フレームの幅/高さ
     */
    fun centeredCrop(ratio: Float?, imageAspect: Float): CropRect {
        if (ratio == null || ratio <= 0f || imageAspect <= 0f) return CropRect()
        var spanX = 1f
        var spanY = imageAspect / ratio
        if (spanY > 1f) {
            spanY = 1f
            spanX = ratio / imageAspect
        }
        spanX = spanX.coerceIn(MIN_CROP_SPAN, 1f)
        spanY = spanY.coerceIn(MIN_CROP_SPAN, 1f)
        val cx = spanX / 2f
        val cy = spanY / 2f
        return CropRect(0.5f - cx, 0.5f - cy, 0.5f + cx, 0.5f + cy)
    }

    /** ドラッグ開始位置（正規化）に最も近い角。許容半径の外なら null。 */
    fun nearestCorner(crop: CropRect, nx: Float, ny: Float, threshold: Float = 0.12f): CropCorner? {
        val c = clampCrop(crop)
        val corners = arrayOf(
            CropCorner.TOP_LEFT to (c.left to c.top),
            CropCorner.TOP_RIGHT to (c.right to c.top),
            CropCorner.BOTTOM_LEFT to (c.left to c.bottom),
            CropCorner.BOTTOM_RIGHT to (c.right to c.bottom),
        )
        val hit = corners.minByOrNull { (_, p) -> abs(p.first - nx) + abs(p.second - ny) } ?: return null
        val (x, y) = hit.second
        return if (abs(x - nx) <= threshold && abs(y - ny) <= threshold) hit.first else null
    }

    /**
     * 角 [corner] を正規化座標の移動量 (dx, dy) だけ動かした結果の切抜矩形。
     * [ratio] を渡すと画素アスペクトを保ち、[minSpan] を下回らない。
     *
     * 比率固定時は横移動 (dx) と縦移動 (dy) の**大きい方**を基準に辺を決める（dy を無視しない）。
     * 画素アスペクト [ratio] の正規化座標換算は `spanY = spanX * imageAspect / ratio`。
     */
    fun resizeCrop(
        crop: CropRect,
        corner: CropCorner,
        dx: Float,
        dy: Float,
        ratio: Float? = null,
        imageAspect: Float = 1f,
        minSpan: Float = MIN_CROP_SPAN,
    ): CropRect {
        val c = clampCrop(crop, minSpan)
        var left = c.left
        var top = c.top
        var right = c.right
        var bottom = c.bottom
        when (corner) {
            CropCorner.TOP_LEFT -> { left += dx; top += dy }
            CropCorner.TOP_RIGHT -> { right += dx; top += dy }
            CropCorner.BOTTOM_LEFT -> { left += dx; bottom += dy }
            CropCorner.BOTTOM_RIGHT -> { right += dx; bottom += dy }
        }
        // 端が交差しても空レンジの coerceIn にならないよう、上限を先に正規化する
        left = left.coerceIn(0f, (right - minSpan).coerceIn(0f, 1f - minSpan))
        right = right.coerceIn((left + minSpan).coerceAtMost(1f), 1f)
        top = top.coerceIn(0f, (bottom - minSpan).coerceIn(0f, 1f - minSpan))
        bottom = bottom.coerceIn((top + minSpan).coerceAtMost(1f), 1f)

        if (ratio != null && ratio > 0f && imageAspect > 0f) {
            // 動かさない側の辺をアンカーにする
            val anchorX = when (corner) {
                CropCorner.TOP_LEFT, CropCorner.BOTTOM_LEFT -> right
                else -> left
            }
            val anchorY = when (corner) {
                CropCorner.TOP_LEFT, CropCorner.TOP_RIGHT -> bottom
                else -> top
            }
            val k = imageAspect / ratio
            var spanX = abs(right - left)
            val spanY = abs(bottom - top)
            // 実際に動かした軸（dx と dy の大きい方）を基準に辺を決める。
            // dy を無視すると縦ドラッグで枠が縮まらない（P1-34）。
            if (abs(dy) > abs(dx)) spanX = spanY / k
            // 枠外へはみ出さない上限
            val roomX = if (corner == CropCorner.TOP_LEFT || corner == CropCorner.BOTTOM_LEFT) anchorX else 1f - anchorX
            val roomY = if (corner == CropCorner.TOP_LEFT || corner == CropCorner.TOP_RIGHT) anchorY else 1f - anchorY
            val maxSpanX = minOf(roomX, roomY / k).coerceAtLeast(0f)
            val minSpanX = minOf(maxSpanX, maxOf(minSpan, minSpan / k))
            spanX = spanX.coerceIn(0f, maxSpanX).coerceAtLeast(minSpanX)
            val spanYFinal = spanX * k
            if (corner == CropCorner.TOP_LEFT || corner == CropCorner.BOTTOM_LEFT) {
                left = (anchorX - spanX).coerceAtLeast(0f)
                right = left + spanX
            } else {
                right = (anchorX + spanX).coerceAtMost(1f)
                left = right - spanX
            }
            if (corner == CropCorner.TOP_LEFT || corner == CropCorner.TOP_RIGHT) {
                top = (anchorY - spanYFinal).coerceAtLeast(0f)
                bottom = top + spanYFinal
            } else {
                bottom = (anchorY + spanYFinal).coerceAtMost(1f)
                top = bottom - spanYFinal
            }
        }
        return clampCrop(CropRect(left, top, right, bottom), minSpan)
    }
}
