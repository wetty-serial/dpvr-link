// SPDX-License-Identifier: Apache-2.0
package io.github.wettyserial.g5.wifi

/** グラス内の 1 ファイル。`kind` は拡張子から決める。 */
data class GlassFile(
    val name: String,
    val path: String,
    val size: Long,
    val kind: Kind,
) {
    enum class Kind { PHOTO, VIDEO, AUDIO }
}

/** 拡張子から種別を決める。未知は写真扱い（3015 は JPG/MP4/WAV のみを返す）。 */
fun mediaKind(name: String): GlassFile.Kind = when (name.substringAfterLast('.', "").lowercase()) {
    "jpg", "jpeg", "png", "heic" -> GlassFile.Kind.PHOTO
    "mp4", "mov", "avi", "mkv" -> GlassFile.Kind.VIDEO
    "wav", "mp3", "aac", "m4a", "opus" -> GlassFile.Kind.AUDIO
    else -> GlassFile.Kind.PHOTO
}

/**
 * グラスが返すファイル名として安全か。`/` `\` `..` 先頭 `.` 制御文字を含む名前は捨てる
 * （`<NAME>` をそのままローカルパスにすると任意パスへ書けてしまう）。
 */
internal fun safeFileName(raw: String): String? {
    val name = raw.trim()
    if (name.isEmpty() || name.length > 255) return null
    if (name.startsWith(".")) return null
    if (name.contains('/') || name.contains('\\') || name.contains("..")) return null
    if (name.any { it.isISOControl() }) return null
    return name
}

/**
 * `?custom=1&cmd=3015` の XML を [GlassFile] に変換する純粋パーサ。
 * `<FILE>` ごとに NAME/SIZE/FPATH を読み、FPATH が無ければ `/DCIM/100HUNTI/<NAME>` とみなす。
 *
 * `<FILELIST>` / `<FILES>` は `<FILE` を含むため、開始タグが `<FILE` そのもの（属性付き可）の
 * ブロックだけを対象にする。`<FILE>` 要素が無い応答のために、NAME/SIZE を出現順で対応させる経路も持つ。
 */
object FileListParser {
    private const val DEFAULT_DIR = "/DCIM/100HUNTI/"

    /** `<FILE ...> … </FILE>` のブロック。`<FILELIST>` には一致しない。 */
    private val FILE_BLOCK = Regex("<FILE(?:\\s[^>]*)?>(.*?)</FILE\\s*>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val NAME_IN_BLOCK = Regex("<NAME>([^<]*)</NAME>", RegexOption.IGNORE_CASE)
    private val SIZE_IN_BLOCK = Regex("<SIZE>([^<]*)</SIZE>", RegexOption.IGNORE_CASE)
    private val PATH_IN_BLOCK = Regex("<FPATH>([^<]*)</FPATH>", RegexOption.IGNORE_CASE)

    fun parse(xml: String): List<GlassFile> {
        if (xml.isBlank()) return emptyList()
        val blocks = FILE_BLOCK.findAll(xml).map { it.groupValues[1] }.toList()
        return if (blocks.isNotEmpty()) blocks.mapNotNull(::fromBlock) else parseByIndex(xml)
    }

    private fun fromBlock(block: String): GlassFile? {
        val name = safeFileName(unescape(NAME_IN_BLOCK.find(block)?.groupValues?.get(1))) ?: return null
        val size = SIZE_IN_BLOCK.find(block)?.groupValues?.get(1)?.trim()?.toLongOrNull() ?: -1L
        val fpath = unescape(PATH_IN_BLOCK.find(block)?.groupValues?.get(1))
        return GlassFile(name, fullPath(fpath, name), size, mediaKind(name))
    }

    private fun parseByIndex(xml: String): List<GlassFile> {
        val names = findAll(xml, "NAME")
        val sizes = findAll(xml, "SIZE")
        val paths = findAll(xml, "FPATH")
        return names.mapIndexedNotNull { k, raw ->
            val name = safeFileName(unescape(raw)) ?: return@mapIndexedNotNull null
            GlassFile(
                name = name,
                path = fullPath(unescape(paths.getOrNull(k)), name),
                size = sizes.getOrNull(k)?.trim()?.toLongOrNull() ?: -1L,
                kind = mediaKind(name),
            )
        }
    }

    private fun findAll(xml: String, name: String): List<String> =
        Regex("<$name>([^<]*)</$name>", RegexOption.IGNORE_CASE).findAll(xml).map { it.groupValues[1] }.toList()

    private fun fullPath(fpath: String, name: String): String = when {
        fpath.startsWith("/") -> fpath
        fpath.contains(":\\") -> "/" + fpath.substringAfter(":\\").replace('\\', '/')
        fpath.isNotBlank() -> "/" + fpath.replace('\\', '/').trimStart('/')
        else -> DEFAULT_DIR + name
    }

    /** XML エンティティを 1 回だけ戻す。`&amp;` を最初に置換すると `&amp;lt;` が二重展開されるため最後に置換する。 */
    private fun unescape(s: String?): String = s.orEmpty()
        .replace("&lt;", "<").replace("&gt;", ">")
        .replace("&quot;", "\"").replace("&apos;", "'")
        .replace("&amp;", "&")
}
