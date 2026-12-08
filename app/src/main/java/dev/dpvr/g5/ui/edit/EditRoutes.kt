package dev.dpvr.g5.ui.edit

import android.net.Uri

/**
 * 編集画面のルート定義（設計 §3.1 / §5.1）。
 *
 * ファイル名はそのままパスに載せず URL エンコードして渡す。
 */
object EditRoutes {
    const val ARG_NAME = "fileName"

    /** `edit/photo/{fileName}`。 */
    const val PHOTO = "edit/photo/{$ARG_NAME}"

    /** `edit/video/{fileName}`（動画編集 P5 用）。 */
    const val VIDEO = "edit/video/{$ARG_NAME}"

    private const val PREFIX = "edit/"

    fun photo(fileName: String): String = "edit/photo/${Uri.encode(fileName)}"

    fun video(fileName: String): String = "edit/video/${Uri.encode(fileName)}"

    /** 共通 TopAppBar / NavigationBar を隠す画面か。 */
    fun isEdit(route: String?): Boolean = route != null && route.startsWith(PREFIX)

    /** ルート引数から元のファイル名へ戻す。 */
    fun fileName(encoded: String?): String = Uri.decode(encoded.orEmpty())
}
