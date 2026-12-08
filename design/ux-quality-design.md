# DPVR Link UX・アプリ品質改善設計書

日付: 2026-12-07 / 対象: `~/dsh-projects/dpvr-g5`（`applicationId = "dev.dpvr.g5"`, `minSdk = 33`, `targetSdk = 35`, Jetpack Compose Material 3 BOM `2025.04.01`）  
前提: Material 3 標準コンポーネント厳守。UI ラベルは 2〜4 字の漢語名詞または定着カタカナ語のみ（語りかけ・和語・動詞句・開発者用語を禁止）。

---

## 1. 現状の問題の洗い出し（重大度つき）

重大度: **P0（致命・出荷不可）** / **P1（高・UX 阻害）** / **P2（中・品質底上げ）**

### 1.1 OS 統合・アプリ外装

| # | 領域 | 重大度 | 現状の問題（根拠） | 改善方針 |
|---|---|---|---|---|
| 1 | アプリアイコン | **P0** | `AndroidManifest.xml:25` に `android:icon`/`roundIcon` 未設定。`res/mipmap-*`・`drawable/` が皆無で既定ドロイド君が表示される | Adaptive Icon（前景・背景・Themed Icon 用モノクロ）を VectorDrawable で追加（§2） |
| 2 | 常駐 FGS 通知 | **P0** | `G5ConnectionService.kt:125-127` が `setSmallIcon(stat_sys_data_bluetooth)`・タイトル `"G5"`・本文 `"接続中"` 固定（未接続時も虚偽表示）・`setContentIntent` 未設定（タップ無反応） | タイトルを `DPVR Link`、本文を `GlassRepository.connection`/`battery`/録音状態と連動更新、タップで `MainActivity` 起動、専用 24dp 通知アイコン適用、`setOnlyAlertOnce(true)` |
| 3 | スプラッシュ・起動色 | **P1** | `themes.xml`/`values-night/themes.xml` が純白/純黒背景で起動時にフラッシュ。Android 13+ SplashScreen 属性未設定 | `minSdk = 33` のため外部依存なしで `windowSplashScreenBackground` / `windowSplashScreenAnimatedIcon` を設定し、MD3 サーフェス色（`#F8F9FF` / `#111318`）と一致させる |
| 4 | 予測型戻る | **P1** | `AndroidManifest.xml` に `enableOnBackInvokedCallback="true"` 未指定。`LiveScreen.kt:260` の `FullscreenLive` が `dismissOnBackPress = false` で戻る操作が詰む | Manifest に `android:enableOnBackInvokedCallback="true"` を明示、`FullscreenLive` を `dismissOnBackPress = true`＋`onDismissRequest = onExit` に修正 |
| 5 | テーマカラー・ダークテーマ | **P2** | `Theme.kt:20-27` の非 Dynamic フォールバックが M3 既定紫のまま。Dynamic Color 切替口もない | 光学スレートブルー（Seed `#255FA6`）の Light/Dark 全トークン（`surfaceContainer*` 含む）を定義し既定フォールバックに設定 |
| 6 | ショートカット / QS タイル | **P2** | 撮影・AI 呼出への即応導線がない | **Static Shortcuts（撮影 / AI）を採用**（XML＋`MainActivity` 分岐で低コスト高効果）。`TileService` は Android 14+ FGS 制約・手動追加コストが高く次期送り |

### 1.2 初回起動・接続状態・操作フィードバック

| # | 領域 | 重大度 | 現状の問題（根拠） | 改善方針 |
|---|---|---|---|---|
| 7 | 初回起動・権限・関連付け | **P0** | `MainActivity.kt:26-35` が起動直後に説明なしで 6 権限を一括要求し、拒否結果を無視して即 `G5Pairing.associate()` を起動。必須手順「5 秒長押し」がアプリ内に一切なく、拒否時の OS 設定誘導もない。`RECORD_AUDIO` も起動時強制 | **専用フルスクリーンオンボーディングは不要**。代わりに「ホーム最上部のインラインセットアップカード（未関連付け・権限不足時のみ表示）」＋「関連付け前確認ダイアログ（5 秒長押し手順を明記）」を採用。起動時強制 CDM を廃止し、必須権限（BLE・通知）はカードから要求、拒否時はアプリ設定へ誘導。`RECORD_AUDIO` は AI 音声利用時のみ要求 |
| 8 | 接続状態の誤表示・視認性 | **P0** | ① `HomeScreen.kt:155` で `CONNECTING`（初回接続試行）に `R.string.status_connected`（`接続中`）を表示し接続済みと区別不可。<br>② `HomeScreen.kt:94` の `deviceName` が `remember` 固定で関連付け後に更新されない。<br>③ `HomeScreen.kt:173` の電池アイコンが常に `BatteryFull`。<br>④ ホーム以外のタブから接続状態が見えない | ① 状態を **`接続済` / `接続試行` / `再接続` / `未接続`** に分離し、試行・再接続時は 14dp `CircularProgressIndicator` 併記。<br>② `ON_RESUME`＋`connection` 変化時に機器名を再読込。<br>③ 残量帯別電池アイコン＋20% 以下は `error` 色。<br>④ `AppScaffold` の `TopAppBar` に接続状態インジケータ（タップで機器設定へ）を常時表示 |
| 9 | 未接続時操作・フィードバック欠如 | **P1** | ① `HomeScreen.kt:222-242` が `connection == READY` を見ず未接続時に撮影/録画/録音が押せて無反応。<br>② 未接続時は操作パネル・最新メディアが丸ごと消える。<br>③ 撮影/録画/録音に Snackbar・触覚・録画中ハイライトがない。<br>④ `GalleryScreen.kt:182,216` だけ `Toast` で不統一 | ① 未接続時は操作ボタン無効化。<br>② 最新メディアは端末保存済みなので未接続時も表示。<br>③ `LocalHapticFeedback`＋撮影時 Snackbar＋録画/録音アクティブ時は `errorContainer`/`onErrorContainer` で強調。<br>④ `AppScaffold` に共通 `SnackbarHost` を集約し `Toast` を全廃 |

