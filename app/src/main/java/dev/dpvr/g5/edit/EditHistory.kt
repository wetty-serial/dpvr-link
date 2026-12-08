package dev.dpvr.g5.edit

/**
 * 写真編集の Undo 履歴（設計 §3.2）。最大 [MAX_STEPS] 手まで保持する。
 *
 * 値の変更を確定するたび（スライダの `onValueChangeFinished`・ボタン押下・
 * フィルタ選択・自動補正）に [commit] して積み、`元に戻す` で [undo] する。
 * 上限を超えたら最も古い履歴から捨てる。
 */
class EditHistory(private val limit: Int = MAX_STEPS) {

    init {
        require(limit >= 1) { "limit must be >= 1: $limit" }
    }

    private val undoStack = ArrayDeque<PhotoEditParams>()

    /** 現在のパラメータ。 */
    var current: PhotoEditParams = PhotoEditParams.DEFAULT
        private set

    /** 積める残り手数ではなく、現在の履歴の深さ。 */
    val size: Int get() = undoStack.size

    val canUndo: Boolean get() = undoStack.isNotEmpty()

    /** 変更後の状態 [next] を確定する。直前の状態を 1 手として積み、[next] を返す。 */
    fun commit(next: PhotoEditParams): PhotoEditParams {
        if (next == current) return current
        if (undoStack.size >= limit) undoStack.removeFirst()
        undoStack.addLast(current)
        current = next
        return current
    }

    /** 1 手戻し、戻した後のパラメータを返す。履歴が空なら現状を返す。 */
    fun undo(): PhotoEditParams {
        if (undoStack.isEmpty()) return current
        current = undoStack.removeLast()
        return current
    }

    /** 初期状態へ。履歴も破棄する。 */
    fun clear() {
        undoStack.clear()
        current = PhotoEditParams.DEFAULT
    }

    companion object {
        /** `元に戻す` の上限（設計 §3.2）。 */
        const val MAX_STEPS = 20
    }
}
