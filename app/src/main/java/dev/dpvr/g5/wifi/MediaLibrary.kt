package dev.dpvr.g5.wifi

import io.github.wettyserial.g5.wifi.GlassFile
import io.github.wettyserial.g5.wifi.mediaKind

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 端末に取得済みの 1 ファイル。`file` は `filesDir/media` 配下。
 * [modified]・[size] は一覧を作った時点の値。同じ名前で中身が変わったとき（グラスの番号振り直し・
 * 手振れ補正の置き換え）に別物として扱い、サムネを作り直させるために持つ。
 */
data class LocalMedia(
    val file: File,
    val kind: GlassFile.Kind,
    val modified: Long = file.lastModified(),
    val size: Long = file.length(),
) {
    /** 編集で生成したファイルか（設計 §4.1）。 */
    val isEdited: Boolean get() = MediaLibrary.isEdited(file.name)

    /** ライブ録画（`LIVE_yyyyMMdd_HHmmss.mp4`）か。グラス側に無いので未取得件数に数えない。 */
    val isLiveRecording: Boolean get() = MediaLibrary.isLiveRecording(file.name)
}

/** 取得済みファイルの置き場（`filesDir/media`）と一覧。 */
object MediaLibrary {
    /** 編集ファイルの末尾に付く連番（`_edit_yyyyMMdd_HHmmss`）。 */
    private val EDIT_SUFFIX = Regex("_edit_\\d{8}_\\d{6}$")
    private const val EDIT_STAMP = "yyyyMMdd_HHmmss"
    private const val TEMP_STAMP = "yyyyMMdd_HHmmss_SSS"

    fun dir(ctx: Context): File = File(ctx.filesDir, "media").apply { mkdirs() }

    fun list(ctx: Context): List<LocalMedia> = (dir(ctx).listFiles() ?: emptyArray())
        .filter { it.isFile && !it.name.startsWith(".") }
        .sortedByDescending { it.lastModified() }
        .map { LocalMedia(it, mediaKind(it.name)) }

    /** グラス側のフルパス（削除 0x4003 の `str=` に渡す形）。 */
    fun remotePath(name: String): String = "/DCIM/100HUNTI/$name"

    /** ライブ録画の接頭辞（[dev.dpvr.g5.stream] の録画名と一致させる）。 */
    private const val LIVE_PREFIX = "LIVE_"

    /** ライブ録画のファイル名か。 */
    fun isLiveRecording(fileName: String): Boolean = fileName.startsWith(LIVE_PREFIX, ignoreCase = true)

    /** ファイル名に `_edit_` を含むか（設計 §4.1）。 */
    fun isEdited(fileName: String): Boolean =
        fileName.substringBeforeLast('.', fileName).contains("_edit_")

    /** 元ファイル名から編集前の stem を取り出す。既存の `_edit_日時` は剥がして肥大化を防ぐ。 */
    fun editedStem(sourceName: String): String =
        sourceName.substringBeforeLast('.', sourceName).replace(EDIT_SUFFIX, "")

    /** 確定ファイル名 `<stem>_edit_<yyyyMMdd_HHmmss>.<ext>` を組み立てる（設計 §4.1）。 */
    fun editedFileName(sourceName: String, ext: String, timestamp: String): String =
        "${editedStem(sourceName)}_edit_$timestamp.${ext.trimStart('.')}"

    /** 一時ファイル名 `.tmp_<yyyyMMdd_HHmmss_SSS>.<ext>` を組み立てる（設計 §4.1）。 */
    fun tempFileName(ext: String, timestamp: String): String =
        ".tmp_$timestamp.${ext.trimStart('.')}"

    /** 元ファイル [source] から新しい編集ファイルを `filesDir/media/` に用意する（中身は未書込）。 */
    fun newEditedFile(ctx: Context, source: File, ext: String): File =
        uniqueName(dir(ctx), editedFileName(source.name, ext, stamp(EDIT_STAMP)))

    /** 原子的保存のための一時ファイルを `filesDir/media/` に用意する（中身は未書込）。 */
    fun tempFile(ctx: Context, ext: String): File =
        uniqueName(dir(ctx), tempFileName(ext, stamp(TEMP_STAMP)))

    /**
     * 同名ファイルが既にあれば `_2`, `_3` … を挟んだ名前の [File] を返す（作成はしない）。
     * 秒・ミリ秒の刻みが同じ 2 件でも上書きしない。
     */
    fun uniqueName(dir: File, name: String): File {
        var candidate = File(dir, name)
        if (!candidate.exists()) return candidate
        val stem = name.substringBeforeLast('.', name)
        val ext = name.substringAfterLast('.', "")
        var n = 2
        while (candidate.exists()) {
            candidate = File(dir, if (ext.isEmpty()) "${stem}_$n" else "${stem}_$n.$ext")
            n++
        }
        return candidate
    }

    private fun stamp(pattern: String): String =
        SimpleDateFormat(pattern, Locale.US).format(Date())
}
