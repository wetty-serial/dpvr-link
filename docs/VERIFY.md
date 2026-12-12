# G5 実機検証手順

確定した仕様は SPEC.md に移してから使う。

## 前提
- 実機確認に使った端末: Nothing Phone (4a) Pro（Android 17）。ワイヤレス adb はポートが再起動・スリープ・Wi-Fi の入り直しで変わる（`adb pair` は別ポート）。
- 端末を複数つないでいるなら adb は必ず `-s <serial>`。以下 `$S` は対象端末の serial。
- スマホを再起動するとワイヤレスデバッグは OFF に戻る。再起動後は手で ON にする。
- 画面: `input keyevent KEYCODE_WAKEUP`。USB 給電でないと `svc power stayon` は効かない。ロック中は CDM 画面などが裏に隠れる → ロックを解除する。
- G5 の破壊的コマンドは送らない。操作系（撮影など）は送る前にグラスの持ち主に予告する（SPEC.md §5 の区分）。

## ビルドと導入
```
./gradlew :app:assembleDebug
adb -s $S install -r app/build/outputs/apk/debug/app-debug.apk   # 入れ直すと常駐サービスは MY_PACKAGE_REPLACED で再起動
```
権限は初回起動のダイアログ、または `pm grant dev.dpvr.g5 android.permission.{BLUETOOTH_CONNECT,BLUETOOTH_SCAN,ACCESS_FINE_LOCATION,POST_NOTIFICATIONS}`。

## adb 検証口
`adb -s $S shell am broadcast -a dev.dpvr.g5.DEBUG -p dev.dpvr.g5 --es op <op>`、結果は `adb -s $S logcat -d -s G5App:I`。
| op | 動作 |
|---|---|
| connect | ボンド済み G5 に GATT 接続、無ければクラシック探索→createBond |
| status | 0x17 / 0x55 / 0x64 / 0x66 を送り 2a19 を read |
| query `--ei cmd 0x45` | 読取専用コマンド（0x40 0x45 0x48 0x69 0x71）を 1 つ送る。それ以外は拒否 |
| inputprobe `--ei sec 60` | 入力プローブ（設計書 §5.4）。既定 60 秒、MediaSession を有効にして KeyEvent（keyCode/action/downTime/eventTime）・STREAM_MUSIC 音量変化・aa14 全通知・0x45 を 1 秒ごとに読んだ差分・正規化 InputEvent を `PROBE ...` で出す |
| pair | クラシック探索→createBond（1 回） |
| bond | CDM 関連付け済みで未ボンドなら、ペアリングモードを 3 分待って createBond |
| disconnect | 張り直しをやめて GATT 切断（`op connect` で再開） |
| mic `--ei sec 5` | グラスのマイクを SCO で録り /sdcard/Android/data/dev.dpvr.g5/files/mic-*.wav（adb pull 可）に保存、RMS をログ（BLE コマンドは送らない） |
| files / wifistop | **操作系**。Wi-Fi Direct で一覧+全 DL（/sdcard/Android/data/dev.dpvr.g5/files/g5files/）/ 0x44 30 01 と切断。**画面オン・アプリ前面で実行** |
| photo `--ei mode 0x30\|0x31` | **操作系**。撮影 0x22。0x31 は HD 画像を aa15 で受けて files/aa15-*.jpg に保存。予告してから使う |
| shot30 | **操作系**。photo mode 0x30 の別名（2026-12-12 自動撮影検証用） |
| recloop `--ei sec N` / glassrec | **操作系**。0x23 で録画開始、N 秒後（別経路では 5 秒後）に 0x24 で停止。自動撮影の録画周期検証用 |
| reclen `--ei sec N` | 0x02 で録画長（秒）を設定。アプリ起動後も有効 |
| recmax | 0x02=3600 を設定後 0.5 秒で 0x48 を照会（録画長反映の確認用） |

ログの読み方: `READY`=通知有効化まで完了、`RX cmd=0x.. 名前 data=..`=復号済み応答、`RAW aa15 ..`=画像データ、`STATE 0/2`=切断/接続、`SERVICE start why=..`=常駐の起動理由、`PRESENCE`=CDM 存在通知、`CDM ..`=関連付け、`PROBE ..`=入力プローブの生ログ。

