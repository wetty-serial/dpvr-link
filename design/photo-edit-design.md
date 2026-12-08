# DPVR Link v1.1 写真・動画編集＆画質改善 機能設計書

作成日: 2026-12-07 / 対象: `~/dsh-projects/dpvr-g5`（`dev.dpvr.g5`, Kotlin 2.1.20, Jetpack Compose Material 3, Gradle 単一 `:app` モジュール）
ツールチェイン前提: `compileSdk = 35`, `targetSdk = 35`, **`minSdk = 33`**（`app/build.gradle.kts` 実測値。API 33 前提のため AGSL `RuntimeShader` が無条件で使用可能）。

---

## 0. 実物メディア診断と制約

### 0.1 実機サンプル（`captures/`）の計測・目視結果

| サンプル | 仕様（`ffprobe` / PIL 実測） | 観察された画質の弱点 |
|---|---|---|
| `g5files/IMAG0002.JPG` | 3000×4000 JPEG, 1.11MB, EXIF `DANHAI GLASS CAMERA`, Orientation=1 | ① **10〜15° の傾き**（装着ズレ）<br>② **狭いダイナミックレンジ**（輝度 p5=14.2, p95=217.9, p99=227.0）<br>③ **黄緑かぶり**（RGB 平均 `[123.8, 125.9, 117.2]`、B が約 8 低い）<br>④ **光学的な甘さ＋高 ISO ノイズ**（12MP 過サンプリングで `lapVar=110.5`） |
| `g5files/IMAG0004.JPG` | 3000×4000 JPEG, 0.78MB | ① **強いシャッターブレ**（`lapVar=9.5`）＋傾き<br>② **白浮き・黒浮き**（p5=20.2〜p95=174.4 で眠い）<br>③ **黄緑かぶり**（RGB 平均 `[109.7, 110.9, 101.9]`） |
| `g5files/IMAG0001.JPG` | 3000×4000 JPEG, 0.68MB | 末尾 10 バイト欠損（`short Huffman data`）。編集デコーダは破損 JPEG に対する安全なフォールバック／エラー処理が必須 |
| `g5files/IMAG0007.MP4` | H.264 **1508×2016** 30fps `yuvj420p` 9.8Mbps + AAC 64kbps, 6.0s | ① **激しい頭ブレ・傾き**（フレーム間差分中央値 12.7 / 最大 29.1）<br>② **幅 1508 が 16 の倍数でない**（`1508 % 16 = 4`）。再エンコード時は 16 整列（`1504×2016` 等）しないと一部 `MediaCodec` で緑線・例外が発生<br>③ 眠いトーン（輝度 p5=24〜p95=178） |
| `photo-hd-20261206-2205.jpg` | 368×480 JPEG, 16KB（BLE `0x22 0x31`） | 強いブロックノイズ・色かぶり（AI 添付用途のため高画質化優先度は低い） |
| `live/live-frame-*.jpg` | 640×480 H.264 15fps 約 70kbps | 暗所室内でほぼ黒つぶれ（輝度 p99=0.2）。表示時の暗所ブーストで視認性が大幅改善 |

### 0.2 制約（厳守）
- **完全オフライン処理**: クラウド送信は一切行わない（プライバシー・配布物前提）。
- **禁止 BLE コマンド不触**: `0x01, 0x02, 0x04, 0x14, 0x60, 0x61, 0x62, 0x63, 0x65, 0x70, 0x72` は定義・送信しない。画質改善はすべてスマホ側後処理。
- **非破壊保存**: 編集結果は `filesDir/media/` に**新規ファイル**として保存し、元ファイルは残す。
- **IMU 生データなし**: 動画ブレ補正は映像フレーム解析（オプティカルフロー＋特徴点追跡）のみで完結させる。
- **APK 増加目安**: 合計 **+30MB 以内**（本設計の実採用合計は **約 +3.1MB**）。

---

## 1. 案出し（機能候補と技術評価）

処理時間は Nothing Phone (4a) Pro（Snapdragon 中上位, Android 16/17）での 3000×4000 写真または 30 秒 1508×2016 動画（900 フレーム）を基準とした見積り。

