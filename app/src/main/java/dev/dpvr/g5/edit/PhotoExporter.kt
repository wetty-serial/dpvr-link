package dev.dpvr.g5.edit

import io.github.wettyserial.g5.G5Log

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorSpace
import android.graphics.HardwareRenderer
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RenderNode
import android.hardware.HardwareBuffer
import android.media.Image
import android.media.ImageReader
import androidx.exifinterface.media.ExifInterface
import dev.dpvr.g5.wifi.MediaLibrary
import java.io.File
import java.io.FileOutputStream
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 写真書出の結果（設計 §4.2）。 */
sealed interface PhotoExportResult {
    data class Success(val file: File) : PhotoExportResult

    /** 元ファイルが読めない（破損 JPEG 等）。 */
    data object DecodeFailed : PhotoExportResult

    data class Failed(val reason: String) : PhotoExportResult
}

/**
 * 写真のフル解像度書出（設計 §4.2）。
 *
 * 1. `BitmapFactory` で最大長辺 [MAX_EDGE]px へデコード（null / 破損は [PhotoExportResult.DecodeFailed]）
 * 2. 幾何変換（rotate90 → flipH → 水平補正＋自動ズーム → 正規化切抜）を 1 枚の [Matrix] で適用
 * 3. `HardwareRenderer` + AGSL（[PhotoShader]）で色調処理。例外時は [CpuPhotoProcessor] へフォールバック
 * 4. JPEG(92) を `.tmp` へ書き、EXIF を複製（Orientation は回転済みのため NORMAL）して `renameTo` で原子的に確定
 */
object PhotoExporter {

    /** 書出時の最大長辺。これより大きい入力だけ縮小する（メモリ保護）。 */
    const val MAX_EDGE = 4096

    /** 編集画面プレビューの最大長辺。 */
    const val PREVIEW_EDGE = 1600

    /** 自動補正の解析用（設計 §4.2.2）。 */
    const val ANALYZE_EDGE = 512

    const val JPEG_QUALITY = 92

    // ------------------------------------------------------------------ 出力

