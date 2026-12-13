package dev.dpvr.g5.edit

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** 書出の段階（設計 §3.1 の段階ラベル `解析` / `書出`）。 */
enum class VideoExportPhase { IDLE, ANALYZING, EXPORTING, DONE, FAILED, CANCELLED }

/**
 * 動画書出の現在状態（設計 §4.3.3）。ギャラリー上部バー・編集画面が共通購読する。
 *
 * @param percent 0..100 の全体進捗（Pass 1: 0〜40、Pass 2: 40〜100）
 * @param message 失敗理由（内部ログ用。UI へは出さない）
 */
data class VideoExportState(
    val phase: VideoExportPhase = VideoExportPhase.IDLE,
    val percent: Int = 0,
    val sourceName: String = "",
    val outputName: String = "",
    val message: String? = null,
    val workId: String? = null,
) {
    val isRunning: Boolean get() = phase == VideoExportPhase.ANALYZING || phase == VideoExportPhase.EXPORTING
    val isFinished: Boolean get() = phase == VideoExportPhase.DONE ||
        phase == VideoExportPhase.FAILED ||
        phase == VideoExportPhase.CANCELLED
}

/**
 * 書出進捗の単一の正本（設計 §4.3.3）。`VideoExportWorker` が書き、UI（P5）が読む。
 *
 * WorkManager の `WorkInfo` は 250ms 周期の細かい進捗を運ぶのには重いため、
 * 画面表示はこの `StateFlow`、プロセス外（再起動後）は `WorkInfo` を見る。
 *
 * 全更新は workId 照合付き（P1-33）。旧ジョブの遅延した `cancelled()` / `fail()` が
 * 新規ジョブの状態を壊さない。
 */
object VideoExportStatus {
    private val _state = MutableStateFlow(VideoExportState())
    val state: StateFlow<VideoExportState> = _state.asStateFlow()

    internal fun begin(sourceName: String, workId: String?) {
        _state.value = VideoExportState(
            phase = VideoExportPhase.ANALYZING,
            percent = 0,
            sourceName = sourceName,
            workId = workId,
        )
    }

    internal fun publish(workId: String?, phase: VideoExportPhase, percent: Int, outputName: String? = null) {
        updateFor(workId) {
            // 終端状態に到達した後の遅延進捗は無視する
            if (it.isFinished) {
                it
            } else {
                it.copy(
                    phase = phase,
                    percent = percent.coerceIn(0, 100),
                    outputName = outputName ?: it.outputName,
                )
            }
        }
    }

    internal fun done(workId: String?, outputName: String) {
        updateFor(workId) { it.copy(phase = VideoExportPhase.DONE, percent = 100, outputName = outputName) }
    }

    internal fun fail(workId: String?, message: String) {
        updateFor(workId) { it.copy(phase = VideoExportPhase.FAILED, message = message) }
    }

    internal fun cancelled(workId: String?) {
        updateFor(workId) { it.copy(phase = VideoExportPhase.CANCELLED) }
    }

    /** 画面を閉じた後・次の編集開始前のリセット。 */
    fun clear() {
        _state.value = VideoExportState()
    }

    /** [workId] が現在のジョブと一致するときだけ更新する（IDLE からの初回更新は受け入れる）。 */
    private fun updateFor(workId: String?, block: (VideoExportState) -> VideoExportState) {
        _state.update { current ->
            if (current.workId != null && workId != null && current.workId != workId) {
                current
            } else {
                block(current).copy(workId = current.workId ?: workId)
            }
        }
    }
}
