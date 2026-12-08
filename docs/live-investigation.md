# ライブ（fps・解像度・P2P 安定性）の公式アプリ調査

対象: DPAI Glasses 1.2.1（com.dpai.app）（jadx 逆コンパイルで調査。逆コンパイル結果は非同梱）。
調査日 2026-12-07。実機には何も送っていない。

## 1. 結論

- **ライブの fps・解像度を変えるパラメータは存在しない**（BLE にも HTTP にも）。30fps 化はグラス側で不可。
  アプリから触れるのは「どの Wi-Fi 方式でライブを開始するか」(0x67 の 1 バイト) だけ。
  画質系の BLE コマンド（0x35 記録スタイル等）は**写真・録画用**で、ライブを指す指定子が無い。
- 公式のライブは `cmd=3001&par=1` を投げたあと、VLC に `rtsp://192.168.49.207/xxx.mov` を渡すだけ。
  解像度・fps・ビットレートの指定は一切ない（`Media` のオプションは受信側の遅延設定のみ）。
- 映像を作っているのはグラスの ISP/エンコーダで、設定値を外から与える経路が見当たらない。
  よって `640x480 / 約15fps` は機材側の固定値と判断する（[実機] の 457 フレーム/30 秒 = 15.2fps と一致）。
- P2P は「公式でも特別なことはしていない」。今回の安定化は**公式に無い安全側の追加**（グループ掃除・後退・チャネル再初期化）。

## 2. ライブの実フロー（公式）

| 段 | クラス | 内容 |
|---|---|---|
| 1 | `DpaiLiveActivity` / `LiveActivity`（S 系） / `TLiveActivity`（T 系=AP） | 画面表示。S 系は `initView()` で `startLive(Command.Param.LIVE_TYPE_P2P)` = BLE `103(0x67)` + DATA `49(0x31)`、`WifiP2pConnector.init()` を同時に開始 |
| 2 | `ModBleResponse.OnWifiDataListener.onWifiData(ssid, password)` | 0x25 受信。password は常に `"12345678"` 固定（P2P では未使用） |
| 3 | `WifiP2pConnector.connectToDirectWifi(ssid, password, cb)` | ホットスポットが立っていれば即エラー、そうでなければ `discoverPeers` |
| 4 | `peerListListener.onPeersAvailable` | `deviceName.contains(ssid)` の端末に `WpsInfo.PBC(setup=0)` で connect |
| 5 | `WifiDirectBroadcastReceiver` | `CONNECTION_STATE_CHANGE` → `groupFormed && !isGroupOwner` で成功 → `onDirectWifiConnected()` |
| 6 | `n1b.requestData()` → `m1b.startLive()` | Retrofit GET `http://192.168.49.207/?custom=1&cmd=3001&par=1`（`t60.E`） |
| 7 | `playLive()` | LibVLC。`rtsp://192.168.49.207/xxx.mov`、`:rtsp-tcp`、`:network-caching=1000`、`:live-caching=100`、`:drop-late-frames=true`、`:skip-frames=true` |
| 8 | `disConnectWifi()` | `stopPeerDiscovery` → `cancelConnect` → `removeGroup` と BLE `0x44`（`WIFI_FILE_DOWNLOAD_FINISH`=0x30, `NOT_CLEAR`=1） |

T 系だけ AP 方式（`WifiApConnector`、`rtsp://192.168.169.1/h264`）。G5 は S 系なので P2P 側が該当。

## 3. パラメータの全量

### BLE（`SendCommandViaBle` が実際に送るもの）

- `0x67` ライブ開始: DATA `0x30`(AP) / `0x31`(P2P) の 2 値のみ（`Command.Param.LIVE_TYPE_AP/P2P`）。品質指定なし。
- ライブ関連で他に送るのは `0x44`（終了通知）だけ。
- 画質・解像度系の実装は BLE 層に**存在はする**が、ライブ用ではない:
  - `setCameraStyle()` = **0x35**（DATA 2 バイト: value1/value2）。定数は
    `CAPTURE_STYLE_1080P=0x31 / 2K=0x30 / 16_9=0x30 / 4_3=0x31` = **写真・録画の記録スタイル**。
    実装はあるが**アプリからは一度も呼ばれない**（`SET_CAPTURE_STYLE` 定数のみ残っている）。
  - `setCameraMode()` = **0x50**（`CAPTURE_MODE_CLASSIC=0x31 / STANDARD=0x30`）も未使用。
  - `setCameraDirection()` = **0x61**（`CAMERA_HORIZONTAL=0x31 / VERTICAL=0x30`）だけは設定画面で使う（撮影の縦横）。
    0x61 は自前実装では禁止 CMD 扱い（`docs/SPEC.md` §5）。
