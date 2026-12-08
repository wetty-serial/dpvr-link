package dev.dpvr.g5.stream

/**
 * RTSP セッションが切れたときの復帰方針（純粋ロジック、[LiveRecoveryPolicyTest] で検証）。
 * P2P は張ったまま、`cmd=3001` と RTSP のやり直しだけを [maxAttempts] 回まで一定間隔で試す。
 * [nextDelay] が null を返したら諦めて Failed にしてよい。
 *
 * `startPreview()`（UI スレッド）と `recoverRtsp()`（コルーチン）から触るので、状態は [lock] で守る。
 */
class LiveRecoveryPolicy(
    private val maxAttempts: Int = 3,
    private val delayMs: Long = 2_000L,
) {
    private val lock = Any()
    private var count = 0

    /** これまでに予約した試行回数。 */
    val attempts: Int get() = synchronized(lock) { count }

    /** 復帰中か（UI を Failed に落とさない判断に使う）。 */
    val active: Boolean get() = synchronized(lock) { count > 0 }

    /** 次の試行までの待ち時間。上限に達していたら null。 */
    fun nextDelay(): Long? = synchronized(lock) {
        if (count >= maxAttempts) return null
        count++
        delayMs
    }

    /** 復帰できたので回数を戻す。 */
    fun reset() {
        synchronized(lock) { count = 0 }
    }

    /** 使い切ったか（次が無い）。 */
    val exhausted: Boolean get() = synchronized(lock) { count >= maxAttempts }
}
