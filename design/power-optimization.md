# DPVR G5 省電力最適化設計（グラス側発熱・電池急減対策）

- **対象**: `DPVR Link`（`dev.dpvr.g5`, `app/src/main/java/dev/dpvr/g5/**`）
- **比較基準**: 公式アプリ `DPAI Glasses`（逆コンパイル（非同梱））、プロトコル正本 `docs/SPEC.md`・ベンダー仕様書（非同梱）
- **前提**: 既知の 3 候補（①クラッシュ時 `0x44` 未送出 → 未終了フラグ ②ホーム画面背景化時の 3 秒ポーリング残留 ③WifiLock/WakeLock/P2P 解放漏れ）は別ワーカー修正中だが、**実コード精査によりそれらだけでは防げない致命的な発熱・放電経路が複数残存**していることを確認した。

---

## 1. グラス（G5）の電力構造と発熱メカニズム

ベンダー仕様書（非同梱）（Three-terminal interaction protocol）より、G5 は **Bluetooth SoC（Jieli JL 系）** と **カメラ ISP＋Wi-Fi SoC** の 2 チップ構成。

| グラス側状態 | 動作ハードウェア | 消費電流目安 | 発熱 | 引き金 |
|---|---|---:|---|---|
| **正常待機（Sleep）** | BT SoC のみ（BLE Sniff/長周期、BR/EDR Sniff） | 数 mA〜10 mA | なし | ISP 電源断、BLE 無通信、A2DP/SCO 無通信 |
| **BLE 連続覚醒** | BT SoC がスリープ不能（高頻度 Write/短 Interval） | +5〜20 mA | 軽微 | 3 秒/1 秒ポーリング、BALANCED(30–50ms)/HIGH 固定、再接続嵐 |
| **A2DP 連続再生 / AVRCP PLAYING** | BT SoC Active + オーディオ DSP + DAC + アンプ | +20〜50 mA | やや温い | `tapCapture` 無音クリップ自己ループ、`STATE_PLAYING` 常時保持 |
| **HFP/SCO 通話リンク開放** | BT 同期 64kbps 双方向 + マイクバイアス + AEC DSP | +50〜100 mA | 明確に発熱 | `setCommunicationDevice(SCO)` / `MODE_IN_COMMUNICATION` の解放漏れ |
| **ISP＋Wi-Fi Direct GO＋カメラ稼働（最大要因）** | **ISP SoC＋CMOS センサ＋H.264/AAC エンコーダ＋2.4GHz Wi-Fi GO** | **+300〜600 mA** | **数分で明確に発熱・急減** | `0x39`/`0x67` 後に `0x44` が届かない／ライブが裏で動き続ける |

**結論**: 「グラスが発熱し電池が急に減る」現象の主犯は **(1) ISP/Wi-Fi の電源残留・裏稼働**、次いで **(2) 常時 3 秒/1 秒の BLE ポーリングによる BT SoC スリープ阻害** と **(3) `tapCapture` の無音 A2DP 自己ループ / HFP SCO リーク** である。

---

## 2. 公式アプリ（DPAI Glasses）との詳細比較

### 2.1 BLE 常時接続・通信パラメータ・定期送信

