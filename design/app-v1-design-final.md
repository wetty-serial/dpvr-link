# DPVR グラス専用アプリ v1 確定設計書

日付: 2026-12-07 / 対象: Android アプリ（`applicationId = "dev.dpvr.g5"`、表示名仮確定: `DPVR Link`）
正本参照: `docs/SPEC.md`（プロトコル正本）、`docs/ARCHITECTURE.md`（既存実装）、`docs/VERIFY.md`（実機検証口）、Hermes Agent ソース（`~/.hermes/hermes-agent/`）。

---

## 0. 設計原則と範囲
- **多機種対応**: G5（S3）で全機能。下位機種（S/SK 系・T 系・カメラ無し機など）は接続時に能力判定し、非対応機能の UI を完全に非表示にする（無効表示にしない）。
- **配布物前提**: サーバー URL・ドメイン・API キー・配信キーは一切ハードコードしない。設定はすべて利用者入力、秘密値は Android Keystore 暗号化で保存。
- **Material 3 厳守**: Jetpack Compose Material 3 + Dynamic Color（Android 12+）+ Edge-to-Edge。標準コンポーネントのみ使用。UI ラベルは 2〜4 文字の短い漢語名詞または定着カタカナ語のみ（語りかけ・和語・開発者文言を禁止）。
- **安全制約**: 禁止コマンド（`0x01, 0x02, 0x04, 0x14, 0x60, 0x61, 0x62, 0x63, 0x65, 0x70, 0x72`）はコードに定義しない。公式アプリ・SDK AAR は同梱しない。

---

## 1. 要望ごとの可否と確定方式

| 要望 | 判定 | 確定方式・根拠 |
|---|---|---|
| 撮影・録画・録音をグラス／アプリ双方から | 可 | アプリ送信: 撮影 `0x22 0x30`（保存）/ `0x22 0x31`（AI用 aa15 転送）、録画 `0x23 0x00` / `0x24 0x00`（[文書]）、録音 `0x34 0x01` / `0x34 0x00`（[文書]）。グラス側操作はファーム任せで残る。自発通知は欠落するため前面時は `0x45`/`0x40` を 3 秒周期＋操作 1 秒後にポーリングして状態を同期。Wi-Fi 転送中は録画・録音を排他ブロック |
| 実時間映像をスマホで見る | 可（実機済） | `0x67` → P2P/AP → `cmd=3001&par=1` → 既存 `G5RtspClient` を拡張し、`MediaCodec` で `SurfaceView` へ直接描画（低遅延）＋ `track2`（AAC 16kHz モノラル）任意再生 |
| Android に「カメラ」として認識 → Discord | **不可（root 必須）** | Android 14+ の `VirtualDeviceManager` / `VirtualCamera` は特権権限 `CREATE_VIRTUAL_DEVICE`（`signature\|privileged`）必須。一般 APK 不可。<br>**代替（v1 実装）**: ① ライブ画面の「全画面」モード（UI 無し・横向き固定・画面常時オン）を Discord モバイルの画面共有で流す ② RTMP/RTSP/SRT で PC（MediaMTX 等）へ配信 → OBS 仮想カメラ → PC 版 Discord |
| RTSP / RTMP 配信（Cloudflare 等汎用） | 可 | **RootEncoder のプロトコルクライアント（`RtmpClient` / `RtspClient` / `SrtClient`）で RTMP(S)・RTSP(S) 配信・SRT の 3 方式を無再エンコード送信**。H.264（`track1`）＋ AAC 16kHz（`track2`）を詰め替え。配信先 URL・キーは複数プロファイル登録。WHIP は v2 検討 |
| Hermes と話す（音声入力：連鎖方式） | 可 | **Hermes ダッシュボード URL 1 本（既定 9119）で完結**。音声取得（`0x46` raw-opus または SCO マイク＋VAD）→ `POST /api/audio/transcribe` → `WS /api/ws`（`prompt.submit`）→ `POST /api/audio/speak` → A2DP 再生 |
| GPT ライブモード切替 | 可（WebRTC） | `stream-webrtc-android` で WebRTC 接続。`POST /api/audio/voice-live/session` で SDP 交換（OpenAI 鍵はサーバー側保持）。DataChannel `oai-events` の `session.delegation.created` を `WS /api/ws` の `prompt.submit(surface="voice-live")` へ委任し、返答を `session.commentary.append` へ戻す |
| チャット履歴表示・セッション ID コピー | 可 | `GET /api/sessions` 一覧 → `GET /api/sessions/{id}/messages` 表示。ID を 1 タップでクリップボードへコピー、タップで `session.resume` により会話継続 |
| 操作割当（クリック/2回/長押し/3回等） | **一部可（要事前実験）** | グラス本体の物理ボタン撮影/録音はファーム固定のため抑止不可。アプリが受信できる入力（AVRCP `MediaSession` の `KeyEvent`・`0x46`・`0x45` 差分）へ追加動作を割当。本実装前に §5.4 の入力確認実験を行い、実際に届く入力種別を確定 |
| グラス側ウェイクワードで AI | 可（[文書]未検証） | 本体固定語 → `aa14` で `0x97`（開始）→ `0x46`（raw-opus 連続）→ `0x99`（終了）。`MediaCodec("audio/opus")` で PCM16→WAV 化し STT へ送る。`0x49` で破棄、`0x51` で TTS 読み上げ即停止 |

---

## 2. 機種対応（能力モデル・下位機種対応）

### 2.1 機器検出・関連付け
- `G5Pairing.NAME_PREFIX` を `"DPVR G5"` から **`"DPVR"`** へ変更（CDM フィルタ: `^DPVR.*` + BR/EDR）。
- `G5BootReceiver` の `ACTION_ACL_CONNECTED` も `"DPVR"` 前方一致（または保存済み CDM 関連付け MAC 一致）で起動。

### 2.2 `0x64` 案件名解析と `DeviceSeries`
- `0x64` 応答ペイロード（8 バイト）: 先頭 4B = `project`（NUL 除去 UTF-8）、後半 4B = `customer`（例: `"S3"` / `"DPVR"`）。
- シリーズ判定（SDK `DeviceSeries.java` 準拠）:
  - `project.contains("SK")` → `DeviceSeries.SK`（Wi-Fi: **P2P**、IP `192.168.49.207`）
  - `project.contains("T")` → `DeviceSeries.T`（Wi-Fi: **AP**、IP `192.168.1.254`、BLE `0x39 0x30` / `0x67 0x30`、WPA2 既定パス `"12345678"`）
  - その他（`"S3"` 等）→ `DeviceSeries.S`（Wi-Fi: **P2P**、IP `192.168.49.207`、BLE `0x39 0x31` / `0x67 0x31`）