| 分類 | 機能案 | 実現手段（API / ライブラリ） | APK 増 | 処理時間 | 効果（実物弱点への効き目） | ライセンス |
|---|---|---|---|---|---|---|
| 写真編集 | 回転（90°）・水平補正（±45°＋自動ズーム）・トリミング（自由/比率） | Android 標準 `Matrix` / `Bitmap` / Compose `Canvas` 枠 | 0 MB | プレビュー <1ms / 書出 ~40ms | **極大**。装着ズレの傾き・縦撮り枠を即修正 | Android SDK (Apache-2.0) |
| 写真編集 | 明るさ・コントラスト・彩度・色温度・シャドウ・ハイライト | AGSL `RuntimeShader` + `RenderEffect`（プレビュー）＋ `HardwareRenderer`（書出） | 0 MB | プレビュー <2ms / 書出 ~80ms | **大**。眠い階調・黄緑かぶりをリアルタイム補正 | Android SDK (Apache-2.0) |
| 写真編集 | フィルタプリセット（8 種＋強度） | 同上 AGSL シェーダ内の 3×3 色変換＋S 字トーンカーブ | 0 MB | 同上（単一パス統合） | **中〜大**。ワンタップで見栄えを底上げ | 自前実装 |
| 写真改善 | ノイズ除去（Y/CbCr エッジ保持バイラテラル） | 同上 AGSL 5×5 バイラテラル（CbCr 強・Y 弱） | 0 MB | 書出 +30ms | **大**。高 ISO カラーノイズを消してからシャープ化可能 | 自前実装 |
| 写真改善 | シャープ化（閾値付き USM＋明瞭度） | 同上 AGSL 閾値付き Unsharp Mask（平坦部ノイズ非増幅） | 0 MB | 書出 +10ms | **大**。固定焦点の甘さを自然に引き締め（※強い動体ブレは限界あり） | 自前実装 |
| 写真改善 | HDR 風トーン・暗所補正 | 同上 AGSL 局所トーンカーブ（シャドウ持上げ＋ハイライト保護） | 0 MB | 同上（単一パス統合） | **大**。黒つぶれ・白飛びを同時に改善 | 自前実装 |
| 写真改善 | ワンタップ自動補正 | 純 Kotlin ヒストグラム解析（p2/p98, Gray World WB, ノイズ推定）→ 上記パラメータ自動設定 | 0 MB | 解析 ~15ms（512px 縮小） | **極大**。1 タップで最適値を出し、その後スライダ微調整可 | 自前実装 |
| 写真改善 | 超解像（Real-ESRGAN / ESRGAN-Lite） | LiteRT (`litert` + NNAPI/GPU delegate) + 量子化モデル (~5〜18MB) | +15〜25 MB | 3000×4000 はタイル処理で 8〜20s | **低（費用対効果悪）**。元が 12MP 過サンプリングのため等倍超解像の意味が薄く、AI 特有の油絵化・文字崩れが出る | Apache-2.0 / BSD-3 |
| 写真改善 | AI デブラー（NAFNet / DeblurGAN-v2） | LiteRT / ONNX Runtime + モデル (~25〜70MB) | +35〜80 MB | 12MP で 15〜60s（発熱大） | **不安定**。強いブレへの効果は魅力だが APK 上限超過＋顔/文字の破綻リスク大 | MIT / Apache-2.0 |
| 写真改善 | ML Kit 画像改善 | Google ML Kit | +5〜15 MB | — | **不適合**。汎用画質改善・デブラー API が存在しない | Google 独自規約 |
| 動画補正 | 動画ブレ補正（案 A: 純 Kotlin LK+RANSAC ＋ Media3） | Pass1: `MediaCodec` Y 面間引き + 純 Kotlin ピラミッド LK + RANSAC 2D 剛体＋ガウス平滑 / Pass2: `media3-transformer:1.9.2` `MatrixTransformation` | **+2.7 MB**（Media3 一式） | 30 秒動画: 解析 ~4s + 書出 ~8s（計 ~12s） | **極大**。頭ブレ・細かな振動を大幅低減。ネイティブ `.so` ゼロで 16KB ページ問題なし・JVM テスト可 | Apache-2.0（Media3 + 自前） |
| 動画補正 | 動画ブレ補正（案 B: OpenCV Android + Media3） | `org.opencv:opencv:4.10.0` (`calcOpticalFlowPyrLK`, `estimateAffinePartial2D`) + Media3 | **+107 MB**（全 ABI）/ +11MB（arm64 のみ） | 30 秒動画: 解析 ~2s + 書出 ~8s | 大だが、全 ABI で上限大幅超過、`abiFilters` 制限は x86_64 検証不可、`libc++_shared.so` 競合・JVM テスト不可 | Apache-2.0 |
| 動画編集 | 動画トリム・90°回転・水平補正・色補正/フィルタ | `media3-transformer:1.9.2` + `media3-effect` + `media3-exoplayer`（プレビュー） | 案 A と共通（+0.4MB WorkManager） | 30 秒動画 ~6〜10s（HW エンコード） | **大**。不要前後カット・傾き修正・色味統一を一括書出 | Apache-2.0 |
| ライブ改善 | ライブ RTSP 表示の暗所・トーン補正 | `LiveScreen` の `SurfaceView` → `TextureView` + AGSL `RenderEffect`（表示のみ、配信生ストリーム無影響） | 0 MB | <1ms/フレーム（GPU） | **大**。暗所で真っ黒な 70kbps 映像が実用レベルで見える | Android SDK (Apache-2.0) |
| BLE 画像 | AI 添付 368×480 JPEG の前処理 | `CpuPhotoProcessor` で軽い自動レベル＋WB | 0 MB | ~5ms | **小**。VLM は元画像でも読めるため v1.1 では必須ではない | 自前実装 |

---

## 2. 選定（v1.1 採用・見送り）

### 2.1 v1.1 で採用するもの（APK 増合計: **約 +3.1 MB**）
1. **写真簡易編集（回転 90°・水平 ±45° 自動ズーム・トリミング・8 項目色調スライダ・8 種フィルタ＋強度）**: 装着ズレの傾きと眠い色味を 0MB 増・60fps AGSL プレビューで即座に直せるため。
2. **写真画質改善（Y/CbCr バイラテラルノイズ除去・閾値付き USM・シャドウ/ハイライト HDR 風トーン・ワンタップ自動補正）**: 実物サンプルの 3 大弱点（狭い階調・黄緑かぶり・甘さとノイズ）を単一 GPU パイプラインで 0.1 秒以内に改善できるため。
3. **動画ブレ補正＆簡易編集（純 Kotlin LK+RANSAC ＋ Media3 Transformer 1.9.2 ＋ WorkManager バックグラウンド処理）**: 頭ブレ動画を OpenCV 無し（+3.1MB のみ・ネイティブ `.so` ゼロ・JVM テスト可能）で実用レベルまで安定化でき、トリム・回転・色補正も同時に書き出せるため。
4. **ライブ映像の暗所補正トグル（`TextureView` + AGSL `RenderEffect`）**: 既存コード数十行の差分で暗所 RTSP の黒つぶれを即解消でき、配信パススルーに一切影響しないため。

### 2.2 v1.1 で見送るもの
1. **OpenCV Android (`org.opencv:opencv`)**: 全 ABI で +107MB と予算超過、arm64 限定でも `libc++_shared.so` 競合・JVM テスト不可のデメリットが純 Kotlin LK 実装を上回るため。
2. **LiteRT 超解像（Real-ESRGAN 等）**: G5 写真は既に 3000×4000（12MP）過サンプリングであり、+15〜25MB・十数秒かけて拡大する意味が薄いため。
3. **AI デブラー（NAFNet 等）**: APK 上限 +30MB を単体で超過し、12MP 処理の遅延・発熱と文字/顔のハルシネーションが実用上許容できないため。
4. **BLE 即時画像（368×480）の常時自動加工**: VLM 側がそのまま認識でき、余計な再圧縮でかえって文字を潰すリスクがあるため。
5. **ライブ配信（RTMP/RTSP/SRT）側への画質補正焼き込み**: 現行の無再エンコード配信の低遅延・省電力メリットを壊すため（表示側のみ補正）。

---

## 3. 画面・UI 設計（Material 3・漢語ラベル規約）

### 3.1 画面遷移と導線
- `GalleryScreen.kt` の `PreviewDialog`:
  - `media.kind == PHOTO` または `VIDEO` のとき、下部アクション行の先頭に **`編集`**（`FilledTonalButton` または `TextButton`）を追加。
  - タップでダイアログを閉じ、NavHost ルートへ遷移:
    - 写真: `edit/photo/{fileName}` → `PhotoEditScreen`
    - 動画: `edit/video/{fileName}` → `VideoEditScreen`
- `GalleryScreen.kt` 上部:
  - 動画バックグラウンド書き出し中（`VideoExportStatus.state` が `Running`）は、Wi-Fi 転送バーとは別に **動画処理進捗バー**（段階ラベル `解析` / `書出`＋`%`＋`中止` ボタン）を表示。完了時は一覧を自動再読込し Snackbar `保存完了`。
- 編集画面では `AppScaffold` の共通 `TopAppBar` / `NavigationBar` を非表示にし（`isEdit` 判定）、各編集画面が専用 `Scaffold` を持つ。