| 項目 | 公式アプリ（根拠） | うちのアプリ（根拠） | グラス消費電力への影響と評価 |
|---|---|---|---|
| **接続方式** | `connectGatt(ctx, false, cb, TRANSPORT_LE)`（`BleCore.java:486`）。`autoConnect=false`、CDM/Boot/ACL 起動なし | `connectGatt(ctx, auto=true, cb, TRANSPORT_LE)`（`G5BleTransport.kt:64`, `G5ConnectionService.kt:128,213`）。FGS 常駐 | 常時接続自体は BLE が真に無通信＋長周期なら許容可。ただし常時接続ゆえ、ポーリングや再接続嵐の悪影響が 24 時間累積する |
| **切断後の再接続** | `MainNewActivity` 生存中のみ最大 3 回（`V1=3`, `MainNewActivity.java:323, 2636-2649`）で停止 | 無条件に **2 秒後 `auto=true` で永久再接続**（`G5ConnectionService.kt:128`）。旧 GATT 切断で新接続破壊バグもあり（`G5BleTransport.kt:110`） | 弱電界や不安定切断時に 2 秒周期の接続→7 コマンド Probe 嵐でグラスを起こし続ける |
| **BLE 接続優先度 / PHY** | `requestConnectionPriority(1)`（`HIGH`: 11.25–15ms, latency=0）＋ `setPreferredPhy(2, 2, 0)`（2M PHY）（`BleCore.java:639-640`） | **両方未設定**（`G5BleTransport.kt:108-123`）。Android 既定 `BALANCED`（30–50ms, latency=0）・1M PHY のまま | 待機時は `LOW_POWER`（100–125ms, latency=2 ≒ 実効 300–375ms）＋ **2M PHY**（空転時間半減）にすれば BLE 無線稼働率を公式比 **1/15〜1/25** に削減可能。`aa15` 画像/`0x46` 音声時のみ一時 `HIGH` へ昇格する |
| **MTU** | 512（サービス発見 3 秒後, `BleCore.java:637,782`） | 512（接続直後, `G5BleTransport.kt:108`） | 同等（問題なし） |
| **CCCD 通知購読** | `aa14`＋`aa15` のみ（`BleCore.java:381-391`）。`180f/2a19` は未購読 | `aa14`＋`aa15`＋**`180f/2a19`**（`G5BleTransport.kt:118-119`） | `aa15` は `0x22 0x31` 時しか飛ばないため待機負荷 0。`2a19` は空値（`SPEC.md §3`）で不要 |
| **接続直後の読取** | 単発 1 回: `0x17`, `0x48`, `0x95`, `0x45`, `0x64`, `0x69`, `0x40`, `0x59`（時刻同期）（`MainNewActivity.java:1105-1167, 2693`） | 単発 1 回: `0x55`, `0x64`, `0x48`, `0x40`, `0x45`, `0x71`, `0x17`（`GlassRepository.kt:168-211`）。**`0x48` が常に 2 秒タイムアウト**（`160, 226` 行） | `0x48` の 2 秒無駄待ちで接続直後の覚醒時間が延びる。`0x59` 未送信は省電力面では影響なし |
| **定期ポーリング（最大差分）** | **ゼロ（完全イベント駆動）**。全 `sendViaBle()` 102 箇所に定期タイマー皆無。画面復帰 `onResume()` 時のみ単発取得（`MainNewActivity.java:1551-1613`, `ActivityPhotoList.java:1853,2270`） | ① **`0x45`+`0x40` を 3 秒ごとに 2 連送信**（`GlassRepository.kt:53,90-112`、300ms 間隔で `WRITE_TYPE_DEFAULT` → **4,800 ATT 往復/時**）<br>② **`HomeScreen.kt:225-228` と `GalleryScreen.kt:170-173`** が `DisposableEffect(Unit)` のみで **`ON_PAUSE`/`ON_STOP` で止まらない**<br>③ **`InputTestScreen.kt:42,51-54` + `InputProbe.kt:30,118-124`** が **1 秒ごと `0x45` を最大 3,600 秒（1 時間）** 送信し、同じく `ON_STOP` で止まらない | **BT SoC のディープスリープを完全阻害**。既知 ② のホーム画面だけでなく **ギャラリー画面・入力テスト画面でも背景ポーリングが継続**。さらに前面表示中でも 3 秒周期は過剰 |
| **電池通知 `0x53`** | `ModBleResponse.java:353-360`（`case 83`）で受信反映 | **未処理・無視**（`GlassRepository.kt:147-157`）。ログ出力と `LogRing` リスト複製だけ毎回実行（`G5BleTransport.kt:141`, `LogRing.kt:26`） | `0x53` を受ければ `0x17` 問い合わせ不要 |

### 2.2 クラシック BT（HFP/SCO・A2DP・MediaSession）

| 項目 | 公式アプリ（根拠） | うちのアプリ（根拠） | グラス側への影響 |
|---|---|---|---|
| **MediaSession / 無音 A2DP** | 通常待機中は不使用（`MediaNewButtonReceiver.java` は翻訳画面 `TransAiActivity.java:202` でのみ生成・画面終了で破棄） | `tapCapture=true` 時、① `MediaSession` を **24 時間 `STATE_PLAYING`** に固定（`InputEvents.kt:159-163, 383-391`） ② `claim()`/`reclaim()` で **300ms 無音 `AudioTrack(USAGE_MEDIA)` を A2DP 再生**（`205-245` 行） ③ **`playbackCallback`（`266-280` 行）に自己除外・クールダウンが無く**、`PLAYBACK_CHECK_MS=500ms` に対して Android BT A2DP の `isMusicActive` 残響（1〜3 秒）が **`otherPlaying=true → false → reclaim()` の無限自己ループ**を起こし得る | `STATE_PLAYING` 常時通知で AVRCP 再生中扱いになり、自己ループ発動時は **2〜4 秒ごとに `AVDTP START` を叩き続け、グラスの A2DP DSP・DAC・アンプが常時オン**になる |
| **HFP / SCO マイク** | 翻訳・通話画面のみ使用（`AudioRecorder.java:233` 等）。待機中は不使用 | ① `G5AudioCapture.record()`（`G5AudioCapture.kt:35-65`）に `try/finally` 無く例外時 `clearCommunicationDevice()` 漏れ<br>② `captureVadAsync()`（`84-92, 108-114`）は `setCommunicationDevice` が `try` 外＋`rec.read() <= 0` で **CPU 100% 無限ループ（SCO 開放固定）**<br>③ `LiveVoice.kt:145, 194-195, 203-219` はキャンセル時に `finish()` を通らず **`MODE_IN_COMMUNICATION`＋SCO が永久残留**<br>④ `VoiceTurn.kt:90-110` は `0x97` 後に `0x99` 欠落で `Listening`＋FGS mic が永久固定 | 1 度でもリークするとグラスの **SCO リンク（64kbps 双方向無線＋マイク＋AEC DSP）が張りっぱなし**になり、発熱と 50〜100 mA 級の連続放電を招く |
| **ライブ音声モニタ** | LibVLC でスマホ側再生 | `GlassAudioMonitor.kt:59-76` が `USAGE_MEDIA` で再生 → G5 が A2DP 先だとグラスマイク→Wi-Fi→スマホ→A2DP→グラススピーカの二重無線＆ハウリング | ライブ中の A2DP 追加消費（モニタ ON 時のみ） |