### 2.3 `Capabilities` 判定規則
接続（`READY`）直後に読取コマンド `0x55`, `0x64`, `0x48`, `0x40`, `0x45`, `0x71`, `0x17` を順に送信（各応答待ち最大 2 秒）し、以下を構築する:

```kotlin
enum class WifiTransportMode { NONE, P2P, AP }
enum class DeviceSeries { S, SK, T, UNKNOWN }

data class Capabilities(
    val series: DeviceSeries = DeviceSeries.UNKNOWN,
    val project: String = "",
    val customer: String = "",
    val btVersion: String = "",
    val ispVersion: String = "",
    val hwVersion: Int = 0,
    val hasCamera: Boolean = false,        // ispVersion 非空 かつ != "0.0.0"（または 0x40 応答あり）
    val hasVideo: Boolean = false,         // hasCamera かつ 0x48 の 0x02 応答あり（既定 true if hasCamera）
    val hasAudioRecord: Boolean = false,   // 0x45 応答あり
    val wifiMode: WifiTransportMode = WifiTransportMode.NONE, // hasCamera なら series に応じ P2P/AP
    val hasLive: Boolean = false,          // hasCamera かつ wifiMode != NONE（0x66 は G5 でも無応答のため判定に使わない）
    val hasWakeWordOpus: Boolean = false,  // 0x71 応答あり かつ (data[0] & 0x02) == 0
    val hasWearDetect: Boolean = false,    // 0x45 が 9B 以上
    val hasImuGestures: Boolean = false,   // 0x45 が 9B 以上（頷き/首振りバイト存在）
)
```
- **重要**: `0x66`（LIVE_SUPPORT）は実機 G5 でも無応答（`SPEC.md` §5）のため、ライブ可否判定には使わない。
- **UI 出し分け**: `hasCamera == false` の機種では、ホームの「撮影」「録画」、ライブタブのプレビュー/配信、ギャラリータブを非表示（タブ自体を隠すか、能力に応じて動的構成）。音声・AI・電池表示はカメラ無し機でも利用可能。

---

## 3. アーキテクチャと Gradle 移行方針（§9-1 確定）

### 3.1 Gradle 構成・ビルド環境
- **方針**: **Gradle（Kotlin DSL + `gradle/libs.versions.toml`）へ完全移行し、`app/build.sh` は T1 完了後に廃止する**。
- **モジュール分割**: **単一アプリモジュール（`:app`）**。理由: 全体 35〜45 ファイル規模であり、マルチモジュール化は設定・DI の複雑化を招くだけ。責務はパッケージで分離し、純粋ロジックは `app/src/test/` の JVM 単体テストで検証する。
- **ツールチェイン固定値（開発機の例）**:
  - `JAVA_HOME`: `~/Android/jdk`（JDK 21）
  - `ANDROID_HOME`: `~/Android/Sdk`
  - `compileSdk = 35`, `targetSdk = 35`, `minSdk = 31`, `buildToolsVersion = "35.0.0"`
  - Gradle Wrapper: `8.14.5`（`~/.gradle/wrapper/dists/gradle-8.14.5-bin` キャッシュ利用）
  - AGP: `8.9.1` / Kotlin: `2.1.20`（`org.jetbrains.kotlin.plugin.compose` + `org.jetbrains.kotlin.plugin.serialization`）
  - `applicationId = "dev.dpvr.g5"` 維持。`signingConfigs.debug` に既存 `$HOME/.android/debug.keystore`（alias `androiddebugkey`, pass `android`）を指定し、`adb install -r` で CDM 関連付け・ボンドを壊さない。
  - `scripts/g5.py build` は `./gradlew :app:assembleDebug` を呼び出し、`app/build/outputs/apk/debug/app-debug.apk` を出力（必要なら `app/out/app.apk` へコピーして既存手順と互換維持）。

### 3.2 依存ライブラリ（確定・最小構成）
リポジトリ: `google()`, `mavenCentral()`, `maven("https://jitpack.io")`（RootEncoder のみ）。

| 用途 | Maven 座標 | 備考 |
|---|---|---|
| Compose BOM | `androidx.compose:compose-bom:2025.04.01` | `ui`, `material3`, `material-icons-extended`, `ui-tooling-preview` |
| Activity / Nav / Lifecycle | `androidx.activity:activity-compose:1.10.1`<br>`androidx.navigation:navigation-compose:2.8.9`<br>`androidx.lifecycle:lifecycle-runtime-compose:2.8.7`<br>`androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7` | Edge-to-Edge, StateFlow 購読 |
| 永続化 | `androidx.datastore:datastore-preferences:1.1.4` | 秘密値は Android Keystore（AES-256-GCM）で暗号化後に格納（非推奨の `security-crypto` は使わない） |
| 通信 / JSON | `com.squareup.okhttp3:okhttp:4.12.0`<br>`org.jetbrains.kotlinx:kotlinx-serialization-json:1.8.1`<br>`org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.1` | HTTP / WebSocket（`/api/ws`） |
| 画像表示 | `io.coil-kt.coil3:coil-compose:3.1.0` | ギャラリーサムネ・AI 添付プレビュー |
| 配信（RTMP/RTSP/SRT） | `com.github.pedroSG94.RootEncoder:library:2.8.2` | ※ T6 で `:rtmp`+`:rtsp`+`:srt` の個別解決が可能なら軽量化可、不可なら `:library:2.8.2`（Apache-2.0） |
| WebRTC（GPT-Live） | `io.getstream:stream-webrtc-android:1.3.10` | Maven Central 公式配布（Apache-2.0, 16KB ページ対応） |
| テスト | `junit:junit:4.13.2`<br>`org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.1`<br>`com.squareup.okhttp3:mockwebserver:4.12.0` | JVM 単体テスト |

### 3.3 ネットワークセキュリティ設定
- `app/src/main/res/xml/network_security_config.xml`:
  - `base-config cleartextTrafficPermitted="false"`
  - `domain-config cleartextTrafficPermitted="true"` で **`192.168.49.207`**（S/SK 系 P2P）と **`192.168.1.254`**（T 系 AP）のみ平文 HTTP 許可。