- 録画関連の `RECORD_TIME(0x02)` などもライブとは無関係。

### HTTP（`t60` の全定数 + 実使用箇所）

| cmd | 用途 | 公式の使用 |
|---|---|---|
| 3001 `&par=1` | ライブ開始（RTSP サーバ起動） | `m1b.startLive()`。`par` は 1 以外の実例なし |
| 3005 / 3006 `&str=` | 日付 / 時刻合わせ | 設定画面 |
| 3015 | ファイル一覧 XML | 一覧画面 |
| 4002 | サムネイル | `axe` |
| 4003 `&str=` | 削除 | 一覧画面 |
| 5001 `&par=1` | OTA アップロード | `DpaiOtaActivity`（公式ファーム更新用。**送らない**） |
| `app/...` | クラウド API（別ホスト `a60`） | ライブとは無関係 |

Novatek 系の `cmd=2002 / 2010 / 2015 / 3002...` に相当する文字列は、逆コンパイルした全ソースに**存在しない**。
`grep "custom=1"` のヒットは上表の 6 種類だけ。

### 画質・fps を変える手段（まとめ）

1. `cmd=3001` の `par` を変える → **根拠なし**（1 以外の値も、値の意味を書いた資料も無い）。送ると挙動不明。
2. `0x35`（setCameraStyle）を送る → **ライブ用ではない**（録画/写真の記録スタイル）。公式も未使用、ライブに効く保証なし。
   送ればグラスの撮影設定を書き換えることになるので、根拠が無い限りやらない。
3. RTSP 側で SDP を変える → サーバはグラス、クライアントは受信のみ。交渉材料なし。
4. デコーダ/表示の遅延を削る → **可能**（フレームは増えないが、体感遅延と落ちフレームは減る）。今回 `KEY_LOW_LATENCY` / `KEY_PRIORITY` を実装。

→ 独自コマンドで fps/解像度を上げる実装は**行わない**（根拠が無く、設定を書き換えるリスクだけがある）。
設定 API（`liveQuality`）も、送るべきコマンドが無いので追加しない。

## 4. P2P 安定性（公式 `WifiP2pConnector` の実装）

- `init()` で `initialize(context, mainLooper, null)` + レシーバ登録 + **180 秒の全体タイムアウト**を開始。
- `searchWifiP2p(ssid, ...)` で `discoverPeers`。接続は **`PEERS_CHANGED` のたびに**（`onPeersAvailable` から）試す。
- `connectP2p()` のガード:
  - `status == 0/1`（CONNECTED/INVITED 相当）なら `connectingTime` を 3 回まで数えて**接続を投げない**
  - 前回 connect から **500ms 未満なら捨てる**（スロットル）
  - 試行ごとに 180 秒タイムアウトを貼り直す
- connect 失敗 `onFailure(reason)` は**ログだけ**。すぐ再接続はしない（次の `PEERS_CHANGED` 待ち）。
- `CONNECTION_STATE_CHANGE` が切断で、`connectTimes >= 8` なら `onError`。`THIS_DEVICE_CHANGED` の `status==3` も切断扱い。
- **接続前にグループを消さない**。`removeGroup` / `cancelConnect` / `stopPeerDiscovery` は `disconnectP2p()`（終了時）だけ。
- 永続グループ（`setGroupPersistent`）もチャネル（周波数）指定も**一切しない**。BT のオン/オフも触らない。
- ホットスポット（テザリング）が有効だと即エラーにする（`HOTSPOT_OPEN`）が、自前実装では未実装。

→ 自前実装は公式とほぼ同じ（25 秒×最大 8 回）。公式との差は「終了時にしか消さない」「失敗時に待たない」の 2 点。

## 5. 今回の変更（この worktree）

