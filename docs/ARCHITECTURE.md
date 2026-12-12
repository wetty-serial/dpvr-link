# G5 アプリ構成（dev.dpvr.g5）

Gradle 2 モジュール（AGP 8.9 / Kotlin 2.1 / Compose Material 3、minSdk 33・targetSdk 35）。debug は `./gradlew :app:assembleDebug`、
release は `./gradlew :app:assembleRelease`（R8 有効、debug と同じ証明書で署名 → 既存インストールを上書きできる）。
ソースは `app/src/main/java/dev/dpvr/g5/` の 1 責務 1 ファイル。設計の経緯: design/app-v1-design-final.md。

## モジュール
| モジュール | ライセンス | 役割 |
|---|---|---|
| `g5-sdk/`（`io.github.wettyserial.g5`） | Apache-2.0 | グラスとのやりとり全部。入口 `G5.get(context)`。依存は coroutines だけ |
| `app/`（`dev.dpvr.g5`） | GPL-3.0-or-later | DPVR Link。SDK の公開 API だけを使うサンプルアプリ。SDK との配線は `DpvrApp.kt` |

## SDK の層（g5-sdk）
| パッケージ | 役割 |
|---|---|
| （直下） | 公開の入口 `G5` / `G5Client`（状態・通知・画像・ペアリング・コマンド）、`G5Event`、`G5Log`、権限確認 |
| proto/ | AB55/AC55 フレーム（G5Frame）、コマンド定義（G5Commands）、禁止コマンドの定義 `G5ForbiddenCommand`（送信不可）、aa15 の画像組み立て（G5FileSync） |
| ble/ | GATT 1 本を直列化する G5BleTransport（禁止 CMD は送信口で拒否）、CDM 関連付けとボンド待ちの G5Pairing、接続維持とバックオフ・BT OFF/ON の G5Link |
| state/ | 状態の正本 GlassRepository（接続・電池・装着・撮影状態・能力判定・ポーリング）、Capabilities |
| wifi/ | G5WifiClient（Wi-Fi Direct / AP、一覧・取得・削除・0x44、`httpCommand`）、G5ApConnector、FileListParser、`G5WifiError` |
| rtsp/ | G5RtspClient（RTSP/RTP → MediaCodec / Surface）と RTP・H.264・AAC の部品 |

## アプリの層（app）
| パッケージ | 役割 |
|---|---|
| service/ | 常駐 FGS connectedDevice の G5ConnectionService（`g5.connect()`、画像保存、通知）、CDM 存在監視、起動系 |
| core/ | CaptureController（撮影/録画/録音の入口）、SettingsRepository + CryptoStore、GlassAction 系 |
| input/ | グラス入力の解釈と割当（`g5.addNotificationListener`） |
| media/ | 音声（SCO・Opus・再生）、LiveEnhance |
| stream/ | 配信（RootEncoder）、LiveController、手振れ補正（ffmpeg-kit, GPL） |
| wifi/ | MediaLibrary・AutoSync・MediaExport、`G5WifiError` の文言（WifiErrorText） |
| ai/ | Hermes 連携 |
| ui/ | Compose 画面 |
| debug/ | adb 検証口 G5AdbReceiver（docs/VERIFY.md） |

## 接続の流れ
1. 初回: アプリ起動 → CDM 選択画面（ボンド済みは候補に出ない）→ 許可 → 関連付け → ペアリングモードを最大 3 分待って探索 → createBond → BONDED → 常駐サービス → GATT → probeDevice（0x55/0x64/0x48/0x40/0x45/0x71/0x17）で能力確定。
2. 以後: OS が BR/EDR を自動再接続 → CDM 存在監視 / ACL_CONNECTED → 常駐サービス → GATT（autoConnect）。
3. 切断: GATT 切断 → close → SDK の G5Link が 2→5→15→30→60 秒のバックオフで autoConnect。BT OFF で捨て、ON で張り直す。

## 安全と配線
- 禁止 CMD（0x01 0x04 0x14 0x61 0x62 0x63 0x65 0x72）は `G5ForbiddenCommand` に定義だけ置き、送信関数は作らない。送信口でも拒否する。再起動 0x60・録画長 0x02 は `commands.dangerous` に隔離。音量 0x70 は利用者許可（2026-12-12）で `commands.volume` から送る。
- release は R8（minify + resource shrink）。keep 規則は `app/proguard-rules.pro`（kotlinx.serialization / OkHttp / org.webrtc / com.pedro）。署名は当面 debug.keystore（`TODO: 配布前に専用鍵へ`）。
- 配信先 URL・トークンは同梱せず設定画面から入力し、トークンは Android Keystore で暗号化して保存する。
