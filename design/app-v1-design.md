# DPVR グラス専用アプリ v1 設計（lead 整理 → Gemini 穴埋め前）

日付: 2026-12-07。土台: docs/SPEC.md（プロトコル正本）・docs/ARCHITECTURE.md（既存コード）。

## 0. 目標
- G5 で全機能。下位機種（S 系 / T 系 / カメラ無し機など）でも、持っている機能だけ出して動く。
- 配布物。サーバー URL・ドメイン・鍵は一切ハードコードしない。各自が自分の Cloudflare / Tailscale / Hermes を設定して使う。
- UI は Material 3 の規範どおり（Jetpack Compose Material3、ダイナミックカラー、標準コンポーネントのみ）。ラベルは短い漢語名詞。

## 1. 要望ごとの可否（先に結論）
| 要望 | 判定 | 方式 |
|---|---|---|
| 撮影・録画・録音をアプリからも | 可 | 0x22 0x30 / 0x23・0x24 / 0x34。グラス側操作はファーム任せでそのまま残る |
| 実時間映像をスマホで見る | 可（実機済） | 既存 G5RtspClient → MediaCodec → SurfaceView |
| Android に「カメラ」として認識 → Discord | **不可（root 必須）** | 仮想カメラ API は特権権限（CREATE_VIRTUAL_DEVICE）だけ。代替: アプリの「全画面表示」を Discord の画面共有で流す。PC 側なら配信 → OBS 仮想カメラ |
| RTSP/RTMP 配信 | 可 | **RTMP(S) と SRT の送信**（再エンコードなし、H.264/AAC をそのまま詰め替え）。宛先は URL＋ストリームキーを利用者が入力（YouTube / Twitch / Cloudflare Stream Live / 自前 MediaMTX）|
| Hermes と話す（音声入力） | 可 | Hermes の STT → セッション会話 → TTS（連鎖方式）|
| GPT ライブモード切替 | 可（要 WebRTC） | Hermes の gpt-live（`/api/audio/voice-live/session` で SDP 交換、委任は Hermes セッションへ）|
| チャット履歴・ID コピー | 可 | Hermes `/api/sessions` 一覧・詳細、ID をクリップボードへ |
| ボタン割当（1 回/2 回/長押しを変更） | **一部** | グラスのファームが撮影・録音を自前で実行するので「止める」ことはできない。アプリが受け取れる入力（下記 §5）に追加の動作を割り当てる方式 |
| グラス側ウェイクワードで AI | 可（文書のみ・未検証）| 0x46 OPUS が届く → MediaCodec の Opus デコード → STT |

## 2. 機種対応（能力モデル）
- 接続直後に 0x55（版）・0x64（案件名）・0x48（スイッチ）を読み、`Capabilities` を作る: camera, video, audioRecord, wifiTransfer(P2P/AP), live, wakeWordOpus, imu(頷き/首振り)。
- 案件名の先頭: "S" = Wi-Fi P2P、"T" = AP（公式アプリ解析どおり）。応答が無いコマンドの機能は隠す。
- UI はこの能力で項目を出し分ける（無い機能はボタンごと非表示。無効表示にしない）。
- CDM の機器フィルタは名前 "DPVR" 前方一致 + BR/EDR。

## 3. 構成
- **Gradle + Jetpack Compose Material3 に移行する**（Gradle なし build.sh では Compose の依存解決が現実的でない）。既存 `app/src/dev/dpvr/g5/**` の proto/ble/service/wifi/media はそのまま移す。
- applicationId は `dev.dpvr.g5` を維持（CDM 関連付けを消さない）。表示名は別途決める。
- 依存（最小）: Compose BOM / material3 / material-icons-extended / navigation-compose / lifecycle / DataStore / OkHttp（HTTP・WebSocket・SSE）/ kotlinx-serialization / RootEncoder（RTMP・SRT 送信、Apache-2.0）/ WebRTC（ライブモードのみ）。
- 秘密値（Hermes トークン、配信キー）は Android Keystore で暗号化して DataStore に保存。
- 状態は 1 つの `GlassRepository`（StateFlow）に集約。サービス・画面はそれを見るだけ。

### ファイル（追加分）
| ファイル | 役割 |
|---|---|
| core/Capabilities.kt | 機種能力の判定 |
| core/GlassRepository.kt | 接続・電池・動作状態（0x45 定期取得）・能力の StateFlow |
| core/Settings.kt | DataStore（割当・配信先・Hermes・AI モード）|
| input/InputEvents.kt | 受信入力の正規化（§5）と割当の実行 |
| capture/CaptureController.kt | 撮影・録画・録音の送信と状態反映 |
| stream/LiveStreamer.kt | RTSP 受信フレーム → RTMP/SRT 送信 |
| ai/HermesClient.kt | セッション一覧・詳細・会話（SSE）・STT・TTS |
| ai/VoiceTurn.kt | 連鎖方式: 録音（SCO or 0x46 OPUS）→ STT → 会話 → TTS 再生 |
| ai/LiveVoice.kt | gpt-live（WebRTC）|
| ui/… | 画面ごとに 1 ファイル（§4）|