| 対象 | 変更 | 根拠 |
|---|---|---|
| `wifi/G5WifiClient` | 接続前に `cancelConnect` + `removeGroup` してから `discoverPeers`（BUSY なら 2 秒おきに最大 5 回投げ直す） | 前セッションのグループ残りで `connect` や探索が BUSY(2) になるのを防ぐ（公式は終了時のみ実施） |
| `wifi/G5WifiClient` + `wifi/P2pRetryPolicy` | connect が `reason=0/2` で失敗したら **3 秒待って**探索し直す。3 連続失敗で `stopPeerDiscovery`+`removeGroup`+チャネル再初期化 | 即再送は `connect fail reason=0` のループを再生産しやすい。公式は 500ms スロットルだけで、待ちは無い |
| `stream/LiveController` + `stream/LiveRecoveryPolicy` | RTSP が切れても P2P を維持したまま `cmd=3001` と RTSP を最大 3 回・2 秒間隔で再試行。表示は「接続中」のまま | 実機で「30 秒で切れる」以外の切断（RST/EOF）から復帰できていなかった |
| `media/G5RtspClient` | デコーダに `KEY_LOW_LATENCY=1` と `KEY_PRIORITY=0`。受け付けない端末は素の format で作り直す | 遅延削減。fps そのものは増えない |
| `stream/LiveController` | 切断時に録画中ならファイルを閉じ、再接続後に**新しいファイル**で録画を続ける | MediaMuxer は pts の飛びに弱いため。ファイルが 2 本に分かれる（既知の妥協） |
| `wifi/G5WifiClient` | LIVE でも通信段の失敗（0x67 拒否・P2P 不成立）を `Failed` として出す | 従来は FILES だけで、ライブが「接続中」のまま固まった |

変わっていないもの: 初回試行の手順（0x67 → 0x25 → discover → WPS PBC）、25 秒タイムアウト、最大 8 回、`cmd=3001&par=1` の中身。

## 6. 残り（未検証・TODO）

- [ ] 実機で「P2P 失敗 → 3 秒後再試行」が `connect fail reason=0` の連発を実際に減らすか（要ログ取得）。
- [ ] 「後からやり直すと 1 回で通る」現象の切り分け（省電力 vs グループ残骸）。今回の `removeGroup` 先行でどちらが効くかは未確認。
- [ ] RTSP 復帰時に録画が 2 ファイルに分かれる仕様を UI/利用者にどう見せるか（`ui/` は今回の担当外）。
- [ ] fps を上げる最後の手段はファーム側の設定（`0x35` 等）だが、ライブに効く根拠が無いので保留。

## 7. 実機 HTTP 調査（2026-12-07 夜、メンテナ許可の上で 2014/2015 も送信）

- グラスの HTTP は **Novatek 系の cmd 番号と一致**。`cmd=3002`（対応一覧）: 1001-1003, 2001-2009, 2011-2025, 3001-3019, 3021-3026, 3028-3034, 3037, 3038, 4001-4005, 5001。**2010（ライブ解像度）は無い**。
- `cmd=3012` = `20250417`（ISP 版）。`cmd=3014` = 現在値（2002=7, 2005=6, 2020=50, 2022=8000 など）。`cmd=3030` = 録画サイズ一覧（FHD P30 / HD P30、どちらも 2016*1508・30fps）。`cmd=3031` は Status -21。
- **`cmd=2014&par=2000000`（ライブ bitrate）は Status 0 を返すが効かない**。配信中・次回配信・`2015 par=0→2014→2015 par=1` のどれでも約 410kbps 固定（CBR）のまま（timing.csv の AU サイズ合計で測定）。
- `cmd=2015&par=0` を送ってから 3001 だけでは映像が来ない（RTSP 読取タイムアウト）。続く P2P は 1 回失敗（P2P-DEVICE-LOST）したが、次の通常ライブで復旧した。
- adb shell の curl は、ある時点から P2P 先へ届かなくなった（http=000）。試験はアプリ経由の `op http` / `op live --es pre` で行う。
- 2026-12-07 22:52 メンテナ許可で 0x60 0x00（再起動）を送信 → 6 秒で BLE 切断・8 秒で再接続、正常。再起動後のライブも約 410kbps（**2014 は再起動後も効かない**）。
- 結論: **ライブの画質（640x480・15fps・約 410kbps）はグラス側で固定**。上げる手段は見つからない。