### 1.3 各画面 UX（空状態・エラー・読み込み・分かりやすさ）

| # | 領域 | 重大度 | 現状の問題（根拠） | 改善方針 |
|---|---|---|---|---|
| 10 | ライブ画面 | **P1** | ① `LiveScreen.kt:74` `if (!caps.hasLive) return` で未接続時・取得前に**画面真っ白**。<br>② 停止中・接続中・失敗が真っ黒な四角のままで状態不明。<br>③ 停止中でも `全画面` が押せる。<br>④ 配信先 0 件時に無効ボタンだけで理由・設定導線なし。<br>⑤ プレビュー操作と外部配信操作が混在 | ① 未接続時は空状態ビュー（アイコン＋`未接続`＋機器設定導線）。<br>② 映像枠上に状態オーバーレイ（停止: アイコン＋`プレビュー停止`、接続中: `CircularProgressIndicator`＋`接続中`、失敗: エラー表示＋`再試行`）。<br>③ `全画面` は `Playing` 時のみ有効。<br>④ `プレビュー` と `配信` を別 `ElevatedCard` に分離し、配信先 0 件時は `配信先未登録`＋`配信先設定` ボタンで `SettingsRoutes.STREAMS` へ直遷移 |
| 11 | ギャラリー画面 | **P1** | ① `GalleryScreen.kt:126,133` で転送中/非転送中の `取得`/`停止` が排他されていない。<br>② 空状態が `なし` 2 文字のみ、失敗も `失敗` のみで再試行なし。<br>③ `PreviewDialog` が狭いダイアログ内の正方形 `ContentScale.Crop` で写真端が切れ、動画再生不可。今後追加される**写真編集ボタンの置き場がない**。<br>④ `filter` が `remember` で回転時に初期化 | ① 転送中は `取得` 無効・`停止` 表示、非転送中は `取得` 有効（未接続時無効）・`停止` 非表示。<br>② 空状態にアイコン＋`メディアなし`＋`取得` 誘導、失敗時に理由＋`再試行`。<br>③ **全画面プレビューダイアログ**へ刷新（`ContentScale.Fit`＋上部バー＋下部 4 項目アクションバー：**`編集`［写真のみ・コールバック口確保］ / `端末保存` / `共有` / `削除`**、動画は `再生` で外部プレイヤー起動）。<br>④ `filter` を `rememberSaveable` 化 |
| 12 | AI 画面 | **P1** | ① `AppScaffold.kt:145` 未設定→`SettingsRoutes.ROOT` に飛び 1 手無駄。<br>② `AiScreen.kt:217` モード `AssistChip(onClick = {})` が無反応の偽ボタン。<br>③ 空会話が完全空白。<br>④ 添付画像に取消 × ボタンなし、画像のみ送信・送信中抑止なし。<br>⑤ `SnackbarHost` が `Composer`/FAB に重なる。<br>⑥ `LivePane` 開始ボタンに `RECORD_AUDIO` 権限チェック漏れ。<br>⑦ UI スレッドで `BitmapFactory.decodeByteArray` 同期実行。<br>⑧ `HistorySheet` 失敗時に再試行なし | ① `SettingsRoutes.AI` へ直遷移。<br>② モードチップ押下で `音声入力`/`ライブ` 切替（設定へ永続化）。<br>③ 空会話にアイコン＋`会話開始` 表示。<br>④ 添付画像サムネに取消 `IconButton` 追加（`AiViewModel.clearPendingImage()`）、送信ボタン条件を `(draft.isNotBlank() \|\| pendingImage != null) && !streaming` に修正。<br>⑤ 共通 `SnackbarHost` 利用で重なり解消。<br>⑥ `LivePane` 開始にもマイク権限チェック適用。<br>⑦ `produceState(Dispatchers.Default)` で非同期デコード。<br>⑧ `HistorySheet` に再試行ボタンと余白追加 |
| 13 | 設定画面 | **P2** | ① `SettingsScreen.kt` に現在値の要約（`supportingContent`）がない。<br>② `DeviceSettingsScreen.kt` は未関連付けでも `解除` が有効、`案件名`/`顧客名` 等がトップに羅列。<br>③ `AiSettingsScreen.kt` は保存とテストが離れ未保存状態が不明、キーボード種別未指定。<br>④ `StreamSettingsScreen.kt` の空状態が不自然、削除完了 Snackbar なし、Snackbar が FAB と重なる。<br>⑤ `InfoSettingsScreen.kt:98` が `LazyColumn` 内 `verticalScroll` の入れ子スクロール | ① 設定トップ 5 項目すべてに `supportingContent`（機器状態/割当数/配信先数/AI 接続先/版）を追加。<br>② `解除` を `enabled = associated` にし、型番・各版は `詳細情報` セクションへ分離。<br>③ AI 設定の保存・接続テストを同列配置、`KeyboardType.Uri`/`Password` 指定。<br>④ 配信先空状態を中央ビュー化、削除時 Snackbar 追加、共通 `SnackbarHost` 使用。<br>⑤ ログ表示の入れ子スクロールを廃止（末尾 50 行表示＋全件コピー） |

### 1.4 アクセシビリティ・レイアウト・ラベル規約