### 3.2 写真編集画面（`PhotoEditScreen.kt`）
```
┌────────────────────────────────────────┐
│ [←] 編集            [元に戻す] [比較] [保存] │  TopAppBar（比較は押下中のみ元画像表示）
├────────────────────────────────────────┤
│                                        │
│          写真プレビュー領域              │  Modifier.graphicsLayer { renderEffect = ... }
│     （長押しでも元画像比較＋「元画像」タグ） │  切抜モード: 3×3グリッド＋4隅ドラッグ枠
│     （水平調整中: ガイドグリッド＋自動ズーム）│  回転/水平: graphicsLayer で即時反映
│                                        │
├────────────────────────────────────────┤
│ [ 選択中ツールの操作パネル（固定高 ~148dp）] │
│  ・補正: [自動補正] [リセット]            │
│          [明るさ][コントラスト][彩度]...   │  横スクロール FilterChip
│          ◀────●────────▶  +24          │  単一 Slider + 数値
│  ・フィルタ: [原画][鮮明][自然][暖色]...   │  LazyRow サムネ 64dp×64dp（選択枠 primary）
│              強度 ◀────●──▶ 80%         │
│  ・回転: [左90°] [右90°] [反転]          │
│          水平 ◀─────●─────▶ +3.5°      │  -45°〜+45°（0° 付近 ±0.8° でスナップ）
│  ・切抜: [自由][1:1][4:3][3:4][16:9][9:16]│  比率チップ + ドラッグ枠リセット
├────────────────────────────────────────┤
│  [補正]    [フィルタ]    [回転]    [切抜]  │  Material 3 NavigationBar（4 項目）
└────────────────────────────────────────┘
```
- **未保存離脱ガード**: 変更あり（`params != PhotoEditParams.DEFAULT`）で戻る押下時は `AlertDialog`（`破棄` / `キャンセル`）。
- **元に戻す**: 値変更確定ごと（スライダの `onValueChangeFinished`・ボタン押下・フィルタ選択・自動補正）に `ArrayDeque<PhotoEditParams>`（最大 20 手）へ積む。
- **保存動作**: 非同期で `PhotoExporter.export(...)` 実行（保存中は中央に `CircularProgressIndicator`）。成功したら `nav.popBackStack()` し、ギャラリー一覧を再読込＋Snackbar `保存完了`。

### 3.3 動画編集画面（`VideoEditScreen.kt`）
```
┌────────────────────────────────────────┐
│ [←] 編集                        [保存]  │  TopAppBar
├────────────────────────────────────────┤
│                                        │
│    ExoPlayer + TextureView プレビュー    │  TextureView.setRenderEffect で色補正即時反映
│       [再生/停止]  00:02.4 / 00:06.0    │  トリム範囲内をループ再生
│                                        │
├────────────────────────────────────────┤
│ [ 選択中ツールの操作パネル（固定高 ~160dp）] │
│  ・手ブレ補正: 強度 [オフ][標準][強]       │  選択下に切抜目安「拡大 1.12x」等の短い数値
│                [左90°][右90°]           │
│                水平 ◀────●────▶ 0.0°   │  -15°〜+15°
│  ・トリム: [■][■][■][■][■][■]           │  等間隔 6 枚の抽出サムネ列
│            ◀──●━━━━━━━●──▶ 00:01〜00:05 │  Material 3 RangeSlider（最小 1.0 秒）
│  ・補正: [原画][鮮明][自然][暖色][シネマ][白黒]│  横スクロール FilterChip
│          [明るさ][コントラスト][彩度][色温度]│  単一 Slider
├────────────────────────────────────────┤
│     [手ブレ補正]     [トリム]     [補正]  │  Material 3 NavigationBar（3 項目）
└────────────────────────────────────────┘
```
- **保存動作**: 変更なし（`isNoOp`）なら `保存` ボタン無効。押下で `VideoExportScheduler.enqueue(context, request)`（WorkManager）を投入し、即座にギャラリー画面へ戻る（バックグラウンドで継続し、ギャラリー上部バー＋通知で進捗表示）。

### 3.4 ライブ画面（`LiveScreen.kt`）の追加要素
- 既存操作バー（`開始`/`停止`・`全画面`・`音声`）の末尾に `FilterChip` **`暗所補正`** を追加。
- 通常表示・全画面表示（`FullscreenLive`）の両方で同じ `lowLightBoost` 状態を共有し、`TextureView` に AGSL `RenderEffect` を適用。

### 3.5 UI ラベル規約（`res/values/strings.xml` 追記一覧）
すべて 2〜4 文字の漢語名詞または定着カタカナ語に統一（語りかけ・和語・英語直訳なし）。

| キー | 文言 | 用途 |
|---|---|---|
| `edit` | `編集` | プレビューボタン・編集画面タイトル |
| `edit_adjust` | `補正` | 下部タブ（写真・動画） |
| `edit_filter` | `フィルタ` | 下部タブ（写真） |
| `edit_rotate` | `回転` | 下部タブ（写真） |
| `edit_crop` | `切抜` | 下部タブ（写真） |
| `edit_stabilize` | `手ブレ補正` | 下部タブ（動画） |
| `edit_trim` | `トリム` | 下部タブ（動画） |
| `edit_auto` | `自動補正` | ワンタップ自動改善ボタン |
| `edit_reset` | `リセット` | パラメータ初期化 |
| `edit_undo` | `元に戻す` | Undo アクション |
| `edit_compare` | `比較` | 元画像比較（長押し） |
| `edit_original` | `元画像` | 比較中バッジ |
| `edit_save` | `保存` | 新規ファイル書き出し |
| `edit_discard` | `破棄` | 未保存離脱確認 |
| `edit_discard_message` | `編集内容を破棄します。` | 確認ダイアログ本文 |
| `edit_brightness` | `明るさ` | 補正スライダ |
| `edit_contrast` | `コントラスト` | 補正スライダ |
| `edit_saturation` | `彩度` | 補正スライダ |
| `edit_temperature` | `色温度` | 補正スライダ |
| `edit_shadows` | `シャドウ` | 補正スライダ |
| `edit_highlights` | `ハイライト` | 補正スライダ |
| `edit_sharpness` | `シャープ` | 補正スライダ |
| `edit_denoise` | `ノイズ除去` | 補正スライダ |
| `edit_strength` | `強度` | フィルタ強度 |
| `edit_level` | `水平` | 傾き微調整 |
| `edit_rotate_left` | `左90°` | 反時計回り 90° |
| `edit_rotate_right` | `右90°` | 時計回り 90° |
| `edit_flip_h` | `左右反転` | 水平ミラー |
| `edit_crop_free` | `自由` | 比率チップ |
| `edit_filter_none` | `原画` | フィルタ 0 |
| `edit_filter_vivid` | `鮮明` | フィルタ 1 |
| `edit_filter_natural` | `自然` | フィルタ 2 |
| `edit_filter_warm` | `暖色` | フィルタ 3 |
| `edit_filter_cool` | `寒色` | フィルタ 4 |
| `edit_filter_cinema` | `シネマ` | フィルタ 5 |
| `edit_filter_mono` | `白黒` | フィルタ 6 |
| `edit_filter_high_contrast` | `高コントラスト` | フィルタ 7 |
| `edit_stab_off` | `オフ` | ブレ補正強度 |
| `edit_stab_standard` | `標準` | ブレ補正強度（10% 枠） |
| `edit_stab_strong` | `強` | ブレ補正強度（18% 枠） |
| `edit_video_analyzing` | `解析` | 進捗フェーズ 1 |
| `edit_video_exporting` | `書出` | 進捗フェーズ 2 |
| `edit_video_queued` | `処理開始` | 投入後 Snackbar |
| `edit_video_cancel` | `中止` | 書き出しキャンセル |
| `edit_corrupt_file` | `読込失敗` | 破損ファイルエラー |
| `live_low_light` | `暗所補正` | ライブ画面チップ |