## 4. 画面（Material 3）
NavigationBar 4 項目: **ホーム / ライブ / ギャラリー / AI**、右上に設定。
1. ホーム: 接続状態カード（機器名・電池・装着）、操作ボタン（撮影 / 録画 / 録音、録画・録音中はトグル表示と経過時間）、最近の撮影サムネ。
2. ライブ: プレビュー（16:9 or 4:3 の枠）、FAB 系で「表示」開始/停止、「全画面」（UI 無し・横向き・画面常時オン。Discord 画面共有用）、「配信」開始/停止（配信先プロファイル選択）、ビットレート・経過時間。
3. ギャラリー: Wi-Fi 取得した写真・動画・音声のグリッド、取得ボタン、端末内保存（MediaStore）、共有。
4. AI: 会話画面（吹き出し）、マイクボタン、モード表示（音声入力 / ライブ）、上部メニューで「履歴」→ セッション一覧（タイトル・日時・ID）、長押し or メニューで「ID コピー」、タップで続きから。
5. 設定: 機器（関連付け・解除案内・版情報）/ 操作割当 / 配信先 / AI（Hermes URL・トークン・モード・音声）/ 情報。

## 5. 操作割当
- 入力（アプリが受け取れるものだけ）:
  - グラス通知: 撮影完了 0x22、録音開始/停止（0x34 or 0x45 差分）、頷き・首振り（0x45 差分、未検証）、ウェイクワード（0x46）。
  - メディアボタン（AVRCP → MediaSession の KEYCODE_MEDIA_PLAY_PAUSE / NEXT / PREVIOUS / HEADSETHOOK）。タッチ操作がこれで届くかは未検証。届けば 1 回 / 2 回 / 3 回 / 長押しをアプリ側で判定できる。
- 動作: なし / 撮影 / 録画切替 / 録音切替 / AI 呼出 / ライブ表示切替 / 配信切替。
- 設定画面に「入力テスト」: 押した操作がどの入力として届いたかを表示（機種差の吸収と未検証項目の確認用）。
- 既定値: グラスのファーム動作に任せ、追加割当は「メディアボタン長押し → AI 呼出」だけ（届く場合）。

## 6. 配信（RTMP/SRT）
- 配信先プロファイル: 名前 / 方式（RTMP(S) or SRT）/ URL / キー。複数保存。
- 流れ: 0x67 → P2P → RTSP 受信（既存）→ H.264 NAL と AAC を RootEncoder の RtmpClient/SrtClient へそのまま渡す（SPS/PPS は SDP の sprop から）。
- Cloudflare の使い方（README に書く、アプリ内には書かない）: ① Cloudflare Stream Live の入力を作って RTMPS URL＋キーを貼る ② 自前サーバー（MediaMTX 等）を Cloudflare Tunnel の下に置く場合は SRT/RTMP は TCP/UDP なのでトンネル越しにしにくい → WHIP(HTTP) 対応は v2 検討。
- 注意: 配信中は Wi-Fi が P2P でグラスに取られる。上り回線はモバイル通信（または P2P と同時接続できる STA Wi-Fi）になる。

## 7. AI（Hermes）
- 接続設定: Hermes ダッシュボード URL（例 Tailscale/Cloudflare 経由の https）＋トークン。既定値なし。
  - 調べた範囲: ダッシュボード（hermes web, 既定 9119）に `/api/audio/transcribe` `/api/audio/speak` `/api/audio/voice-live/session` `/api/audio/voice-config`、ゲートウェイ api_server（8642）に `/api/sessions` `/api/sessions/{id}/chat/stream` `/api/sessions/{id}/messages` `/v1/responses`。**URL が 2 つ要るかは要確認**。
- 呼出: ウェイクワード（0x46）または割当入力 → 連鎖方式:
  1. 音声取得: 0x46 OPUS があればそれ、無ければ SCO マイク（G5AudioCapture）＋無音検出で終了。
  2. STT → 3. セッションへ送信（SSE で受信、画面に吹き出し）→ 4. TTS をグラスのスピーカー（A2DP）で再生。
- ライブモード（設定で切替）: WebRTC で gpt-live、SDP を Hermes 経由で交換（鍵はスマホに置かない）。委任イベントを Hermes セッションに送り、返答をライブ音声に戻す。音声経路は SCO。
- カメラ連携: 「これ何？」系の発話で 0x22 0x31 の画像（368x480）を添付（v1 は手動ボタン「画像添付」だけ）。
- 履歴: `/api/sessions` 一覧 → 詳細 → ID コピー / 続きから。

## 8. 安全
- 禁止コマンド（0x01 0x02 0x04 0x14 0x60 0x61 0x62 0x63 0x65 0x70 0x72）はコードに定義しない。0x72（ウェイクワード有効化）は v1 では入れない（グラス側の設定は公式アプリ or 本体で）。
- 公式アプリ・SDK AAR は同梱しない。
- 開発中の実機検証で操作系コマンドを送るときは、利用者に予告する。

## 9. 未決・要確認（Gemini に詰めてほしい）
1. Gradle 移行の方法（既存 build.sh 廃止 or 残す）とモジュール分割の要否。
2. Hermes の URL 1 本で済むか（ダッシュボードがセッション API も持つか / プロファイル `/p/{profile}` の扱い）と認証方式。
3. RTMP 送信ライブラリの選定（RootEncoder で「既にエンコード済みの H.264/AAC」を流せるか）、WHIP の要否。
4. ライブモードの WebRTC 実装（libwebrtc の Android 配布、SCO マイクとの両立）。
5. 操作割当の入力の実際（AVRCP で何が届くか）を実装前に確かめる実験の手順。
6. 表示名（アプリ名）。
7. v1 の範囲と作業順・並列分割（DeepSeek ワーカー向けの 1 タスク粒度と検証条件）。