| # | 領域 | 重大度 | 現状の問題（根拠） | 改善方針 |
|---|---|---|---|---|
| 14 | アクセシビリティ・小幅端末 | **P1** | ① `StreamSettingsScreen.kt:234`・`AiSettingsScreen.kt:117` のパスワード表示切替 Icon に `contentDescription = null`。<br>② `GalleryScreen.kt:277` の動画再生白アイコンに背景スクリムがなく明画像で視認不能、セルに種別説明なし。<br>③ `GalleryScreen.kt:200` の Checkbox 行が `clickable`＋`onCheckedChange` で二重フォーカス。<br>④ `ActionSettingsScreen.kt:143` のラジオ行が 48dp 未満の恐れ。<br>⑤ `HomeScreen.kt:262` の 3 列横並び `CaptureButton` が 360dp 幅で「録画停止」が文字切れする | ① パスワード表示切替に `表示`/`非表示` の `contentDescription` 付与。<br>② 動画セルの再生アイコンに `Color.Black.copy(alpha = 0.54f)` 円形スクリム追加＋セルに種別・ファイル名の `semantics` 設定。<br>③ `Modifier.toggleable(role = Role.Checkbox)`＋`Checkbox(onCheckedChange = null)` に修正。<br>④ ラジオ行に `heightIn(min = 48.dp)` 明示。<br>⑤ 操作ボタンを「アイコン上＋ラベル下」縦構成（`contentPadding = PaddingValues(horizontal = 8.dp, vertical = 10.dp)`、`minHeight = 64.dp`）へ変更 |
| 15 | 大画面・横画面・Edge-to-Edge | **P2** | ① `AppScaffold.kt` が常時 `NavigationBar`＋幅無制限でタブレット/横画面で間延び、`TopAppBar` に `scrollBehavior` なし。<br>② `LiveScreen` 横画面で映像枠が縦にはみ出す。<br>③ `FullscreenLive` / `PreviewDialog` で `safeDrawingPadding()` 未考慮 | ① 画面幅 `>= 600dp` で `NavigationRail` へ切替＋メインコンテンツ最大幅 `840.dp` 中央寄せ、`TopAppBarDefaults.pinnedScrollBehavior()` 適用。<br>② ギャラリーを `GridCells.Adaptive(112.dp)`、ライブ横画面（幅 `>= 600dp`）を左右 2 ペイン化。<br>③ 全画面ダイアログの操作バーに `safeDrawingPadding()` 適用 |
| 16 | ラベル文言・ハードコード | **P2** | `AppScaffold.kt` に日本語ハードコード（タブ名/戻る/設定）。`strings.xml` に和語・曖昧語・開発者語が混在（`接続中` 重複、`すべて`、`なし`、`設定`［OS設定］、`案件名`/`顧客名`） | ハードコードを `strings.xml` へ集約し、下表の漢語名詞・定着カタカナへ統一 |

#### ラベル統一表（`ui-label-wording` 準拠）

| 現行キー / 箇所 | 現行文言 | 変更後 | 理由 |
|---|---|---|---|
| `status_connected` | `接続中` | `接続済` | `CONNECTING`（`接続試行`）と一意に区別 |
| （新規）`status_connecting` | （未定義） | `接続試行` | 初回接続処理中を明示 |
| `status_reconnecting` | `再接続中` | `再接続` | 2〜4 字漢語名詞に統一 |
| `filter_all` | `すべて` | `全件` | 和語を排し `写真`/`動画`/`音声` と漢語 2 字で揃える |
| `media_empty` | `なし` | `メディアなし` | 単体 2 文字の文脈不足を解消 |
| `settings_action_none` | `なし` | `未割当` | 他動作（`撮影`/`AI呼出` 等）と漢語名詞で揃える |
| `cancel` | `キャンセル` | `取消` | 確認ダイアログの肯定（`削除`/`実行`）と漢語 2 字で揃える |
| `settings_open_settings` | `設定` | `Bluetooth設定` | 遷移先が OS 設定であることを明確化 |
| `settings_project` / `settings_customer` | `案件名` / `顧客名` | `型番` / `製造元` | SDK 直訳の開発者用語を排除 |
| `G5ConnectionService` 通知タイトル | `G5` | `DPVR Link` | アプリ正式名へ統一 |

---

## 2. アプリアイコン・通知アイコン設計

### 2.1 コンセプト比較（3 案）

| 案 | コンセプト | 強み | 弱み | 採否 |
|---|---|---|---|---|
| **案 A** | **スマートグラス＋リンク波（Optical Frame & Link Waves）**<br>丸みのある対称スマートグラス枠の上部に、無線接続を示す 2 本の円弧を配置 | アプリ名 `DPVR Link`（グラス＋連携）が一目で伝わる。左右対称で均整が取れ、Themed Icon（モノクロ）や 24dp 通知アイコンでも潰れない | レンズ部のカメラ表現は控えめ | **採用** |
| **案 B** | **レンズ絞りモノグラム（D＋Aperture）**<br>頭文字 D とカメラ絞りを組み合わせたマーク | モダンで記号的 | 汎用カメラアプリに見え「スマートグラス」であることが伝わらない | 不採用 |
| **案 C** | **グラス＋右上角カメラアイ（Temple Camera）**<br>グラス枠の右上隅にカメラレンズ穴を配置 | G5 実機の外観に忠実 | 24dp 縮小時に隅の穴が潰れやすく、左右非対称で視認性が不安定 | 不採用 |

### 2.2 アダプティブアイコン仕様（案 A）

- **ビューポート**: `108dp × 108dp`（中心 `(54, 54)`、セーフゾーン直径 `66dp` = 半径 `33dp`）。
- **幾何検証**:
  - グラス外枠: `x ∈ [27, 81]`, `y ∈ [48, 68]`（角丸 `r = 6`）。最遠頂点 `(27, 68)` の中心距離 `√(27² + 14²) = 30.41dp <= 33dp`（セーフゾーン内）。
  - リンク波 2 本（中心 `(54, 48)`、`-135°〜-45°`）: 内弧 `R = 8`（頂点 `y = 40`）、外弧 `R = 14.5`（頂点 `y = 33.5`、線幅 `3.2` 込み上端 `y = 31.9`、中心距離 `22.1dp <= 33dp`）。
