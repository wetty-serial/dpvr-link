# 録音ポップアップ設計（2026-12-12）

## 意図
ホームの「録音」ボタン長押しは、現在の自動撮影ダイアログではなく、録音に特化した設定ポップアップを出す。選択済み配置は [録音ポップアップのデザイン案](../../../mockups/audio-capture-popup-20261212.html) の①「録音画面下のポップアップ」。

## ゴール
- 録音ボタン長押しで、画面下から出る録音専用ポップアップを表示する。
- ポップアップには録音状態（停止中/録音中/転送中）、経過時間、保存先注意、停止ボタンを出す。
- 既存の自動撮影（間隔写真・間隔動画・無限録画）は変更しない。
- 撮影ボタンと録画ボタン長押しは既存の自動撮影ダイアログのままにする。

## 非ゴール
- 録音ファイルのスマホ側編集、トランスコード、自動転送は今回やらない。
- 転送中にメディアが次へ飛ばされるバグの修正は別タスク。原因調査（logcat）を先に行う。
- 録音の無音検出、自動分割、録音品質設定は未確定のため実装しない。

## 現状
- `HomeScreen.kt` の撮影・録画・録音ボタンはいずれも `onLongClick = { tap(onOpenAutoCapture) }` で、`AutoCaptureDialog` を開く。
- `AutoCaptureDialog` は自動撮影 3 モード専用で、録音モード持っていない。
- 録音送信は `CaptureController.toggleAudioRec()` が `g5.commands.audioRecord(start)` を送る。
- Wi-Fi 転送中は `CaptureController.toggleAudioRec()` が開始をブロックする。

## 方針
1. `HomeScreen.kt` で長押し先をボタン別に分ける。
   - 撮影: `onOpenAutoCapture`
   - 録画: `onOpenAutoCapture`
   - 録音: `onOpenAudioCapturePopup`
2. `AudioCapturePopup.kt` を追加する。
   - `ModalBottomSheet` または既存 M3 の Bottom Sheet パターンを使う。
   - 入力は `capture.audio`, `autoCapture` の転送中状態, 電池しきい値表示のみ。
   - 録音中は「停止」ボタンで `CaptureController.toggleAudioRec()` を呼ぶ。
   - 転送中は「転送中」を理由に開始不可であることを表示する。
3. 表示文言は漢語名詞にする。
   - タイトル: `録音`
   - 状態: `停止中`, `録音中`, `転送中`
   - ボタン: `開始`, `停止`, `閉じる`
   - 注意: `録音ファイルはグラス本体に保存されます`
4. スクリーンショットテストを追加する。
   - 停止中
   - 録音中
   - 転送中

## 受け入れ条件
- 録音ボタン長押しで自動撮影ダイアログではなく録音ポップアップが出る。
- 撮影・録画ボタン長押しは従来どおり自動撮影ダイアログが出る。
- 録音ポップアップから録音開始/停止できる。
- 転送中は録音開始できないことが画面上看える。
- `:app:testDebugUnitTest` と `:app:assembleDebug` が通る。

## 未決
なし。配置は①で確定済み。