---

## 4. アーキテクチャ・データフロー・詳細実装仕様

### 4.1 ファイル命名規則と `MediaLibrary` 拡張
- **保存先**: 既存と同じ `filesDir/media/`（`FileProvider`・`saveToMediaStore`・`GalleryScreen` がそのまま動作）。
- **命名規則**:
  - 確定ファイル: `<baseStem>_edit_<yyyyMMdd_HHmmss>.jpg`（写真）/ `.mp4`（動画）。※元ファイルが既に `_edit_` を含む場合は末尾の `_edit_\d{8}_\d{6}` を剥がしてから再付与し、ファイル名肥大化を防ぐ。
  - 一時ファイル: `.tmp_<yyyyMMdd_HHmmss_SSS>.<ext>`（書込完了後に `renameTo` で原子的に確定）。
- **`MediaLibrary.kt` 拡張**:
  - `list(ctx)`: `.` 始まりファイル（一時ファイル）を除外するフィルタ `!it.name.startsWith(".")` を追加。
  - `LocalMedia.isEdited: Boolean`: `file.nameWithoutExtension.contains("_edit_")`。
  - `newEditedFile(ctx: Context, source: File, ext: String): File` と `tempFile(ctx: Context, ext: String): File` を追加。
  - `GalleryScreen.kt`:
    - 未取得件数: `val pending = (glassCount - media.count { !it.isEdited }).coerceAtLeast(0)`（編集ファイルで未取得バッジが狂わないようにする）。
    - 削除ダイアログ: `!target.isEdited` のときのみ `グラス側` チェックボックスを表示。

### 4.2 写真編集・画質改善パイプライン

```
[filesDir/media/IMAG0002.JPG]
   ├─(編集開始時・最大長辺 1600px)─▶ previewBitmap ─▶ Compose Image + AGSL RenderEffect (60fps)
   ├─(自動補正押下・最大長辺 512px)─▶ PhotoAnalyzer.analyze() ─▶ AutoEnhance.suggest() ─▶ PhotoEditParams 更新
   └─(保存押下・フル解像度 3000×4000)─▶ PhotoExporter:
        1. BitmapFactory.decodeFile (ARGB_8888, null/破損チェック)
        2. 幾何変換 (rotate90 → flipH → straighten+autoZoom → normalizedCrop)
        3. HardwareRenderer + RenderNode + AGSL RuntimeShader (2パス: Denoise → Tone/USM/Filter)
        4. JPEG(quality=92) を .tmp へ保存 → ExifInterface で元メタデータ複製 (Orientation=NORMAL) → renameTo
```

#### 4.2.1 パラメータモデル（`edit/PhotoEditParams.kt`）
```kotlin
enum class FilterPreset { NONE, VIVID, NATURAL, WARM, COOL, CINEMA, MONO, HIGH_CONTRAST }

data class CropRect(val left: Float = 0f, val top: Float = 0f, val right: Float = 1f, val bottom: Float = 1f) {
    fun isFull(): Boolean = left <= 0.001f && top <= 0.001f && right >= 0.999f && bottom >= 0.999f
}

data class PhotoEditParams(
    val brightness: Float = 0f,      // -1.0 .. +1.0（露出オフセット ±0.35 相当）
    val contrast: Float = 0f,        // -1.0 .. +1.0（倍率 0.5 .. 1.6）
    val saturation: Float = 0f,      // -1.0 .. +1.0（倍率 0.0 .. 1.8）
    val temperature: Float = 0f,     // -1.0（寒色）.. +1.0（暖色）
    val tint: Float = 0f,            // -1.0（緑）.. +1.0（マゼンタ、主に自動補正の黄緑かぶり除去用）
    val shadows: Float = 0f,         // -1.0 .. +1.0（暗部リフト）
    val highlights: Float = 0f,      // -1.0 .. +1.0（明部圧縮）
    val sharpness: Float = 0f,       //  0.0 .. +1.0（閾値付き USM 強度）
    val denoise: Float = 0f,         //  0.0 .. +1.0（Y/CbCr バイラテラル強度）
    val filter: FilterPreset = FilterPreset.NONE,
    val filterStrength: Float = 0.8f,//  0.0 ..  1.0
    val rotate90: Int = 0,           // 0, 90, 180, 270
    val flipH: Boolean = false,
    val levelDegrees: Float = 0f,    // -45.0 .. +45.0
    val crop: CropRect = CropRect(),
)
```

#### 4.2.2 自動補正アルゴリズム（`edit/PhotoAnalyzer.kt`, `edit/AutoEnhance.kt` — 純 Kotlin・Android 非依存）
入力: `IntArray`（ARGB_8888, 幅 `w`, 高さ `h`, 最大 512px 縮小画像）。
1. **輝度ヒストグラム**（`Y = 0.299R + 0.587G + 0.114B`, 0..255）から `p2`, `p5`, `p50`, `p95`, `p98` を算出。
2. **露出・シャドウ・ハイライト・コントラスト**:
   - `brightness = clamp((128f - p50) / 140f, -0.35f, 0.45f)`
   - 暗所持ち上げ: `p5 < 25` かつ `p50 < 120` なら `shadows = clamp((120f - p50) / 120f * 0.65f, 0f, 0.65f)`
   - 明部保護: `p98 > 235` なら `highlights = -clamp((p98 - 235f) / 40f, 0f, 0.5f)`
   - コントラスト伸長: `span = (p95 - p5).coerceAtLeast(30f)` → `contrast = clamp((200f - span) / 220f, 0f, 0.55f)`（`IMAG0004` のような狭いレンジで強く効き、適正画像では控えめ）
3. **色かぶり補正（Gray World クリップ版）**:
   - 極端な暗部 (`Y < 20`)・白飛び (`Y > 235`) を除外した画素の `avgR, avgG, avgB` を集計し `avg = (avgR + avgG + avgB) / 3f`。
   - `temperature = clamp(((avgB - avgR) / avg) * 1.4f, -0.45f, 0.45f)`（青不足・黄かぶりを寒色側へ戻す）
   - `tint = clamp(((avgG - (avgR + avgB) * 0.5f) / avg) * 1.8f, -0.35f, 0.35f)`（G5 特有の緑かぶりをマゼンタ側へ補正）
