package dev.dpvr.g5.input

/**
 * タップ占有（無音クリップ）の再実行制限。
 *
 * 自分の無音も AudioManager からは「再生中」に見えるため、「再生検知 → 無音再生 → 再生検知…」の
 * 自己ループで 1 秒おきに音声経路を起こし続ける恐れがある。ここで
 * - 自分のクリップ再生中と終了後 [SELF_QUIET_MS] は再占有しない
 * - 再占有は最短 [RECLAIM_MIN_INTERVAL_MS] 間隔
 * - 1 セッションで連続 [RECLAIM_MAX] 回まで
 * を保証する。Android 非依存（単体テスト対象）。
 */
class ReclaimGovernor(
    private val minIntervalMs: Long = RECLAIM_MIN_INTERVAL_MS,
    private val maxReclaims: Int = RECLAIM_MAX,
    private val selfQuietMs: Long = SELF_QUIET_MS,
) {
    private var selfUntil = 0L
    private var lastReclaimAt = Long.MIN_VALUE
    private var reclaims = 0

    /** 自分のクリップを鳴らし始めた時刻と長さを記録する。 */
    fun noteSelfClip(now: Long, clipMs: Long) {
        selfUntil = maxOf(selfUntil, now + clipMs + selfQuietMs)
    }

    /** 自分のクリップ再生中・終了直後か（この間に届く再生検知は自分自身）。 */
    fun selfQuiet(now: Long): Boolean = now < selfUntil

    fun canReclaim(now: Long): Boolean =
        !selfQuiet(now) && reclaims < maxReclaims &&
            (lastReclaimAt == Long.MIN_VALUE || now - lastReclaimAt >= minIntervalMs)

    fun noteReclaimed(now: Long) {
        reclaims++
        lastReclaimAt = now
    }

    fun reset() {
        selfUntil = 0L
        lastReclaimAt = Long.MIN_VALUE
        reclaims = 0
    }

    companion object {
        /** 無音クリップ（300ms）後の静穏期間。自分の再生終了通知を確実に捨てる長さ。 */
        const val SELF_QUIET_MS = 2_000L
        const val RECLAIM_MIN_INTERVAL_MS = 30_000L
        const val RECLAIM_MAX = 3
    }
}

/**
 * 再生構成の変化で「他アプリの再生」を確認しに行くべきか。
 * 自分の無音クリップの再生中・終了直後に届く変化は自分自身なので確認しない（自己ループ防止）。
 * （AudioPlaybackConfiguration の clientUid は公開 API ではないため、時間窓で自分の再生を除外する）
 */
internal fun shouldCheckPlayback(now: Long, governor: ReclaimGovernor): Boolean = !governor.selfQuiet(now)
