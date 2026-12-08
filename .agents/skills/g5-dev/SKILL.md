---
name: g5-dev
description: DPVR G5 スマートグラス用 Android アプリ（dev.dpvr.g5）をビルド・実機導入し、adb 検証口で動作を確かめる手順と実機の落とし穴。ペアリング・再接続・撮影・録音・Wi-Fi 取得・RTSP ライブ・マイクを実装、デバッグ、実機検証するときに使う。
---

# DPVR G5 アプリの開発と実機検証

プロトコル（コマンド・フレーム・安全区分）を触るときは g5-protocol スキルも読む。SDK を使う別アプリを作るときは g5-sdk-app。

構成: `g5-sdk/`（Apache-2.0。接続・コマンド・状態・Wi-Fi 転送・RTSP 受信、入口は `G5.get(context)`）と `app/`（DPVR Link、GPL。SDK の公開 API だけを使う）。グラスとのやりとりは必ず SDK 側に書く。

## 最初に読む（リポジトリ内の正本）
- `docs/ARCHITECTURE.md`: パッケージ構成と接続の流れ
- `docs/VERIFY.md`: adb 検証口の op 一覧・ログの読み方・合格条件。検証したら「状態」欄を更新する
- `docs/SPEC.md`: プロトコル正本（**[実機]** / **[文書]** を区別）

## 1. 状態確認 → ビルド → 導入 → 検証
スクリプトはこのスキルの `scripts/`（標準ライブラリのみ、Linux/macOS/Windows 共通）。
```bash
S=.agents/skills/g5-dev/scripts/g5.py
export ANDROID_SERIAL=<adb の serial>   # 端末が複数あるなら必須
python3 $S build                        # ./gradlew :app:assembleDebug（JAVA_HOME=JDK 17+, ANDROID_HOME 要）
python3 $S state                        # adb 接続・ボンド数・G5 の ACL（BR/EDR, LE）
python3 $S install                      # 入れ直し + 権限付与。常駐サービスは MY_PACKAGE_REPLACED で再起動
python3 $S op status                    # 0x17 0x55 0x64 0x66 + 2a19 → G5App ログ
python3 $S op query --cmd 0x45          # 読取専用コマンドを 1 つ
python3 $S log                          # G5App ログ全体（op は実行前にログを消す）
./gradlew :g5-sdk:testDebugUnitTest :app:testDebugUnitTest   # 単体テスト（SDK の禁止 CMD 検査 G5CommandsSafetyTest を含む）
```
- `FAIL adb: no device`: ワイヤレス adb のポートが変わった。`python3 .agents/skills/g5-dev/scripts/find_adb.py <スマホの IP>` が `OK ip:port` を出したら、それを `ANDROID_SERIAL` に入れる。`NO_PORT` なら端末側でワイヤレスデバッグを OFF→ON してもらう（スマホ再起動後は必ず OFF）。
- 画面スクショのテスト: `./gradlew :app:recordRoborazziDebug -Pscreenshots`（既定の単体テストからは除外）。
- 実画像テスト `RealImageEnhanceTest` は `captures/g5files`（または `G5_SAMPLE_DIR`）にサンプルが無ければスキップする。
- debug / release とも `~/.android/debug.keystore` で署名する。証明書を変えると既存インストールの CDM 関連付け・ボンドが壊れるので変えない。

## 2. 完了の条件
- 「完了」は実機で動作を確かめてから。ビルドやテストが通っただけなら「実機未確認」と書く。
- adb で確かめられないもの（グラスのボタン操作・装着・目視）は、グラスの持ち主に 1 操作ずつ頼んで、その都度ログを読む。
- 確かめた結果は `docs/VERIFY.md` の状態欄に、新しく分かったプロトコルの事実は `docs/SPEC.md` に書く（二重に書かない）。

## 3. 実機の落とし穴
- ペアリングモード（ボタン 5 秒長押し）の G5 は **BR/EDR inquiry にだけ出る**。BLE スキャンでは見つからない。
- 接続中の G5 は BLE 広告を出さない。GATT はボンド済みデバイスへ `connectGatt(TRANSPORT_LE)`。
- **CDM の選択画面はボンド済み機器を候補に出さない**。CDM で関連付けるなら、ペア解除 → ペアリングモード → アプリ起動。
- ペアリングモードは数分で切れ、切れた後の createBond は `HCI_ERR_PAGE_TIMEOUT`。アプリは関連付け後 3 分間、探索を繰り返して待つ（op bond）。
- **スマホの BT OFF では GATT の切断コールバックが来ない**。死んだ GATT を持ち続けると再接続しない → ACTION_STATE_CHANGED で reset している。
- Wi-Fi Direct（op files / op live）は画面オン・アプリ前面が一番つながる。画面オフでは connect を何度か繰り返してやっとつながる（WifiLock+WakeLock を持つ）。電池が少ない（13% 以下）と 0x39/0x67 は `00` で拒否される。
- Wi-Fi Direct 中はスマホの他の Bluetooth イヤホンが途切れることがある（2.4GHz の取り合い）。
- RTSP（LIVE555）は DESCRIBE の Content-Base（`rtsp://192.168.49.207/00000000/`）を基準に SETUP/PLAY を送る。`xxx.mov` 宛ての PLAY は 404。10 秒ごとに OPTIONS を送らないと約 30 秒で切られる。
- グラスからの自発通知（0x34, 0x45）は届かない回がある。状態は 0x45 / 0x40 を問い合わせて取る。
- ロック中のスマホでは CDM 画面などが裏に隠れる。`svc power stayon` は USB 給電でないと効かない。
- ペア解除は一般アプリから不可（removeBond は非公開 API）。Android の設定 → 接続済みの機器 → DPVR G5 の歯車 → 削除。

## 4. 配布物の決まり
- 公式アプリ（com.dpai.app）・ベンダー SDK の AAR・ベンダー文書・その逆コンパイル結果をリポジトリに入れない。`captures/` `official/` など .gitignore 済みの場所に置く。
- 実機のログ・BT スキャン結果には周囲の機器の MAC や名前が入る。コミットしない。
