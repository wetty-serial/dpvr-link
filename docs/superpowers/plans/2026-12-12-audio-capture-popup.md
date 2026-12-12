# 録音ポップアップ Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use subagent-driven-development (recommended) or executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 録音ボタン長押しで自動撮影ダイアログではなく、録音専用の画面下ポップアップを出す。

**Architecture:** `HomeScreen.kt` の長押し先をボタン別に分け、録音だけ新 file `AudioCapturePopup.kt` の Bottom Sheet を開く。自動撮影の既存 3 モードと送信ロジックは変更しない。

**Tech Stack:** Kotlin, Jetpack Compose Material 3, existing `CaptureController`, existing screenshot tests.

**Spec:** `docs/superpowers/specs/2026-12-12-audio-capture-popup-design.md`

## Global Constraints
- UI labels は短漢語名詞: `録音`, `停止中`, `録音中`, `転送中`, `開始`, `停止`, `閉じる`.
- 撮影・録画ボタン長押しは既存の自動撮影ダイアログのまま。
- 録音送信は既存 `CaptureController.toggleAudioRec()` を使う。
- Wi-Fi 転送中は録音を開始しない。
- 重い検証は rtx3060-build で行う。

## Review Focus
- 録音ボタン長押しが自動撮影ダイアログへ誤遷移しないこと。Task 1 の UI routing test で固定する。
- 転送中に録音開始操作を押しても送信しないこと。Task 2 の pure state/content test で固定する。
- 既存の自動撮影ダイアログが回帰しないこと。Task 3 の screenshot/test で固定する。

---

### Task 1: 長押しルーティング分離

**Files:**
- Modify: `app/src/main/java/dev/dpvr/g5/ui/home/HomeScreen.kt`
- Test: `app/src/test/java/dev/dpvr/g5/ui/home/AudioCaptureUiLogicTest.kt`

**Interfaces:**
- Produces: `HomeScreen` 内で録音長押しだけを開く state/flag 名 (`showAudioCapturePopup`)。

- [ ] **Step 1: Write failing test**

`audioLongPressOpensAudioPopupNotAutoCapture()` を追加し、録音長押しのハンドラが auto capture flag を true にしないことをテストする。

- [ ] **Step 2: Run test to verify it fails**

Run: `./gradlew :app:testDebugUnitTest --tests "dev.dpvr.g5.ui.home.AudioCaptureUiLogicTest"`
Expected: FAIL because routing is not separated.

- [ ] **Step 3: Implement routing split**

`CaptureButton` の録音行だけ `onLongClick = { tap(onOpenAudioCapturePopup) }` に変更し、`showAudioCapturePopup` state を追加する。撮影・録画の `onOpenAutoCapture` は変更しない。

- [ ] **Step 4: Run test to verify it passes**

Run: `./gradlew :app:testDebugUnitTest --tests "dev.dpvr.g5.ui.home.AudioCaptureUiLogicTest"`
Expected: PASS

### Task 2: 録音ポップアップ本体

**Files:**
- Create: `app/src/main/java/dev/dpvr/g5/ui/home/AudioCapturePopup.kt`
- Modify: `app/src/main/java/dev/dpvr/g5/ui/home/HomeScreen.kt`
- Modify: `app/src/main/res/values/strings.xml`
- Test: `app/src/test/java/dev/dpvr/g5/ui/home/AudioCaptureUiLogicTest.kt`

**Interfaces:**
- Consumes: `capture.audio`, `g5.wifiTransferActive`, `CaptureController.toggleAudioRec()`.
- Produces: `AudioCapturePopup(onDismiss, onStartStop)` と pure content `AudioCapturePopupContent(state, transferActive, onDismiss, onStartStop)`.

- [ ] **Step 1: Write failing pure UI tests**

`stoppedStateShowsStart`, `recordingStateShowsStop`, `transferActiveDisablesStart` を追加する。

- [ ] **Step 2: Run tests to verify they fail**

Run: `./gradlew :app:testDebugUnitTest --tests "dev.dpvr.g5.ui.home.AudioCaptureUiLogicTest"`
Expected: FAIL because `AudioCapturePopup` does not exist.

- [ ] **Step 3: Implement popup and strings**

M3 Bottom Sheet に録音状態・経過・注意・開始/停止を出す。転送中は開始不可表示にする。文言は strings.xml に追加する。

- [ ] **Step 4: Run tests to verify they pass**

Run: `./gradlew :app:testDebugUnitTest --tests "dev.dpvr.g5.ui.home.AudioCaptureUiLogicTest"`
Expected: PASS

### Task 3: スクリーンショットと全体検証

**Files:**
- Create or Modify: `app/src/test/java/dev/dpvr/g5/screenshot/ScreenshotAudioCapturePopupTest.kt`
- Test: existing screenshot tests.

**Interfaces:**
- Consumes: `AudioCapturePopupContent`.
- Produces: goldens for stopped/recording/transfer states.

- [ ] **Step 1: Add screenshot tests**

停止中・録音中・転送中の 3 state を記録対象にする。

- [ ] **Step 2: Record goldens when explicitly requested**

Run only when user asks to update screenshots: `./gradlew :app:recordRoborazziDebug -Pscreenshots`
Expected: new/updated goldens under app screenshot output.

- [ ] **Step 3: Run full verification on rtx3060**

Run: `~/.dsh/skills/rtx3060-build/scripts/rbuild.sh gradle :g5-sdk:testDebugUnitTest :app:testDebugUnitTest :app:assembleDebug`
Expected: BUILD SUCCESSFUL.

- [ ] **Step 4: Commit**

```bash
git add app/src/main/java/dev/dpvr/g5/ui/home/HomeScreen.kt \
  app/src/main/java/dev/dpvr/g5/ui/home/AudioCapturePopup.kt \
  app/src/main/res/values/strings.xml \
  app/src/test/java/dev/dpvr/g5/ui/home/AudioCaptureUiLogicTest.kt \
  app/src/test/java/dev/dpvr/g5/screenshot/ScreenshotAudioCapturePopupTest.kt \
  docs/superpowers/specs/2026-12-12-audio-capture-popup-design.md \
  docs/superpowers/plans/2026-12-12-audio-capture-popup.md
git commit -m "feat(app): 録音長押しを専用ポップアップに分離"
```