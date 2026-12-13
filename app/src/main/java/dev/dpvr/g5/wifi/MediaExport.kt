package dev.dpvr.g5.wifi

import io.github.wettyserial.g5.G5Log

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import dev.dpvr.g5.core.SettingsRepository
import dev.dpvr.g5.edit.AutoStraighten
import dev.dpvr.g5.edit.PhotoOrientation
import java.io.File
import java.util.concurrent.Executors

/**
 * 取得・録画したメディアを、設定で選んだ SAF フォルダ（ツリー URI）へ複製する。
 * 正本は `filesDir/media` のまま。同名・同サイズが既にあれば飛ばす（何度呼んでも重複しない）。
 * 複製は 1 本のスレッドで順に行う（大きな動画で呼び出し元を待たせない）。
 */
object MediaExport {
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "g5-export").apply { isDaemon = true } }

    private fun log(s: String) = G5Log.i("EXPORT $s")

    /** 1 ファイルを複製する（位置メタデータの書き込みを先に行う。フォルダ未設定なら複製はしない）。 */
    fun copyAsync(ctx: Context, file: File) {
        val c = ctx.applicationContext
        io.execute {
            runCatching { MediaLocationTagger.tagIfNeeded(c, file) }
                .onFailure { log("location tag ERR ${it.javaClass.simpleName}: ${it.message}") }
            runCatching { AutoStraighten.process(c, file) }
                .onFailure { log("straighten ERR ${it.javaClass.simpleName}: ${it.message}") }
            runCatching { copyAll(c, listOf(file)) }
                .onFailure { log("ERR ${it.javaClass.simpleName}: ${it.message}") }
        }
    }

    /**
     * 取り込み済みの写真のうち向き未判定のものを直す（起動時に呼ぶ）。
     * 判定モデルが無ければ取得してから行う。編集ファイルとライブ録画は対象外。
     */
    fun uprightLibraryAsync(ctx: Context) {
        val c = ctx.applicationContext
        io.execute {
            if (!PhotoOrientation.ensureModel(c)) return@execute
            for (m in MediaLibrary.list(c)) {
                val f = m.file
                if (MediaLibrary.isEdited(f.name)) continue
                val fixed = runCatching { AutoStraighten.process(c, f) }
                    .onFailure { log("upright ERR ${f.name} ${it.javaClass.simpleName}: ${it.message}") }
                    .getOrDefault(false)
                if (fixed) runCatching { copyAll(c, listOf(f)) }
            }
        }
    }

    /** 取得済みの全件を複製する（フォルダを選んだ直後に使う）。 */
    fun copyLibraryAsync(ctx: Context, treeUri: String? = null) {
        val c = ctx.applicationContext
        io.execute {
            runCatching { copyAll(c, MediaLibrary.list(c).map { it.file }, treeUri) }
                .onFailure { log("ERR ${it.javaClass.simpleName}: ${it.message}") }
        }
    }

    /** [explicitTree] は保存直後の呼び出し用（設定の StateFlow がまだ古い値のことがある）。 */
    private fun copyAll(ctx: Context, files: List<File>, explicitTree: String? = null) {
        val tree = explicitTree ?: SettingsRepository.get(ctx).settings.value.exportTreeUri
        if (tree.isEmpty() || files.isEmpty()) return
        val treeUri = Uri.parse(tree)
        val rootId = DocumentsContract.getTreeDocumentId(treeUri)
        val parent = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootId)
        val existing = children(ctx, treeUri, rootId)
        val cr = ctx.contentResolver
        var copied = 0
        for (f in files) {
            if (!f.isFile || f.name.startsWith(".")) continue
            if (existing[f.name] == f.length()) continue
            // 同名でサイズ違い（途中で切れた前回の複製など）は消して作り直す
            existing[f.name]?.let { _ ->
                childUri(ctx, treeUri, rootId, f.name)?.let { runCatching { DocumentsContract.deleteDocument(cr, it) } }
            }
            val doc = DocumentsContract.createDocument(cr, parent, mime(f.name), f.name)
            if (doc == null) { log("create failed ${f.name}"); continue }
            val ok = runCatching {
                cr.openOutputStream(doc, "w")!!.use { out -> f.inputStream().use { it.copyTo(out, 256 * 1024) } }
            }.isSuccess
            if (ok) copied++ else { log("write failed ${f.name}"); runCatching { DocumentsContract.deleteDocument(cr, doc) } }
        }
        if (copied > 0) log("copied $copied")
    }

    /** フォルダ直下の 名前 → サイズ。 */
    private fun children(ctx: Context, treeUri: Uri, parentId: String): Map<String, Long> {
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentId)
        val cols = arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_SIZE)
        val out = HashMap<String, Long>()
        ctx.contentResolver.query(uri, cols, null, null, null)?.use { c ->
            while (c.moveToNext()) out[c.getString(0) ?: continue] = if (c.isNull(1)) -1L else c.getLong(1)
        }
        return out
    }

    private fun childUri(ctx: Context, treeUri: Uri, parentId: String, name: String): Uri? {
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentId)
        val cols = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME)
        ctx.contentResolver.query(uri, cols, null, null, null)?.use { c ->
            while (c.moveToNext()) {
                if (c.getString(1) == name) return DocumentsContract.buildDocumentUriUsingTree(treeUri, c.getString(0))
            }
        }
        return null
    }

    private fun mime(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "mp4" -> "video/mp4"
        "mov" -> "video/quicktime"
        "wav" -> "audio/wav"
        "m4a", "aac" -> "audio/mp4"
        else -> "application/octet-stream"
    }
}
