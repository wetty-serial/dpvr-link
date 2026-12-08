# G5 SDK 切り出し 設計

日付: 2026-12-08。対象: このリポジトリ（dpvr-link）。

## 1. 目的（なぜ）
DPVR G5 の持ち主それぞれが、自分に合うアプリを選んだり作ったりできるようにする。DPVR Link はその作例の 1 つにする。
そのために、実機でつまずいた難所（ペアリング・再接続・Wi-Fi Direct・RTSP）を引き受けるライブラリを用意し、
他人のアプリでも縛りなく使えるライセンスで配る。

## 2. ゴール / 非ゴール / アンチゴール
ゴール
- Android ライブラリ `:g5-sdk` を作る。中身は 接続（CDM 関連付け・ボンド・GATT・再接続）、コマンド（安全区分つき）、状態（電池・装着・撮影状態・ファイル数・能力）、通知（ボタン等）、Wi-Fi 転送（一覧・取得・削除）、ライブ受信（RTSP → Surface / コールバック）。
- `:app`（DPVR Link）は `:g5-sdk` だけを通してグラスを扱うサンプルアプリになる。
- JitPack で `implementation("com.github.wetty-serial:dpvr-link:<tag>")` として取れる。
- 「SDK で自分用アプリを作る」エージェント向けスキルを同梱する。

非ゴール（v1 ではやらない）
- SCO マイク取得、0x46 OPUS 音声、AI 連携、配信（RTMP/RTSP/SRT 送出）、写真・動画編集、手振れ補正、自動同期、保存先複製、設定の永続化、常駐サービス。これらは `:app` に残す。
- Maven Central 公開、iOS / PC 対応、純 Kotlin（非 Android）モジュール。

アンチゴール（動いても失敗）
- 禁止コマンド（工場出荷・OTA・設定変更）を SDK 利用者が簡単に送れてしまう。
- 分割後に DPVR Link の実機での動き（自動接続・撮影・Wi-Fi 取得・ライブ）が今より悪くなる。
- 既存インストールの CDM 関連付け・ボンドが壊れる（applicationId・署名を変える）。
- SDK に GPL の依存（ffmpeg-kit）が入る。

## 3. 制約
- minSdk 33（CDM / `BluetoothGatt.writeCharacteristic` の新 API）、compileSdk/targetSdk 35、Kotlin 2.1、AGP 8.9（今のまま）。
- `:app` の applicationId `dev.dpvr.g5` と署名は変えない。
- 実機確認は Nothing Phone (4a) Pro と G5 1 台。adb で確かめられない操作は持ち主に頼む。
- 重いビルドは開発機ではなくビルドサーバー（rtx3060-build スキル）で回す。
- `G5CommandsSafetyTest` の禁止リストが禁止コマンドの正本。

## 4. 検討した案（選定済み）
- **A（採用）**: Android SDK 1 モジュール＋サンプルアプリ。SDK は Apache-2.0、JitPack 配布。難所をまとめて引き受けられ、他人のアプリを縛らない。
- B: 純 Kotlin のプロトコル部＋Android 部の 2 段。G5 とつなぐのは現状 Android だけなので分割の手間に見合わない。
- C: プロトコル部だけ切り出す。BLE・Wi-Fi の難所が利用者に丸投げになり、目的に合わない。

## 5. 決めたこと
### 5.1 モジュールとライセンス
```
settings.gradle.kts   include(":g5-sdk", ":app")
g5-sdk/               Android library。LICENSE = Apache-2.0（g5-sdk/LICENSE）
app/                  DPVR Link。GPL-3.0-or-later（リポジトリ直下 LICENSE）
jitpack.yml           JDK 17 指定。JitPack は :g5-sdk の maven-publish だけを公開
```
- ルート README に「g5-sdk/ は Apache-2.0、それ以外は GPL-3.0-or-later」を明記。`g5-sdk/` 内のソース先頭に SPDX 行（`// SPDX-License-Identifier: Apache-2.0`）。
- SDK の依存は AndroidX core / coroutines / OkHttp まで。ffmpeg-kit・RootEncoder・WebRTC・Media3・Compose は入れない。