### 2.3 Wi-Fi Direct（P2P）開始・終了手順と ISP 電源断（`0x44`）

| 手順 | 公式アプリ（根拠） | うちのアプリ（根拠） | 抜け・バグと発熱影響 |
|---|---|---|---|
| **開始タイムアウト** | `WifiP2pConnector.java:40-41, 294`: 最大 8 回かつ **全体 180 秒タイムアウト**で打ち切り → `onError` → `disConnectWifi()` | ① `begin()`（`G5WifiClient.kt:224-241`）に **`0x25` 待ちタイムアウトなし**<br>② `onConnectFailed()`（`122-140` 行）が `retry` を消して 3 秒後に `connectTo()` を呼ぶが、`connectTo()`（`106-116` 行）に **`attempts >= 8` 判定がなく永久ループ**<br>③ `startDiscovery()`（`336-348` 行）の上限（5 回）で `fail()` を呼ばず無言停止<br>④ `g5-wifi` スレッド（`384-388` 行）に `try/catch` なし | どの経路でも **`0x44` 未送信・WifiLock/WakeLock 保持・グラス ISP 電源残留** に直結する |
| **ライブ失敗時の後始末** | `LiveActivity.java:93, 211` / `DpaiLiveActivity.java:98, 196`: `onError` / `onLiveFail` で必ず `disConnectWifi()`（`disconnectP2p()` + `0x44 30 01`） | **`LiveController.failPreview()`（`LiveController.kt:188-199`）が `client.stop()` も `G5WifiClient.stop()` も `rtsp = null` も呼ばない！** | **最重大バグ**: RTSP 3 回復帰失敗で画面は「失敗」になるが、**グラスは ISP＋Wi-Fi Direct GO が点きっぱなし**、再試行ボタンも `if (rtsp != null) return`（`73` 行）で無反応 |
| **画面離脱・背景移行** | `LiveActivity.java:198, 229-230`: `onPause(isFinishing)` / `onDestroy` で必ず `disConnectWifi()`＋VLC 停止 | **`LiveScreen.kt:167-231` に離脱/背景停止なし**。Surface 破棄しても `G5RtspClient.kt:388-404` が **10 秒ごと RTSP `OPTIONS` keep-alive を送り続け**、グラス側の 30 秒自動終了を阻止 | プレビューを止めずにタブ切替・画面オフすると、**配信/録画していなくてもグラスのカメラ＋エンコーダ＋Wi-Fi が電池切れまで全開稼働** |
| **RTSP 終了** | LibVLC `mediaPlayer.stop()` が RTSP `TEARDOWN` を送信 | `G5RtspClient.stop()`（`G5RtspClient.kt:110-114`）は TCP `sock.close()` のみ（`TEARDOWN` なし） | グラス側 LIVE555 が即座にエンコーダ停止せずソケットタイムアウトまで残る |
| **`0x44` 送信と P2P 切断順・信頼性** | ライブ: `disconnectP2p()` → `0x44 30 01`（`LiveActivity.java:121-125`）<br>ファイル: `0x44`（全件 `30 00` / 部分 `31 n` / 0 件 `30 01`）→ `disconnectP2p()`（`axe.java:1138-1156`） | `teardownLink()`（`G5WifiClient.kt:505-513`）: `0x44 30 01` を投げっぱなし＋即 `removeGroup()`＋即 `unhook()`。<br>・2.4GHz 干渉で BLE 瞬断すると `ops.clear()`（`G5BleTransport.kt:110`）で **`0x44` が無言消失**<br>・`0x39`/`0x67` 後〜`0x25` 到着前（約 3.7 秒）に `stop()` すると、早すぎた `0x44` の後に ISP が起動完了して `0x25` を吐いても `unhook()` 済みで誰も `0x44` を再送しない<br>・`rx`（`322` 行）が未 `unregisterReceiver` | **クラッシュ時だけでなく通常終了・瞬断・早すぎキャンセルでも ISP 電源が切れない**。`0x44` は **ACK（`RX cmd=0x44`）確認＋永続フラグ＋遅延 `0x25` 時の自動 `0x44` 返送**が必須 |