- **配色**:
  - 背景 (`ic_launcher_background.xml`): 光学ネイビー `#163A63`＋中央上部に柔らかな光彩 `#14FFFFFF`
  - 前景 (`ic_launcher_foreground.xml`): フレーム `#FFFFFF`、リンク波 `#7CC4FF`（背景比コントラスト 7.3:1）
  - モノクロ (`ic_launcher_monochrome.xml`): 全パス `#FFFFFF`（OS Themed Icon で自動着色）
  - スプラッシュ (`ic_splash_mark.xml` / `drawable-night/ic_splash_mark.xml`): 同一パスをライト時は `#1F5A9E` / `#00667D`、ダーク時は `#A7C8FF` / `#7DD2EE` で描画（白背景で白アイコンが消える問題を回避）

#### `res/mipmap-anydpi-v26/ic_launcher.xml`（`ic_launcher_round.xml` も同一内容）
```xml
<?xml version="1.0" encoding="utf-8"?>
<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">
    <background android:drawable="@drawable/ic_launcher_background" />
    <foreground android:drawable="@drawable/ic_launcher_foreground" />
    <monochrome android:drawable="@drawable/ic_launcher_monochrome" />
</adaptive-icon>
```

#### `res/drawable/ic_launcher_background.xml`
```xml
<?xml version="1.0" encoding="utf-8"?>
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    android:width="108dp"
    android:height="108dp"
    android:viewportWidth="108"
    android:viewportHeight="108">
    <path
        android:fillColor="#163A63"
        android:pathData="M0,0 H108 V108 H0 Z" />
    <path
        android:fillColor="#14FFFFFF"
        android:pathData="M54,14 A40,40 0 1,1 53.99,14 Z" />
</vector>
```

#### `res/drawable/ic_launcher_foreground.xml`
```xml
<?xml version="1.0" encoding="utf-8"?>
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    android:width="108dp"
    android:height="108dp"
    android:viewportWidth="108"
    android:viewportHeight="108">
    <!-- 左右レンズ枠（evenOdd 抜き） -->
    <path
        android:fillColor="#FFFFFF"
        android:fillType="evenOdd"
        android:pathData="M33,48 H43 A6,6 0 0,1 49,54 V62 A6,6 0 0,1 43,68 H33 A6,6 0 0,1 27,62 V54 A6,6 0 0,1 33,48 Z M34,52 H42 A3,3 0 0,1 45,55 V61 A3,3 0 0,1 42,64 H34 A3,3 0 0,1 31,61 V55 A3,3 0 0,1 34,52 Z M65,48 H75 A6,6 0 0,1 81,54 V62 A6,6 0 0,1 75,68 H65 A6,6 0 0,1 59,62 V54 A6,6 0 0,1 65,48 Z M66,52 H74 A3,3 0 0,1 77,55 V61 A3,3 0 0,1 74,64 H66 A3,3 0 0,1 63,61 V55 A3,3 0 0,1 66,52 Z" />
    <!-- ブリッジ -->
    <path
        android:fillColor="#FFFFFF"
        android:pathData="M48.5,52 H59.5 V56.5 H48.5 Z" />
    <!-- リンク波（内側・外側） -->
    <path
        android:fillColor="#00000000"
        android:strokeColor="#7CC4FF"
        android:strokeWidth="3.2"
        android:strokeLineCap="round"
        android:pathData="M48.34,42.34 A8,8 0 0,1 59.66,42.34" />
    <path
        android:fillColor="#00000000"
        android:strokeColor="#7CC4FF"
        android:strokeWidth="3.2"
        android:strokeLineCap="round"
        android:pathData="M43.75,37.75 A14.5,14.5 0 0,1 64.25,37.75" />
</vector>
```

#### `res/drawable/ic_launcher_monochrome.xml`
- `ic_launcher_foreground.xml` と完全に同じ `pathData` を使用し、リンク波 2 本の `strokeColor` も `#FFFFFF` に統一する。

#### `res/drawable/ic_splash_mark.xml` / `res/drawable-night/ic_splash_mark.xml`
- `ic_launcher_foreground.xml` と完全に同じ `pathData` を使用。
  - ライト (`res/drawable/ic_splash_mark.xml`): フレーム・ブリッジ `#1F5A9E`、リンク波 `#00667D`
  - ダーク (`res/drawable-night/ic_splash_mark.xml`): フレーム・ブリッジ `#A7C8FF`、リンク波 `#7DD2EE`

### 2.3 通知用小アイコン（24dp 単色）

#### `res/drawable/ic_stat_glasses.xml`
```xml
<?xml version="1.0" encoding="utf-8"?>
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    android:width="24dp"
    android:height="24dp"
    android:viewportWidth="24"
    android:viewportHeight="24">
    <!-- 左右レンズ枠（evenOdd 抜き、壁厚 1.8dp） -->
    <path
        android:fillColor="#FFFFFFFF"
        android:fillType="evenOdd"
        android:pathData="M4.5,10.5 H8 A2.5,2.5 0 0,1 10.5,13 V17 A2.5,2.5 0 0,1 8,19.5 H4.5 A2.5,2.5 0 0,1 2,17 V13 A2.5,2.5 0 0,1 4.5,10.5 Z M5,12.3 H7.5 A1.2,1.2 0 0,1 8.7,13.5 V16.5 A1.2,1.2 0 0,1 7.5,17.7 H5 A1.2,1.2 0 0,1 3.8,16.5 V13.5 A1.2,1.2 0 0,1 5,12.3 Z M16,10.5 H19.5 A2.5,2.5 0 0,1 22,13 V17 A2.5,2.5 0 0,1 19.5,19.5 H16 A2.5,2.5 0 0,1 13.5,17 V13 A2.5,2.5 0 0,1 16,10.5 Z M16.5,12.3 H19 A1.2,1.2 0 0,1 20.2,13.5 V16.5 A1.2,1.2 0 0,1 19,17.7 H16.5 A1.2,1.2 0 0,1 15.3,16.5 V13.5 A1.2,1.2 0 0,1 16.5,12.3 Z" />
    <!-- ブリッジ -->
    <path
        android:fillColor="#FFFFFFFF"
        android:pathData="M10,12.5 H14 V14.5 H10 Z" />
    <!-- リンク波（内側・外側） -->
    <path
        android:fillColor="#00000000"
        android:strokeColor="#FFFFFFFF"
        android:strokeWidth="1.6"
        android:strokeLineCap="round"
        android:pathData="M9.74,8.74 A3.2,3.2 0 0,1 14.26,8.74" />
    <path
        android:fillColor="#00000000"
        android:strokeColor="#FFFFFFFF"
        android:strokeWidth="1.6"
        android:strokeLineCap="round"
        android:pathData="M7.62,6.62 A6.2,6.2 0 0,1 16.38,6.62" />
</vector>
```

