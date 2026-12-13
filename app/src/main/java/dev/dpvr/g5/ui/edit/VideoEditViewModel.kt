package dev.dpvr.g5.ui.edit

import android.graphics.Bitmap
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import dev.dpvr.g5.edit.VideoEditRequest

/**
 * 動画編集の状態保持（設計 §3.3）。
 *
 * 回転で再コンポーズされてもトリム・補正・タブ・保存中フラグを失わない。
 * リクエストとタブは [SavedStateHandle] に載せてプロセス死からも復元し、
 * トリム帯サムネの [Bitmap] は再取得せずに保持して [onCleared] で recycle する。
 */
class VideoEditViewModel(
    private val savedStateHandle: SavedStateHandle,
) : ViewModel() {

    /** 編集対象のファイル名（nav 引数 `fileName`）。 */
    val fileName: String = savedStateHandle.get<String>(KEY_FILE_NAME).orEmpty()

    private val requestState = mutableStateOf(
        VideoEditRequest.fromJson(savedStateHandle.get<String>(KEY_REQUEST_JSON))
            ?: VideoEditRequest(sourceName = fileName),
    )

    /** 書き出しリクエスト（トリム・補正・回転・水平）。 */
    val request: VideoEditRequest get() = requestState.value

    private val toolIndexState =
        mutableIntStateOf(savedStateHandle.get<Int>(KEY_TOOL_INDEX) ?: 0)

    /** 選択中のタブ（0..2）。範囲の丸めは画面側で行う。 */
    var toolIndex: Int
        get() = toolIndexState.intValue
        set(value) {
            if (toolIndexState.intValue == value) return
            toolIndexState.intValue = value
            savedStateHandle[KEY_TOOL_INDEX] = value
        }

    /** 連打によるジョブ重複投入を防ぐ保存中フラグ（回転をまたいで保持）。 */
    var saving: Boolean
        get() = savingState.value
        set(value) {
            savingState.value = value
        }
    private val savingState = mutableStateOf(false)

    private val durationState = mutableLongStateOf(0L)
    val durationMs: Long get() = durationState.longValue

    private val aspectState = mutableFloatStateOf(9f / 16f)
    val videoAspect: Float get() = aspectState.floatValue

    private val thumbsState = mutableStateOf(emptyList<Bitmap>())
    val thumbs: List<Bitmap> get() = thumbsState.value

    private val readyState = mutableStateOf(false)
    val ready: Boolean get() = readyState.value

    private val loadFailedState = mutableStateOf(false)
    val loadFailed: Boolean get() = loadFailedState.value

    /** 操作でリクエストを更新し、復元用に JSON を書き戻す。 */
    fun updateRequest(next: VideoEditRequest) {
        requestState.value = next
        savedStateHandle[KEY_REQUEST_JSON] = next.toJson()
    }

    /** 動画メタデータとサムネの初回読み込み結果。2 回目以降は無視（Bitmap の二重 recycle 防止）。 */
    fun onMediaLoaded(durationMs: Long, videoAspect: Float, thumbs: List<Bitmap>) {
        if (readyState.value) return
        durationState.longValue = durationMs.coerceAtLeast(0L)
        aspectState.floatValue = videoAspect
        thumbsState.value = thumbs
        readyState.value = true
        loadFailedState.value = false
    }

    fun onLoadFailed() {
        loadFailedState.value = true
    }

    /** メタデータで尺が取れなかった場合の補完（`ExoPlayer` の報告値）。 */
    fun onPlayerDuration(reportedMs: Long) {
        if (durationState.longValue <= 0L && reportedMs > 0L) {
            durationState.longValue = reportedMs
        }
    }

    override fun onCleared() {
        thumbsState.value.forEach { if (!it.isRecycled) it.recycle() }
        thumbsState.value = emptyList()
    }

    companion object {
        internal const val KEY_FILE_NAME = "fileName"
        internal const val KEY_REQUEST_JSON = "video_request_json"
        internal const val KEY_TOOL_INDEX = "video_tool_index"
    }
}