---

## 3. 省電力最適化の設計（優先度つき）

### 優先度 P0（発熱・電池急減を直接止める必須対策）

#### P0-1. ISP / Wi-Fi 電源断（`0x44 30 01`）の完全保証（既知 ①③ の補強含む）
- **新規 `wifi/IspPowerGuard.kt`**（単一の正本、`SharedPreferences("g5_power")` に `commit()` で即時永続化）:
  1. `markSessionRequested()`: `0x39`/`0x67` 送信**直前**に `ispActive = true` を永続化。
  2. `markShutdownConfirmed()`: `RX cmd=0x44` 受信、または `0x39`/`0x67` の拒否応答（`data[0] == 0x00`）受信時**のみ** `ispActive = false` へクリア（`TX 0x44` キュー投入だけではクリアしない）。
  3. **ACK 付き `0x44` 送出**: `requestShutdown()` で `0x44 30 01` を送信し、`2,500ms` 以内に `RX cmd=0x44` が来なければ最大 2 回再送（`teardownLink()` で先に P2P `removeGroup()` して 2.4GHz 干渉を減らしてから送る／または送信直後に `removeGroup()` し未応答なら再送）。
  4. **BLE 復帰時の自動掃討**: `G5BleTransport.link` が `READY` になった直後（`probeDevice()` より先）、`ispActive == true` なら `requestShutdown()` を自動実行（アプリクラッシュ復帰・Wi-Fi 中の BLE 瞬断復帰の双方をカバー）。
  5. **遅延 `0x25` レースの封殺**: `G5WifiClient` が非アクティブなのに `RX cmd=0x25`（Wi-Fi SSID 通知）が届いたら、`0x39`/`0x67` の遅れ起動とみなして即座に `requestShutdown()`（`0x44 30 01`）を返送する。
- **`wifi/G5WifiClient.kt` の抜け穴修正**:
  - `connectTo()`（`106` 行）冒頭に `if (attempts >= MAX_CONNECT_ATTEMPTS) { fail("接続失敗"); return }`（`MAX_CONNECT_ATTEMPTS = 8`）を追加し、`onConnectFailed()` の無限ループを根絶。
  - `begin()`（`224` 行）に **`0x25` 待ちタイムアウト `SSID_TIMEOUT_MS = 15_000L`** と **全体セッションタイムアウト `CONNECT_OVERALL_MS = 180_000L`**（公式 `WifiP2pConnector.java:41` 準拠）を追加し、超過で `fail()` → `0x44`。
  - `startDiscovery()`（`344` 行）の上限到達時に `fail("探索失敗")` を呼ぶ。
  - `g5-wifi` スレッド（`384-388` 行）全体を `try/catch (Exception)` で包み、例外時は必ず `fail()`。
  - `teardownLink()`（`505-513` 行）で `if (registered) { runCatching { app.unregisterReceiver(rx) }; registered = false }` を実行し、`rx.onReceive` 先頭で `!ending && (connecting || connected || ssid != null)` を検査。
  - `release()`（`309` 行）を `wifiLock` と `wakeLock` で別々の `if (isHeld) runCatching { release() }` に分離。

#### P0-2. ライブ失敗時の確実停止と背景自動停止
- **`stream/LiveController.kt`**:
  - `failPreview()`（`188-199` 行）で `rtsp = null`・`previewJob`/`recoverJob`/`wifiJob` キャンセル・`G5WifiClient.onReady = null`・`client.stop()`・**`G5WifiClient.stop()`（`0x44 30 01`＋P2P 切断＋ロック解放）** を必ず実行する。
  - `startPreview()`（`127-134` 行）の `G5WifiClient.transfer` 購読を `wifiJob` に保持し `stopPreview()`/`failPreview()` で必ず `cancel()`。
  - **背景自動停止 `onPreviewVisibilityChanged(visible: Boolean)`** を追加:
    - `visible == false` になったとき、**配信中（`Live`/`Connecting`）でも録画中（`Recording`）でもない**なら `PREVIEW_BG_GRACE_MS = 10_000L` の遅延タイマーを開始し、満了時に `stopPreview()` を自動実行する（全画面 Dialog 切替や一瞬の画面回転では切れないよう 10 秒猶予）。`visible == true` でキャンセル。
