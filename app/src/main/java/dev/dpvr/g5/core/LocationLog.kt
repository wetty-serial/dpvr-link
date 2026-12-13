package dev.dpvr.g5.core

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.CancellationSignal
import io.github.wettyserial.g5.G5Log
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

/** 記録済みの位置 1 件（JSON Lines の 1 行）。 */
@Serializable
data class LocationRecord(
    val epochMs: Long,
    val lat: Double,
    val lon: Double,
    val accuracyM: Float,
    val altitudeM: Double? = null,
)

/**
 * 連続呼び出しのまとめ判定（純粋関数）。
 * 前回要求から [windowMs] 未満なら true（間引く）。初回（[lastRequestedAtMs] <= 0）は常に false。
 */
internal fun shouldThrottleLocation(
    lastRequestedAtMs: Long,
    nowMs: Long,
    windowMs: Long = LocationLog.THROTTLE_MS,
): Boolean {
    if (lastRequestedAtMs <= 0L) return false
    val elapsed = nowMs - lastRequestedAtMs
    return elapsed in 0L until windowMs
}

/**
 * 撮影時刻 [targetEpochMs] に最も近い位置記録を [maxDiffMs] 以内から選ぶ（純粋関数）。
 * 該当なし・空一覧なら null。
 */
internal fun findNearestLocation(
    records: List<LocationRecord>,
    targetEpochMs: Long,
    maxDiffMs: Long = LocationLog.MAX_MATCH_DIFF_MS,
): LocationRecord? {
    var best: LocationRecord? = null
    var bestDiff = Long.MAX_VALUE
    for (record in records) {
        val diff = abs(record.epochMs - targetEpochMs)
        if (diff <= maxDiffMs && diff < bestDiff) {
            bestDiff = diff
            best = record
        }
    }
    return best
}

/**
 * ffmpeg / MP4 の location メタデータ向け ISO 6709 文字列（符号付き小数 4 桁 + 末尾 `/`）。
 * 例: `(35.6812, 139.7671)` -> `"+35.6812+139.7671/"`。
 */
internal fun formatIso6709Location(lat: Double, lon: Double): String {
    val safeLat = lat.coerceIn(-90.0, 90.0).let { if (it == 0.0) 0.0 else it }
    val safeLon = lon.coerceIn(-180.0, 180.0).let { if (it == 0.0) 0.0 else it }
    return String.format(Locale.US, "%+08.4f%+09.4f/", safeLat, safeLon)
}

/**
 * ISO 6709 形式の location 文字列（例: `+35.6812+139.7671/`、`+35.6812+139.7671+012.3/`）から
 * 緯度・経度を取り出す。解析できなければ null。
 */
internal fun parseIso6709Location(raw: String?): Pair<Double, Double>? {
    if (raw.isNullOrBlank()) return null
    val match = ISO6709_REGEX.find(raw.trim()) ?: return null
    val lat = match.groupValues[1].toDoubleOrNull() ?: return null
    val lon = match.groupValues[2].toDoubleOrNull() ?: return null
    if (lat !in -90.0..90.0 || lon !in -180.0..180.0) return null
    return lat to lon
}

private val ISO6709_REGEX = Regex("^([+-]\\d+(?:\\.\\d+)?)([+-]\\d+(?:\\.\\d+)?)")

/**
 * スマホの位置を時刻つきで `filesDir/location_log.jsonl` へ記録する。
 * Play Services には依存せず Android 標準の [LocationManager] のみを使う。
 * 権限なし・設定 OFF のときは何もせず例外も出さない。
 */
object LocationLog {
    /** 連続要求を 1 回にまとめる間隔（30 秒）。 */
    const val THROTTLE_MS = 30_000L

    /** 撮影時刻との照合許容幅（±10 分）。 */
    const val MAX_MATCH_DIFF_MS = 10L * 60L * 1_000L

    /** getCurrentLocation の待機上限（10 秒）。 */
    private const val CURRENT_TIMEOUT_MS = 10_000L

    /** getLastKnownLocation の有効期限（2 分）。 */
    private const val LAST_KNOWN_MAX_AGE_MS = 2L * 60L * 1_000L

