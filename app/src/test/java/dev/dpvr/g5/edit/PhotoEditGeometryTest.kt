package dev.dpvr.g5.edit

import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 設計 §6 P2 完了条件②: 回転・切抜矩形クランプの単体テスト。 */
class PhotoEditGeometryTest {

    // ---------------------------------------------------------------- 回転

    @Test
    fun normalizeRotateFoldsIntoQuarterTurns() {
        assertEquals(0, PhotoEditGeometry.normalizeRotate(0))
        assertEquals(90, PhotoEditGeometry.normalizeRotate(90))
        assertEquals(90, PhotoEditGeometry.normalizeRotate(450))
        assertEquals(270, PhotoEditGeometry.normalizeRotate(-90))
        assertEquals(180, PhotoEditGeometry.normalizeRotate(-180))
    }

    @Test
    fun rotateLeftAndRightAreInverse() {
        assertEquals(270, PhotoEditGeometry.rotateLeft(0))
        assertEquals(0, PhotoEditGeometry.rotateRight(270))
        assertEquals(90, PhotoEditGeometry.rotateLeft(180))
        // 4 回まわすと元に戻る
        var angle = 0
        repeat(4) { angle = PhotoEditGeometry.rotateRight(angle) }
        assertEquals(0, angle)
    }

    @Test
    fun rotatedSizeSwapsOnlyForQuarterTurns() {
        assertEquals(ImageSize(3000, 4000), PhotoEditGeometry.rotatedSize(3000, 4000, 0))
        assertEquals(ImageSize(3000, 4000), PhotoEditGeometry.rotatedSize(3000, 4000, 180))
        assertEquals(ImageSize(4000, 3000), PhotoEditGeometry.rotatedSize(3000, 4000, 90))
        assertEquals(ImageSize(4000, 3000), PhotoEditGeometry.rotatedSize(3000, 4000, 270))
    }

    @Test
    fun outputSizeAppliesCropInsideRotatedFrame() {
        val half = CropRect(0.25f, 0.25f, 0.75f, 0.75f)
        assertEquals(ImageSize(2000, 1500), PhotoEditGeometry.outputSize(3000, 4000, 90, half))
        assertEquals(ImageSize(1500, 2000), PhotoEditGeometry.outputSize(3000, 4000, 0, half))
        assertEquals(ImageSize(3000, 4000), PhotoEditGeometry.outputSize(3000, 4000, 0, CropRect()))
    }

    // ------------------------------------------------------------ 切抜クランプ

    @Test
    fun clampCropPullsOutsideRectIntoFrame() {
        val clamped = PhotoEditGeometry.clampCrop(CropRect(-0.2f, -0.1f, 1.3f, 1.2f))
        assertEquals(CropRect(0f, 0f, 1f, 1f), clamped)
    }

    @Test
    fun clampCropReordersInvertedEdges() {
        val clamped = PhotoEditGeometry.clampCrop(CropRect(0.8f, 0.9f, 0.2f, 0.3f))
        assertEquals(CropRect(0.2f, 0.3f, 0.8f, 0.9f), clamped)
    }

    @Test
    fun clampCropKeepsMinimumSpan() {
        val point = PhotoEditGeometry.clampCrop(CropRect(0.5f, 0.5f, 0.5f, 0.5f))
        assertTrue(point.right - point.left >= PhotoEditGeometry.MIN_CROP_SPAN - 1e-6f)
        assertTrue(point.bottom - point.top >= PhotoEditGeometry.MIN_CROP_SPAN - 1e-6f)
        // 画像の外へは出ない
        assertTrue(point.right <= 1f && point.bottom <= 1f)
    }

    @Test
    fun clampCropLeavesValidRectUntouched() {
        val rect = CropRect(0.1f, 0.2f, 0.9f, 0.8f)
        assertEquals(rect, PhotoEditGeometry.clampCrop(rect))
    }

    // --------------------------------------------------------------- 比率・枠

    @Test
    fun centeredCropMatchesPixelAspect() {
        // 3:4 縦（aspect 0.75）に 1:1 → 幅いっぱい・高さ 0.75
        val square = PhotoEditGeometry.centeredCrop(1f, 0.75f)
        assertEquals(0f, square.left, 1e-6f)
        assertEquals(1f, square.right, 1e-6f)
        assertEquals(0.125f, square.top, 1e-6f)
        assertEquals(0.875f, square.bottom, 1e-6f)
        assertEquals(1f, pixelAspect(square, 0.75f), 1e-4f)

        // 9:16 縦は高さいっぱい
        val portrait = PhotoEditGeometry.centeredCrop(9f / 16f, 0.75f)
        assertEquals(0.75f, portrait.right - portrait.left, 1e-6f)
        assertEquals(1f, portrait.bottom - portrait.top, 1e-6f)
        assertEquals(9f / 16f, pixelAspect(portrait, 0.75f), 1e-4f)

        assertEquals(CropRect(), PhotoEditGeometry.centeredCrop(null, 0.75f))
    }

