package dev.dpvr.g5.wifi

import android.content.Context
import android.media.MediaMetadataRetriever
import androidx.exifinterface.media.ExifInterface
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.ReturnCode
import dev.dpvr.g5.core.LocationLog
import dev.dpvr.g5.core.LocationRecord
import dev.dpvr.g5.core.findNearestLocation
import dev.dpvr.g5.core.formatIso6709Location
import dev.dpvr.g5.core.parseIso6709Location
import io.github.wettyserial.g5.G5Log
import io.github.wettyserial.g5.wifi.GlassFile
import java.io.File
import java.text.SimpleDateFormat
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * ダウンロード済みメディア（JPG / MP4）へ [LocationLog] の位置情報を書き込む。
 * 既に位置が入っているファイルは触らない。WAV 等の非対象形式は何もしない。
 */
object MediaLocationTagger {

    private fun log(s: String) = G5Log.i("LOC-TAG $s")

    /** 未処理の JPG / MP4 に位置メタデータを書き込む。書き込んだら true。 */
    fun tagIfNeeded(ctx: Context, file: File): Boolean {
        if (!file.isFile || file.name.startsWith(".")) return false
        val ext = file.extension.lowercase(Locale.US)
        if (ext != "jpg" && ext != "jpeg" && ext != "mp4") return false
        val records = LocationLog.readRecords(ctx)
        if (records.isEmpty()) return false
        return when (ext) {
            "jpg", "jpeg" -> tagJpeg(file, records)
            "mp4" -> tagMp4(file, records)
            else -> false
        }
    }

    /** ギャラリープレビュー用: ファイルに埋め込まれた位置（緯度, 経度）を読む。無ければ null。 */
    fun readLocation(file: File, kind: GlassFile.Kind): Pair<Double, Double>? {
        if (!file.isFile) return null
        return when (kind) {
            GlassFile.Kind.PHOTO -> runCatching {
                val latLong = ExifInterface(file.absolutePath).latLong ?: return null
                latLong[0] to latLong[1]
            }.getOrNull()
            GlassFile.Kind.VIDEO -> readMp4Location(file)
            GlassFile.Kind.AUDIO -> null
        }
    }

    private fun tagJpeg(file: File, records: List<LocationRecord>): Boolean {
        val exif = runCatching { ExifInterface(file.absolutePath) }.getOrNull() ?: return false
        // 既に GPS があれば触らない
        if (exif.latLong != null) return false
        val captureMs = parseExifDateTime(
            exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL),
            exif.getAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL),
        ) ?: parseTimestampFromFileName(file.name)
            ?: file.lastModified().takeIf { it > 0L }
            ?: return false
        val loc = findNearestLocation(records, captureMs) ?: return false
        val modified = file.lastModified()
        return runCatching {
            exif.setLatLong(loc.lat, loc.lon)
            val utc = TimeZone.getTimeZone("UTC")
            val dateFmt = SimpleDateFormat("yyyy:MM:dd", Locale.US).apply { timeZone = utc }
            val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US).apply { timeZone = utc }
            val d = Date(loc.epochMs)
            exif.setAttribute(ExifInterface.TAG_GPS_DATESTAMP, dateFmt.format(d))
            exif.setAttribute(ExifInterface.TAG_GPS_TIMESTAMP, timeFmt.format(d))
            loc.altitudeM?.let { exif.setAltitude(it) }
            exif.saveAttributes()
            if (modified > 0L) file.setLastModified(modified)
            log("jpg ${file.name} -> ${String.format(Locale.US, "%.4f,%.4f", loc.lat, loc.lon)}")
            true
        }.onFailure {
            log("jpg ERR ${file.name} ${it.javaClass.simpleName}: ${it.message}")
        }.getOrDefault(false)
    }

    private fun tagMp4(file: File, records: List<LocationRecord>): Boolean {
        val meta = readMp4Meta(file) ?: return false
        // 既に位置（METADATA_KEY_LOCATION）があれば触らない
        if (!meta.location.isNullOrBlank()) return false
        val captureMs = parseMp4Date(meta.date)
            ?: parseTimestampFromFileName(file.name)
            ?: file.lastModified().takeIf { it > 0L }
            ?: return false
        val loc = findNearestLocation(records, captureMs) ?: return false
        val locationTag = formatIso6709Location(loc.lat, loc.lon)
        // 一覧に出さないよう「.」始まりの一時名へ書いて成功時のみ置き換える
        val tmp = File(file.parentFile, ".${file.nameWithoutExtension}.gps.mp4")
        val modified = file.lastModified()
        return try {
            val session = FFmpegKit.executeWithArguments(
                arrayOf(
                    "-y",
                    "-i", file.absolutePath,
                    "-map", "0",
                    "-c", "copy",
                    "-metadata", "location=$locationTag",
                    "-movflags", "+faststart",
                    tmp.absolutePath,
                ),
            )
            if (!ReturnCode.isSuccess(session.returnCode) || tmp.length() <= 0L) {
                log("mp4 failed ${file.name} rc=${session.returnCode}")
                return false
            }
            if (!tmp.renameTo(file)) {
                log("mp4 rename failed ${file.name}")
                return false
            }
            if (modified > 0L) file.setLastModified(modified)
            log("mp4 ${file.name} -> $locationTag")
            true
        } catch (t: Throwable) {
            log("mp4 ERR ${file.name} ${t.javaClass.simpleName}: ${t.message}")
            false
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    private data class Mp4Meta(val date: String?, val location: String?)

    private fun readMp4Meta(file: File): Mp4Meta? {
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(file.absolutePath)
            Mp4Meta(
                date = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DATE),
                location = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_LOCATION),
            )
        } catch (_: Exception) {
            null
        } finally {
            runCatching { mmr.release() }
        }
    }

    private fun readMp4Location(file: File): Pair<Double, Double>? =
        parseIso6709Location(readMp4Meta(file)?.location)
}

