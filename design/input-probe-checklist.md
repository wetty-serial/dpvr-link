# 入力テスト実験（設計 §5.4）

目的: グラスの操作のうち、どれがスマホ（DPVR Link）に届くかを確かめ、届いたものだけを操作割当の候補にする。

## 準備（lead）
1. Nothing のワイヤレスデバッグ ON → `python3 ~/.dsh/skills/dpvr-g5-dev/scripts/find_adb.py` → `G5_ADB_SERIAL=<ip:port>`
2. `python3 ~/.dsh/skills/dpvr-g5-dev/scripts/g5.py install`（最新 main）
3. `adb -s $G5_ADB_SERIAL shell am broadcast -n dev.dpvr.g5/.debug.G5AdbReceiver --es op inputprobe --ei seconds 180`（VERIFY.md の op 形式に合わせる）
4. `adb logcat -s G5App | grep PROBE` を記録

## 利用者の操作（各 5 秒あける。lead が番号を読み上げる）
| # | 操作 | 届いた入力（記入） |
|---|---|---|
| 1 | 物理ボタン 1 回 | |
| 2 | 物理ボタン 2 回 | |
| 3 | 物理ボタン 2 秒長押し（5 秒未満） | |
| 4 | タッチ 1 回 | |
| 5 | タッチ 2 回 | |
| 6 | タッチ 3 回 | |
| 7 | タッチ長押し | |
| 8 | 前後スワイプ | |
| 9 | 頷き | |
| 10 | 首振り | |
| 11 | ウェイクワード発話 | |

注意: 1・2 はグラスが撮影・録音を実行する（ファーム動作）。3 は 5 秒を超えるとペアリングモードに入るので短めに。

## 記録
結果は docs/SPEC.md §8「ボタン操作」に **[実機]** で追記し、届かなかった入力は設定の操作割当から外す。