4. **ノイズ推定とシャープ強度**:
   - 3×3 ラプラシアン絶対値の中央値 `mad`（Immerkaer 簡易推定）からノイズレベル `sigma = mad * 0.85f`。
   - `denoise = clamp((sigma - 4f) / 18f, 0.15f, 0.70f)`
   - `sharpness = clamp(0.55f - denoise * 0.35f, 0.25f, 0.55f)`（ノイズが多いほどシャープ控えめ＋バイラテラル強め）
   - `saturation = 0.15f`（眠い彩度を軽く底上げ）

#### 4.2.3 水平補正の自動内接ズーム数式（`edit/GeometryMath.kt` — 純 Kotlin）
傾き角 $\theta = |\text{levelDegrees}| \cdot \pi / 180$、アスペクト比 $a = w / h$ のとき、回転後に黒縁が出ない最小拡大率:
$$s(\theta, a) = \cos\theta + \sin\theta \cdot \max\left(a, \frac{1}{a}\right)$$
（例: 3000×4000 `a=0.75` で $\theta=10^\circ$ のとき $s = 0.9848 + 0.1736 \times 1.3333 \approx 1.216$）。プレビュー（`graphicsLayer`）と書出（`Matrix`）の両方でこの単一関数を使う。

#### 4.2.4 AGSL シェーダ仕様（`edit/PhotoShader.kt`）
**処理順序（厳守）**: `① YCbCr 5×5 エッジ保持バイラテラル（denoise > 0 のみ）` → `② WB（temperature/tint）・露出・シャドウ/ハイライト・コントラスト・彩度・フィルタ合成` → `③ 閾値付き USM 3×3（sharpness > 0 のみ、|center - blur| > 0.03 のエッジのみ強調）`。
- 2 パス構成を `RenderEffect.createChainEffect(toneAndSharpenEffect, denoiseEffect)` で連結する（`denoise == 0f` のときは `toneAndSharpenEffect` 単体でスキップ）。
- **Uniform 契約**:
  - `DenoiseShader`: `uniform shader inputShader; uniform float2 texelSize; uniform float strength;`
    - 空間重み $\sigma_s = 1.5$、輝度レンジ重み $\sigma_Y = 0.04 + 0.08 \cdot \text{strength}$、色差レンジ重み $\sigma_C = 0.12 + 0.20 \cdot \text{strength}$（色ノイズを強く消しエッジを保つ）。
  - `ToneSharpenShader`: `uniform shader inputShader; uniform float2 texelSize; uniform float brightness, contrast, saturation, temperature, tint, shadows, highlights, sharpness, filterStrength; uniform int filterId;`
- **GPU フル解像度書き出し（`edit/PhotoExporter.kt`）**:
  - `HardwareRenderer` + `RenderNode("photo_export")` + `ImageReader.newInstance(outW, outH, PixelFormat.RGBA_8888, 1, HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE or HardwareBuffer.USAGE_GPU_COLOR_OUTPUT)`。
  - 取得した `image.hardwareBuffer` を `Bitmap.wrapHardwareBuffer(hb, ColorSpace.get(ColorSpace.Named.SRGB))` → `.copy(Bitmap.Config.ARGB_8888, false)` で安全に読み出し（`rowStride` ズレを完全回避）。
  - 入力長辺が 4096px 超の場合のみ 4096px へ縮小。`HardwareRenderer` 例外時は `CpuPhotoProcessor` へフォールバック。
  - `ExifInterface`: 元ファイルから `TAG_DATETIME`, `TAG_DATETIME_ORIGINAL`, `TAG_MAKE`, `TAG_MODEL`, `TAG_IMAGE_DESCRIPTION`, GPS タグ群をコピーし、`TAG_ORIENTATION` は `ORIENTATION_NORMAL`（回転済みのため）を書き込む。

#### 4.2.5 JVM 検証用 CPU リファレンス処理（`edit/CpuPhotoProcessor.kt`）
- `PhotoShader` と同一の式（バイラテラル簡易 3×3/5×5・WB・露出・シャドウ/ハイライト・コントラスト・彩度・閾値付き USM・フィルタ）を純 Kotlin `IntArray` 上で実装。
- 用途: ① 開発機上の JVM 単体テストで `captures/g5files/IMAG0002.JPG` / `IMAG0004.JPG` に適用し数値改善を機械検証、② GPU 書き出し例外時の安全フォールバック。

---

### 4.3 動画ブレ補正・編集パイプライン（2 パス・バックグラウンド）

```
[VideoEditScreen: 保存押下]
   └─▶ VideoExportScheduler.enqueue(WorkManager: OneTimeWorkRequest, tag="video_export")
         └─▶ VideoExportWorker (CoroutineWorker + ForegroundInfo(FOREGROUND_SERVICE_TYPE_DATA_SYNC))
               ├─ [Pass 1: 0% → 40%] (stabilize != OFF のとき)
               │    MediaExtractor + MediaCodec(HW Decode, Surface 無し, YUV420Flexible)
               │      → Y プレーンを 8×8 間引き (~188×252 FloatArray)
               │      → OpticalFlowLk (6×8 格子 Shi-Tomasi 最大 96 点 + 3階層ピラミッド LK)
               │      → RigidRansac (2D 剛体 dx, dy, dTheta, 60回, inlier 閾値 2.0px)
               │      → TrajectorySmoother (ガウス平滑 + tanh ソフトクランプ + 最小ズーム確定)
               │      → StabilizationTrack(frameTransforms: List<FrameTransform>, zoom: Float)
               └─ [Pass 2: 40% → 100%]
                    HandlerThread("media3-transformer") 上で Media3 Transformer 1.9.2 起動:
                      MediaItem (ClippingConfiguration: trimStartMs..trimEndMs)
                      Video Effects:
                        1. StabilizeMatrixTransformation (時間補間 NDC 行列 + 90°回転 + 水平角)
                        2. VideoToneEffects (Contrast / RgbAdjustment / HslAdjustment / Filter)
                        3. Presentation.createForWidthAndHeight(alignedW, alignedH, LAYOUT_SCALE_TO_FIT)
                      Audio: パススルー（トリム同期は Media3 自動処理）
                      出力: .tmp_xxx.mp4 → 完了後 renameTo(<stem>_edit_<ts>.mp4)
```

#### 4.3.1 Pass 1: 純 Kotlin オプティカルフロー＆軌道平滑化の詳細仕様
Android 非依存パッケージ（`edit/stabilize/`）として実装し、JVM 単体テスト可能にする。
1. **特徴点選択（`OpticalFlowLk.kt`）**:
   - 入力グレイスケール `FloatArray(w * h)`（`w ≈ 188, h ≈ 252`, 値域 `0..255`）。
   - 画像端 10% を除外し、6×8 グリッド（48 セル）に分割。各セルで勾配構造テンソル（3×3 窓）の最小固有値 $\lambda_{\min} = \frac{I_{xx}+I_{yy} - \sqrt{(I_{xx}-I_{yy})^2 + 4I_{xy}^2}}{2}$ を計算し、閾値以上の極大点から上位 2 点（計最大 96 点）を抽出。