/** EXIF の DateTimeOriginal（`yyyy:MM:dd HH:mm:ss`）を epochMs へ変換する。 */
internal fun parseExifDateTime(
    raw: String?,
    offsetRaw: String? = null,
    defaultZone: ZoneId = ZoneId.systemDefault(),
): Long? {
    val s = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val ldt = runCatching { LocalDateTime.parse(s, EXIF_DT_FORMAT) }.getOrNull() ?: return null
    val zone = offsetRaw?.trim()?.takeIf { it.isNotEmpty() }?.let {
        runCatching { ZoneOffset.of(it) }.getOrNull()
    } ?: defaultZone
    return ldt.atZone(zone).toInstant().toEpochMilli()
}

/** MediaMetadataRetriever.METADATA_KEY_DATE（UTC ISO-8601 系）を epochMs へ変換する。 */
internal fun parseMp4Date(raw: String?): Long? {
    val s = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    runCatching { Instant.parse(s).toEpochMilli() }.getOrNull()?.let { return it }
    for (fmt in MP4_DATE_FORMATS) {
        val ldt = runCatching { LocalDateTime.parse(s, fmt) }.getOrNull()
        if (ldt != null) return ldt.toInstant(ZoneOffset.UTC).toEpochMilli()
    }
    return null
}

/** ファイル名中の日時（`yyyyMMdd_HHmmss` / `yyyyMMddHHmmss` 等）をローカル時刻として解釈する。 */
internal fun parseTimestampFromFileName(
    fileName: String,
    zone: ZoneId = ZoneId.systemDefault(),
): Long? {
    val match = FILE_TS_REGEX.find(fileName) ?: return null
    val year = match.groupValues[1].toIntOrNull() ?: return null
    val month = match.groupValues[2].toIntOrNull() ?: return null
    val day = match.groupValues[3].toIntOrNull() ?: return null
    val hour = match.groupValues[4].toIntOrNull() ?: return null
    val minute = match.groupValues[5].toIntOrNull() ?: return null
    val second = match.groupValues[6].toIntOrNull() ?: return null
    return runCatching {
        LocalDateTime.of(year, month, day, hour, minute, second).atZone(zone).toInstant().toEpochMilli()
    }.getOrNull()
}

private val EXIF_DT_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy:MM:dd HH:mm:ss", Locale.US)

private val MP4_DATE_FORMATS: List<DateTimeFormatter> = listOf(
    DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss.SSS'Z'", Locale.US),
    DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'", Locale.US),
    DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss", Locale.US),
    DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US),
    DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.US),
)

private val FILE_TS_REGEX = Regex("(20\\d{2})[_-]?(\\d{2})[_-]?(\\d{2})[_-]?(\\d{2})[_-]?(\\d{2})[_-]?(\\d{2})")