- **`media/G5RtspClient.kt`**:
  - `stop()`（`110-114` 行）でソケットを閉じる前に、短時間（timeout 500ms、ワーカースレッド）で **`TEARDOWN <contentBase>/ RTSP/1.0`** をベストエフォート送信してから `sock?.close()` する。
- **`ui/live/LiveScreen.kt`**:
  - `LiveContent` に `LifecycleEventEffect(ON_START)` → `onPreviewVisibilityChanged(true)`、`ON_STOP` / `DisposableEffect.onDispose` → `onPreviewVisibilityChanged(false)` を接続する。
- **`service/G5ConnectionService.kt`**:
  - 常駐通知（`171-199` 行）に「ライブ中」「転送中」の状態を反映し、意図せぬ裏稼働を利用者が即座に気付けるようにする。

#### P0-3. 3 秒 / 1 秒 BLE ポーリングの廃止とイベント駆動化（既知 ② の完全化）
- **方針**: 公式アプリと同じく**待機時の定期 BLE 送信を 0 にする**。
- **`core/GlassRepository.kt`**:
  - 常時 3 秒ポーリング（`POLL_MS = 3_000L`, `90-112` 行）を廃止し、以下へ置換:
    1. **`syncOnForeground()`（単発）**: 画面 `ON_RESUME` 時に 1 回だけ `0x45`＋`0x40` を送信（直近 3 秒以内の重複はスキップ）。
    2. **アクティブ録画/録音中のみ低頻度確認**: `capture.video || capture.audio` が `true` の間かつ画面フォアグラウンド時のみ **`ACTIVE_CAPTURE_POLL_MS = 15_000L`** で `0x45` のみ送信（`0x40` は送らない）。録画/録音終了で即停止。
    3. **`0x53`（`BATTERY_STATUS`）の受信対応**: `apply()`（`147-157` 行）に `G5Commands.BATTERY_STATUS`（`data[0] != 0` 充電、`data[1] and 0xFF` 残量）を追加し `_battery` を更新。
    4. **`0x48` 読取の 2 秒無駄待ち解消**（`168-191, 226-232` 行）: `0x48` 送信後は `SWITCHES_SETTLE_MS = 500L` の収集窓のみにして 2 秒タイムアウトを排除。
- **`ui/home/HomeScreen.kt:225-228`・`ui/gallery/GalleryScreen.kt:170-173`**:
  - `DisposableEffect(Unit)` を廃止し、`LifecycleStartEffect`（`ON_START` で `setForeground(true)`＋`syncOnForeground()`、`ON_STOP` で `setForeground(false)`）へ変更。**両画面とも背景移行で完全無通信化**する。
- **`ui/settings/InputTestScreen.kt:42,51-54`・`input/InputProbe.kt:30,118-124`**:
  - `PROBE_SECONDS` を `3_600` → **`120`** に短縮し、`LifecycleStartEffect` を使って `ON_STOP` で即 `InputEvents.stopProbe()` を呼ぶ。

#### P0-4. `InputEvents` 無音 A2DP 自己ループの遮断と `STATE_PLAYING` 抑制
- **`input/InputEvents.kt`**:
  - **自己ループ完全遮断**: `private var suppressReclaimUntilMs = 0L` を導入し、`playClaimClip()` 実行時に `suppressReclaimUntilMs = SystemClock.uptimeMillis() + CLAIM_COOLDOWN_MS`（**`CLAIM_COOLDOWN_MS = 4_000L`**、AudioFlinger A2DP standby 時間 1–3 秒より長く）を設定。`playbackCheck`（`274-280` 行）は `SystemClock.uptimeMillis() < suppressReclaimUntilMs` の間は `otherPlaying` を更新せず `reclaim()` もしない。
  - **例外時リーク防止**: `playClaimClip()`（`205-240` 行）で `abandonFocus()` を先行実行し、例外時は必ず `releaseTrack()` + `abandonFocus()`。
  - **AVRCP `STATE_PLAYING` 抑制**: まず `CLAIM_STATE` を `STATE_PAUSED` で実機 AVRCP 受信可否を確認する（`PAUSED` で届く端末なら `STATE_PLAYING` を廃止）。`PLAYING` が必須だった場合でも、`tapCapture` 既定値 `false` を維持し、設定画面の説明に「電池消費増」を明記＋接続切断時（`GlassRepository.connection != READY`）は `MediaSession.isActive = false` にして非接続時の無駄保持を防ぐ。

