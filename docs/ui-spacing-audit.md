# UI 余白（spacing）実測 — 現状の棚卸し

対象: `app/src/main/java/dev/dpvr/g5/ui/**/*.kt`（24 ファイル）。
集計方法: 次の 4 形式に現れる `N.dp` を 1 件ずつ数える（値の合計 212 件）。

- `.padding(...)` — 119 件（`horizontal` / `vertical` / `start` など方向引数も 1 件ずつ）
- `Arrangement.spacedBy(...)` — 43 件
- `Spacer(Modifier.height|width|size(...))` — 39 件
- `contentPadding = PaddingValues(...)` — 11 件

画面側の Composable（Stateless 化した `*Content`）も含む。ダイアログ・シート内も含む。

## 値 → 件数（全体）

| dp | 件数 | 内訳（padding / spacedBy / Spacer / contentPadding） | 主なファイル |
|---|---|---|---|
| 8dp | 65 | 29 / 17 / 16 / 3 | ai/AiScreen.kt (13), edit/PhotoEditScreen.kt (10), gallery/GalleryScreen.kt (10), edit/VideoEditScreen.kt (9) |
| 16dp | 42 | 37 / 0 / 4 / 1 | settings/AiSettingsScreen.kt (8), gallery/GalleryScreen.kt (7), live/LiveScreen.kt (6), home/HomeScreen.kt (5) |
| 12dp | 31 | 17 / 10 / 4 / 0 | live/LiveScreen.kt (7), edit/VideoEditScreen.kt (6), edit/PhotoEditScreen.kt (5), ai/AiScreen.kt (4) |
| 4dp | 29 | 16 / 5 / 8 / 0 | gallery/GalleryScreen.kt (8), edit/PhotoEditScreen.kt (4), edit/VideoEditScreen.kt (3), settings/AiSettingsScreen.kt (2) |
| 6dp | 18 | 7 / 5 / 6 / 0 | settings/AiSettingsScreen.kt (6), ai/AiScreen.kt (4), edit/PhotoEditScreen.kt (2), gallery/GalleryScreen.kt (2) |
| 2dp | 7 | 3 / 4 / 0 / 0 | gallery/GalleryScreen.kt (3), edit/VideoEditScreen.kt (2), edit/PhotoEditScreen.kt (1), home/HomeScreen.kt (1) |
| 24dp | 7 | 4 / 0 / 0 / 3 | ai/AiScreen.kt (2), settings/ActionSettingsScreen.kt (1), settings/DeviceSettingsScreen.kt (1), settings/InputTestScreen.kt (1) |
| 10dp | 6 | 3 / 2 / 0 / 1 | home/HomeScreen.kt (2), settings/DeviceSettingsScreen.kt (1), settings/StreamSettingsScreen.kt (1), ai/AiScreen.kt (1) |
| 32dp | 5 | 2 / 0 / 1 / 2 | settings/AiSettingsScreen.kt (1), settings/InfoSettingsScreen.kt (1), gallery/GalleryScreen.kt (1), ai/HistorySheet.kt (1) |
| 96dp | 2 | 1 / 0 / 0 / 1 | settings/StreamSettingsScreen.kt (2) |

## 形式別

### .padding() — 119 件

