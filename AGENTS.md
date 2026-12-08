# AGENTS.md

DPVR G5 スマートグラス用の非公式 Android アプリ（Kotlin / Jetpack Compose、パッケージ `dev.dpvr.g5`）。

## 読む順
1. `docs/ARCHITECTURE.md`: 構成と接続の流れ
2. `docs/SPEC.md`: プロトコルの単一の正本（**[実機]** / **[文書]** を区別）
3. `docs/VERIFY.md`: adb 検証口と合格条件

## 構成
- `g5-sdk/`: Android ライブラリ（Apache-2.0）。グラスとのやりとりはすべてここ。入口 `G5.get(context)`
- `app/`: DPVR Link（GPL-3.0-or-later）。SDK の公開 API だけを使うサンプルアプリ

## スキル
- `.agents/skills/g5-dev`: ビルド・実機導入・検証・実機の落とし穴
- `.agents/skills/g5-protocol`: BLE コマンドを追加・変更・送信する前に必ず読む（安全区分）
- `.agents/skills/g5-sdk-app`: SDK を使って別のアプリを作る

## 守ること
- 禁止コマンド（工場出荷・OTA・設定変更）は持ち主が明示するまで送らない。正本は SDK の `G5ForbiddenCommand`（送信不可、定義のみ）。
- 撮影・録画・録音・Wi-Fi・ライブなどの操作系は、送る前に何を送るか伝える。
- 公式アプリ・ベンダー SDK・ベンダー文書・逆コンパイル結果・実機ログ（周囲の機器の MAC を含む）をコミットしない。
- 「完了」は実機で確かめてから。テストが通っただけなら「実機未確認」と書く。
- 変更後は `./gradlew :g5-sdk:testDebugUnitTest :app:testDebugUnitTest` を通す。