- `app/src/debug/res/xml/network_security_config.xml`:
  - 開発・LAN 検証用に `base-config cleartextTrafficPermitted="true"` をオーバーライド（release ビルドでは HTTPS 必須＋上記 2 IP のみ例外）。※ release でも Tailscale/LAN の平文 HTTP Hermes を許すかは利用者確認事項。

### 3.4 パッケージ・ファイル構成
```
app/src/main/java/dev/dpvr/g5/
├── proto/
│   ├── G5Frame.kt               # 既存移行 + decodeAll()（連結フレーム対応）
│   ├── G5Commands.kt            # 既存移行 + 0x23/0x24/0x34/0x39(AP)/0x67(AP) 追加（禁止CMDは絶対定義しない）
│   └── G5FileSync.kt            # 既存移行（aa15 5258 フレーム組立）
├── ble/
│   ├── G5BleTransport.kt        # 既存移行 + onFrame をマルチリスナー(SharedFlow)化・decodeAll 適用
│   └── G5Pairing.kt             # 既存移行 + NAME_PREFIX="DPVR" へ一般化
├── wifi/
│   ├── G5WifiClient.kt          # 既存 P2P 移行 + 進捗 StateFlow + 個別 DL/削除
│   └── G5ApConnector.kt         # 新規: T 系 AP モード（WifiNetworkSpecifier, socketFactory 束縛）
├── media/
│   ├── G5AudioCapture.kt        # 既存移行 + VAD 無音検出停止 + ByteArray WAV 出力 + SCO 排他ロック
│   ├── G5RtspClient.kt          # 既存移行 + Surface 直描画 + track2 AAC(RFC3640) + Raw フレームコールバック
│   └── OpusDecoder.kt           # 新規: 0x46 raw-opus → MediaCodec("audio/opus") → PCM16 → WAV
├── stream/
│   ├── StreamProfile.kt         # 配信先プロファイル（名前, RTMP/RTSP/SRT, URL, キー）
│   └── LiveStreamer.kt          # 新規: RTSP H.264/AAC → RootEncoder(RtmpClient/RtspClient/SrtClient)
├── ai/
│   ├── HermesModels.kt          # REST / WS JSON-RPC / GPT-Live の @Serializable モデル
│   ├── HermesClient.kt          # 新規: ダッシュボード REST（認証・セッション・STT・TTS・voice-live）
│   ├── HermesWsClient.kt        # 新規: WS /api/ws（ws-ticket→token フォールバック・JSON-RPC・再接続）
│   ├── VoiceTurn.kt             # 新規: 連鎖音声ターン（0x46/SCO → STT → WS → TTS 再生・0x51 中止）
│   └── LiveVoice.kt             # 新規: GPT-Live（WebRTC + SCO + oai-events 委任ループ）
├── input/
│   ├── InputEvents.kt           # 新規: MediaSession(AVRCP) + BLE 通知統合・マルチタップ/長押し判定
│   └── ActionDispatcher.kt      # 新規: 割当設定に基づくアクション実行
├── core/
│   ├── Capabilities.kt          # 新規: 機種能力モデル
│   ├── GlassRepository.kt       # 新規: 単一 StateFlow ストア（接続/電池/0x45/0x40/能力/転送状態）
│   ├── CaptureController.kt     # 新規: 撮影・録画・録音コマンド送信と排他制御
│   ├── CryptoStore.kt           # 新規: Android Keystore AES-256-GCM 暗号化ヘルパ
│   └── SettingsRepository.kt    # 新規: DataStore（Hermes/配信先/操作割当/AIモード）
├── service/
│   ├── G5ConnectionService.kt   # 既存移行 + MediaSession 保持 + FGS microphone 動的付与 + Repository 連動
│   ├── G5PresenceService.kt     # 既存移行
│   └── G5BootReceiver.kt        # 既存移行 + "DPVR" / 関連付け MAC 判定
├── debug/
│   └── G5AdbReceiver.kt         # 既存移行（VERIFY.md 互換維持 + inputprobe 追加。BuildConfig.DEBUG で有効）
└── ui/
    ├── MainActivity.kt          # Compose エントリ（enableEdgeToEdge + MaterialTheme + NavHost）
    ├── theme/Theme.kt           # Material 3 Dynamic Color テーマ
    ├── AppScaffold.kt           # NavigationBar（ホーム/ライブ/ギャラリー/AI）+ TopAppBar（設定）
    ├── home/HomeScreen.kt
    ├── live/LiveScreen.kt       # プレビュー・配信・全画面モード（Discord 画面共有用）
    ├── gallery/GalleryScreen.kt
    ├── ai/AiScreen.kt           # 会話画面 + 履歴ボトムシート/画面（ID コピー・再開）
    └── settings/SettingsScreen.kt # 機器 / 操作割当(+入力テスト) / 配信先 / AI / 情報
```

---

## 4. 画面仕様（Material 3・漢語ラベル規約）

### 4.1 ナビゲーション
- 下部 `NavigationBar`（最大 4 項目、能力により「ライブ」「ギャラリー」は `hasCamera == false` 時非表示）:
  1. **ホーム** (`Icons.Outlined.Home` / `Icons.Filled.Home`)
  2. **ライブ** (`Icons.Outlined.Videocam` / `Icons.Filled.Videocam`)
  3. **ギャラリー** (`Icons.Outlined.PhotoLibrary` / `Icons.Filled.PhotoLibrary`)
  4. **AI** (`Icons.Outlined.AutoAwesome` / `Icons.Filled.AutoAwesome`)
- 上部 `TopAppBar` 右端に **設定** アイコン（`Icons.Outlined.Settings`）→ 設定画面へ push 遷移。

### 4.2 各画面の要素とラベル
1. **ホーム (`HomeScreen.kt`)**:
   - 接続状態カード（`ElevatedCard`）: 機器名、状態バッジ（`接続中` / `再接続中` / `未接続`）、電池残量（`%` + 充電アイコン）、装着状態（`装着` / `未装着`、`hasWearDetect` 時）、未関連付け時は `関連付け` ボタン。
   - 操作パネル（能力に応じて表示）: `撮影`（`0x22 0x30`）、`録画` / `録画停止`（トグル＋経過時間）、`録音` / `録音停止`（トグル＋経過時間）。Wi-Fi 転送中は `転送中` バッジを出し録画・録音を一時ロック。
   - 最新メディア（`hasCamera` 時）: 端末取得済みの最新 4 件のサムネと `全件表示`（ギャラリーへ遷移）。