### 優先度 P1（待機電力を公式アプリ以下へ最適化）

#### P1-1. BLE 省電力リンク制御（`LOW_POWER` + `2M PHY` + 動的 `HIGH`）
- **`ble/G5BleTransport.kt`**:
  - `onServicesDiscovered()`（`114-123` 行）から **`180f/2a19` の CCCD 購読（`119` 行）を削除**。
  - `READY` 到達時に以下を実行:
    1. `g.setPreferredPhy(BluetoothDevice.PHY_LE_2M_MASK, BluetoothDevice.PHY_LE_2M_MASK, BluetoothDevice.PHY_OPTION_NO_PREFERRED)`（2M PHY で送受信時間を半減、未対応端末はコールバック無視で安全フォールバック）。
    2. `g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_LOW_POWER)`（Interval 100–125ms, Slave Latency 2 → 実効ウェイク約 300–375ms）。
  - **オンデマンド高速化 `boostPriority(reason, durationMs = 15_000L)`**:
    - `0x22 0x31`（aa15 HD 画像取得）送信時および `0x97`（ウェイクワード OPUS 音声開始）受信時に `CONNECTION_PRIORITY_HIGH` へ切替。
    - 画像終了（aa15 `0x99`）・音声終了（`0x99`/`0x49`）・または `15_000ms` タイムアウトで必ず `CONNECTION_PRIORITY_LOW_POWER` へ戻す。
  - **書き込み間隔の最適化**: `onCharacteristicWrite()`（`129` 行）の固定遅延 `300ms` を公式に近い `80ms` に短縮し、Probe や終了シーケンスの覚醒時間を削減。
  - **世代 ID `connId` の導入**: 古い GATT の `onConnectionStateChange(DISCONNECTED)` が新接続の `ready`/`ops` を壊さないよう `if (gatt !== g) return` で隔離。

#### P1-2. HFP / SCO リーク根絶
- **`media/G5AudioCapture.kt`**:
  - `record()`（`31-70` 行）と `captureVadAsync()`（`76-131` 行）の双方で、`setCommunicationDevice(sco)` 実行直前からスレッド終了までを単一 `try { ... } finally { ... }` で囲む。
  - `finally` で個別に `runCatching` しつつ `rec.stop()` → `rec.release()` → `am.clearCommunicationDevice()` → `am.mode = AudioManager.MODE_NORMAL` → `running = false` を絶対保証する。
  - `captureVadAsync()`（`109-110` 行）で `if (n < 0) { G5BleTransport.log("MIC vad read err=$n"); break }` を入れ、SCO 断時の無限ループを防止。
- **`ai/LiveVoice.kt`**:
  - `setUpSco()`（`203-219` 行）冒頭で `this.audioManager = manager` を代入してから `MODE_IN_COMMUNICATION` / `setCommunicationDevice` を呼ぶ。
  - `runSession()`（`194-195` 行）で `CancellationException` でも `finish()` を呼び、`finalized` を `AtomicBoolean` 化。
- **`ai/VoiceTurn.kt`**:
  - `onWakeStarted()`（`90-94` 行）に `WAKE_TIMEOUT_MS = 35_000L` タイマーを張り、`0x99`/`0x49` 未着でも自動で `cancel()`＋`setMicActive(false)`。

#### P1-3. BLE 再接続の指数バックオフ
- **`service/G5ConnectionService.kt:128`**:
  - 固定 `2000ms` 再接続を **`[2_000L, 5_000L, 15_000L, 30_000L, 60_000L]` の指数バックオフ**へ変更（`LinkState.READY` 到達でインデックスを 0 にリセット）。
  - `BluetoothAdapter` が OFF またはボンド解除済みなら再接続を止める。

### 優先度 P2（定量検証の仕組み）

#### P2-1. 電力実測用 adb 検証口 `op powerlog`
- **`debug/PowerLogger.kt` + `debug/G5AdbReceiver.kt`**:
  - `op powerlog --es cmd start|stop|dump` を追加（**グラスへの BLE 送信は開始/終了の `0x17` 1 回ずつのみ、計測中は完全受動**）。
  - `G5BleTransport.frames` から `0x53`（残量・充電）を受動記録し、送信/受信フレーム数（CMD 別）・再接続回数・`IspPowerGuard.isActive`・`connPriority` を集計。
  - `dump` / `stop` で `files/power-log-<ts>.csv` に保存し、logcat `G5App` に 1 行サマリを出力:
    `POWER min=30.0 batt=84->81 (-3%) rate=6.0%/h tx=0 rx=62(0x53:62) reconn=0 isp=false prio=LOW_POWER`