    @Test
    fun resizeCropStaysInsideFrame() {
        val dragged = PhotoEditGeometry.resizeCrop(
            crop = CropRect(),
            corner = CropCorner.TOP_LEFT,
            dx = 2f,
            dy = 2f,
        )
        assertEquals(0.95f, dragged.left, 1e-6f)
        assertEquals(0.95f, dragged.top, 1e-6f)
        assertEquals(1f, dragged.right, 1e-6f)
        assertEquals(1f, dragged.bottom, 1e-6f)
    }

    @Test
    fun resizeCropKeepsRatioWhileShrinking() {
        val start = PhotoEditGeometry.centeredCrop(1f, 0.75f)
        val dragged = PhotoEditGeometry.resizeCrop(
            crop = start,
            corner = CropCorner.BOTTOM_RIGHT,
            dx = -0.3f,
            dy = -0.3f,
            ratio = 1f,
            imageAspect = 0.75f,
        )
        assertEquals(1f, pixelAspect(dragged, 0.75f), 1e-3f)
        assertTrue(dragged.right - dragged.left < start.right - start.left)
        assertTrue(dragged.left >= 0f && dragged.top >= 0f)
        assertTrue(dragged.right <= 1f && dragged.bottom <= 1f)
    }

    @Test
    fun nearestCornerPicksClosestVertexOnly() {
        val crop = CropRect(0.2f, 0.2f, 0.8f, 0.8f)
        assertEquals(CropCorner.TOP_LEFT, PhotoEditGeometry.nearestCorner(crop, 0.21f, 0.19f))
        assertEquals(CropCorner.BOTTOM_RIGHT, PhotoEditGeometry.nearestCorner(crop, 0.79f, 0.81f))
        assertNull(PhotoEditGeometry.nearestCorner(crop, 0.5f, 0.5f))
    }

    @Test
    fun resizeCropRatioHonoursVerticalDrag() {
        // 比率固定でも縦ドラッグ (dy) を無視しない（P1-34: dy 無視＆比率破壊の修正）
        val start = PhotoEditGeometry.centeredCrop(1f, 0.75f)
        val wide = PhotoEditGeometry.resizeCrop(
            crop = start,
            corner = CropCorner.BOTTOM_RIGHT,
            dx = 0f,
            dy = -0.2f,
            ratio = 1f,
            imageAspect = 0.75f,
        )
        assertEquals(1f, pixelAspect(wide, 0.75f), 1e-3f)
        assertTrue("縦ドラッグで縮む: ${start.bottom} -> ${wide.bottom}", wide.bottom < start.bottom)
        assertTrue(wide.right < start.right)
    }

    @Test
    fun resizeCropRatioStaysInsideFrameForAllCorners() {
        val start = PhotoEditGeometry.centeredCrop(4f / 3f, 0.75f)
        for (corner in CropCorner.entries) {
            for (drag in listOf(-0.9f, 0.9f)) {
                val moved = PhotoEditGeometry.resizeCrop(
                    crop = start,
                    corner = corner,
                    dx = drag,
                    dy = drag,
                    ratio = 4f / 3f,
                    imageAspect = 0.75f,
                )
                assertTrue("corner=$corner drag=$drag $moved", moved.left >= 0f && moved.top >= 0f)
                assertTrue("corner=$corner drag=$drag $moved", moved.right <= 1f && moved.bottom <= 1f)
                assertEquals("corner=$corner drag=$drag", 4f / 3f, pixelAspect(moved, 0.75f), 2e-3f)
            }
        }
    }

    @Test
    fun geometryTransformDetectionMatchesExporterFastPath() {
        // 無変換なら PhotoExporter はデコード結果を使い回す（P0-07）
        assertFalse(PhotoEditGeometry.hasGeometryTransform(PhotoEditParams.DEFAULT))
        assertTrue(PhotoEditGeometry.hasGeometryTransform(PhotoEditParams(rotate90 = 90)))
        assertTrue(PhotoEditGeometry.hasGeometryTransform(PhotoEditParams(flipH = true)))
        assertTrue(PhotoEditGeometry.hasGeometryTransform(PhotoEditParams(levelDegrees = 1f)))
        assertTrue(PhotoEditGeometry.hasGeometryTransform(PhotoEditParams(crop = CropRect(0.1f, 0.1f, 0.9f, 0.9f))))
        // 色調だけなら幾何変換ではない
        assertFalse(PhotoEditGeometry.hasGeometryTransform(PhotoEditParams(brightness = 0.4f, filter = FilterPreset.WARM)))
    }

    /** 正規化矩形の画素アスペクト（幅/高さ）。 */
    private fun pixelAspect(crop: CropRect, imageAspect: Float): Float {
        val spanX = crop.right - crop.left
        val spanY = crop.bottom - crop.top
        return abs(spanX * imageAspect / spanY)
    }
}
