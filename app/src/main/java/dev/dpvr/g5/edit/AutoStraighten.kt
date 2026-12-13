package dev.dpvr.g5.edit

import io.github.wettyserial.g5.G5Log

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.exifinterface.media.ExifInterface
import dev.dpvr.g5.wifi.MediaLibrary
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.sqrt

/**
 * 取り込み時の写真自動水平補正。
 * 縮小グレー画像の Sobel 勾配から主なエッジ方向を推定し、1〜12° の傾きだけ補正する。
 * 元ファイルは `.original/` に残し、EXIF UserComment で処理済みを記録する。
 */
object AutoStraighten {
    private const val MARKER = "dpvr-straightened"
    private const val BIN_DEG = 0.5
    private const val BIN_COUNT = 180
    private const val MIN_ANGLE = 1.0f
    private const val MAX_ANGLE = 12.0f
    private const val PEAK_RATIO = 2.5

    private fun log(s: String) = G5Log.i("STRAIGHTEN $s")

    /** JPG を 1 枚処理する。補正したら true。IO スレッドから呼ぶ。 */
    fun process(ctx: Context, file: File): Boolean {
        if (!file.isFile) return false
        if (file.extension.lowercase(Locale.US) !in setOf("jpg", "jpeg")) return false
        if (file.name.startsWith("LIVE_", ignoreCase = true)) return false
        val srcExif = runCatching { ExifInterface(file.absolutePath) }.getOrNull() ?: return false
        if (srcExif.getAttribute(ExifInterface.TAG_USER_COMMENT) == MARKER) return false

        val gray = decodeGray(file) ?: return false
        val angle = estimateAngle(gray.first, gray.second, gray.third) ?: return false
        val src = BitmapFactory.decodeFile(file.absolutePath) ?: return false
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        try {
            val zoom = GeometryMath.autoZoomForAngle(angle, src.width.toFloat() / src.height)
            val canvas = Canvas(out)
            canvas.drawColor(Color.BLACK)
            val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
            canvas.save()
            canvas.translate(src.width / 2f, src.height / 2f)
            canvas.rotate(-angle)
            canvas.scale(zoom, zoom)
            canvas.translate(-src.width / 2f, -src.height / 2f)
            canvas.drawBitmap(src, 0f, 0f, paint)
            canvas.restore()

            val tmp = File(file.parentFile, ".${file.nameWithoutExtension}.straighten.jpg")
            FileOutputStream(tmp).use { out.compress(Bitmap.CompressFormat.JPEG, 92, it) }
            try {
                applyExif(srcExif, tmp)
                val originalDir = File(MediaLibrary.dir(ctx), ".original").apply { mkdirs() }
                // 同名の古い原本があっても別の写真（グラスは番号を振り直す）。別名で残す
                val backup = MediaLibrary.uniqueName(originalDir, file.name)
                file.copyTo(backup, overwrite = false)
                if (!replace(tmp, file)) {
                    tmp.delete()
                    return false
                }
            } finally {
                tmp.delete()
            }
            log("${file.name} angle=${String.format(Locale.US, "%.2f", angle)}")
            return true
        } catch (t: Throwable) {
            log("ERR ${file.name} ${t.javaClass.simpleName}: ${t.message}")
            return false
        } finally {
            src.recycle()
            out.recycle()
        }
    }

