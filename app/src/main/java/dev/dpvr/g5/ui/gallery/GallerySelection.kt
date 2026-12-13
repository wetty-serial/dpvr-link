package dev.dpvr.g5.ui.gallery

import io.github.wettyserial.g5.wifi.GlassFile

/** ギャラリー複数選択と共有 MIME 判定の純粋ロジック。 */
internal object GallerySelection {
    /** 指定パスの選択状態を切り替える。 */
    fun toggle(selected: Set<String>, path: String): Set<String> =
        if (path in selected) selected - path else selected + path

    /** 表示中の全件が選択済みなら解除し、そうでなければ表示中の全件を選択する。 */
    fun toggleAll(selected: Set<String>, visiblePaths: Collection<String>): Set<String> {
        if (visiblePaths.isEmpty()) return emptySet()
        val visible = visiblePaths.toSet()
        return if (visible.all { it in selected }) emptySet() else visible
    }

    /** 表示対象から外れたパスを選択集合から除く。 */
    fun prune(selected: Set<String>, visiblePaths: Collection<String>): Set<String> {
        if (selected.isEmpty()) return emptySet()
        val visible = visiblePaths.toSet()
        return selected.filterTo(LinkedHashSet()) { it in visible }
    }

    /** 共有 MIME を判定する（写真のみ image/*、動画のみ video/*、音声のみ audio/*、混在または空は */*）。 */
    fun shareMimeType(kinds: Collection<GlassFile.Kind>): String {
        val distinct = kinds.toSet()
        if (distinct.size != 1) return "*/*"
        return when (distinct.first()) {
            GlassFile.Kind.PHOTO -> "image/*"
            GlassFile.Kind.VIDEO -> "video/*"
            GlassFile.Kind.AUDIO -> "audio/*"
        }
    }
}