| dp | 件数 | 主なファイル |
|---|---|---|
| 16dp | 37 | settings/AiSettingsScreen.kt (8), gallery/GalleryScreen.kt (6), live/LiveScreen.kt (5), settings/InfoSettingsScreen.kt (4) |
| 8dp | 29 | ai/AiScreen.kt (8), edit/VideoEditScreen.kt (6), edit/PhotoEditScreen.kt (5), settings/AiSettingsScreen.kt (3) |
| 12dp | 17 | edit/VideoEditScreen.kt (6), edit/PhotoEditScreen.kt (5), ai/AiScreen.kt (3), settings/DeviceSettingsScreen.kt (2) |
| 4dp | 16 | gallery/GalleryScreen.kt (4), edit/VideoEditScreen.kt (2), settings/AiSettingsScreen.kt (2), settings/DeviceSettingsScreen.kt (2) |
| 6dp | 7 | settings/AiSettingsScreen.kt (5), ai/AiScreen.kt (2) |
| 24dp | 4 | ai/AiScreen.kt (2), ai/HistorySheet.kt (1), live/LiveScreen.kt (1) |
| 2dp | 3 | edit/PhotoEditScreen.kt (1), edit/VideoEditScreen.kt (1), gallery/GalleryScreen.kt (1) |
| 10dp | 3 | settings/DeviceSettingsScreen.kt (1), ai/AiScreen.kt (1), ai/HistorySheet.kt (1) |
| 32dp | 2 | gallery/GalleryScreen.kt (1), live/LiveScreen.kt (1) |
| 96dp | 1 | settings/StreamSettingsScreen.kt (1) |

### Arrangement.spacedBy() — 43 件

| dp | 件数 | 主なファイル |
|---|---|---|
| 8dp | 17 | live/LiveScreen.kt (5), edit/PhotoEditScreen.kt (3), gallery/GalleryScreen.kt (3), settings/DeviceSettingsScreen.kt (2) |
| 12dp | 10 | live/LiveScreen.kt (5), home/HomeScreen.kt (3), settings/AiSettingsScreen.kt (1), settings/DeviceSettingsScreen.kt (1) |
| 6dp | 5 | edit/PhotoEditScreen.kt (2), edit/VideoEditScreen.kt (1), settings/AiSettingsScreen.kt (1), ai/AiScreen.kt (1) |
| 4dp | 5 | gallery/GalleryScreen.kt (3), home/HomeScreen.kt (1), ai/AiScreen.kt (1) |
| 2dp | 4 | gallery/GalleryScreen.kt (2), edit/VideoEditScreen.kt (1), home/HomeScreen.kt (1) |
| 10dp | 2 | settings/StreamSettingsScreen.kt (1), home/HomeScreen.kt (1) |

### Spacer(Modifier.height/width/size) — 39 件

| dp | 件数 | 主なファイル |
|---|---|---|
| 8dp | 16 | ai/AiScreen.kt (5), gallery/GalleryScreen.kt (3), edit/PhotoEditScreen.kt (2), edit/VideoEditScreen.kt (2) |
| 4dp | 8 | edit/PhotoEditScreen.kt (3), live/LiveScreen.kt (2), MediaThumbnail.kt (1), edit/VideoEditScreen.kt (1) |
| 6dp | 6 | gallery/GalleryScreen.kt (2), home/HomeScreen.kt (2), ai/AiScreen.kt (1), live/LiveScreen.kt (1) |
| 12dp | 4 | live/LiveScreen.kt (2), gallery/GalleryScreen.kt (1), ai/AiScreen.kt (1) |
| 16dp | 4 | gallery/GalleryScreen.kt (1), home/HomeScreen.kt (1), ai/AiScreen.kt (1), live/LiveScreen.kt (1) |
| 32dp | 1 | ai/HistorySheet.kt (1) |

### contentPadding = PaddingValues() — 11 件

| dp | 件数 | 主なファイル |
|---|---|---|
| 24dp | 3 | settings/ActionSettingsScreen.kt (1), settings/DeviceSettingsScreen.kt (1), settings/InputTestScreen.kt (1) |
| 8dp | 3 | settings/SettingsScreen.kt (1), gallery/GalleryScreen.kt (1), home/HomeScreen.kt (1) |
| 32dp | 2 | settings/AiSettingsScreen.kt (1), settings/InfoSettingsScreen.kt (1) |
| 96dp | 1 | settings/StreamSettingsScreen.kt (1) |
| 16dp | 1 | home/HomeScreen.kt (1) |
| 10dp | 1 | home/HomeScreen.kt (1) |

## 読み取れること