## 手順と合格条件
| 項目 | 手順 | 合格 | 状態 |
|---|---|---|---|
| ペアリング（自前探索） | ボンド解除 → G5 を 5 秒長押し → op pair | BOND → 12、READY | 合格 2026-12-06 |
| 読取コマンド | op status / query | RX 0x17 0x55 0x64、0x45 0x42 0x69 0x71 | 合格 2026-12-06 |
| ボタン通知 | 1 操作ずつ押して query 0x45 | SPEC.md §8 | 合格 2026-12-06 |
| CDM 関連付け | ボンド解除 → ペアリングモード → アプリ起動 → 「許可」 | `CDM created`、`dumpsys companiondevice` に dev.dpvr.g5 | 合格 2026-12-06（1 回目のボンドはモード切れで PAGE_TIMEOUT） |
| CDM 後のボンド | ペアリングモード → op bond | BOND → 12、SERVICE start why=bonded、READY | 合格 2026-12-06（ボンドは 21:48 に成立、起点は未特定。GATT READY 確認） |
| BT 再有効化 | `cmd bluetooth_manager disable; sleep 5; … enable` | 15 秒以内に STATE 2 → READY | 合格 2026-12-06（ON から 3 秒で READY。PRESENCE と ACL の両方で起動） |
| スマホ再起動 | `adb reboot` → 再接続後 logcat | SERVICE start why=BOOT_COMPLETED → READY | 合格 2026-12-07（adb reboot → ロック解除 → 08:30 にアプリ自動起動・常駐サービス foreground、手を触れずに 0x17/0x55/0x64 応答。起動直後のログはバッファから消えていた） |
| マイク実時間（SCO） | op mic → 話す | MIC start routed=DPVR G5、rms が無音（約 3）より大きい | 合格 2026-12-06（発話区間 RMS 100〜320・ピーク 3192、無音区間 2〜4。音量は低め） |
| 撮影+HD 転送 | 予告 → op photo --ei mode 0x31 | SYNC start/end、SYNC saved *.jpg が開ける | 合格 2026-12-06（368x480 JPEG 16KB、送信から保存まで約 2.3 秒） |
| Wi-Fi 取得（P2P） | 画面オン・アプリ前面 → op files | WIFI connected → GET 3015 200 → dl | 合格 2026-12-07（アプリ裏・画面オン: 10/10 件、76MB 動画を Range 206 で続きから取得、約 0.56MB/s。画面オフ・ロック中: 2026-12-07 03:02 に 5 回目の再接続で接続→一覧取得まで合格（約 1 分 50 秒。新規ファイルが無く DL 量は未確認）） |
| RTSP ライブ | op live --ei sec 30 | RTSP PLAY 200、`RTSP stat` で rendered≒au（約 76/5 秒）・inDrop=0、.h264 と timing.csv | 合格 2026-12-07 21:30（0x67→PLAY 11 秒、描画 15.2fps、入力落ち 0、到着間隔最大 210ms を 120ms 遅延で吸収。JPEG 保存は UBWC で JNI abort したため廃止、静止画は .h264 から ffmpeg） |
| グラス電源断・圏外 | 持ち主が電源 OFF→ON | STATE 0 → STATE 2 → READY | 合格 2026-12-07（電池切れ→電源 ON で ACL_CONNECTED → SERVICE start why=acl → 0.4 秒で READY） |
| op 間のタイムアウト | 入れ直し → op status / query 0x48 | 書込完了ごとに opTimeout を消すので `ERR op timeout` が出ない | 未確認（2026-12-09 修正。ワイヤレスデバッグ OFF で実機未導入） |
| アプリ終了 | 設定 > 機器 > 終了 | `SHUTDOWN start` → `WIFI powerDownCamera` → `SHUTDOWN done`、`SERVICE destroy`。ACL 再接続で `SERVICE skip … アプリ終了中`、アプリを開くと `SHUTDOWN cleared` | 未確認（2026-12-09 実装） |
| 撮影 0x22 0x30（自動撮影） | 予告 → op shot30 を 10 秒間隔 3 連発 | 毎回 0x45 byte0=01→00、0x42 +1、FILE_COUNT 増加 | 合格 2026-12-12（充電中 27〜31% で FILE_COUNT 19→22、3 連発全て成功。14% では 2 発目以降無応答 = グラス側の低電量プロテクション。3000×4000 でグラス内保存） |
| 動画 0x23/0x24（自動撮影） | 予告 → op glassrec --ei sec 5 → 停止確認 | 0x23→01+0x45 byte2=01、0x24→00+byte2=00、0x42 +1 | 合格 2026-12-12（アプリ送信の開始/停止が往復で確認。14% では 0x23 無応答） |
| 録画長 0x02 | 予告 → op reclen --ei sec 20 → 発火して自動停止 | 設定値エコー（20→`00 14`）、自動停止 0x02=20→byte2=00 | 合格 2026-12-12（設定→発火→約 22 秒で自動停止。3600 は `0E 10` で受理のみ、60 分の通し録画は未実施） |
| 循環録画（上書き） | 約 50 分（3.8GB・9.8Mbps 想定）録り続けて oldest 上書きか確認 | 容量到達後も録画が続く | 未確認（BLE から容量が読めないためアプリ側は開始時警告のみ） |
| 音量 0x70（ホームの音量・消音） | 予告 → op volume --ei target 1 --ei value 5 / 0 → op query 0x69 で読み直す | 0x69 のメディア値が送った値になる | 合格 2026-12-12（5→`01 05 09`、3→`01 03 09`、0→`01 00 09`、10→`01 0A 09`。**11〜16 は拒否**され 10 のまま。実機のメディア上限は 10。A2DP の絶対音量（Absolute Volume）が有効なので、グラスを変えるとスマホの STREAM_MUSIC 表示も同じ値に動く。`15:A3: true`、`Devices: bt_a2dp(80)`） |
| 消音の上書き | op mute --ez on true → op volume --ei target 1 --ei value 9 | `VOLUME mute enforce: media=9 -> 0` が出て 0x69 が `01 00 09` に戻る | 合格 2026-12-12（消音中はグラス側の値変更を 3 秒間隔で 0 に戻す。消音解除は `01 08 09` = 記憶値へ復帰し、上書きと競合しない） |
| 連続動画の連鎖（0x02＋0x23/0x24） | op autocap --es mode video --ei clip 15 を 75 秒 | 15 秒ごとにクリップが切り替わり 3 本以上続く | 合格 2026-12-12（`02 00 0F` → `23`、2 本目は 18 秒で終了検知→1.5 秒後に次の `23`。1 本目だけはグラス側の自動停止が届かず 45 秒タイムアウトで停止した＝初回のみの取りこぼし、要観察） |
| 自動撮影が転送で止まる件 | 自動撮影の実行中に WIFI 転送を走らせる | 自動撮影が PAUSED_TRANSFER のまま再開しない | **原因判明 2026-12-12**: AutoSync の P2P 再接続ループで `wifiTransferActive` が戻らず、`waitUntilReady()` が永久待ち。対策として AutoSync は自動撮影・録画中に起動しない／転送待ちは 45 秒で打ち切る／AutoSync の転送見届けは 15 分上限にした |
