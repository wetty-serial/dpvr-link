# G5 アプリ構成（dev.dpvr.g5）

Gradle（AGP 8.9 / Kotlin 2.1 / Compose Material 3、minSdk 33・targetSdk 35）。debug は `./gradlew :app:assembleDebug`、
release は `./gradlew :app:assembleRelease`（R8 有効、debug と同じ証明書で署名 → 既存インストールを上書きできる）。
ソースは `app/src/main/java/dev/dpvr/g5/` の 1 責務 1 ファイル。設計の経緯: design/app-v1-design-final.md。

## 層
| パッケージ | 役割 |
|---|---|
| proto/ | AB55/AC55 フレームの encode/decode（G5Frame）、安全なコマンドだけの定義（G5Commands）、aa15 のファイル受信（G5FileSync）。禁止 CMD は G5CommandsSafetyTest が全ソースを走査して検査 |
| ble/ | GATT 1 本を直列化する G5BleTransport（MTU512 → CCCD → READY、logcat `G5App` に 1 行/イベント）、CDM 関連付けとボンド待ちの G5Pairing、LogRing |
| service/ | 常駐 FGS connectedDevice の G5ConnectionService（autoConnect・切断 2 秒で張り直し）、CDM 存在監視の G5PresenceService、起動系の G5BootReceiver |
| core/ | 状態の正本。GlassRepository（接続・能力判定・状態同期）、Capabilities、CaptureController（撮影/録画/録音）、SettingsRepository + CryptoStore（DataStore と Keystore 暗号化）、GlassAction / ActionMapCodec / AppActionSink |
| input/ | グラス入力の解釈。InputEvent(s)、TapDetector、InputSync（0x45 同期）、ActionDispatcher（割当 → GlassAction 実行）、InputProbe |
| media/ | 音声・映像。G5RtspClient（RTSP/RTP → MediaCodec・JPEG 切り出し）、G5AudioCapture / ScoVoiceCapture（SCO 16kHz）、Opus 復号、AudioPlayback、RtpClock、Wav |
| stream/ | 配信。LiveStreamer（RootEncoder の Rtmp/Rtsp/Srt クライアント）、LiveController、StreamProfile |
| wifi/ | Wi-Fi 経由のファイル転送。G5WifiClient（Wi-Fi Direct / AP、HTTP 一覧・取得・0x44）、G5ApConnector、MediaLibrary、FileListParser |
| ai/ | Hermes 連携。HermesClient / HermesWsClient、LiveVoice（GPT-Live WebRTC）、VoiceTurn、AiRuntime、ConversationStore、GlassImageBus |
| ui/ | Compose。MainActivity / AppScaffold、home・live・gallery・ai・settings の各画面とテーマ |
| debug/ | adb 検証口 G5AdbReceiver（docs/VERIFY.md 参照。UI には出ない） |

## 接続の流れ
1. 初回: アプリ起動 → CDM 選択画面（ボンド済みは候補に出ない）→ 許可 → 関連付け → ペアリングモードを最大 3 分待って探索 → createBond → BONDED → 常駐サービス → GATT → probeDevice（0x55/0x64/0x48/0x40/0x45/0x71/0x17）で能力確定。
2. 以後: OS が BR/EDR を自動再接続 → CDM 存在監視 / ACL_CONNECTED → 常駐サービス → GATT（autoConnect）。
3. 切断: GATT 切断 → close → 2 秒後に autoConnect で待ち受け。

## 安全と配線
- 禁止 CMD（0x01 0x02 0x04 0x14 0x60 0x61 0x62 0x63 0x65 0x70 0x72）は G5Commands に定義しない。送信前に利用者へ予告する操作系と、自由に送れる読取専用（QUERY_SAFE）を分ける。
- release は R8（minify + resource shrink）。keep 規則は `app/proguard-rules.pro`（kotlinx.serialization / OkHttp / org.webrtc / com.pedro）。署名は当面 debug.keystore（`TODO: 配布前に専用鍵へ`）。
- 配信先 URL・トークンは同梱せず設定画面から入力し、トークンは Android Keystore で暗号化して保存する。