    suspend fun export(
        context: Context,
        source: File,
        params: PhotoEditParams,
    ): PhotoExportResult = withContext(Dispatchers.Default) {
        // P0-07: 幾何変換が無いときはデコード結果を使い回し、変換したら即座に元を解放する。
        // 変換後・色調後の Bitmap を同時に 3 枚（90MB 級）保持しないため、最大メモリは約 1/3 になる。
        var decoded: Bitmap? = decode(source, MAX_EDGE) ?: return@withContext PhotoExportResult.DecodeFailed
        var base: Bitmap? = null
        var rendered: Bitmap? = null
        try {
            val geometry = PhotoEditGeometry.hasGeometryTransform(params)
            base = if (geometry) {
                val transformed = transform(decoded!!, params) ?: return@withContext PhotoExportResult.DecodeFailed
                decoded!!.recycle()
                decoded = null
                transformed
            } else {
                decoded
            }
            rendered = applyEffects(base!!, params)

            val tmp = MediaLibrary.tempFile(context, "jpg")
            try {
                FileOutputStream(tmp).use { out ->
                    if (!rendered.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)) {
                        return@withContext PhotoExportResult.Failed("encode failed")
                    }
                }
                copyExif(source, tmp)
                val target = MediaLibrary.newEditedFile(context, source, "jpg")
                if (!tmp.renameTo(target)) {
                    // 同一ディレクトリなので通常は成功する。失敗時だけコピーへ退避
                    tmp.copyTo(target, overwrite = true)
                }
                PhotoExportResult.Success(target)
            } finally {
                if (tmp.exists()) tmp.delete()
            }
        } catch (t: Throwable) {
            PhotoExportResult.Failed(t.message ?: t.javaClass.simpleName)
        } finally {
            if (rendered != null && rendered !== base) runCatching { rendered.recycle() }
            if (base != null && base !== decoded) runCatching { base.recycle() }
            runCatching { decoded?.recycle() }
        }
    }

    /** 幾何変換だけを適用した画像（出力寸法＝切抜後の寸法）。 */
    private fun transform(source: Bitmap, params: PhotoEditParams): Bitmap? = runCatching {
        val out = PhotoEditGeometry.outputSize(source.width, source.height, params.rotate90, params.crop)
        val matrix = geometryMatrix(source.width, source.height, params)
        val bitmap = Bitmap.createBitmap(out.width, out.height, Bitmap.Config.ARGB_8888)
        Canvas(bitmap).drawBitmap(source, matrix, Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG))
        bitmap
    }.getOrNull()

    /**
     * 幾何変換の単一の真実（プレビューもこの関数を使う）。
     * 元画像の画素座標 → 出力画素座標（左上原点）の写像。
     */
    fun geometryMatrix(sourceWidth: Int, sourceHeight: Int, params: PhotoEditParams): Matrix {
        val rotate = PhotoEditGeometry.normalizeRotate(params.rotate90)
        val frame = PhotoEditGeometry.rotatedSize(sourceWidth, sourceHeight, rotate)
        val aspect = frame.width.toFloat() / frame.height.toFloat()
        val zoom = GeometryMath.autoZoomForAngle(params.levelDegrees, aspect)
        val crop = PhotoEditGeometry.clampCrop(params.crop)
        val out = PhotoEditGeometry.outputSize(sourceWidth, sourceHeight, rotate, crop)
        val cropCenterX = ((crop.left + crop.right) / 2f - 0.5f) * frame.width
        val cropCenterY = ((crop.top + crop.bottom) / 2f - 0.5f) * frame.height

        val m = Matrix()
        m.postTranslate(-sourceWidth / 2f, -sourceHeight / 2f)
        m.postRotate(rotate.toFloat())
        if (params.flipH) m.postScale(-1f, 1f)
        m.postScale(zoom, zoom)
        m.postRotate(params.levelDegrees)
        m.postTranslate(-cropCenterX, -cropCenterY)
        m.postTranslate(out.width / 2f, out.height / 2f)
        return m
    }

    // ------------------------------------------------------------- 色調処理

    private fun applyEffects(bitmap: Bitmap, params: PhotoEditParams): Bitmap {
        if (!CpuPhotoProcessor.hasEffect(params)) return bitmap
        renderOnGpu(bitmap, params)?.let { return it }
        // 設計 §4.2.4: HardwareRenderer 例外時は CPU 参照実装へフォールバック
        val w = bitmap.width
        val h = bitmap.height
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        val processed = CpuPhotoProcessor.process(pixels, w, h, params)
        return Bitmap.createBitmap(processed, w, h, Bitmap.Config.ARGB_8888)
    }

    /** AGSL を GPU で 1 回適用して ARGB_8888 で読み出す。失敗したら null（CPU フォールバック）。 */
    private fun renderOnGpu(source: Bitmap, params: PhotoEditParams): Bitmap? {
        val w = source.width
        val h = source.height
        if (w <= 0 || h <= 0) return null
        val effect = PhotoShader.createRenderEffect(params, w.toFloat(), h.toFloat()) ?: return null
        var reader: ImageReader? = null
        var renderer: HardwareRenderer? = null
        var node: RenderNode? = null
        var image: Image? = null
        var buffer: HardwareBuffer? = null
        var wrapped: Bitmap? = null
        try {
            val renderNode = RenderNode("photo_export").apply {
                setPosition(0, 0, w, h)
                setRenderEffect(effect)
                beginRecording().drawBitmap(source, 0f, 0f, Paint(Paint.FILTER_BITMAP_FLAG))
                endRecording()
            }
            node = renderNode

            val imageReader = ImageReader.newInstance(
                w,
                h,
                PixelFormat.RGBA_8888,
                1,
                HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE or HardwareBuffer.USAGE_GPU_COLOR_OUTPUT,
            )
            reader = imageReader
            val hwRenderer = HardwareRenderer().apply {
                setContentRoot(renderNode)
                setSurface(imageReader.surface)
            }
            renderer = hwRenderer
            val sync = hwRenderer.createRenderRequest()
                .apply { setWaitForPresent(true) }
                .syncAndDraw()
            if (sync != HardwareRenderer.SYNC_OK) {
                G5Log.i("PHOTO export render failed: sync=$sync (${w}x$h)")
                return null
            }

            val acquired = imageReader.acquireNextImage() ?: return null
            image = acquired
            val hwBuffer = acquired.hardwareBuffer ?: return null
            buffer = hwBuffer
            val wrappedBmp = Bitmap.wrapHardwareBuffer(hwBuffer, ColorSpace.get(ColorSpace.Named.SRGB)) ?: return null
            wrapped = wrappedBmp
            return wrappedBmp.copy(Bitmap.Config.ARGB_8888, false)
        } catch (t: Throwable) {
            G5Log.i("PHOTO export GpuFailed: ${t.javaClass.simpleName}: ${t.message}")
            return null
        } finally {
            // P0-08: RenderThread が使っている Surface を先に閉じない。
            //   読み出し Bitmap → HardwareBuffer → Image → Surface を外す → Renderer 破棄 → RenderNode 解放 → ImageReader close
            runCatching { wrapped?.recycle() }
            runCatching { buffer?.close() }
            runCatching { image?.close() }
            runCatching { renderer?.setSurface(null) }
            runCatching { renderer?.destroy() }
            runCatching { node?.discardDisplayList() }
            runCatching { reader?.close() }
        }
    }

    // ------------------------------------------------------------------ 読込

    /** [maxEdge]px 以内に収まるよう（必要なら縮小して）デコードする。破損ファイルは null。 */
    fun decode(source: File, maxEdge: Int): Bitmap? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(source.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null
        var sample = 1
        val longEdge = max(bounds.outWidth, bounds.outHeight)
        while (longEdge / (sample * 2) >= maxEdge) sample *= 2
        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bitmap = BitmapFactory.decodeFile(source.absolutePath, options) ?: return@runCatching null
        val decodedEdge = max(bitmap.width, bitmap.height)
        val scaled = if (decodedEdge <= maxEdge) {
            bitmap
        } else {
            val scale = maxEdge.toFloat() / decodedEdge
            val resized = Bitmap.createScaledBitmap(
                bitmap,
                (bitmap.width * scale).roundToInt().coerceAtLeast(1),
                (bitmap.height * scale).roundToInt().coerceAtLeast(1),
                true,
            )
            if (resized !== bitmap) bitmap.recycle()
            resized
        }
        // P0-06: EXIF Orientation を画素へ焼き込む。ここで正立させないと編集・保存のたびに横倒しになる。
        applyExifOrientation(scaled, readOrientation(source))
    }.getOrNull()

    /** EXIF の Orientation（読めない・非対応は NORMAL）。 */
    private fun readOrientation(source: File): Int = runCatching {
        ExifInterface(source.absolutePath)
            .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
    }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

    /** Orientation 2〜8 を回転・反転して正立 Bitmap にする（1 と NORMAL はそのまま）。 */
    private fun applyExifOrientation(bitmap: Bitmap, orientation: Int): Bitmap {
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.setScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.setRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> {
                matrix.setRotate(180f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.setRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.setRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.setRotate(-90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.setRotate(-90f)
            else -> return bitmap
        }
        val upright = runCatching {
            Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        }.getOrNull() ?: return bitmap
        if (upright !== bitmap) bitmap.recycle()
        return upright
    }

    // ------------------------------------------------------------------ EXIF

    private val COPIED_TAGS = listOf(
        ExifInterface.TAG_DATETIME,
        ExifInterface.TAG_DATETIME_ORIGINAL,
        ExifInterface.TAG_MAKE,
        ExifInterface.TAG_MODEL,
        ExifInterface.TAG_IMAGE_DESCRIPTION,
        ExifInterface.TAG_GPS_LATITUDE,
        ExifInterface.TAG_GPS_LATITUDE_REF,
        ExifInterface.TAG_GPS_LONGITUDE,
        ExifInterface.TAG_GPS_LONGITUDE_REF,
        ExifInterface.TAG_GPS_ALTITUDE,
        ExifInterface.TAG_GPS_ALTITUDE_REF,
        ExifInterface.TAG_GPS_TIMESTAMP,
        ExifInterface.TAG_GPS_DATESTAMP,
        ExifInterface.TAG_GPS_PROCESSING_METHOD,
    )

    /** 元ファイルのメタデータを複製し、回転済みなので Orientation は NORMAL にする（設計 §4.2.4）。 */
    private fun copyExif(source: File, target: File) {
        runCatching {
            val from = ExifInterface(source.absolutePath)
            val to = ExifInterface(target.absolutePath)
            COPIED_TAGS.forEach { tag ->
                from.getAttribute(tag)?.let { to.setAttribute(tag, it) }
            }
            to.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())
            to.saveAttributes()
        }
    }
}