---

## 4. 電力・状態の定量実測手順

### 4.1 スマホ側（`dumpsys` による接続パラメータ・リーク確認）

```bash
S=<ip:port>  # find_adb.py で取得

# 1. BLE 接続パラメータ（Connection Interval / Latency / PHY）・A2DP・HFP SCO 状態確認
adb -s $S shell dumpsys bluetooth_manager | grep -E "DPVR|C2:02|ConnInt|interval|latency|PHY|mAudioState|Sco|A2dp|Gatt"

# 2. Wi-Fi P2P グループ残留 & WifiLock 確認
adb -s $S shell dumpsys wifip2p | grep -E "Group|mNetworkInfo|Peer|Client"
adb -s $S shell dumpsys wifi | grep -E "WifiLock|g5:p2p|Locks held"

# 3. WakeLock 残留確認
adb -s $S shell dumpsys power | grep -E "g5:p2p|dev.dpvr.g5"

# 4. Audio ルーティング（SCO / communicationDevice）& MediaSession 状態確認
adb -s $S shell dumpsys audio | grep -E "Communication device|mMode|BLUETOOTH_SCO|isMusicActive|dev.dpvr.g5"
adb -s $S shell dumpsys media_session | grep -A 6 "G5Input"

# 5. BatteryStats 計測（30〜60 分放置の前後）
adb -s $S shell dumpsys batterystats --reset
# ... 30〜60 分待機 ...
adb -s $S shell dumpsys batterystats dev.dpvr.g5
```

### 4.2 グラス側（電池残量推移 `%/時` の比較手順）

1. **計測開始**:
   ```bash
   adb -s $S shell am broadcast -a dev.dpvr.g5.DEBUG -p dev.dpvr.g5 --es op powerlog --es cmd start
   ```
2. **共通条件**: G5 残量 70–90%・非充電・机上静置（未装着）・スマホ画面オフで **30 分（可能なら 60 分）** 放置。
3. **3 条件の比較**:
   - **条件 A（基準）**: 公式アプリ `DPAI Glasses` を接続して画面オフ放置（グラス残量は開始/終了時に画面確認）。
   - **条件 B（改修前）**: 現行 `DPVR Link` で①ホーム表示→画面オフ放置、②ライブ開始→強制失敗/画面オフ放置。
   - **条件 C（改修後）**: 対策適用後 `DPVR Link` で①ホーム表示→画面オフ放置、②ライブ開始→タブ切替/画面オフ（10 秒後自動停止確認）→30 分放置。
4. **計測終了・回収**:
   ```bash
   adb -s $S shell am broadcast -a dev.dpvr.g5.DEBUG -p dev.dpvr.g5 --es op powerlog --es cmd stop
   adb -s $S logcat -d -s G5App:I | grep "POWER "
   ```

### 4.3 合格基準（機械判定）

| 項目 | 合格条件 |
|---|---|
| グラス待機消費率（条件 C①） | 条件 A（公式アプリ）と **同等以下（差 ≤ +1%/時）**、かつ発熱なし |
| 待機中 BLE 送信数（30 分） | **`tx = 0`**（`0x45`/`0x40` 送信 0 件） |
| BLE 接続パラメータ | `dumpsys bluetooth_manager` で `LOW_POWER` 相当（interval ≥ 100ms または latency > 0） |
| ライブ背景移行後（条件 C②） | 10 秒後に `RX cmd=0x44` 確認、`dumpsys wifip2p` グループなし、`WifiLock`/`WakeLock` 保持 0 |
| Classic BT 待機状態 | `dumpsys audio` に `BLUETOOTH_SCO` なし・`MODE_NORMAL`、`media_session` に常時 `PLAYING` なし |

---

## 5. 作業分割（DeepSeek ワーカー 2 人・半日以内）

2 名でファイル競合ゼロで並列実行できる構成（合計 5 タスク・見積 4.5 時間以内、並列 2.5 時間）。