    /**
     * グレー画像 [gray]（幅 [width]・高さ [height]）から補正角を推定する。
     * 主方向が 1° 未満・12° 超、またはピークが中央値の 2.5 倍未満なら null。
     */
    fun estimateAngle(gray: FloatArray, width: Int, height: Int): Float? {
        if (width < 8 || height < 8 || gray.size < width * height) return null
        val hist = DoubleArray(BIN_COUNT)
        var total = 0.0
        for (y in 1 until height - 1) {
            val row = y * width
            for (x in 1 until width - 1) {
                val i = row + x
                val gx = (gray[i - width + 1] + 2f * gray[i + 1] + gray[i + width + 1]) -
                    (gray[i - width - 1] + 2f * gray[i - 1] + gray[i + width - 1])
                val gy = (gray[i + width - 1] + 2f * gray[i + width] + gray[i + width + 1]) -
                    (gray[i - width - 1] + 2f * gray[i - width] + gray[i - width + 1])
                val mag = sqrt((gx * gx + gy * gy).toDouble())
                if (mag < 1.0) continue
                // 勾配に直交するエッジ方向を 90° 周期へ畳む
                var a = Math.toDegrees(atan2(gy.toDouble(), gx.toDouble())) + 90.0
                a %= 90.0
                if (a < 0) a += 90.0
                hist[(a / BIN_DEG).toInt().coerceIn(0, BIN_COUNT - 1)] += mag
                total += mag
            }
        }
        if (total <= 0.0) return null

        // 5 ビン移動平均で平滑化
        val kernel = doubleArrayOf(1.0, 2.0, 3.0, 2.0, 1.0)
        val smooth = DoubleArray(BIN_COUNT)
        for (i in 0 until BIN_COUNT) {
            var s = 0.0
            for (j in -2..2) {
                val k = ((i + j) % BIN_COUNT + BIN_COUNT) % BIN_COUNT
                s += hist[k] * kernel[j + 2]
            }
            smooth[i] = s / 9.0
        }
        var peakIdx = 0
        for (i in 1 until BIN_COUNT) if (smooth[i] > smooth[peakIdx]) peakIdx = i
        val peak = smooth[peakIdx]
        if (peak <= 0.0) return null
        val median = smooth.sorted()[BIN_COUNT / 2]
        if (peak < PEAK_RATIO * median) return null

        // 放物線補間で 0.5° より細かくする
        val left = smooth[(peakIdx - 1 + BIN_COUNT) % BIN_COUNT]
        val right = smooth[(peakIdx + 1) % BIN_COUNT]
        val denom = left - 2.0 * peak + right
        var delta = if (abs(denom) > 1e-12) 0.5 * (left - right) / denom else 0.0
        delta = delta.coerceIn(-0.5, 0.5)
        var angle = (peakIdx + 0.5 + delta) * BIN_DEG
        if (angle >= 45.0) angle -= 90.0
        val a = angle.toFloat()
        if (abs(a) < MIN_ANGLE || abs(a) > MAX_ANGLE) return null
        return a
    }