2. **ライブ (`LiveScreen.kt`)**:
   - 映像枠: `AndroidView(SurfaceView)` を `AspectRatio(4f/3f)`（SDP 解像度取得後は実比率、G5 実測 640x480 = 4:3）で配置。
   - ステータス行: `解像度・FPS` / `配信状態`（`配信中` + ビットレート kbps + 経過時間）。
   - 操作バー: `開始` / `停止`（プレビュー）、`全画面`（UI 全非表示・横向き固定 `SCREEN_ORIENTATION_SENSOR_LANDSCAPE`・システムバー隠蔽・`FLAG_KEEP_SCREEN_ON`・画面タップで 3 秒だけ終了ボタン表示 ＝ **Discord 画面共有用**）、`配信` / `配信停止`（配信先プロファイル選択チップ付き）、`音声`（グラス音声のスマホ側モニタリング ON/OFF）。
3. **ギャラリー (`GalleryScreen.kt`)**:
   - 上部アクション: `取得` / `停止`（未取得件数バッジ＝`0x42`）、進捗バー（現在ファイル名・件数・速度 kB/s）。
   - フィルタチップ: `すべて` / `写真` / `動画` / `音声`。
   - 3 列グリッド（Coil3 で写真・動画サムネ、音声はアイコン＋ファイル名）。
   - タップでプレビュー表示、アクション: `端末保存`（MediaStore へコピー、`Pictures/DPVR`・`Movies/DPVR`・`Music/DPVR`）、`共有`（FileProvider）、`削除`（確認ダイアログ後、ローカルまたはグラス側 `cmd=4003`）。
4. **AI (`AiScreen.kt`)**:
   - 上部バー: 現在セッションタイトル、モード表示チップ（`音声入力` / `ライブ`）、`新規` ボタン、`履歴` ボタン、`IDコピー` アイコンボタン（押下で即クリップボードコピー＋Snackbar `IDコピー完了`）。
   - メッセージ一覧（`LazyColumn`）: ユーザー/アシスタント吹き出し、ストリーミング中の追従スクロール、添付画像サムネ。
   - 入力エリア:
     - **音声入力モード（連鎖）**: テキスト入力欄＋`画像添付`（`0x22 0x31` でグラスから即撮影・添付）＋`送信`＋`音声入力` FAB（押下で録音開始、再押下または無音検出で送信。TTS 再生中は `停止` ボタン）。
     - **ライブモード（GPT-Live）**: 中央に状態インジケータ（`待機` / `聴取` / `応答` / `委任処理`）、リアルタイム字幕、`開始` / `終了` ボタン、`ミュート` トグル、`画像添付`（次委任へ添付）。
   - **履歴画面 / モーダルシート**: `GET /api/sessions` 一覧（タイトル・更新日時・短縮 ID・メッセージ数）。各行に `IDコピー` アイコンボタン、行タップで `session.resume` して会話再開。
5. **設定 (`SettingsScreen.kt`)**:
   - `機器`: 関連付け状態、機種名・案件名・版（BT/ISP/HW）・能力一覧、`関連付け` / 解除手順案内（Android 制約で OS 設定を開く）。
   - `操作割当`: 検出可能な入力種別ごとに動作を選択（`なし` / `撮影` / `録画切替` / `録音切替` / `AI呼出` / `ライブ切替` / `配信切替`）＋ **`入力テスト`** サブ画面（グラスを操作するとリアルタイムで受信イベント名を表示）。
   - `配信先`: プロファイル一覧・追加・編集・削除（名称 / 方式 `RTMP(S)`・`RTSP(S)`・`SRT` / URL / ストリームキー［マスク入力］）。
   - `AI`: `接続先URL`、`トークン`（マスク入力）、`認証方式`（`セッショントークン` 既定 / `Bearer`）、`プロファイル`（`接続テスト` 後に一覧から選択）、`音声モード`（`音声入力` / `ライブ`）、`接続テスト` ボタン（`/api/profiles` + `/api/audio/voice-live/status` を確認し成否と GPT-Live 可否を表示）。
   - `情報`: バージョン、ライセンス、`診断ログ`（G5App ログ閲覧・コピー）。

---

## 5. 操作割当と事前実機実験（§9-5 確定）

### 5.1 入力モデル（アプリが受け取れる経路）
1. **AVRCP メディアボタン（`MediaSession`）**: `G5ConnectionService` が `MediaSession` を保持し、`KEYCODE_MEDIA_PLAY_PAUSE`, `KEYCODE_MEDIA_NEXT`, `KEYCODE_MEDIA_PREVIOUS`, `KEYCODE_HEADSETHOOK`, `KEYCODE_MEDIA_PLAY`, `KEYCODE_MEDIA_PAUSE` を受信。
   - **マルチクリック / 長押し判定**: `ACTION_DOWN`→`ACTION_UP` の間隔が 600ms 以上なら `LONG_PRESS`。未満なら 350ms 窓で連続回数を数え `SINGLE` / `DOUBLE` / `TRIPLE` を確定。
   - **注意点**: 他アプリ（音楽再生アプリ）の再生を奪わないよう、メディアボタン横取りは設定で「メディアボタン割当」が 1 件以上有効な場合のみ `MediaSession` をアクティブにする。
2. **BLE 通知（`aa14`）**:
   - `0x46` / `0x97`（グラス固定ウェイクワード発話）→ 既定で `AI呼出`（連鎖音声ターン開始）。
   - `0x45` 差分（頷き byte[5] / 首振り byte[6]、実機未検証のため §5.4 で確認できた場合のみ割当候補に表示）。
   - `0x22`（グラス撮影完了通知）・`0x34`（録音通知）は状態同期に使用（追加動作のトリガにも割当可）。

### 5.2 割当可能な動作（`GlassAction`）
`NONE`（なし）/ `TAKE_PHOTO`（撮影）/ `TOGGLE_VIDEO`（録画切替）/ `TOGGLE_AUDIO_REC`（録音切替）/ `INVOKE_AI`（AI呼出）/ `TOGGLE_LIVE_VIEW`（ライブ切替）/ `TOGGLE_STREAM`（配信切替）。

### 5.3 既定割当
- ウェイクワード（`0x46`）→ `INVOKE_AI`
- メディアボタン長押し（§5.4 で到達確認された場合）→ `INVOKE_AI`
- その他 → `NONE`（グラス本体のファーム動作に任せる）