### 5.2 パッケージ（判断: 設計者）
- SDK: `io.github.wettyserial.g5`（`dev.dpvr` は他者のドメインに見えるため、公開ライブラリでは使わない）。
- app: `dev.dpvr.g5` のまま（applicationId を変えないため）。

### 5.3 SDK に移すもの（現在のファイル → SDK）
| 今 | SDK での扱い |
|---|---|
| `proto/`（G5Frame, G5Commands, G5FileSync） | そのまま移す（internal 中心） |
| `ble/G5BleTransport`, `ble/G5Pairing`, `LogRing` | 移す。`G5Pairing` が app の `G5ConnectionService.start()` を呼んでいる 2 箇所は、SDK のコールバック（`onBonded`）に置き換え、app がそこで常駐サービスを起動する |
| `core/GlassRepository` の接続・電池・装着・撮影状態・ファイル数・能力判定（probe）・ポーリング、`Capabilities`, `parseBattery` 系 | 移す。`ProcessLifecycleOwner` によるポーリング停止は app 側の判断に出す（SDK は `startPolling()/stopPolling()` を公開） |
| `wifi/G5WifiClient`, `G5ApConnector`, `FileListParser`, `P2pRetryPolicy`, `WifiSessionState`, `TransferProgress` | 移す。保存先は `MediaLibrary.dir` 固定をやめ、呼び出し側が `File` ディレクトリを渡す |
| `media/G5RtspClient` と依存（RtpVideo, RtpClock, AvcCsd, H264Sps, AacDepacketizer, AacConfig） | 移す |
| `input/` の通知の解釈（0x45 ActionState、0x22/0x23/0x34/0x69 の通知） | 型つきイベントとして SDK の Flow に出す。割当（ActionDispatcher, MediaKeyMap, TapDetector）は app に残す |
| 上記のテスト | 一緒に `g5-sdk/src/test` へ移す。`G5CommandsSafetyTest` は SDK 側で SDK のソースを走査する |

app に残すもの: service/, ai/, stream/, edit/, ui/, settings 系（SettingsRepository, CryptoStore）、AutoSync, MediaExport, MediaLibrary, LiveEnhance, 音声系, debug/G5AdbReceiver（SDK の公開 API だけで書き直す）。

### 5.4 公開 API の形
入口は 1 つのクラス。1 台のスマホにつなぐ G5 は 1 台なので、プロセス内で 1 インスタンス。
```kotlin
val g5 = G5.get(context)                       // applicationContext を保持
g5.pairing.associate(activity)                 // CDM 関連付け → ボンド待ち（最大 3 分）
g5.connect()                                   // ボンド済みへ GATT（autoConnect、BT OFF/ON・切断後の張り直し込み）
g5.disconnect()

g5.connection: StateFlow<ConnectionState>      // DISCONNECTED / CONNECTING / READY
g5.battery: StateFlow<Battery?>
g5.wear: StateFlow<WearState>
g5.capture: StateFlow<CaptureState>
g5.fileCount: StateFlow<Int>
g5.capabilities: StateFlow<Capabilities>
g5.events: SharedFlow<G5Event>                 // sealed: PhotoTaken, VideoStarted, AudioRecording(on), Volume(...), WearChanged, BatteryStatus, Raw(cmd, data)

g5.commands.photo(sendToPhone = false)         // 操作系
g5.commands.video(start = true)
g5.commands.audioRecord(start = true)
g5.commands.syncTime()
g5.commands.query(cmd)                         // 読取専用だけ（QUERY_SAFE 以外は IllegalArgumentException）
g5.commands.dangerous.reboot()                 // 許可済みの危険操作は dangerous の下に隔離（recordLength も）

g5.files: G5Files                              // list(): List<GlassFile>, download(file, dir, onProgress), delete(file), link/transfer の StateFlow
g5.live: G5Live                                // start(surface), stop(), state: StateFlow, onVideoAccessUnit / onAudioFrame
```
- 禁止コマンドは **禁止と明記して定義だけ置く**（判断: シリアル「任せる」→設計者）。`enum class G5ForbiddenCommand(val cmd: Int, val meaning: String, val reason: String)` に 0x01 0x04 0x14 0x61 0x62 0x63 0x65 0x70 0x72 を、番号・意味・禁止理由（工場出荷 / OTA で文鎮化の恐れ / 設定変更で公式アプリとの整合が崩れる 等）つきで列挙し、KDoc と README に「送信不可」と書く。送信関数は作らない。SDK の送信口（内部の send）は `G5ForbiddenCommand` に含まれる CMD を実行時にも拒否し、ログに `BLOCKED cmd=0x..` を出す。
- `G5CommandsSafetyTest` は「`G5ForbiddenCommand` の一覧 = 禁止リスト」とし、(1) 送信関数・定数に禁止 CMD が無い、(2) 送信口が禁止 CMD を拒否する、を検査する。
- 生のフレーム送信（`send(ByteArray)`）は公開しない。
- 権限（BLUETOOTH_CONNECT / SCAN, NEARBY_WIFI_DEVICES 等）の宣言は SDK の Manifest に入れ、実行時の要求は利用側アプリの責任（README とスキルに書く）。
- ログは `G5.log: SharedFlow<String>`＋logcat タグ `G5Sdk`。app のデバッグ検証口と VERIFY.md のログ形式（`READY`, `RX cmd=…`）は保つ。

