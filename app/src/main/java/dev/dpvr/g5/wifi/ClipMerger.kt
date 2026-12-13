package dev.dpvr.g5.wifi

import io.github.wettyserial.g5.G5Log
import io.github.wettyserial.g5.wifi.G5WifiClient

import android.content.Context
import android.media.MediaMetadataRetriever
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.ReturnCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/** 連続録画クリップ 1 本の判定用情報。 */
internal data class ClipInfo(
    val name: String,
    val startMs: Long,
    val durationMs: Long,
    val width: Int,
    val height: Int,
)

/**
 * 連続録画の MP4 をつなぐ。前クリップ終了の 5 秒以内に次が始まり、解像度も同じ 2 本以上を
 * concat demuxer（ストリームコピー）で 1 本にまとめ、元クリップは `.original/` へ退避する。
 */
object ClipMerger {
    private const val MAX_GAP_MS = 5_000L
    private const val MIN_GAP_MS = -2_000L
    private const val MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000
    private const val MIN_SIZE_RATIO = 0.9

    private val mergeLock = Mutex()

    private fun log(s: String) = G5Log.i("MERGE $s")

    /** 転送が完了するたびに [mergeNewClips] を回す（サービスから 1 回呼ぶ）。 */
    fun observe(ctx: Context, scope: CoroutineScope) {
        val c = ctx.applicationContext
        scope.launch {
            G5WifiClient.transfer.drop(1).collect { st ->
                if (st is G5WifiClient.TransferState.Done) mergeNewClips(c)
            }
        }
    }

    /** 直近 7 日の IMAG*.MP4 を調べて結合する。Mutex で同時実行を防ぐ。 */
    suspend fun mergeNewClips(ctx: Context) {
        val c = ctx.applicationContext
        mergeLock.withLock {
            withContext(Dispatchers.IO) {
                runCatching { mergeNow(c) }
                    .onFailure { log("ERR ${it.javaClass.simpleName}: ${it.message}") }
            }
        }
    }

    /**
     * 開始時刻順のクリップを、間隔 [minGapMs]..[maxGapMs] かつ同解像度で連結する。
     * 2 本以上のグループだけ返す（1 本は結合しない）。
     */
    internal fun groupConsecutive(
        clips: List<ClipInfo>,
        maxGapMs: Long = MAX_GAP_MS,
        minGapMs: Long = MIN_GAP_MS,
    ): List<List<ClipInfo>> {
        if (clips.size < 2) return emptyList()
        val sorted = clips.sortedWith(compareBy({ it.startMs }, { it.name }))
        val groups = mutableListOf<List<ClipInfo>>()
        var current = mutableListOf(sorted.first())
        for (clip in sorted.drop(1)) {
            val prev = current.last()
            val gap = clip.startMs - (prev.startMs + prev.durationMs)
            val sameSize = clip.width == prev.width && clip.height == prev.height
            if (gap in minGapMs..maxGapMs && sameSize) {
                current.add(clip)
            } else {
                if (current.size >= 2) groups.add(current)
                current = mutableListOf(clip)
            }
        }
        if (current.size >= 2) groups.add(current)
        return groups
    }

    private fun mergeNow(ctx: Context) {
        val dir = MediaLibrary.dir(ctx)
        val cutoff = System.currentTimeMillis() - MAX_AGE_MS
        val files = (dir.listFiles() ?: return).filter { f ->
            f.isFile &&
                f.name.startsWith("IMAG", ignoreCase = true) &&
                f.extension.equals("mp4", ignoreCase = true) &&
                !f.name.endsWith("_M.MP4", ignoreCase = true) &&
                !f.name.startsWith(".") &&
                f.lastModified() >= cutoff
        }
        if (files.size < 2) return
        val byName = files.associateBy { it.name }
        val clips = files.mapNotNull { readClip(it) }.sortedWith(compareBy({ it.startMs }, { it.name }))
        val groups = groupConsecutive(clips)
        if (groups.isEmpty()) return
        val originalDir = File(dir, ".original").apply { mkdirs() }
        for (group in groups) mergeGroup(ctx, dir, originalDir, group, byName)
    }

    private fun mergeGroup(
        ctx: Context,
        dir: File,
        originalDir: File,
        group: List<ClipInfo>,
        byName: Map<String, File>,
    ) {
        val srcFiles = group.mapNotNull { byName[it.name] }
        if (srcFiles.size < 2) return
        val stem = srcFiles.first().name.substringBeforeLast('.')
        val outName = "${stem}_M.MP4"
        val out = File(dir, outName)
        if (out.exists() && out.length() > 0) {
            // 前回成功して退避前で止まった場合の後始末
            srcFiles.forEach { moveToOriginal(it, originalDir) }
            log("exists $outName")
            MediaExport.copyAsync(ctx, out)
            return
        }
        if (out.exists()) out.delete()

        val listFile = File(ctx.cacheDir, "merge_${stem}.txt")
        val tmp = File(dir, ".tmp_${stem}_M.mp4")
        try {
            listFile.writeText(
                srcFiles.joinToString("\n") { "file '${it.absolutePath.replace("'", "'\\''")}'" } + "\n",
            )
            val sum = srcFiles.sumOf { it.length() }
            val session = FFmpegKit.executeWithArguments(
                arrayOf(
                    "-y", "-f", "concat", "-safe", "0", "-i", listFile.absolutePath,
                    "-c", "copy", "-movflags", "+faststart", tmp.absolutePath,
                ),
            )
            val ok = ReturnCode.isSuccess(session.returnCode) &&
                tmp.length() > 0 &&
                tmp.length() > (sum * MIN_SIZE_RATIO).toLong()
            if (!ok) {
                log("fail $stem rc=${session.returnCode} size=${tmp.length()}/$sum")
                tmp.delete()
                return
            }
            if (!tmp.renameTo(out)) {
                log("rename fail $outName")
                tmp.delete()
                return
            }
            srcFiles.forEach { moveToOriginal(it, originalDir) }
            log("ok $outName n=${srcFiles.size} bytes=${out.length()}")
            MediaExport.copyAsync(ctx, out)
        } catch (t: Throwable) {
            log("ERR $stem ${t.javaClass.simpleName}: ${t.message}")
            tmp.delete()
        } finally {
            listFile.delete()
        }
    }

    private fun readClip(file: File): ClipInfo? {
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(file.absolutePath)
            val duration = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: return null
            if (duration <= 0L) return null
            val start = parseMp4Date(mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DATE))
                ?: (file.lastModified() - duration)
            ClipInfo(
                name = file.name,
                startMs = start,
                durationMs = duration,
                width = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0,
                height = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0,
            )
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { mmr.release() }
        }
    }

    private fun moveToOriginal(src: File, originalDir: File) {
        // 同名が既にあっても別のファイル（グラスは番号を振り直す）。消さずに別名で残す（実機 2026-12-13）
        val dest = MediaLibrary.uniqueName(originalDir, src.name)
        if (src.renameTo(dest)) return
        runCatching {
            src.copyTo(dest, overwrite = true)
            src.delete()
        }.onFailure { log("move fail ${src.name}") }
    }
}
