package dev.dpvr.g5.input

/** タップ判定の結果。 */
enum class TapPattern { SINGLE, DOUBLE, TRIPLE, LONG }

/** 遅延実行を差し替え可能にする（テストでは手動で進める偽タイマーを渡す）。 */
fun interface Scheduler {
    fun post(delayMs: Long, task: () -> Unit): Cancellable
}

fun interface Cancellable {
    fun cancel()
}

/**
 * 1 ボタン分のマルチタップ／長押し判定。Android に依存しない純粋な Kotlin。
 *
 * - DOWN→UP が `longPressMs` 以上なら [TapPattern.LONG]（保留中のタップは捨てる）。
 * - それ未満は押下回数を数え、最後の UP から `windowMs` 経過時点で 1/2/3 回を
 *   [TapPattern.SINGLE]/[TapPattern.DOUBLE]/[TapPattern.TRIPLE] として確定する。
 *   4 回以上は [TapPattern.TRIPLE]。
 */
class TapDetector(
    private val clock: () -> Long,
    private val scheduler: Scheduler,
    private val onPattern: (TapPattern) -> Unit,
    private val windowMs: Long = WINDOW_MS,
    private val longPressMs: Long = LONG_PRESS_MS,
) {
    private var down = false
    private var downAt = 0L
    private var count = 0
    private var pending: Cancellable? = null

    fun down() {
        val now = clock()
        if (down) {
            // UP を取りこぼしたまま次の DOWN が来た場合は、古い押下を捨てて新しい押下として扱う。
            // 捨てないと次回の UP が「長押し」と誤判定される。
            if (now - downAt < longPressMs) return
            down = false
            pending?.cancel()
            pending = null
        }
        down = true
        downAt = now
        // 窓の途中で次の押下が来たら確定を待つ（回数は続きから数える）
        pending?.cancel()
        pending = null
    }

    fun up() {
        if (!down) return
        down = false
        if (clock() - downAt >= longPressMs) {
            count = 0
            onPattern(TapPattern.LONG)
            return
        }
        count++
        pending?.cancel()
        pending = scheduler.post(windowMs) { fire() }
    }

    /** 保留中のタップを確定させずに捨てる（サービス停止時など）。 */
    fun reset() {
        pending?.cancel()
        pending = null
        count = 0
        down = false
    }

    private fun fire() {
        pending = null
        val n = count
        count = 0
        when {
            n <= 0 -> Unit
            n == 1 -> onPattern(TapPattern.SINGLE)
            n == 2 -> onPattern(TapPattern.DOUBLE)
            else -> onPattern(TapPattern.TRIPLE)
        }
    }

    companion object {
        const val WINDOW_MS = 350L
        const val LONG_PRESS_MS = 600L
    }
}