### 5.4 本実装前の入力確認実験手順（T3 着手時に実施）
1. `G5ConnectionService` に診断用 `MediaSession` + 音量変化レシーバを組み込み、`op inputprobe` で 60 秒間、`KEYEvent`（`keyCode`, `action`, `downTime`, `eventTime`）・`STREAM_MUSIC` 音量変化・`aa14` 全通知・`0x45` 1 秒ポーリング差分を `G5App` へ `PROBE ...` で出力する。
2. 利用者に以下を 1 操作ずつ（間隔 5 秒）実行してもらう:
   - ① 物理ボタン 1 回 / ② 2 回 / ③ 2 秒長押し（5 秒未満）
   - ④ タッチ 1 回 / ⑤ 2 回 / ⑥ 3 回 / ⑦ タッチ長押し / ⑧ 前後スワイプ
   - ⑨ 頷き / ⑩ 首振り / ⑪ ウェイクワード発話
3. `docs/SPEC.md` に **[実機]** 結果を追記し、実際に届いた入力種別だけを `SettingsScreen` の操作割当リストに有効化する。

---

## 6. ライブ配信設計（§9-3 確定）

### 6.1 ライブラリ選定と WHIP 結論
- **採用**: **RootEncoder (`com.github.pedroSG94.RootEncoder:library:2.8.2`, Apache-2.0)** の低レイヤークライアント **`RtmpClient`**（RTMP/RTMPS）、**`RtspClient`**（RTSP/RTSPS PUSH）、**`SrtClient`**（SRT）。
  - 理由: 既エンコードの H.264 / AAC を `setVideoInfo(sps, pps, null)` + `setAudioInfo(16000, false)` + `sendVideo(buf, info)` + `sendAudio(buf, info)` で無再エンコード送信できる。電池消費・発熱・遅延を最小化。
- **WHIP**: **v1 では見送り（v2 検討）**。
  - 理由: Cloudflare Stream Live は RTMPS / SRT を標準サポートし、自前 MediaMTX も RTMP / RTSP / SRT を受理する。Cloudflare Tunnel（HTTP のみ）は WebRTC メディア（UDP）を通さないため WHIP を入れても Tunnel 単体配信はできず、既エンコード H.264 の WebRTC パススルー実装コストに見合わない。

### 6.2 配信パイプライン（映像＋音声）
1. **RTSP 受信（`G5RtspClient` 拡張）**:
   - `DESCRIBE` で SDP を取得し、映像 `track1`（`H264/90000`, `sprop-parameter-sets` から SPS/PPS）と音声 `track2`（`MPEG4-GENERIC/16000`, `mode=AAC-hbr`, `sizelength=13;indexlength=3;indexdeltalength=3`, `config=1408`）の両方を `SETUP`（映像 `interleaved=0-1`、音声 `interleaved=2-3`）→ `PLAY`。
   - **映像（channel 0）**: 既存どおり単一 NAL / STAP-A(24) / FU-A(28) を Annex-B Access Unit に組み立て、以下 2 系統へファンアウト:
     1. プレビュー用 `MediaCodec`（`SurfaceView` 直出力）
     2. 配信用 `LiveStreamer`（`presentationTimeUs = (rtpTs - baseVideoTs) * 1_000_000L / 90_000L`、NAL type 5 を含む AU に `MediaCodec.BUFFER_FLAG_KEY_FRAME` を付与）
   - **音声（channel 2）**: RFC 3640 `MPEG4-GENERIC` デパケタイズ:
     - 先頭 2 バイト = `auHeadersLengthBits`（ビット長、通常 16 = AU 1 件）→ ヘッダ部 `ceil(bits/8)` バイトを読み、各 2 バイトの上位 13 bit が AU サイズ（`auSize = header16 ushr 3`）。続くペイロードから `auSize` バイトずつ切り出して生 AAC フレームを得る。
     - `presentationTimeUs = (rtpTs - baseAudioTs) * 1_000_000L / 16_000L` で `sendAudio` へ送出（`setAudioInfo(16000, false)`）。
     - ※ YouTube Live や Cloudflare Stream Live は無音でも音声トラックが存在する方が安定するため、SDP に `track2` があれば必ず流す。
2. **ネットワーク経路（P2P/AP と上り回線の両立）**:
   - **S/SK 系（P2P）**: P2P（`192.168.49.207`）とインターネット回線（モバイル回線または DBS 対応機の STA Wi-Fi）は OS が別経路でルーティングする。接続前に `ConnectivityManager.activeNetwork` の `NET_CAPABILITY_INTERNET` を確認し、無ければ警告を表示。
   - **T 系（AP）**: `WifiNetworkSpecifier` 接続時に **`bindProcessToNetwork()` を呼ばない**。グラス通信（HTTP/RTSP）のみ `apNetwork.socketFactory` に束縛し、配信クライアントは既定のインターネットネットワーク（モバイル回線）を使用する。
3. **配布時の Cloudflare / 配信先ガイド（`README.md` に記載、アプリ内ハードコード禁止）**:
   - **Cloudflare Stream Live**: ダッシュボードで Live Input を作成 → 発行された RTMPS URL（`rtmps://live.cloudflare.com:443/live/`）とストリームキー（または SRT URL）をアプリの「設定 → 配信先」に登録。
   - **自前サーバー（MediaMTX 等）＋独自ドメイン**: Tailscale 経由またはポート開放で `rtmp://` / `rtsp://` / `srt://` を登録。PC 版 Discord でカメラ化したい場合は OBS で受信 → 仮想カメラ出力。

---

## 7. AI 連携（Hermes API 確定仕様）（§9-2, §9-4 確定）

Hermes Agent ソース（`hermes_cli/web_server.py`, `web_routers/{sessions,audio,chat_ws,profiles}.py`, `dashboard_auth/{middleware,routes,ws_tickets}.py`, `tui_gateway/contracts/`, `speech/voice/live.py`, `apps/desktop/src/lib/voice-live.ts`）の実読結果に基づく確定仕様。

### 7.1 接続先 URL と認証（1 URL で完結）
- **URL は 1 本**: **Hermes ダッシュボード URL（既定ポート `9119`）のみ**。
  - 理由: ゲートウェイ API（ポート 8642）には `/api/audio/*`（STT/TTS/GPT-Live）が存在しない。一方、ダッシュボード（9119）はセッション管理・チャット（WS `/api/ws`）・画像添付・STT・TTS・GPT-Live の全 API を持つ。
