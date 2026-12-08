package dev.dpvr.g5.ui.theme

import androidx.compose.ui.unit.dp

/**
 * 余白トークン（4dp グリッド）。`ui` 配下の `.padding` / `Arrangement.spacedBy` / `Spacer` /
 * `contentPadding` はすべてここを経由する（直に `N.dp` を書かない）。
 *
 * 使い分け（設計 §3 U4・[design/app-v1-design-final.md]）:
 * - [xs] 4: 小さな組の中（アイコンと文字、行内の密着）
 * - [sm] 8: 同じ行のボタン・チップ同士、ラベルと値、カード内の行間
 * - [md] 12: カード同士・セクション内のブロック間
 * - [lg] 16: 画面左右の余白（page margin）、カード内側、FAB と画面端
 * - [xl] 24: セクション見出しの上、空状態の外周
 */
object Spacing {
    val xs = 4.dp
    val sm = 8.dp
    val md = 12.dp
    val lg = 16.dp
    val xl = 24.dp

    /** FAB・NavigationBar にリスト末尾が隠れないための下端（96dp）。 */
    val fabClearance = 96.dp

    /** 輪・枠の線幅（余白ではないが、直書きの散らばりを避けるためここに置く）。 */
    val stroke = 2.dp
}