### 5.5 配布
- `g5-sdk/build.gradle.kts` に `maven-publish`（groupId `com.github.wetty-serial`, artifactId `g5-sdk`）。
- 初版タグ `v0.1.0`。タグを push すると JitPack がビルドする。ビルド成功を jitpack.io のログで確認してから README に依存行を書く。

### 5.6 同梱スキル
- `.agents/skills/g5-sdk-app/`（新規）: SDK で自分用アプリを作る手順。依存追加、権限、関連付け → 接続 → 状態表示 → 撮影 → ファイル取得 → ライブの最小例、落とし穴（画面オフで Wi-Fi Direct が通りにくい等）、禁止コマンドの扱い。
- 既存 `g5-dev` / `g5-protocol` はファイルの場所（`g5-sdk/…`）を書き直す。

### 5.7 実装時の変更（実装者の判断）
- `files` / `live` の別クラスは作らず、`g5.wifi`（= 公開 object `G5WifiClient`）と公開クラス `G5RtspClient` をそのまま API にした。既存の実機確認済みの経路を崩さないため。
- グラスの生 HTTP は `G5WifiClient.httpCommand(query)` だけを公開し、`FORBIDDEN_HTTP_CMDS`（3007 3010 3011 3013 4004 5001）を拒否する。
- 受信フレームの同期購読 `addNotificationListener`（入力処理の順序維持のため）を `events` と別に置いた。
- adb 検証口の `op disconnect` は張り直しも止める（`op connect` で再開）。

## 6. 完了条件
1. `./gradlew :g5-sdk:testDebugUnitTest :app:testDebugUnitTest :app:assembleDebug` が通る（ビルドサーバーで）。
2. SDK の依存ツリーに ffmpeg-kit / RootEncoder / WebRTC / Media3 / Compose が無い（`:g5-sdk:dependencies` で確認）。
3. 実機回帰（DPVR Link を入れ直して）: 自動接続 READY、`op status`、撮影（予告のうえ）、Wi-Fi 取得、ライブ表示、BT OFF→ON 復帰。docs/VERIFY.md の手順で確かめ、状態欄を更新。
4. JitPack で `v0.1.0` のビルドが成功し、別の空プロジェクトから依存を解決できる。
5. app の applicationId と署名が変わっていない（上書きインストールで関連付けが残る）。

## 7. 実装者に任せること
- SDK 内部のクラス分け、internal / public の線引き（5.4 の公開 API を満たす範囲で）。
- シングルトン object を残すかクラスに直すか（外から見て `G5.get()` 1 つなら可）。
- `G5Event` の細かい型。
- 移行の順番（proto → ble → 状態 → wifi → rtsp の順が自然）と、途中のコミットの切り方。
