---
name: g5-sdk-app
description: G5 SDK（io.github.wettyserial.g5, JitPack の com.github.wetty-serial.dpvr-link:g5-sdk）を使って DPVR G5 スマートグラス用の自分のアプリを作る手順。新しい Android アプリから G5 に接続・撮影・ファイル取得・ライブ受信したいとき、DPVR Link 以外のアプリを作るときに使う。
---

# G5 SDK で自分用アプリを作る

SDK の中身を直すときは g5-dev / g5-protocol スキル。プロトコルの正本は docs/SPEC.md。

## 1. 依存と設定（全部要る。欠けると黙って動かない）
```kotlin
// settings.gradle.kts
dependencyResolutionManagement { repositories { google(); mavenCentral(); maven { url = uri("https://jitpack.io") } } }
// app/build.gradle.kts（minSdk 33 以上）
dependencies { implementation("com.github.wetty-serial.dpvr-link:g5-sdk:<tag>") }   // 同じリポジトリ内なら project(":g5-sdk")
```
- 権限の宣言は SDK の Manifest が持つ。**実行時の要求はアプリが行う**: `BLUETOOTH_CONNECT`, `BLUETOOTH_SCAN`, `NEARBY_WIFI_DEVICES`（Wi-Fi 転送・ライブ）。
- `res/xml/network_security_config.xml` でグラスへの平文 HTTP を許可する（`192.168.49.207` と `192.168.1.254`）。無いと一覧・取得・ライブが失敗する。見本は `app/src/main/res/xml/network_security_config.xml`。
- 解決できたかの確認: `./gradlew :app:dependencies | grep g5-sdk`。

## 2. 最小の流れ
```kotlin
val g5 = G5.get(context)
g5.pairing.onPaired = { g5.connect() }                 // 関連付け・ボンド完了
if (!g5.pairing.isPaired) g5.pairing.associate(activity) // G5 をボタン 5 秒長押しでペアリングモードにしてから
else g5.connect()                                        // 以後は切れても SDK が張り直す（BT OFF/ON 含む）

g5.connection.collect { }          // DISCONNECTED / CONNECTING / READY
g5.capabilities.collect { }        // READY 後に機種判定（hasCamera, wifiMode など）。false の機能は出さない
g5.events.collect { e -> when (e) { is G5Event.PhotoTaken -> …; is G5Event.Action -> …; else -> Unit } }

g5.commands.photo()                // 操作系。READY でないとキューに溜まり、再接続時に突然送られる → 送る前に connection を見る
g5.commands.photo(sendToPhone = true); g5.images.collect { img -> /* JPEG 368x480 */ }

g5.wifi.fetchAll(context)          // Wi-Fi Direct で一覧+全取得。g5.wifi.transfer / link で進み具合
g5.wifi.transfer.collect { if (it is G5WifiClient.TransferState.Failed) show(it.error) }  // G5WifiError は sealed
```
- ライブ: `g5.wifi.onReady = { g5.wifi.httpCommand("cmd=3001&par=1"); G5RtspClient(G5WifiClient.RTSP_URL).apply { attachSurface(surface); start() } }` → `g5.wifi.start(ctx, G5WifiClient.Mode.LIVE)`。終わったら `client.stop()` と `g5.wifi.stop()`（0x44 を送らないとグラスの電池が減り続ける）。完全な例は `app/src/main/java/dev/dpvr/g5/stream/LiveController.kt`。
- ポーリング: 状態を表示する画面の前面中だけ `startPolling()` / `stopPolling()`。アプリの前面/背面は `setAppForeground()` に渡す。
- ログ: `G5Log.lines`（直近 200 行）、logcat タグ `G5Log.tag`。

## 3. 守ること
- 禁止コマンド（`G5ForbiddenCommand`: 工場出荷・OTA・設定変更）は SDK から送れない。迂回しない。
- `commands.dangerous`（再起動・録画長）は利用者に確認ダイアログを出してから。
- 撮影・録画・録音・Wi-Fi・ライブは操作系。開発中に実機へ送るときはグラスの持ち主に予告する。
- バックグラウンドで接続を保つなら、アプリ側で FGS（connectedDevice）を持つ。見本は `app/.../service/G5ConnectionService.kt`。

## 4. 完了の確かめ方
1. ビルド: `./gradlew :app:assembleDebug`
2. 実機: アプリを入れ、権限を許可 → 関連付け → logcat `-s G5Sdk:I`（または設定したタグ）に `READY` と `CAPS …` が出る。
3. 使う機能ごとに 1 回ずつ実機で動かし、ログ（`RX cmd=…`, `WIFI …`, `RTSP …`）で確かめてから完了とする。

## 5. 落とし穴
- Wi-Fi Direct は画面オン・アプリ前面が一番つながる。画面オフでは数回やり直す。電池 20% 以下では 0x39/0x67 が拒否される（`G5WifiError.Refused`）。
- CDM の選択画面はボンド済み機器を出さない。関連付けし直すなら Android の設定でペア解除してから。
- 自発通知は届かない回がある。状態は `pollOnce()` で問い合わせて取る。