| 担当 | タスク | 編集ファイル（競合なし） | 実装内容の要点 | 機械的な完了条件 |
|---|---|---|---|---|
| **Worker A**（~2.0h） | **T1: ISP/Wi-Fi `0x44` 確実化＋タイムアウト/無限リトライ修正** | `wifi/IspPowerGuard.kt`（新規）<br>`wifi/G5WifiClient.kt`<br>`test/.../wifi/IspPowerGuardTest.kt`（新規） | `ispActive` 永続化、`RX 0x44`/拒否応答でのみクリア、ACK 未着 2 回再送、遅延 `0x25` 即 `0x44` 返送、`connectTo` 上限 8 回、`0x25` 15 秒/全体 180 秒タイムアウト、`startDiscovery` 上限で `fail()`、`g5-wifi` `try/catch`、`rx` 解除、ロック個別解放 | `./gradlew :app:testDebugUnitTest --tests "*.wifi.*"` 全 PASS、`G5WifiClient.kt` に `unregisterReceiver` と `attempts >=` 検査あり、禁止 CMD 検査（`G5CommandsSafetyTest`）PASS |
| **Worker A** | **T2: ライブ失敗時停止・RTSP `TEARDOWN`・背景 10 秒自動停止** | `stream/LiveController.kt`<br>`media/G5RtspClient.kt`<br>`ui/live/LiveScreen.kt`<br>`test/.../stream/LiveControllerPowerTest.kt`（新規） | `failPreview()` で `rtsp` 解放＋`client.stop()`＋`G5WifiClient.stop()`、`wifiJob` 保持キャンセル、配信/録画外での背景 10 秒自動 `stopPreview()`、`G5RtspClient.stop()` のベストエフォート `TEARDOWN`、`LiveScreen` の `ON_START`/`ON_STOP` 連動 | `./gradlew :app:testDebugUnitTest --tests "*.stream.*"` 全 PASS、`LiveController.failPreview` から `G5WifiClient.stop()` 呼び出し確認、`LiveScreen` に `onPreviewVisibilityChanged` 接続 |
| **Worker B**（~2.5h） | **T3: BLE 省電力リンク＋再接続バックオフ＋通知状態表示** | `ble/G5BleTransport.kt`<br>`service/G5ConnectionService.kt` | READY で `2M PHY`＋`CONNECTION_PRIORITY_LOW_POWER`、`aa15`/`0x97` 時のみ一時 `HIGH`（15 秒/終了で復帰）、`2a19` CCCD 削除、書込遅延 80ms、世代 ID `connId` 隔離、再接続指数バックオフ（2→5→15→30→60 秒）、通知にライブ/転送表示、`onCreate` で `IspPowerGuard.attach(this)` | `./gradlew :app:testDebugUnitTest` PASS、`G5BleTransport.kt` に `CONNECTION_PRIORITY_LOW_POWER` / `PHY_LE_2M_MASK` / `connId` 実装、`2a19` 購読削除確認 |
| **Worker B** | **T4: 3 秒/1 秒ポーリング廃止＋`ON_STOP` 停止＋`0x53`/`0x48` 修正** | `core/GlassRepository.kt`<br>`ui/home/HomeScreen.kt`<br>`ui/gallery/GalleryScreen.kt`<br>`ui/settings/InputTestScreen.kt`<br>`input/InputProbe.kt`<br>`test/.../core/GlassRepositoryPowerTest.kt`（新規） | 常時 3 秒ポーリング廃止 → `ON_RESUME` 単発同期＋録画/録音中のみ 15 秒 `0x45`、`0x53` 電池反映、`0x48` 収集 500ms 化、3 画面すべて `LifecycleStartEffect` で `ON_STOP` 停止、`PROBE_SECONDS=120` | `./gradlew :app:testDebugUnitTest --tests "*.core.*" --tests "*.input.*"` 全 PASS、3 画面から `DisposableEffect(Unit)` のポーリング起動が消えていること |
| **Worker B** | **T5: Classic BT（無音ループ・SCO）修正＋`op powerlog` 追加** | `input/InputEvents.kt`<br>`media/G5AudioCapture.kt`<br>`ai/LiveVoice.kt`<br>`ai/VoiceTurn.kt`<br>`debug/PowerLogger.kt`（新規）<br>`debug/G5AdbReceiver.kt`<br>`test/.../input/InputEventsClaimTest.kt`（新規） | `InputEvents` 4 秒クールダウン＋例外時解放＋非接続時 `isActive=false`、`G5AudioCapture` `try/finally`＋`n < 0` 終了＋`MODE_NORMAL`、`LiveVoice` `audioManager` 先行代入＋キャンセル時 `finish()`、`VoiceTurn` `0x97` 35 秒タイムアウト、`op powerlog` 受動記録実装 | `./gradlew :app:testDebugUnitTest` 全 PASS、`./gradlew :app:assembleDebug` 成功、実機で §4.3 の 5 項目（特に `tx=0`・`LOW_POWER`・`0x44`・SCO なし）を検証 |

> **マージ順の注意**: Worker A が `wifi/IspPowerGuard.kt` を作成するため、Worker B の T3 で `G5ConnectionService.onCreate()` から `IspPowerGuard.attach(this)` を呼ぶ 1 行のみ統合時に結合する（または T3 側で `IspPowerGuard` の最小インタフェースに依存せず、`G5WifiClient.recoverPendingIsp(this)` 経由にする）。
