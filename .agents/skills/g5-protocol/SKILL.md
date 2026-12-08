---
name: g5-protocol
description: DPVR G5 の BLE コマンド（AB55/AC55 フレーム、aa13/aa14/aa15）を追加・変更・解析するときの安全区分と手順。G5Commands / G5Frame / G5FileSync を触る、新しいコマンドを試す、グラスの応答や通知を読み解く、docs/SPEC.md を更新するときに使う。
---

# DPVR G5 プロトコルの扱い

正本は `docs/SPEC.md`。ここに無い値を記憶や推測で書かない。ビルドと実機検証の手順は g5-dev スキル。

## 1. 安全区分（コマンドを送る・定義する前に必ず判定）
| 区分 | CMD | 扱い |
|---|---|---|
| 読取 | 0x17 0x40 0x45 0x48 0x55 0x64 0x66 0x69 0x71 | 自由に送ってよい。adb 検証口の `op query` は `G5Commands.QUERY_SAFE` だけ通す |
| 操作 | 0x22 0x23/0x24 0x34 0x39 0x44 0x59 0x67 0x30–0x33 など | 送る前にグラスの持ち主に「何を送るか」を伝える |
| 許可済み | 0x02（録画長）0x60（再起動） | アプリの設定画面（確認ダイアログ）からだけ送る |
| 禁止 | 0x01 0x04 0x14 0x61 0x62 0x63 0x65 0x70 0x72 | 工場出荷・OTA・設定変更。持ち主が明示するまで送らない。`G5Commands` に定数も関数も置かない |

禁止リストの正本は `app/src/test/java/dev/dpvr/g5/proto/G5CommandsSafetyTest.kt` の `forbidden`。定数のリフレクションとソース走査で検査する。禁止 CMD を許可へ移すときは、持ち主の明示許可を得てから `forbidden` から外し、コメントに理由を書く。

## 2. フレーム（詳細は SPEC.md §4・§10）
- App→グラス `AB 55 | LEN(2, BE) | CMD | DATA… | CRC`、グラス→App `AC 55 | …`。LEN = DATA 長 + 2、CRC = (CMD + ΣDATA) & 0xFF。
- エンコード・デコードは `proto/G5Frame.kt` だけで行う（`encode` / `decodeAll`）。手でバイト列を組まない。
- aa15 の画像転送は `52 58 … 58 52` の別フレーム。組み立ては `proto/G5FileSync.kt`。
- 0x17 電池の応答は 0x30+数字の 2 桁（`33 33`=33%、100% は `3A 30`）。0x53 の残量は素の数値。

## 3. コマンドを追加する手順
1. SPEC.md で区分と DATA を確かめる。**[文書]** だけの行は、実機で確かめるまで仮の値として扱う。
2. `proto/G5Commands.kt` に定数と送信関数を足す（`G5Frame.encode` を使う）。`name()` にも名前を足す。
3. `app/src/test/java/dev/dpvr/g5/proto/` にエンコード結果のテストを足し、`./gradlew :app:testDebugUnitTest` を通す（安全テストも同時に回る）。
4. 実機で試すなら `app/src/debug/.../G5AdbReceiver.kt` に op を足し、`g5.py op <op>` で応答を `RX cmd=0x.. 名前 data=..` の行から読む。操作系は送る前に予告する。
5. 実機で確かめた値は SPEC.md の該当行を **[実機]** に書き換える。同じ事実を別の文書に二重に書かない。

## 4. 読み解きの注意
- 自発通知（0x34, 0x45 など）は届かない回がある。状態は 0x45 / 0x40 を問い合わせて取る。
- 0x48 の応答は項目ごとに別 CMD のフレームとして続けて届く。
- 0x45 の byte1/byte2 は文書（録画/録音）と実機（録音/録画）で逆。実機の並びを使う。
- 0x39 / 0x67 が `00` を返したら拒否（電池不足や前のセッションの残り）。
