package dev.dpvr.g5.ui.edit

import android.graphics.Bitmap
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import dev.dpvr.g5.edit.EditHistory
import dev.dpvr.g5.edit.PhotoEditParams

/**
 * 写真編集の状態保持（設計 §3.2）。
 *
 * 回転で再コンポーズされても編集内容を失わないよう、画面の `remember` ではなく
 * ここに状態を持つ。現在値とタブは [SavedStateHandle] にも書き、プロセス死からも復元する。
 * プレビュー [Bitmap] は差し替え時と [onCleared] で recycle する（端末の Bitmap を漏らさない）。
 */
class PhotoEditViewModel(
    private val savedStateHandle: SavedStateHandle,
) : ViewModel() {

    /** 編集対象のファイル名（nav 引数 `fileName`）。 */
    val fileName: String = savedStateHandle.get<String>(KEY_FILE_NAME).orEmpty()

    /** 確定済み（Undo の基準）の値。 */
    private var committed: PhotoEditParams =
        PhotoEditParams.fromJson(savedStateHandle.get<String>(KEY_PARAMS_JSON))
            ?: PhotoEditParams.DEFAULT

    private val paramsState = mutableStateOf(committed)

    /** 表示中の値（スライダ・切抜ドラッグ中は未確定でも先行して更新する）。 */
    val params: PhotoEditParams get() = paramsState.value

    private val undoStack = ArrayDeque<PhotoEditParams>()
    private val redoStack = ArrayDeque<PhotoEditParams>()

    private val canUndoState = mutableStateOf(false)
    val canUndo: Boolean get() = canUndoState.value

    private val canRedoState = mutableStateOf(false)
    val canRedo: Boolean get() = canRedoState.value

    private val toolIndexState =
        mutableIntStateOf(savedStateHandle.get<Int>(KEY_TOOL_INDEX) ?: 0)

    /** 選択中のタブ（0..3）。範囲の丸めは画面側で行う。 */
    var toolIndex: Int
        get() = toolIndexState.intValue
        set(value) {
            if (toolIndexState.intValue == value) return
            toolIndexState.intValue = value
            savedStateHandle[KEY_TOOL_INDEX] = value
        }

    private val comparingState = mutableStateOf(false)

    /** `比較` 長押し中か（回転でポインタが切れても finally で false に戻る）。 */
    var comparing: Boolean
        get() = comparingState.value
        set(value) {
            comparingState.value = value
        }

    private val previewState = mutableStateOf<Bitmap?>(null)

    /** デコード済みプレビュー。 */
    val preview: Bitmap? get() = previewState.value

    private val loadFailedState = mutableStateOf(false)
    val loadFailed: Boolean get() = loadFailedState.value

    /** ドラッグ中など、履歴に積まない表示値の更新。 */
    fun updateParams(next: PhotoEditParams) {
        paramsState.value = next
        persistParams()
    }

    /** 変更を 1 手として確定する（直前の確定値を Undo に積む）。 */
    fun commitParams(next: PhotoEditParams = params) {
        if (next == committed) return
        if (undoStack.size >= EditHistory.MAX_STEPS) undoStack.removeFirst()
        undoStack.addLast(committed)
        redoStack.clear()
        committed = next
        paramsState.value = next
        canUndoState.value = true
        canRedoState.value = false
        persistParams()
    }

    /** 1 手戻す。履歴が空なら現状維持。 */
    fun undo() {
        if (undoStack.isEmpty()) return
        redoStack.addLast(committed)
        committed = undoStack.removeLast()
        paramsState.value = committed
        canUndoState.value = undoStack.isNotEmpty()
        canRedoState.value = true
        persistParams()
    }

    /** 1 手やり直す。 */
    fun redo() {
        if (redoStack.isEmpty()) return
        if (undoStack.size >= EditHistory.MAX_STEPS) undoStack.removeFirst()
        undoStack.addLast(committed)
        committed = redoStack.removeLast()
        paramsState.value = committed
        canUndoState.value = true
        canRedoState.value = redoStack.isNotEmpty()
        persistParams()
    }

    /** デコード結果を受け取る。null は破損扱い。差し替え時は旧 Bitmap を recycle する。 */
    fun onPreviewLoaded(bitmap: Bitmap?) {
        if (bitmap == null) {
            loadFailedState.value = true
            return
        }
        val previous = previewState.value
        if (previous !== bitmap) previous?.recycle()
        previewState.value = bitmap
        loadFailedState.value = false
    }

    override fun onCleared() {
        previewState.value?.recycle()
        previewState.value = null
    }

    private fun persistParams() {
        savedStateHandle[KEY_PARAMS_JSON] = paramsState.value.toJson()
    }

    companion object {
        internal const val KEY_FILE_NAME = "fileName"
        internal const val KEY_PARAMS_JSON = "photo_params_json"
        internal const val KEY_TOOL_INDEX = "photo_tool_index"
    }
}