    /** 長辺 ~512px のグレー画像（画素値 0..255）を作る。 */
    private fun decodeGray(file: File): Triple<FloatArray, Int, Int>? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (max(bounds.outWidth, bounds.outHeight) / sample > 768) sample *= 2
        val bmp = BitmapFactory.decodeFile(
            file.absolutePath,
            BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            },
        ) ?: return null
        val w = bmp.width
        val h = bmp.height
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        bmp.recycle()
        val gray = FloatArray(w * h)
        for (i in px.indices) {
            val p = px[i]
            gray[i] = 0.299f * ((p shr 16) and 0xFF) +
                0.587f * ((p shr 8) and 0xFF) +
                0.114f * (p and 0xFF)
        }
        return Triple(gray, w, h)
    }

    private fun applyExif(src: ExifInterface, jpeg: File) {
        val dst = ExifInterface(jpeg.absolutePath)
        for (tag in COPY_TAGS) {
            runCatching { src.getAttribute(tag)?.let { dst.setAttribute(tag, it) } }
        }
        dst.setAttribute(ExifInterface.TAG_ORIENTATION, "1")
        dst.setAttribute(ExifInterface.TAG_USER_COMMENT, MARKER)
        dst.saveAttributes()
    }

    private fun replace(tmp: File, target: File): Boolean {
        val atomic = runCatching {
            Files.move(
                tmp.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        }.isSuccess
        if (!atomic) {
            val moved = runCatching {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }.isSuccess
            if (!moved) return false
        }
        return true
    }

    /** 保存する EXIF（画像データのオフセット類は除く）。 */
    private val COPY_TAGS by lazy { listOf(
        ExifInterface.TAG_MAKE,
        ExifInterface.TAG_MODEL,
        ExifInterface.TAG_SOFTWARE,
        ExifInterface.TAG_ARTIST,
        ExifInterface.TAG_COPYRIGHT,
        ExifInterface.TAG_IMAGE_DESCRIPTION,
        ExifInterface.TAG_IMAGE_UNIQUE_ID,
        ExifInterface.TAG_DATETIME,
        ExifInterface.TAG_DATETIME_ORIGINAL,
        ExifInterface.TAG_DATETIME_DIGITIZED,
        ExifInterface.TAG_OFFSET_TIME,
        ExifInterface.TAG_OFFSET_TIME_ORIGINAL,
        ExifInterface.TAG_OFFSET_TIME_DIGITIZED,
        ExifInterface.TAG_SUBSEC_TIME,
        ExifInterface.TAG_SUBSEC_TIME_ORIGINAL,
        ExifInterface.TAG_SUBSEC_TIME_DIGITIZED,
        ExifInterface.TAG_EXIF_VERSION,
        ExifInterface.TAG_FLASH,
        ExifInterface.TAG_FOCAL_LENGTH,
        ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM,
        ExifInterface.TAG_F_NUMBER,
        ExifInterface.TAG_APERTURE_VALUE,
        ExifInterface.TAG_MAX_APERTURE_VALUE,
        ExifInterface.TAG_EXPOSURE_TIME,
        ExifInterface.TAG_EXPOSURE_BIAS_VALUE,
        ExifInterface.TAG_EXPOSURE_MODE,
        ExifInterface.TAG_EXPOSURE_PROGRAM,
        ExifInterface.TAG_ISO_SPEED_RATINGS,
        ExifInterface.TAG_ISO_SPEED,
        ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY,
        ExifInterface.TAG_METERING_MODE,
        ExifInterface.TAG_WHITE_BALANCE,
        ExifInterface.TAG_LIGHT_SOURCE,
        ExifInterface.TAG_SCENE_CAPTURE_TYPE,
        ExifInterface.TAG_SCENE_TYPE,
        ExifInterface.TAG_SENSING_METHOD,
        ExifInterface.TAG_COLOR_SPACE,
        ExifInterface.TAG_PIXEL_X_DIMENSION,
        ExifInterface.TAG_PIXEL_Y_DIMENSION,
        ExifInterface.TAG_MAKER_NOTE,
        ExifInterface.TAG_LENS_MAKE,
        ExifInterface.TAG_LENS_MODEL,
        ExifInterface.TAG_LENS_SPECIFICATION,
        ExifInterface.TAG_LENS_SERIAL_NUMBER,
        ExifInterface.TAG_CAMERA_OWNER_NAME,
        ExifInterface.TAG_BODY_SERIAL_NUMBER,
        ExifInterface.TAG_GPS_VERSION_ID,
        ExifInterface.TAG_GPS_LATITUDE,
        ExifInterface.TAG_GPS_LATITUDE_REF,
        ExifInterface.TAG_GPS_LONGITUDE,
        ExifInterface.TAG_GPS_LONGITUDE_REF,
        ExifInterface.TAG_GPS_ALTITUDE,
        ExifInterface.TAG_GPS_ALTITUDE_REF,
        ExifInterface.TAG_GPS_TIMESTAMP,
        ExifInterface.TAG_GPS_DATESTAMP,
        ExifInterface.TAG_GPS_PROCESSING_METHOD,
        ExifInterface.TAG_GPS_SPEED,
        ExifInterface.TAG_GPS_SPEED_REF,
        ExifInterface.TAG_GPS_IMG_DIRECTION,
        ExifInterface.TAG_GPS_IMG_DIRECTION_REF,
        ExifInterface.TAG_GPS_AREA_INFORMATION,
        ExifInterface.TAG_GPS_DOP,
        ExifInterface.TAG_GPS_MEASURE_MODE,
        ExifInterface.TAG_GPS_STATUS,
        ExifInterface.TAG_GPS_SATELLITES,
        ExifInterface.TAG_GPS_TRACK,
        ExifInterface.TAG_GPS_TRACK_REF,
    ) }
}