    /** ログ保持期間（7 日）。これより古い行は捨てる。 */
    private const val RETENTION_MS = 7L * 24L * 60L * 60L * 1_000L

    private const val FILE_NAME = "location_log.jsonl"

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }
    private val fileLock = Any()
    private val throttleLock = Any()
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "g5-loc").apply { isDaemon = true } }

    @Volatile private var appContext: Context? = null
    @Volatile private var lastRequestedAtMs: Long = 0L

    /** アプリ起動時に Application Context を登録する。 */
    fun init(ctx: Context) {
        appContext = ctx.applicationContext
    }

    /** 前面位置権限（FINE または COARSE）が付与されているか。 */
    fun hasPermission(ctx: Context): Boolean =
        ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ctx.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    /** 常時位置権限（ACCESS_BACKGROUND_LOCATION）が付与されているか。 */
    fun hasBackgroundPermission(ctx: Context): Boolean =
        ctx.checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED

    /** 登録済み Context で非同期に位置を記録する（30 秒以内の連打はまとめる）。 */
    fun recordAsync(reason: String = "") {
        val ctx = appContext ?: return
        recordAsync(ctx, reason)
    }

    /** 非同期に位置を 1 回記録する。設定 OFF・権限なし・30 秒以内の重複は何もしない。 */
    fun recordAsync(ctx: Context, reason: String = "") {
        val c = ctx.applicationContext
        if (appContext == null) appContext = c
        if (!SettingsRepository.get(c).settings.value.locationLog) return
        if (!hasPermission(c)) return
        val now = System.currentTimeMillis()
        synchronized(throttleLock) {
            if (shouldThrottleLocation(lastRequestedAtMs, now)) return
            lastRequestedAtMs = now
        }
        io.execute {
            runCatching { fetchAndAppend(c, reason) }
                .onFailure { G5Log.i("LOC ERR ${it.javaClass.simpleName}: ${it.message}") }
        }
    }

    /**
     * 同期的に直近の有効位置を返す（ライブ録画開始時の MediaMuxer.setLocation 用）。
     * 2 分以内の getLastKnownLocation を優先し、無ければログ内の ±10 分以内の直近値を返す。
     */
    fun lastKnownLocation(ctx: Context): LocationRecord? {
        val c = ctx.applicationContext
        if (!SettingsRepository.get(c).settings.value.locationLog) return null
        if (!hasPermission(c)) return null
        val now = System.currentTimeMillis()
        val recent = runCatching { getRecentLastKnown(c, now) }.getOrNull()
        if (recent != null) return recent.toRecord(now)
        return findNearestLocation(readRecords(c), now)
    }

    /** 撮影時刻 [targetEpochMs] に最も近い記録（±10 分以内）を返す。 */
    fun findNearest(ctx: Context, targetEpochMs: Long): LocationRecord? =
        findNearestLocation(readRecords(ctx), targetEpochMs)

    /** 保存済みの位置記録をすべて読む（壊れた行は無視）。 */
    fun readRecords(ctx: Context): List<LocationRecord> = synchronized(fileLock) {
        val file = logFile(ctx)
        if (!file.isFile) return emptyList()
        runCatching {
            file.readLines().mapNotNull { line ->
                val trimmed = line.trim()
                if (trimmed.isEmpty()) null
                else runCatching { json.decodeFromString<LocationRecord>(trimmed) }.getOrNull()
            }
        }.getOrDefault(emptyList())
    }

    @SuppressLint("MissingPermission")
    private fun fetchAndAppend(ctx: Context, reason: String) {
        if (!hasPermission(ctx)) return
        val lm = ctx.getSystemService(LocationManager::class.java) ?: return
        val provider = selectProvider(lm)
        val location = (if (provider != null) fetchCurrentLocation(lm, provider) else null)
            ?: getRecentLastKnown(ctx, System.currentTimeMillis())
            ?: return
        val now = System.currentTimeMillis()
        val record = location.toRecord(now)
        appendRecord(ctx, record, now)
        G5Log.i(
            "LOC saved reason=$reason provider=${location.provider} " +
                "lat=${String.format(Locale.US, "%.4f", record.lat)} " +
                "lon=${String.format(Locale.US, "%.4f", record.lon)} acc=${record.accuracyM.toInt()}m",
        )
    }

    /** FUSED_PROVIDER があれば優先、無ければ GPS → NETWORK。 */
    private fun selectProvider(lm: LocationManager): String? {
        val providers = runCatching { lm.allProviders }.getOrDefault(emptyList())
        val candidates = listOf(
            LocationManager.FUSED_PROVIDER,
            LocationManager.GPS_PROVIDER,
            LocationManager.NETWORK_PROVIDER,
        )
        for (p in candidates) {
            if (p in providers && runCatching { lm.isProviderEnabled(p) }.getOrDefault(false)) {
                return p
            }
        }
        return null
    }

    @SuppressLint("MissingPermission")
    private fun fetchCurrentLocation(lm: LocationManager, provider: String): Location? {
        val result = AtomicReference<Location?>(null)
        val latch = CountDownLatch(1)
        val signal = CancellationSignal()
        val callbackExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "g5-loc-cb").apply { isDaemon = true }
        }
        return try {
            lm.getCurrentLocation(provider, signal, callbackExecutor) { loc ->
                result.set(loc)
                latch.countDown()
            }
            if (!latch.await(CURRENT_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                signal.cancel()
            }
            result.get()
        } catch (_: SecurityException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        } finally {
            callbackExecutor.shutdownNow()
        }
    }

    @SuppressLint("MissingPermission")
    private fun getRecentLastKnown(ctx: Context, nowMs: Long): Location? {
        if (!hasPermission(ctx)) return null
        val lm = ctx.getSystemService(LocationManager::class.java) ?: return null
        val providers = runCatching { lm.allProviders }.getOrDefault(emptyList())
        val candidates = listOf(
            LocationManager.FUSED_PROVIDER,
            LocationManager.GPS_PROVIDER,
            LocationManager.NETWORK_PROVIDER,
        )
        var freshest: Location? = null
        for (p in candidates) {
            if (p !in providers) continue
            val loc = runCatching { lm.getLastKnownLocation(p) }.getOrNull() ?: continue
            val age = nowMs - loc.time
            if (loc.time > 0L && age in 0L..LAST_KNOWN_MAX_AGE_MS) {
                if (freshest == null || loc.time > freshest.time) {
                    freshest = loc
                }
            }
        }
        return freshest
    }

    private fun Location.toRecord(fallbackEpochMs: Long): LocationRecord = LocationRecord(
        epochMs = if (time > 0L) time else fallbackEpochMs,
        lat = latitude,
        lon = longitude,
        accuracyM = accuracy,
        altitudeM = if (hasAltitude()) altitude else null,
    )

    /** 7 日より古い行を捨てて追記する（一時ファイル経由で安全に置き換え）。 */
    private fun appendRecord(ctx: Context, record: LocationRecord, nowMs: Long) {
        synchronized(fileLock) {
            val file = logFile(ctx)
            val cutoff = nowMs - RETENTION_MS
            val kept = if (file.isFile) {
                runCatching {
                    file.readLines().mapNotNull { line ->
                        val trimmed = line.trim()
                        if (trimmed.isEmpty()) return@mapNotNull null
                        val parsed = runCatching { json.decodeFromString<LocationRecord>(trimmed) }.getOrNull()
                            ?: return@mapNotNull null
                        if (parsed.epochMs >= cutoff) trimmed else null
                    }
                }.getOrDefault(emptyList())
            } else {
                emptyList()
            }
            val lines = kept + json.encodeToString(record)
            val content = lines.joinToString("\n", postfix = "\n")
            val tmp = File(ctx.filesDir, ".$FILE_NAME.tmp")
            try {
                tmp.writeText(content)
                if (!tmp.renameTo(file)) {
                    file.writeText(content)
                }
            } finally {
                if (tmp.exists()) tmp.delete()
            }
        }
    }

    private fun logFile(ctx: Context): File = File(ctx.applicationContext.filesDir, FILE_NAME)
}