---

## 3. 改善の採用リスト（効果 / コスト順: U1..U13）

| ID | 改善項目 | 対象ファイル | 具体的な変更（M3 コンポーネント・文言・実装仕様） | 機械的完了条件 |
|---|---|---|---|---|
| **U1** | アプリアイコン・モノクロ・通知アイコン追加 | `res/mipmap-anydpi-v26/ic_launcher*.xml`<br>`res/drawable/ic_launcher_*.xml`<br>`res/drawable/ic_stat_glasses.xml`<br>`AndroidManifest.xml` | §2 の XML 一式を作成し、`AndroidManifest.xml` `<application>` に `android:icon="@mipmap/ic_launcher"`・`android:roundIcon="@mipmap/ic_launcher_round"` を設定 | ① `./gradlew :app:assembleDebug` 成功<br>② `aapt2 dump badging app-debug.apk` に `application-icon` が含まれる |
| **U2** | 常駐 FGS 通知の状態連動・タップ遷移 | `service/G5ConnectionService.kt`<br>`res/values/strings.xml` | 通知タイトル `R.string.app_name`（`DPVR Link`）、アイコン `R.drawable.ic_stat_glasses`、`PendingIntent.getActivity(..., FLAG_IMMUTABLE or FLAG_UPDATE_CURRENT)` で `MainActivity` 起動、`setOnlyAlertOnce(true)`。`scope.launch` で `combine(GlassRepository.connection, GlassRepository.battery)` を購読し本文を動的更新（例: `接続済・電池 85%` / `接続試行` / `未接続` / マイク有効時は `音声入力中`）。純粋フォーマット関数 `formatNotificationText(...)` を切り出して単体テスト | ① `NotificationTextTest` 全合格<br>② 実機 `adb shell dumpsys notification --noredact` で `pkg=dev.dpvr.g5` に `DPVR Link` と `contentIntent` 非 null を確認 |
| **U3** | スプラッシュ・既定テーマカラー・予測型戻る | `res/values/themes.xml`<br>`res/values-night/themes.xml`<br>`res/drawable/ic_splash_mark.xml`<br>`res/drawable-night/ic_splash_mark.xml`<br>`ui/theme/Theme.kt`<br>`AndroidManifest.xml` | ① `themes.xml` に `windowBackground=#F8F9FF`（night `#111318`）、`android:windowSplashScreenBackground`、`android:windowSplashScreenAnimatedIcon="@drawable/ic_splash_mark"`。<br>② `Theme.kt` に `dynamicColor: Boolean = true` と光学スレートブルー（Seed `#255FA6`）の `DpvrLightColorScheme` / `DpvrDarkColorScheme` 全ロール定義（§3.1 参照）。<br>③ `AndroidManifest.xml` に `android:enableOnBackInvokedCallback="true"` | ① `./gradlew :app:assembleDebug` 成功<br>② `Theme.kt` に `surfaceContainerHigh` 等の全 M3 トークン定義を確認 |
| **U4** | 共通 Scaffold 骨格・常時接続表示・適応ナビ・ショートカット | `ui/AppScaffold.kt`<br>`ui/UiFeedback.kt`（新規）<br>`res/xml/shortcuts.xml`（新規）<br>`res/drawable/ic_shortcut_*.xml`（新規）<br>`AndroidManifest.xml`<br>`res/values/strings.xml` | ① `UiFeedback.kt` に `LocalSnackbarHostState`・`LocalAppNavigate`（`(String) -> Unit`）を定義し `AppScaffold` から提供。<br>② `AppScaffold` に `TopAppBarDefaults.pinnedScrollBehavior()`＋`nestedScroll`、タブ表示時に TopAppBar 右側へ接続状態インジケータ（`IconButton` / ステータスドット＋`contentDescription`、タップで `SettingsRoutes.DEVICE` へ遷移）。<br>③ `screenWidthDp >= 600` で `NavigationRail`＋コンテンツ最大幅 `840.dp` 中央寄せ。<br>④ `AppScaffold` のハードコード文字列（タブ・戻る・設定）を `strings.xml` 化。<br>⑤ `shortcuts.xml` に 2 件の Static Shortcut（`action_photo`: `撮影`、`action_ai`: `AI`）を定義し `MainActivity` へ `meta-data` 登録、`AppScaffold(initialRoute, pendingAction)` 受け口を追加 | ① `./gradlew :app:assembleDebug` 成功<br>② `uiautomator dump` で TopAppBar 接続状態ノードと 4 タブを確認<br>③ `adb shell dumpsys shortcut` で `dev.dpvr.g5` の 2 件のショートカットを確認 |
| **U5** | `strings.xml` 一括整備（ラベル規約統一＋全追加キー） | `res/values/strings.xml` | §1.4 のラベル統一表（`接続済`/`接続試行`/`再接続`/`全件`/`メディアなし`/`未割当`/`取消`/`Bluetooth設定`/`型番`/`製造元`）と、U6〜U13 で使用する全文字列リソースを先行定義（並列タスクの競合を防止） | ① `./gradlew :app:assembleDebug :app:testDebugUnitTest` 成功<br>② `strings.xml` に和語 NG 語（`すべて` 等）が残っていないことを `grep` 確認 |
| **U6** | 初回起動・権限・関連付けの段階導線 | `ui/MainActivity.kt`<br>`ui/home/HomeScreen.kt` | ① `MainActivity.kt` の起動時強制 6 権限要求と強制 `G5Pairing.associate()` を廃止。起動時は「関連付け済みかつ BLE 権限ありなら `G5Pairing.onAssociated()` でサービス開始」のみ実施。ショートカット Intent（`action_photo` → 接続済みなら `CaptureController.takePhoto()`、`action_ai` → AI タブ遷移）を処理。<br>② `HomeScreen.kt` に未関連付けまたは必須権限（`BLUETOOTH_CONNECT` / `BLUETOOTH_SCAN` / `POST_NOTIFICATIONS`）不足時のみ最上部に **`SetupCard`（`Card` / `primaryContainer`）** を表示: 権限不足時は `権限許可` ボタン（永続拒否時は `アプリ設定` で `ACTION_APPLICATION_DETAILS_SETTINGS` 起動）、未関連付け時は `関連付け` ボタン → **確認 `AlertDialog`**（手順「グラスを 5 秒以上長押ししてペアリング待機にしてください」＋`開始`/`取消`）→ `G5Pairing.associate()` | ① `adb shell pm clear dev.dpvr.g5` 後初回起動で OS CDM ダイアログが勝手に開かず、`uiautomator dump` に `権限許可` または `関連付け` が表示される<br>② `関連付け` タップで 5 秒長押し手順ダイアログが出る |
| **U7** | ホーム接続カード・操作パネル・フィードバック改善 | `ui/home/HomeScreen.kt` | ① `CONNECTING` を `接続試行`（`everReady` なら `再接続`）へ修正し、`CircularProgressIndicator(14.dp, strokeWidth=2.dp)` を併記。<br>② `deviceName` を `ON_RESUME`＋`connection` 変化で再取得。<br>③ 電池アイコンを残量帯別（`BatteryAlert` ≤20% `error` 色、`Battery2Bar`〜`BatteryFull`）に切替＋行に `semantics(mergeDescendants = true)`。<br>④ 操作ボタンを `enabled = connected && !transferActive` に制御し、「アイコン上＋ラベル下」縦構成（`minHeight = 64.dp`, `contentPadding = PaddingValues(horizontal = 8.dp, vertical = 10.dp)`）へ変更。録画/録音アクティブ時は `errorContainer`/`onErrorContainer`。<br>⑤ 撮影/録画/録音タップ時に `LocalHapticFeedback.current.performHapticFeedback(LongPress)`、撮影時に `LocalSnackbarHostState` で `撮影指示送信` 表示。<br>⑥ 最新メディアは未接続時（`caps.hasCamera \|\| caps.series == UNKNOWN`）も表示 | ① `HomeStatusTest`（接続状態ラベル・電池アイコン帯判定の純粋関数テスト）全合格<br>② `uiautomator dump` で未接続時に `撮影` ボタンが `enabled="false"`、接続時に `接続済` 表示を確認 |
| **U8** | ライブ画面の空状態・オーバーレイ・構造分離・全画面改善 | `ui/live/LiveScreen.kt` | ① `if (!caps.hasLive) return` を廃止: `connection != READY` または `!caps.hasLive` の時は空状態ビュー（`VideocamOff` アイコン＋`未接続` または `非対応`＋`機器設定` ボタン）。<br>② 映像枠（`Box`）に状態オーバーレイ: `Idle`＝アイコン＋`プレビュー停止`、`Connecting`＝`CircularProgressIndicator`＋`接続中`、`Failed`＝エラーアイコン＋理由＋`再試行` ボタン。<br>③ `プレビュー` カード（`開始`/`停止`, `全画面`［`enabled = playing != null`］, `音声` `FilterChip`）と `配信` カード（プロファイル選択 `FilterChip`＋`配信`/`配信停止`、プロファイル 0 件時は `配信先未登録`＋`配信先設定` ボタンで `LocalAppNavigate(SettingsRoutes.STREAMS)`）の 2 枚の `ElevatedCard` に分離。<br>④ `FullscreenLive` を `dismissOnBackPress = true`, `onDismissRequest = onExit` に変更し、終了ボタンに `safeDrawingPadding()` 付与。<br>⑤ 画面幅 `>= 600dp` 時は左右 2 ペイン（左 `weight(1.3f)` 映像、右 `weight(1f)` 操作カード） | ① `./gradlew :app:assembleDebug` 成功<br>② 未接続状態でライブタブを開き `uiautomator dump` に `未接続` が表示され真っ白でないことを確認<br>③ 配信先 0 件時に `配信先設定` ボタンが表示されることを確認 |
| **U9** | ギャラリー改善＋全画面プレビュー＋**写真編集ボタン置き場確保** | `ui/gallery/GalleryScreen.kt`<br>`ui/MediaThumbnail.kt` | ① 転送状態に応じたボタン制御: 転送中（`Connecting`/`Listing`/`Downloading`）は `取得` 無効・`停止` 表示、非転送中は `取得` 有効（`connected` 時）・`停止` 非表示。`Failed` 時はエラー文言＋`再試行` ボタン。<br>② 空状態にアイコン＋`メディアなし`＋（接続時）`取得` ボタン。<br>③ `filter` を `rememberSaveable` 化、グリッドを `GridCells.Adaptive(112.dp)` 化。<br>④ `MediaCell` の動画再生アイコンに `Color.Black.copy(alpha = 0.54f)` 円形背景スクリムを追加し、セルに種別＋ファイル名の `semantics` を付与。<br>⑤ `Toast` を全廃し `LocalSnackbarHostState` へ統一、削除ダイアログの Checkbox 行を `Modifier.toggleable(role = Role.Checkbox)` へ修正。<br>⑥ `PreviewDialog` を **全画面ダイアログ（`DialogProperties(usePlatformDefaultWidth = false)`）** へ刷新: 上部バー（`safeDrawingPadding`・閉じる＋ファイル名）、中央 `ContentScale.Fit` プレビュー（動画は中央に `再生` ボタンで `Intent.ACTION_VIEW` 起動）、**下部アクションバー（4 項目アイコン＋ラベル：`編集`［`media.kind == PHOTO` のみ表示・`onEdit: ((LocalMedia) -> Unit)? = null` 受け口、未接続時は `準備中` Snackbar］ / `端末保存` / `共有` / `削除`）** | ① `./gradlew :app:assembleDebug` 成功<br>② `uiautomator dump` で空状態に `メディアなし`、フィルタチップに `全件`/`写真`/`動画`/`音声` を確認<br>③ 写真プレビュー時に下部バーに `編集`/`端末保存`/`共有`/`削除` が揃い、横切れしないことを確認 |
| **U10** | AI 画面の導線・操作性・権限・描画改善 | `ui/ai/AiScreen.kt`<br>`ui/ai/AiViewModel.kt`<br>`ui/ai/HistorySheet.kt` | ① 未設定画面の `設定` ボタンを `LocalAppNavigate(SettingsRoutes.AI)` で AI 設定へ直遷移。<br>② `SessionHeader` のモード `AssistChip` を押下で `CHAINED`⇔`LIVE` 切替（`AiViewModel.toggleAiMode()` 追加）に変更。<br>③ 会話 0 件時の空状態ビュー（`AutoAwesome` アイコン＋`会話開始`）を追加。<br>④ 添付画像プレビューに取消 `IconButton`（`Icons.Filled.Close`, `contentDescription = 添付取消`）＋`AiViewModel.clearPendingImage()` を追加。送信ボタンの `enabled` を `(draft.isNotBlank() \|\| pendingImage != null) && !chat.streaming` に修正。<br>⑤ 独自 `SnackbarHost` を廃止し `LocalSnackbarHostState` を使用（Composer 重なり解消）。<br>⑥ `LivePane` 開始ボタンにも `RECORD_AUDIO` 権限チェックを適用、`Connecting`/`Delegating` 時に `LiveStatusIndicator` 外周へ `CircularProgressIndicator` を重ねる。<br>⑦ `BitmapFactory.decodeByteArray` を `produceState` + `Dispatchers.Default` で非同期化。<br>⑧ `HistorySheet` の失敗時に `再試行` ボタンと余白を追加 | ① `./gradlew :app:assembleDebug :app:testDebugUnitTest` 成功<br>② 未設定状態で AI タブの `設定` 押下→タイトル `AI` の設定画面へ直接遷移することを `uiautomator dump` で確認 |
| **U11** | 設定画面の要約・情報設計・フォーム改善 | `ui/settings/SettingsScreen.kt`<br>`ui/settings/DeviceSettingsScreen.kt`<br>`ui/settings/StreamSettingsScreen.kt`<br>`ui/settings/AiSettingsScreen.kt`<br>`ui/settings/InfoSettingsScreen.kt` | ① `SettingsScreen` で `GlassRepository` / `SettingsRepository` を購読し、全 5 項目に `supportingContent`（機器: 接続状態＋機器名、操作割当: 有効割当件数、配信先: 登録件数、AI: URL ホストまたは `未設定`＋モード、情報: `BuildConfig.VERSION_NAME`）を表示。<br>② `DeviceSettingsScreen`: `解除` を `enabled = associated` に修正。`シリーズ`/`型番`/`製造元`/`BT版`/`ISP版`/`HW版` を `詳細情報` セクションへ分離。<br>③ `AiSettingsScreen`: `保存` と `接続テスト` を 1 行に配置（未保存変更がある時 `保存` を `Button`、保存済みなら `FilledTonalButton`）、URL に `KeyboardType.Uri`・トークンに `KeyboardType.Password`、独自 `SnackbarHost` を共通化。<br>④ `StreamSettingsScreen`: 空状態を中央ビュー（アイコン＋`配信先なし`）化、ダイアログ内入力欄に `KeyboardType.Uri`/`Password`、削除完了時も共通 Snackbar 表示（FAB 重なり解消）。<br>⑤ `InfoSettingsScreen`: `LazyColumn` 内の入れ子 `verticalScroll` を廃止し末尾 50 行を直接表示＋`コピー`（ClipData ラベル `DPVR Link`）、共通 Snackbar 化 | ① `./gradlew :app:assembleDebug` 成功<br>② 設定画面トップで `uiautomator dump` に 5 項目それぞれの要約テキストが出力されることを確認 |
| **U12** | アクセシビリティ総点検（TalkBack・48dp） | `ui/settings/StreamSettingsScreen.kt`<br>`ui/settings/AiSettingsScreen.kt`<br>`ui/settings/ActionSettingsScreen.kt` | ① パスワード/トークン/ストリームキーの表示切替 `IconButton` に `表示`/`非表示` の `contentDescription` を設定。<br>② `ActionSettingsScreen` のラジオ選択行に `Modifier.heightIn(min = 48.dp)` を明示。<br>③ `SettingsCommon.kt` の `SettingsSectionHeader` に `Modifier.semantics { heading() }` を付与 | ① `grep -rn 'VisibilityOff' app/src/main/java` 周辺に `contentDescription = null` が残っていないことを確認<br>② `./gradlew :app:assembleDebug` 成功 |
| **U13** | 共通ユーティリティの重複排除 | `ui/UiFeedback.kt`<br>`ui/home/HomeScreen.kt`<br>`ui/live/LiveScreen.kt`<br>`ui/settings/SettingsCommon.kt` | 3 ファイルに重複している `Context.findActivity()` を `ui/UiFeedback.kt` に 1 箇所へ集約 | `grep -rn 'fun Context.findActivity' app/src/main/java` が 1 件のみになること |

