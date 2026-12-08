// SPDX-License-Identifier: Apache-2.0
package io.github.wettyserial.g5.wifi

/**
 * Wi-Fi 転送セッションの段階（純粋な状態機械、[WifiSessionStateTest] で検証）。
 *
 * WifiLock（FULL_HIGH_PERF）・WakeLock・P2P グループ・遅延再接続は [RUNNING] の間だけ持ってよい。
 * 成功・失敗・利用者の停止・プレビュー停止のどの経路でも [FINISHED] へ落としてから
 * `G5WifiClient.teardownLink()` でまとめて解放する（WakeLock のタイムアウト任せにしない）。
 */
enum class WifiSessionPhase {
    /** 走っていない（開始前・完全停止後）。 */
    IDLE,

    /** connect / 探索 / 一覧 / DL のいずれか。ここだけリソースを持つ。 */
    RUNNING,

    /** 畳み終わった。リソースを持っていないことが保証される段階。 */
    FINISHED,
}

/** セッションに効く出来事。 */
enum class WifiSessionEvent {
    /** 転送・ライブ開始。 */
    START,
    /** 接続確定後に一時停止して畳む（stop() / 失敗 / 完了 / プレビュー停止）。 */
    FINISH,
}

/** 遷移。どの段階からでも START で走り出し、FINISH で終了段階へ落ちる。 */
fun WifiSessionPhase.next(event: WifiSessionEvent): WifiSessionPhase = when (event) {
    WifiSessionEvent.START -> WifiSessionPhase.RUNNING
    WifiSessionEvent.FINISH -> WifiSessionPhase.FINISHED
}

/** lock・P2P グループ・遅延再接続を保持してよい段階か。 */
fun WifiSessionPhase.holdsResources(): Boolean = this == WifiSessionPhase.RUNNING