- **プロファイル指定**: ダッシュボードは `/p/{profile}` ではなく、**REST はクエリ `?profile=<name>`**、**WS JSON-RPC は `params.profile`** で指定（未指定時はサーバーの既定プロファイル）。
- **認証方式**:
  - トークンの出所: サーバー側環境変数 **`HERMES_DASHBOARD_SESSION_TOKEN`**（外部アクセス利用者は固定値を設定。未設定時は起動ごとに変わるため不可。README に記載）。
  - **HTTP ヘッダ**: 既定で **`X-Hermes-Session-Token: <token>`** を付与（リバースプロキシの `Authorization` ヘッダと衝突しない。設定で `Bearer` モード選択時は `Authorization: Bearer <token>` を付与）。
  - **WebSocket `/api/ws` 認証手順（loopback / gated 両対応）**:
    1. まず `POST <baseUrl>/api/auth/ws-ticket`（認証ヘッダ付き、空ボディ）を実行。
    2. HTTP 200 で `{"ticket": "<t>", "ttl_seconds": 30}` が返れば **`ws(s)://<host>/api/ws?ticket=<t>`** で接続（gated モード対応）。
    3. 401/403/404 等でチケット発行不可の場合は **`ws(s)://<host>/api/ws?token=<token>`** で接続（loopback モード対応、`web_server_chat.py:357`）。
  - **リバースプロキシ注意**: Hermes ダッシュボードには DNS rebinding 対策の `host_header_middleware` があるため、独自ドメイン経由で使う場合は Hermes 側で `dashboard.public_url` を設定する（README 記載）。

### 7.2 REST エンドポイント契約（確定）

| 用途 | メソッド・パス | 要求 | 応答（主要フィールド） |
|---|---|---|---|
| 接続確認・プロファイル一覧 | `GET /api/profiles` | — | プロファイル一覧 JSON（200 なら認証成功） |
| セッション一覧 | `GET /api/sessions?limit=50&offset=0&order=recent&archived=exclude[&profile=P]` | — | `{"sessions":[{"id","title","preview","started_at","message_count","profile","is_active","archived","pinned"}],"total":N}` |
| セッション詳細 | `GET /api/sessions/{session_id}[?profile=P]` | — | セッションメタデータ JSON |
| メッセージ履歴 | `GET /api/sessions/{session_id}/messages?limit=100&order=latest&inline_images=false[&profile=P]` | — | `{"session_id","profile","messages":[{"role","content",...}],"pagination":{...}}` |
| WS チケット取得 | `POST /api/auth/ws-ticket` | `{}` | `{"ticket":"...","ttl_seconds":30}` |
| 音声 STT | `POST /api/audio/transcribe[?profile=P]` | `{"data_url":"data:audio/wav;base64,...","mime_type":"audio/wav"}`（上限 25MB） | `{"ok":true,"transcript":"...","provider":"..."}`（無音は `transcript:""` で 200） |
| 音声 TTS | `POST /api/audio/speak[?profile=P]` | `{"text":"..."}` | `{"ok":true,"data_url":"data:audio/mpeg;base64,...","mime_type":"audio/mpeg"}`（mpeg/ogg/wav/flac） |
| GPT-Live 状態 | `GET /api/audio/voice-live/status[?profile=P]` | — | `{"ok":true,"mode":"chained"\|"gpt-live","available":bool,"reason":str?,"model":"gpt-live-1","voice":"marin"}` |
| GPT-Live 開始 | `POST /api/audio/voice-live/session[?profile=P]` | `{"sdp":"<offer 末尾CRLF保持・trim禁止>","history":[...]}` | `{"ok":true,"session":{"id":"..."},"transport":{"type":"webrtc","sdp":"<answer>"}}` |

### 7.3 チャット WebSocket（`WS /api/ws` JSON-RPC 2.0）
- **フレーム形式**:
  - 要求: `{"jsonrpc":"2.0","id":"r1","method":"<method>","params":{...}}`
  - 応答: `{"jsonrpc":"2.0","id":"r1","result":{...}}` または `{"jsonrpc":"2.0","id":"r1","error":{"code":...,"message":"..."}}`
  - 通知: `{"jsonrpc":"2.0","method":"event","params":{"type":"<event>","session_id":"...","payload":{...}}}`
- **使用メソッド**:
  1. 接続後 `gateway.ready` イベント受信。以後 15 秒ごとに `gateway.ping` 送信（45 秒無応答で再接続）。
  2. `session.create`: `params: {"profile": P, "source": "dpvr-glass"}` → `result.session_id`（ランタイム ID）, `result.stored_session_id`（永続 ID＝ID コピー対象）。
  3. `session.resume`: `params: {"session_id": storedId, "profile": P, "inline_images": false}` → `result.session_id`, `result.stored_session_id`, `result.messages`。
  4. `image.attach_bytes`: `params: {"session_id": runtimeId, "profile": P, "content_base64": b64, "filename": "glass.jpg"}` → 次ターンの画像添付（`0x22 0x31` JPEG をそのまま送れる）。
  5. `prompt.submit`:
     - 通常／連鎖音声: `params: {"session_id": runtimeId, "profile": P, "text": text, "voice_turn": true}`
     - GPT-Live 委任: `params: {"session_id": runtimeId, "profile": P, "text": prompt, "surface": "voice-live", "voice_context": recentTranscript}`
- **購読するイベント（`params.type`）**:
  - `message.delta`: `payload.text`（非 null なら追記表示）
  - `message.interim`: ツール実行前の途中発話（`payload.text`）
  - `message.complete`: ターン完了（`payload.text`, `payload.status` = `"complete"|"error"|"interrupted"`, `payload.error`）
  - `error`: セッションエラー（`payload.message`）

### 7.4 音声入力モード（連鎖方式: `VoiceTurn.kt`）
1. **音声取得**:
   - `0x97`→`0x46`→`0x99`（グラスウェイクワード）経由: 受信した raw-opus パケット列を `OpusDecoder`（`MediaCodec("audio/opus")`, 16kHz モノラル, `OpusHead` CSD 設定）で PCM16 へ復号→WAV 化。途中で `0x49` を受けたら即破棄。
   - ボタン／画面マイク押下経由: `G5ConnectionService` を `microphone` FGS 付きで起動し、`G5AudioCapture`（SCO 16kHz モノラル PCM16）で録音。簡易エネルギー VAD（RMS 閾値・発話検知後の無音 1.2 秒で自動終了、最大 30 秒、手動停止可）→ WAV 化。グラス未接続時はスマホ内蔵マイクへフォールバック。