### 3.1 既定シード色トークン（`Theme.kt` 実装用、Seed `#255FA6`）

| Role | Light (`DpvrLightColorScheme`) | Dark (`DpvrDarkColorScheme`) |
|---|---|---|
| `primary` / `onPrimary` | `#1F5A9E` / `#FFFFFF` | `#A7C8FF` / `#003062` |
| `primaryContainer` / `onPrimaryContainer` | `#D5E3FF` / `#001B3D` | `#00468B` / `#D5E3FF` |
| `secondary` / `onSecondary` | `#545F71` / `#FFFFFF` | `#BCC7DC` / `#263141` |
| `secondaryContainer` / `onSecondaryContainer` | `#D8E3F8` / `#111C2B` | `#3C4758` / `#D8E3F8` |
| `tertiary` / `onTertiary` | `#00667D` / `#FFFFFF` | `#7DD2EE` / `#003543` |
| `tertiaryContainer` / `onTertiaryContainer` | `#BBEBFF` / `#001F28` | `#004D60` / `#BBEBFF` |
| `error` / `onError` | `#BA1A1A` / `#FFFFFF` | `#FFB4AB` / `#690005` |
| `errorContainer` / `onErrorContainer` | `#FFDAD6` / `#410002` | `#93000A` / `#FFDAD6` |
| `background` / `surface` / `onSurface` | `#F8F9FF` / `#F8F9FF` / `#191C20` | `#111318` / `#111318` / `#E2E2E9` |
| `surfaceVariant` / `onSurfaceVariant` | `#E0E2EC` / `#43474E` | `#43474E` / `#C4C6D0` |
| `outline` / `outlineVariant` | `#74777F` / `#C4C6D0` | `#8E9099` / `#43474E` |
| `surfaceContainerLowest`..`Highest` | `#FFFFFF`, `#F2F3FA`, `#ECEDF4`, `#E6E8EE`, `#E0E2E8` | `#0C0E13`, `#191C20`, `#1D2024`, `#282A2F`, `#33353A` |