2. **3 階層ピラミッド Lucas-Kanade（`OpticalFlowLk.kt`）**:
   - ピラミッド層: Level 0 (`w×h`), Level 1 (`w/2 × h/2`), Level 2 (`w/4 × h/4`)（2×2 ボックス平均で生成）。
   - 各層で 7×7 窓の反復 LK（最大 10 回、更新量 $< 0.05\text{px}$ で収束）。
   - **Forward-Backward チェック**: $I_{t-1} \to I_t$ で得た点 $p'$ から $I_t \to I_{t-1}$ へ逆追跡して $p''$ を得て $\|p - p''\| > 1.5\text{px}$ の点を棄却（動体やオクルージョンによる誤追跡を排除）。
3. **RANSAC 2D 剛体推定（`RigidRansac.kt`）**:
   - 対応点ペア $(p_i, q_i)$ から 2 点 $(a, b)$ をランダム抽出（再現性のため固定シード `Random(42)` 使用、距離 $< 10\text{px}$ のペアは除外）。
   - 角度 $\Delta\theta = \text{atan2}(q_b - q_a) - \text{atan2}(p_b - p_a)$、並進 $(\Delta x, \Delta y) = \bar{q} - R(\Delta\theta)\bar{p}$ を算出。
   - 60 回サンプリングで距離誤差 $< 2.0\text{px}$ のインライア最大モデルを選び、全インライアで最小二乗再推定（Procrustes 閉形式解）。
   - インライア $< 6$ 点、またはフレーム平均輝度 $< 8$（暗転）や異常ジャンプ（$|\Delta x| > 0.25w$ or $|\Delta\theta| > 15^\circ$）は `(0f, 0f, 0f)` へフォールバック。