2. **STT**: `POST /api/audio/transcribe` に WAV の data URL を送信。`transcript` が空なら無音扱いで終了。
3. **会話**: 必要なら事前に `image.attach_bytes`（`0x22 0x31` の JPEG）を送り、`prompt.submit` を送信。`message.delta` を UI へ逐次表示し、`message.complete` の最終文を取得。
4. **TTS 再生**: `POST /api/audio/speak` で音声 data URL を取得し、SCO を解放した状態（A2DP 音質）で `MediaPlayer` 再生。再生中に `0x51` 通知または停止ボタンが来たら即座に `MediaPlayer.stop()`。

### 7.5 GPT ライブモード（WebRTC + SCO 両立: `LiveVoice.kt`）（§9-4 確定）
- **ライブラリ**: `io.getstream:stream-webrtc-android:1.3.10`（Maven Central）。
- **音声経路（SCO 両立手順）**:
  1. `G5AudioCapture` と排他ロックを取得し、`G5ConnectionService` に `FOREGROUND_SERVICE_TYPE_MICROPHONE` を付与。
  2. `AudioManager` で `mode = MODE_IN_COMMUNICATION`、接続済みグラスの `TYPE_BLUETOOTH_SCO` を `setCommunicationDevice(dev)` で指定し、`communicationDevice?.type == TYPE_BLUETOOTH_SCO` になるまで最大 3 秒待機（既存 `G5AudioCapture.kt` と同じ待機手順）。
  3. `JavaAudioDeviceModule.builder(ctx).setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION).setUseHardwareAcousticEchoCanceler(true).setUseHardwareNoiseSuppressor(true).createAudioDeviceModule()` で `PeerConnectionFactory` を生成。
  4. **重要**: `createOffer()` の**前**に `peerConnection.createDataChannel("oai-events", DataChannel.Init())` を作成し、ローカル音声トラックを追加。
  5. ICE gathering 完了（または 10 秒タイムアウト）後の `localDescription.description` を **`trim()` せず末尾 CRLF のまま** `POST /api/audio/voice-live/session`（`history` に直近最大 24 ターン・6000 文字を添付）へ送信し、返却された `transport.sdp` を `setRemoteDescription(ANSWER)` に設定。
- **DataChannel `oai-events` 委任プロトコル（`apps/desktop/src/lib/voice-live.ts` 準拠）**:
  - 受信:
    - `session.started`: 開始確定
    - `session.input_transcript.delta` / `session.output_transcript.delta`: 字幕更新＋直近 5 分・最大 80 フラグメントの会話窓に蓄積
    - `session.delegation.created`: `delegation.id` を記録し、会話窓の最新ユーザー発話と文脈を `WS /api/ws` の `prompt.submit(surface="voice-live", voice_context=...)` へ送信
    - `session.closed` / `error`: セッション終了・通知
  - 送信:
    - Hermes 実行中の中間状況: `{"type":"session.thinking.append","delegation_id":id,"event_id":"...","content":"..."}`
    - Hermes 完了返答: 文境界で **最大 1,400 文字**に分割して `{"type":"session.commentary.append","delegation_id":id,"event_id":"...","content":chunk}` を順次送信
    - ミュート: ローカルトラック `setEnabled(!muted)` ＋ `{"type":"session.input_audio.mute"|"session.input_audio.unmute","event_id":"..."}`
    - 終了: `{"type":"session.close"}` 送信 → `session.closed` 待機（最大 5 秒）→ `peerConnection.close()` → `audioDeviceModule.release()` → `audioManager.clearCommunicationDevice()` → `audioManager.mode = MODE_NORMAL`（A2DP 復帰）。

---

## 8. アプリ名・配布・安全チェック（§9-6 確定）
- **表示名（推奨確定）**: **`DPVR Link`**（G5 以外の下位機種も含む汎用配布名。`applicationId` は `dev.dpvr.g5` を維持）。※ 別候補: `OpenGlass`（商標非依存）/ `G5 Companion`。
- **安全ゲート**:
  - 禁止コマンド（`0x01, 0x02, 0x04, 0x14, 0x60, 0x61, 0x62, 0x63, 0x65, 0x70, 0x72`）のエンコード定義が存在しないことを単体テストで検証。
  - 操作系コマンドの実機検証時は、送信前に必ず利用者へ内容を予告する。

---

## 9. v1 作業分割・依存関係・完了条件（§9-7 確定）

1 タスク = 1 DeepSeek ワーカー（半日以内）。完了条件はビルド・単体テスト・adb コマンドで機械的に検証できるもののみ記載。

### 依存グラフと並列レーン
```
T1 (Gradle + Compose M3 骨格移行)
 ├── [レーン A] T2 (Core: 能力モデル / Repository / 暗号化設定 / CaptureController)
 │     ├── [レーン A] T5 (Wi-Fi AP/P2P 統合 + ホーム画面 + ギャラリー画面)
 │     └── [レーン D] T6 (RTSP Surface/AAC 拡張 + RootEncoder 配信 + ライブ画面)
 ├── [レーン B] T3 (入力プローブ + 操作割当エンジン + 実機入力実験)
 └── [レーン C] T4 (Hermes REST + WS JSON-RPC クライアント)
       └── (T2 + T4) → T7 (連鎖音声ターン + 0x46 Opus + AI 画面・履歴/ID コピー)
                         └── T8 (GPT-Live WebRTC + SCO 両立)
(T2, T3, T5, T6, T7, T8) → T9 (設定画面一式 + 入力テスト UI + README)
                         → T10 (安全監査 + M3/ラベル監査 + 実機 E2E 統合検証)
```