- 使われている値は 8 / 16 / 12 / 4 / 6 / 2 / 24 / 10 / 32 / 96 dp の 10 種のみ。4 の倍数に 6・10 が混ざる形。
- 最頻は **8dp（65 件）**、次いで **16dp（42 件）**、**12dp（31 件）**。M3 の 4dp グリッドにほぼ乗っている。
- 画面外周は 16dp が基本（`HomeScreen` の `contentPadding = 16.dp`、`GalleryScreen` の `horizontal = 16.dp`、`AiScreen` の `start = 16.dp` など）。
- カード内側は 16dp、行間は 8 / 12dp が中心。ギャラリーのグリッド間隔だけ 4dp。
- 例外値: 6dp（チップ・アイコンと文字の間、18 件）、10dp（カード内の行間、6 件）、2dp（密着させたい行間、7 件）、96dp（FAB 逃げ、2 件）。
- トークン化するなら: space-1=4, space-2=8, space-3=12, space-4=16, space-5=24, space-6=32。6dp・10dp は「アイコン脇」「行間」の別名（space-1.5 / space-2.5）に寄せられる。

## 統一後（フェーズ2 で適用済み）

余白は `app/src/main/java/dev/dpvr/g5/ui/theme/Spacing.kt` の 1 か所だけに定義した。

| トークン | 値 | 用途 |
|---|---|---|
| `Spacing.xs` | 4dp | 小さな組の中（アイコンと文字、行内の密着） |
| `Spacing.sm` | 8dp | 同じ行のボタン・チップ同士、ラベルと値、カード内の行間 |
| `Spacing.md` | 12dp | カード同士・セクション内のブロック間 |
| `Spacing.lg` | 16dp | 画面左右の余白、カード内側、FAB と画面端 |
| `Spacing.xl` | 24dp | セクション見出しの上、空状態の外周 |
| `Spacing.fabClearance` | 96dp | FAB・NavigationBar に隠れないためのリスト下端 |
| `Spacing.stroke` | 2dp | 輪・枠の線幅（余白ではない） |

置換の対応: 2→xs(4) / 4→xs / 6→sm(8) / 8→sm / 10→md(12) / 12→md / 16→lg / 24→xl / 32→xl(24) / 96→fabClearance。

画面ごとの規則:
- 画面左右の余白 = 16（ホーム・ギャラリー・AI・設定の入力欄と見出し・編集パネル）。AI の会話リストと入力バーも 16。
- カード内側 = 16（接続カード・操作パネル・ライブのプレビュー/配信カード・設定の結果カード）。
- カード同士・セクションのブロック間 = 12。
- 同じ行のボタン・チップ = 8（初回設定カードのボタン間も 12→8）。
- ギャラリー: グリッド間隔 4→8、グリッド外周 8→16、空状態の外周 32→24。
- AI: 吹き出しの左右 12→16、吹き出し同士 6→8。
- 設定の小見出し: 上 16→24・下 4→8。
- 設定 > AI: 見出しラベル（認証方式・プロファイル・音声モード）は上 24・下 8、保存/接続テストの行は入力欄から 16。
- ライブ: 録画ボタン（40dp）・回転（`IconButton` 40dp）・音声/暗所補正チップ（32dp）を同じ行で縦中央揃え、行間 8。

検証（2026-12-07）: `./gradlew :app:assembleDebug :app:testDebugUnitTest :app:recordRoborazziDebug` 成功。
`grep -rnP "(?<![0-9.])(2|6|10|14)\.dp" app/src/main/java/dev/dpvr/g5/ui` の結果は
`theme/Spacing.kt: val stroke = 2.dp`（トークン定義そのもの）のみ。余白 4 形式（`.padding` /
`Arrangement.spacedBy` / `Spacer` / `contentPadding`）に生の `N.dp` は 0 件。
比較画像: `app/src/test/screenshots/compare/<画面名>.png`（左=HEAD の撮影・右=統一後、dark）。