4. **軌道平滑化とズーム制約（`TrajectorySmoother.kt`）**:
   - 累積軌道 $X_t = \sum_{k=1}^t \Delta x_k$, $Y_t = \sum_{k=1}^t \Delta y_k$, $\Theta_t = \sum_{k=1}^t \Delta \theta_k$。
   - 強度プリセット:
     - `STANDARD`: ガウス窓 $\sigma = 10$ フレーム（半径 30）、最大変位上限 `maxShiftRatio = 0.05`（片側 5% = 合計 10% クロップ枠）、最大回転補正 `maxRotDeg = 3.5°`、固定/最小ズーム `zoom = 1.12f`。
     - `STRONG`: ガウス窓 $\sigma = 20$ フレーム（半径 60）、`maxShiftRatio = 0.08`（合計 16〜18% 枠）、`maxRotDeg = 6.0°`、`zoom = 1.22f`。
   - 生補正量 $c_t = \text{smooth}_t - \text{raw}_t$ に対し、端が切れないよう滑らかにクランプ: $c'_t = M \cdot \tanh(c_t / M)$（ここで $M$ は各軸の上限）。
   - 全フレームの $(c'_{x,t}, c'_{y,t}, c'_{\theta,t})$ から四隅が画面内に収まる必要ズーム $z_{\text{req}}$ を計算し、`finalZoom = max(presetMinZoom, z_req).coerceAtMost(1.30f)` とする。

#### 4.3.2 Pass 2: `StabilizeMatrixTransformation` の NDC 行列仕様（重要罠の明記）
Media3 1.9.2 の `MatrixTransformation.getMatrix(presentationTimeUs)` は **OpenGL NDC 座標 `[-1, +1] × [-1, +1]`**（中央原点・**Y 軸上向き**）で動作する。
- 入力サイズ `(w, h)` を `configure(inputWidth, inputHeight)` で保持し、`ar = w.toFloat() / h.toFloat()`。
- **時刻補間**: `presentationTimeUs` に対し `frameTransforms` を二分探索して隣接 2 フレームを線形補間（トリム開始時は `presentationTimeUs + trimStartUs` で参照するか、Pass 1 自体を `trimStartUs..trimEndUs` のみ解析する → **推奨: Pass 1 も `trimStartUs..trimEndUs` のみ解析し、`ptsUs - trimStartUs` をキーにする**ことで解析時間も短縮・時刻ズレなし）。
- **行列組立（この順序を厳守。順序を誤ると回転で画像が平行四辺形に歪む）**:
  ```kotlin
  val m = android.graphics.Matrix()
  val txNdc = (2f * dxPx / w)
  val tyNdc = (-2f * dyPx / h) // 画像座標 Y 下向き → OpenGL NDC Y 上向き
  val totalRotDeg = rotDeg + userLevelDegrees + userRotate90
  val totalZoom = zoom * GeometryMath.autoZoomForAngle(userLevelDegrees, ar)
  m.postScale(ar, 1f)             // 1. 正方形空間へ
  m.postRotate(-totalRotDeg)      // 2. OpenGL 反時計回り補正（符号は実機・単体テストで統一）
  m.postScale(1f / ar, 1f)        // 3. 元アスペクトへ戻す
  m.postScale(totalZoom, totalZoom) // 4. 黒縁隠し拡大
  m.postTranslate(txNdc, tyNdc)   // 5. 並進補正
  ```
- **90° / 270° 回転時の出力サイズ**: `configure(w, h)` で 90°/270° のときは `Size(h, w)` を返す（または Media3 標準の `ScaleAndRotateTransformation.Builder().setRotationDegrees(rotate90).build()` を手前に別 Effect として積む → **推奨: 90° 回転は `ScaleAndRotateTransformation` を別 Effect に分離し、`StabilizeMatrixTransformation` はブレ補正＋水平微調整に専念させる**ことでアスペクト計算が単純化）。
- **16 ピクセル整列（G5 動画 `1508×2016` 対策）**:
  - 最終 Effect に `Presentation.createForWidthAndHeight(alignedW, alignedH, Presentation.LAYOUT_SCALE_TO_FIT)` を追加（`alignedW = (w / 16) * 16`, `alignedH = (h / 16) * 16`。G5 縦動画 `1508×2016` → `1504×2016`）。

#### 4.3.3 バックグラウンド実行（`WorkManager` + `ForegroundInfo`）
- `VideoExportWorker : CoroutineWorker`
- 起動直後に `setForeground(createForegroundInfo(phase, percent))` を呼ぶ（`ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC`、通知チャンネル `dpvr_media_export` IMPORTANCE_LOW）。
- Media3 `Transformer` は単一 Looper スレッド制約があるため、`HandlerThread("dpvr-video-export")` を生成し `Transformer.Builder(applicationContext).setLooper(ht.looper).setVideoMimeType(MimeTypes.VIDEO_H264)` で起動。`suspendCancellableCoroutine` で完了/失敗を待機し、キャンセル時は `handler.post { transformer.cancel() }`＋`.tmp` 削除＋`ht.quitSafely()`。
- 250ms 周期で `transformer.getProgress(progressHolder)` をポーリングし、全体進捗 `40 + (progress * 60 / 100)` を `VideoExportStatus`（`StateFlow`）と通知へ反映。

### 4.4 ライブ映像の暗所補正（`LiveScreen.kt` + `edit/LiveLowLightShader.kt`）
- `LiveScreen.kt` の `VideoSurface` を `SurfaceView` → `TextureView` に置換:
  - `onSurfaceTextureAvailable`: `val s = Surface(st); attached = s; controller.attachSurface(s)`
  - `onSurfaceTextureDestroyed`: `attached?.let { controller.detachSurface(it); it.release() }; attached = null; return true`
- `lowLightBoost: Boolean` に応じて `AndroidView` の `update` ブロックで `view.setRenderEffect(if (lowLightBoost) LiveLowLightShader.createRenderEffect() else null)` を切り替え。
- シェーダ内容（軽量 1 パス・<1ms）: `pow(rgb, vec3(0.68))` ガンマ補正＋暗部リフト `rgb += (1.0 - lum) * (1.0 - lum) * 0.10 * rgb`＋ハイライトソフトクリップ＋軽い彩度維持。`LiveStreamer` には一切触れない。

---

## 5. パッケージ・ファイル構成と依存ライブラリ

### 5.1 新規ファイル一覧
```
app/src/main/java/dev/dpvr/g5/
├── edit/
│   ├── PhotoEditParams.kt           # 写真編集パラメータ・CropRect・FilterPreset
│   ├── GeometryMath.kt              # 水平補正自動ズーム・クロップ座標計算（純 Kotlin）
│   ├── PhotoAnalyzer.kt             # ヒストグラム・色平均・ノイズ推定（純 Kotlin）
│   ├── AutoEnhance.kt               # 解析結果 → 推奨 PhotoEditParams（純 Kotlin）
│   ├── CpuPhotoProcessor.kt         # 純 Kotlin CPU 画素処理（JVM 検証＋GPU フォールバック）
│   ├── PhotoShader.kt               # AGSL RuntimeShader（Denoise + Tone/USM/Filter）
│   ├── PhotoExporter.kt             # HardwareRenderer フル解像度書出＋EXIF 複製＋原子的保存
│   ├── LiveLowLightShader.kt        # ライブ RTSP 用軽量 AGSL 暗所補正
│   ├── VideoEditRequest.kt          # 動画編集パラメータ（Serializable: WorkManager InputData 用）
│   ├── VideoExportStatus.kt         # 書き出し進捗 StateFlow（Gallery/VideoEdit 共通購読）
│   ├── VideoExportWorker.kt         # WorkManager CoroutineWorker + FGS + Media3 Transformer 1.9.2
│   └── stabilize/
│       ├── OpticalFlowLk.kt         # 6×8 格子 Shi-Tomasi + 3階層ピラミッド LK + FB チェック（純 Kotlin）
│       ├── RigidRansac.kt           # RANSAC 2D 剛体推定 + Procrustes 精密化（純 Kotlin）
│       ├── TrajectorySmoother.kt    # 軌道ガウス平滑 + tanh クランプ + 必要ズーム計算（純 Kotlin）
│       ├── VideoMotionEstimator.kt  # MediaExtractor + MediaCodec Y プレーン間引き → Pass1 実行
│       └── StabilizeMatrixTransformation.kt # Media3 MatrixTransformation（NDC 補間行列）
└── ui/edit/
    ├── EditRoutes.kt                # edit/photo/{name}, edit/video/{name} ルート定義
    ├── PhotoEditScreen.kt           # 写真編集画面（M3: 補正/フィルタ/回転/切抜・比較・Undo・保存）
    ├── CropOverlay.kt               # 切抜 3×3 グリッド・4隅ドラッグ枠・比率固定
    └── VideoEditScreen.kt           # 動画編集画面（M3: ExoPlayer+TextureView・手ブレ補正/トリム/補正）
```

### 5.2 既存ファイルへの最小変更点
| 既存ファイル | 変更内容 |
|---|---|
| `gradle/libs.versions.toml` | 下表の 6 ライブラリ追加（`minCompileSdk <= 35` 実測確認済） |
| `app/build.gradle.kts` | 上記 6 依存を追加 |
| `app/src/main/AndroidManifest.xml` | `FOREGROUND_SERVICE_DATA_SYNC` 権限追加、`WorkManager` `SystemForegroundService` に `foregroundServiceType="dataSync"`（`tools:node="merge"`）宣言 |
| `app/src/main/res/values/strings.xml` | §3.5 の文字列追加、`settings_licenses` に `AndroidX Media3 Apache-2.0` 追加 |
| `wifi/MediaLibrary.kt` | `.` 始まり除外、`LocalMedia.isEdited`、`newEditedFile` / `tempFile` 追加 |
| `ui/AppScaffold.kt` | `EditRoutes.PHOTO` / `EditRoutes.VIDEO` の `composable` 登録、編集画面では共通 TopBar/BottomBar を隠す |
| `ui/gallery/GalleryScreen.kt` | `PreviewDialog` に `編集` ボタン追加、`VideoExportStatus` 進捗バー＋完了自動更新、`pending` / 削除ダイアログの `isEdited` 対応 |
| `ui/live/LiveScreen.kt` | `SurfaceView` → `TextureView` 置換、`暗所補正` `FilterChip` 追加 |

### 5.3 追加依存ライブラリ（Maven 座標・バージョン確定）
すべて Google Maven（既存リポジトリ設定のまま解決可）、`compileSdk = 35` / AGP `8.9.1` 互換を AAR メタデータで検証済み（※Media3 `1.10.0+` は `minCompileSdk=36` のため **`1.9.2`** を固定）。

```toml
# gradle/libs.versions.toml ([versions] 追記)
exifinterface = "1.4.1"
media3 = "1.9.2"
work = "2.10.1"

# ([libraries] 追記)
androidx-exifinterface = { group = "androidx.exifinterface", name = "exifinterface", version.ref = "exifinterface" }
androidx-media3-common = { group = "androidx.media3", name = "media3-common", version.ref = "media3" }
androidx-media3-effect = { group = "androidx.media3", name = "media3-effect", version.ref = "media3" }
androidx-media3-exoplayer = { group = "androidx.media3", name = "media3-exoplayer", version.ref = "media3" }
androidx-media3-transformer = { group = "androidx.media3", name = "media3-transformer", version.ref = "media3" }
androidx-work-runtime-ktx = { group = "androidx.work", name = "work-runtime-ktx", version.ref = "work" }
```

| ライブラリ | バージョン | AAR/APK 増分目安 | minCompileSdk | ライセンス |
|---|---:|---:|---:|---|
| `androidx.exifinterface:exifinterface` | `1.4.1` | +0.07 MB | 34 | Apache-2.0 |
| `androidx.media3:media3-transformer` | `1.9.2` | +0.40 MB | 35 | Apache-2.0 |
| `androidx.media3:media3-effect` | `1.9.2` | +0.25 MB | 35 | Apache-2.0 |
| `androidx.media3:media3-exoplayer` | `1.9.2` | +1.51 MB | 35 | Apache-2.0 |
| `androidx.media3:media3-common` | `1.9.2` | +0.51 MB | 35 | Apache-2.0 |
| `androidx.work:work-runtime-ktx` | `2.10.1` | +0.35 MB | 35 | Apache-2.0 |
| **合計** | — | **約 +3.1 MB**（ネイティブ `.so` 0 本） | **≤ 35** | **すべて Apache-2.0** |

---

## 6. 作業分割（P1〜P6）・依存関係・機械的完了条件

1 タスク = 1 DeepSeek ワーカー（半日以内）。

### 依存グラフと並列レーン
```
P1 (依存追加 + MediaLibrary 拡張 + 写真モデル/自動補正/CPU処理 + 実画像 JVM テスト)
 ├── [レーン A] P2 (写真 AGSL シェーダ + GPU 書出 + PhotoEditScreen + Gallery/Nav 接続)
 ├── [レーン B] P3 (純 Kotlin 動画スタビライザ: LK + RANSAC + 平滑化 + 合成/実データ JVM テスト)
 │                └── P4 (VideoMotionEstimator + StabilizeMatrix + VideoExportWorker/WorkManager)
 │                      └── P5 (VideoEditScreen + ExoPlayer/TextureView + Gallery 進捗連携)
 └── [レーン C] P6 (LiveScreen TextureView 化 + 暗所補正 AGSL)
(P2, P5, P6) → 最終監査（ビルド・全テスト・APK サイズ・実機 E2E）
```

| ID | タスク名 | 依存 | 並列可否 | 主な成果物 | 機械的完了条件 |
|---|---|---|---|---|---|
| **P1** | 基盤依存・MediaLibrary・写真解析＆自動補正コア | なし | 単独先行 | `libs.versions.toml`, `app/build.gradle.kts`, `AndroidManifest.xml`, `strings.xml`, `MediaLibrary.kt`, `PhotoEditParams.kt`, `GeometryMath.kt`, `PhotoAnalyzer.kt`, `AutoEnhance.kt`, `CpuPhotoProcessor.kt` | ① `./gradlew :app:testDebugUnitTest :app:assembleDebug` 成功<br>② JVM 単体テストで `captures/g5files/IMAG0002.JPG` と `IMAG0004.JPG` を `ImageIO.read` で読み込み、`AutoEnhance` → `CpuPhotoProcessor` 適用前後の数値を検証:<br>　- `IMAG0004`: 輝度 `(p95 - p5)` が適用前（~154）より **+15 以上拡大**<br>　- 両画像: RGB 平均の最大差 `max(R,G,B) - min(R,G,B)` が適用前より **30% 以上縮小**（色かぶり低減）<br>　- 両画像: 白飛び/黒つぶれ画素（0 または 255）が **2% 未満**<br>③ `GeometryMath.autoZoomForAngle`（0°=1.0, 10°/3:4≈1.216）と `MediaLibrary.isEdited` / 連番命名テスト合格 |
| **P2** | 写真 AGSL シェーダ・GPU 書き出し・写真編集画面 | P1 | P3, P6 と並列可 | `PhotoShader.kt`, `PhotoExporter.kt`, `EditRoutes.kt`, `CropOverlay.kt`, `PhotoEditScreen.kt`, `AppScaffold.kt`（写真ルート）, `GalleryScreen.kt`（`編集` ボタン・`isEdited` 補正） | ① `./gradlew :app:testDebugUnitTest :app:assembleDebug` 成功<br>② 回転・クロップ矩形クランプ・Undo スタック上限（20 手）の単体テスト合格<br>③ 実機検証（または `adb` 確認）: ギャラリー写真 → `編集` → `自動補正`・フィルタ・傾き調整・`比較` 長押し → `保存` で `filesDir/media/*_edit_*.jpg` が生成され、元ファイルが残存し、EXIF `Orientation=1` かつ寸法正常 |
| **P3** | 純 Kotlin 動画ブレ補正アルゴリズム群（LK・RANSAC・平滑化） | P1 | P2, P6 と並列可 | `edit/stabilize/OpticalFlowLk.kt`, `RigidRansac.kt`, `TrajectorySmoother.kt`, `StabilizeMatrixTransformation.kt`（純行列計算部） | ① `./gradlew :app:testDebugUnitTest` 全合格:<br>　- 合成画像（チェッカー/テクスチャ）に既知 `(dx=+4.0px, dy=-3.0px, θ=+2.0°)` を与えた推定誤差が **並進 < 0.8px・回転 < 0.3°**<br>　- 60 フレーム合成ブレ軌道（低周波パン＋高周波ジッタ振幅 8px / 3°）で、平滑化後のフレーム間ジッタ分散が **60% 以上削減** かつ全フレーム変位がクロップ上限内<br>　- 全黒（暗転）フレーム・特徴点 0 件で例外なく `(0, 0, 0)` フォールバック<br>　- NDC 行列生成テスト（Y 反転・アスペクト補正回転）合格 |
| **P4** | 動画モーション抽出＆WorkManager/Media3 バックグラウンド書出 | P3 | P2, P6 と並列可 | `VideoEditRequest.kt`, `VideoExportStatus.kt`, `VideoMotionEstimator.kt`, `VideoExportWorker.kt` | ① `VideoEditRequest` JSON 直列化/復号、16px 整列計算（`1508×2016 → 1504×2016`）、時刻補間二分探索の JVM 単体テスト全合格<br>② `./gradlew :app:assembleDebug :app:assembleRelease` 成功（ProGuard/R8 難読化通過を確認） |
| **P5** | 動画編集画面＆ギャラリー進捗・キャンセル連携 | P2, P4 | P6 と並列可 | `VideoEditScreen.kt`, `AppScaffold.kt`（動画ルート）, `GalleryScreen.kt`（進捗バー・中止・完了更新） | ① トリム範囲クランプ（最小 1.0 秒）・`isNoOp` 判定の単体テスト合格<br>② `./gradlew :app:assembleDebug` 成功<br>③ 実機で `IMAG0007.MP4`（または端末内 MP4）→ `編集` → `手ブレ補正=標準`＋トリム → `保存` → 通知＆ギャラリー進捗バー完走 → `*_edit_*.mp4` 生成・再生可能・元動画残存を確認 |
| **P6** | ライブ映像暗所補正（`TextureView` + AGSL）＆統合監査 | P1 | P2〜P5 と並列可（監査は最後） | `LiveLowLightShader.kt`, `LiveScreen.kt`（`SurfaceView`→`TextureView`・`暗所補正` チップ） | ① `./gradlew :app:testDebugUnitTest :app:assembleRelease` 成功<br>② 禁止 BLE コマンド不在テスト（既存 `G5CommandsSafetyTest`）合格維持<br>③ `app-release.apk` サイズ増が v1.0（46MB）比 **+10MB 未満**（予算 +30MB 以内）<br>④ 実機でライブプレビュー表示・`暗所補正` ON/OFF 即時切替・全画面表示・配信無影響を確認 |