| ID | タスク名 | 依存 | 並列可否 | 主な成果物 | 機械的完了条件 |
|---|---|---|---|---|---|
| **T1** | Gradle + Compose M3 骨格移行 | なし | 単独先行 | `settings.gradle.kts`, `gradle/libs.versions.toml`, `app/build.gradle.kts`, `network_security_config.xml`, 既存 13 ファイル移行（`NAME_PREFIX="DPVR"`）, `Theme.kt`, `AppScaffold.kt`（4 タブ空画面＋設定）, `g5.py build` 更新, `app/build.sh` 削除 | ① `JAVA_HOME=~/Android/jdk ANDROID_HOME=~/Android/Sdk ./gradlew :app:assembleDebug :app:testDebugUnitTest` 成功<br>② `adb install -r` 成功（ボンド・CDM 維持）<br>③ `op status` で `RX 0x17/0x55/0x64` ログ確認<br>④ アプリ起動し 4 タブ切替でクラッシュなし |
| **T2** | コア状態・能力モデル・暗号化設定・撮影制御 | T1 | T3, T4 と並列可 | `G5Frame.decodeAll`, `G5Commands`（0x23/0x24/0x34/AP 追加）, `G5BleTransport` マルチリスナー化, `Capabilities.kt`, `GlassRepository.kt`（0x45/0x40 ポーリング）, `CryptoStore.kt`, `SettingsRepository.kt`, `CaptureController.kt` | ① `G5FrameTest`（連結フレーム）・`CapabilitiesTest`（S/SK/T/カメラ無し）・`G5CommandsSafetyTest`（禁止 CMD 不在）全合格<br>② `./gradlew :app:testDebugUnitTest :app:assembleDebug` 成功<br>③ 実機接続ログで `Capabilities(series=S, project=S3, ...)` 出力確認 |
| **T3** | 入力プローブ＆操作割当エンジン＋事前実験 | T1 | T2, T4 と並列可 | `InputEvents.kt`（`MediaSession` + BLE 統合、マルチタップ/長押し判定）, `ActionDispatcher.kt`, `G5AdbReceiver` へ `op inputprobe` 追加, §5.4 実機実験結果の `SPEC.md` 反映 | ① マルチタップ（1/2/3回・長押し・窓境界）の JVM 単体テスト全合格<br>② 実機 `op inputprobe` で全操作ログ採取完了し、`SPEC.md` 更新 |
| **T4** | Hermes クライアント層（REST + WS） | T1 | T2, T3 と並列可 | `HermesModels.kt`, `HermesClient.kt`（`X-Hermes-Session-Token`/Bearer, profiles/sessions/messages/transcribe/speak/voice-live）, `HermesWsClient.kt`（`ws-ticket`→`?token=` 自動フォールバック, JSON-RPC 2.0, ping/再接続） | ① `MockWebServer` による全 REST 経路・WS 認証フォールバック・`session.create`/`resume`/`image.attach_bytes`/`prompt.submit`/`message.delta`〜`complete` の JVM 単体テスト全合格<br>② SDP 末尾 CRLF 非破壊テスト合格 |
| **T5** | Wi-Fi AP/P2P 統合＆ホーム・ギャラリー画面 | T2 | T4, T6 と並列可 | `G5WifiClient.kt`（進捗 Flow・個別 DL・削除）, `G5ApConnector.kt`（T 系 AP, `socketFactory` 束縛）, `HomeScreen.kt`, `GalleryScreen.kt`（MediaStore 保存・FileProvider 共有） | ① `filelist.xml` パース・進捗計算の単体テスト合格<br>② `./gradlew :app:assembleDebug` 成功<br>③ 実機でホーム接続表示（電池・装着）＋ギャラリー `取得` → サムネ表示 → `端末保存` で `Pictures/DPVR` にファイル確認 |
| **T6** | ライブ表示（Surface/全画面）＆RTMP/RTSP/SRT 配信 | T2 | T4, T5 と並列可 | `G5RtspClient.kt`（`Surface` 直デコード・`track2` AAC RFC 3640・無期限連続稼働）, `StreamProfile.kt`, `LiveStreamer.kt`（RootEncoder `RtmpClient`/`RtspClient`/`SrtClient`）, `LiveScreen.kt`（プレビュー・全画面・配信切替） | ① RFC 3640 AAC デパケタイザと 90kHz/16kHz タイムスタンプ単調増加の単体テスト全合格<br>② 実機でライブプレビュー描画＋全画面切替確認<br>③ テスト用 RTMP/RTSP 受信（開発機の `ffmpeg`/`mediamtx` 等）へ配信し `ffprobe` で H.264 映像＋AAC 音声を確認 |
| **T7** | 連鎖音声 AI（0x46 Opus / SCO VAD）＆AI 画面 | T2, T4 | T5, T6 と並列可 | `G5AudioCapture` VAD/WAV 拡張, `OpusDecoder.kt`, `VoiceTurn.kt`（0x46/SCO → STT → WS → TTS・0x51 中止）, `AiScreen.kt`（会話・画像添付・履歴一覧・ID コピー・再開） | ① VAD・WAV ヘッダ・`VoiceTurn` 状態遷移の単体テスト全合格<br>② 実機で Hermes 接続 → 履歴一覧表示 → `IDコピー`（クリップボード確認）→ 音声質問 → 返答表示＆A2DP 再生まで疎通 |
| **T8** | GPT-Live モード（WebRTC + SCO 両立） | T4, T7 | T9 と一部並列可 | `LiveVoice.kt`（`stream-webrtc-android`, `setCommunicationDevice(SCO)`, `oai-events` DataChannel, `session.delegation.created` → `prompt.submit(surface="voice-live")` → `session.commentary.append` 1400 字分割） | ① `chunkForCommentary`・`toLiveHistory`・`oai-events` パーサの単体テスト全合格<br>② 実機（または内蔵マイクフォールバック）で GPT-Live 開始→音声応答→Hermes 委任→終了後の `AudioManager.mode == MODE_NORMAL` 復帰を確認 |
| **T9** | 設定画面一式＆操作割当 UI＆README | T2, T3, T5, T6, T7, T8 | 収束 | `SettingsScreen.kt`（機器・操作割当＋入力テスト・配信先 CRUD・AI 接続＋テスト＋プロファイル選択＋モード切替・情報＋診断ログ）, `README.md`（Hermes/Cloudflare Stream Live/MediaMTX/Discord 画面共有＆OBS 手順） | ① 各設定の保存→アプリ再起動後の復元を確認<br>② `adb shell run-as dev.dpvr.g5` で DataStore 実ファイルにトークン・配信キーの平文が存在しないことを確認<br>③ `./gradlew :app:assembleDebug :app:testDebugUnitTest` 成功 |
| **T10** | 安全監査・M3 ラベル監査・統合 E2E 検証 | T9 | 最終 | 禁止コマンド不在テスト、ハードコード値不在検査（grep）、M3/漢語ラベル最終修正、`docs/VERIFY.md` 更新 | ① `./gradlew :app:assembleRelease :app:lintDebug :app:testDebugUnitTest` 成功<br>② 禁止 CMD・公式 AAR・固定ドメイン/鍵の grep 0 件<br>③ 実機 E2E（再起動自動接続・撮影・ギャラリー・全画面ライブ・配信・AI 連鎖/履歴 ID コピー）全合格 |
