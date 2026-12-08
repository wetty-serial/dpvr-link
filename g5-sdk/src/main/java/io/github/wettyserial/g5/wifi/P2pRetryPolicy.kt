// SPDX-License-Identifier: Apache-2.0
package io.github.wettyserial.g5.wifi

/**
 * Wi-Fi P2P の connect 失敗に対する後退方針（純粋ロジック、[P2pRetryPolicyTest] で検証）。
 *
 * 最初の connect は今までどおり即時（実機で通っている経路を変えない）。失敗が返ったときだけ
 * [BACKOFF_MS] 待ってから探索し直し、[fullResetAfter] 回続けて失敗したら呼び出し側が
 * グループ削除とチャネル初期化を挟む。対象は「待てば直る」失敗だけで、
 * それ以外（P2P 非対応など）は今までどおり呼び出し側のタイムアウトに任せる。
 */
class P2pRetryPolicy(
    private val fullResetAfter: Int = 3,
) {
    init {
        // 0 だと `streak % fullResetAfter` が ArithmeticException になる（設定値の取り違えを早期に落とす）
        require(fullResetAfter > 0) { "fullResetAfter must be > 0: $fullResetAfter" }
    }

    enum class Step { BACKOFF, FULL_RESET }

    /** 連続失敗回数。リンク確立で [onConnected] が 0 に戻す。 */
    var streak = 0
        private set

    /** 待ってからやり直す価値のある失敗か。0=ERROR, 2=BUSY（WifiP2pManager の定数）。 */
    fun isRetryable(reason: Int): Boolean = reason == REASON_ERROR || reason == REASON_BUSY

    /** connect 失敗を通報する。対象外なら null（既存の 25 秒タイムアウトに任せる）。 */
    fun onFailure(reason: Int): Step? {
        if (!isRetryable(reason)) return null
        streak++
        return if (streak % fullResetAfter == 0) Step.FULL_RESET else Step.BACKOFF
    }

    fun onConnected() {
        streak = 0
    }

    companion object {
        /** connect 失敗後に空ける時間（すぐ投げ直すと reason=0 を繰り返しやすい）。 */
        const val BACKOFF_MS = 3_000L
        /** WifiP2pManager.ERROR */
        private const val REASON_ERROR = 0
        /** WifiP2pManager.BUSY */
        private const val REASON_BUSY = 2
    }
}