---

## 4. ワーカー作業分割（4 タスク・1 先行＋3 並列・競合なし）

各タスクは DeepSeek ワーカー 1 名・半日以内で完結する粒度。**UX-1** で `strings.xml`・`UiFeedback.kt`（`LocalSnackbarHostState` / `LocalAppNavigate` / `findActivity()`）を確定させることで、後続の **UX-2 / UX-3 / UX-4 は編集ファイルが完全に分離され、3 並列で無競合実行できる**。

```
UX-1 (外装・通知・テーマ・共通Scaffold・文字列正本)  [単独先行]
  ├── UX-2 (初回セットアップ・ホーム・操作フィードバック)      [並列可]
  ├── UX-3 (ライブ・ギャラリー・全画面プレビュー＋編集口)      [並列可]
  └── UX-4 (AI 画面・設定画面・アクセシビリティ総仕上げ)       [並列可]
```

| タスク | 含む項目 | 依存 | 並列可否 | 専有編集ファイル（他タスクと非重複） | 完了条件（全タスク共通: `:app:assembleDebug :app:testDebugUnitTest` 合格） |
|---|---|---|---|---|---|
| **UX-1** | U1, U2, U3, U4, U5, U13（基盤側） | なし | 単独先行 | `AndroidManifest.xml`, `res/mipmap-anydpi-v26/*`, `res/drawable/*`, `res/drawable-night/*`, `res/xml/shortcuts.xml`, `res/values/themes.xml`, `res/values-night/themes.xml`, `res/values/strings.xml`, `ui/theme/Theme.kt`, `service/G5ConnectionService.kt`, `ui/UiFeedback.kt`, `ui/AppScaffold.kt`, `test/.../NotificationTextTest.kt` | ① `aapt2 dump badging` にアイコン出力<br>② `NotificationTextTest` 合格<br>③ `dumpsys notification` で `DPVR Link`・`contentIntent` 確認<br>④ `dumpsys shortcut` で 2 件確認 |
| **UX-2** | U6, U7, U13（Home） | UX-1 | UX-3, UX-4 と並列可 | `ui/MainActivity.kt`, `ui/home/HomeScreen.kt`, `test/.../HomeStatusTest.kt` | ① `HomeStatusTest` 合格<br>② `pm clear` 後初回起動で自動 CDM が開かずセットアップカード表示を `uiautomator dump` 確認<br>③ 未接続時 `撮影` 無効・接続時 `接続済` 表示を確認 |
| **UX-3** | U8, U9, U13（Live） | UX-1 | UX-2, UX-4 と並列可 | `ui/live/LiveScreen.kt`, `ui/gallery/GalleryScreen.kt`, `ui/MediaThumbnail.kt` | ① 未接続ライブタブで `uiautomator dump` に `未接続` 表示（白画面解消）<br>② ギャラリーに `全件`/`メディアなし`、写真プレビューに `編集`/`端末保存`/`共有`/`削除` の 4 ボタン確認<br>③ `Toast` の参照が 0 件 |
| **UX-4** | U10, U11, U12, U13（Settings） | UX-1 | UX-2, UX-3 と並列可 | `ui/ai/AiScreen.kt`, `ui/ai/AiViewModel.kt`, `ui/ai/HistorySheet.kt`, `ui/settings/*.kt` | ① AI 未設定→`設定` で AI 設定画面直遷移を `uiautomator dump` 確認<br>② 設定トップ 5 項目すべてに要約行あり<br>③ パスワード切替ボタンの `contentDescription = null` が 0 件 |

### 4.1 別途設計中の「写真編集機能」との接続仕様（UX-3 確保枠）
- `GalleryScreen` の全画面プレビュー（`PreviewDialog`）下部アクションバーに、左端（`media.kind == GlassFile.Kind.PHOTO` のときのみ表示）で `編集`（アイコン `Icons.Outlined.Edit`）を配置する。
- シグネチャ: `fun GalleryScreen(modifier: Modifier = Modifier, onEditPhoto: ((LocalMedia) -> Unit)? = null)`。
- `onEditPhoto != null` ならコールバックを呼び、`null`（写真編集機能の統合前）のときはボタン自体は表示しタップ時に共通 Snackbar で `準備中` を表示する（または写真編集タスク側で `AppScaffold` から `onEditPhoto` を渡すだけで即接続できる）。
