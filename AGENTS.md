# AGENTS.md

DPVR G5 スマートグラス用の非公式 Android アプリ（Kotlin / Jetpack Compose、パッケージ `dev.dpvr.g5`）。

## 読む順
1. `docs/ARCHITECTURE.md`: 構成と接続の流れ
2. `docs/SPEC.md`: プロトコルの単一の正本（**[実機]** / **[文書]** を区別）
3. `docs/VERIFY.md`: adb 検証口と合格条件

## スキル
- `.agents/skills/g5-dev`: ビルド・実機導入・検証・実機の落とし穴
- `.agents/skills/g5-protocol`: BLE コマンドを追加・変更・送信する前に必ず読む（安全区分）

## 守ること
- 禁止コマンド（工場出荷・OTA・設定変更）は持ち主が明示するまで送らない。正本は `G5CommandsSafetyTest` の `forbidden`。
- 撮影・録画・録音・Wi-Fi・ライブなどの操作系は、送る前に何を送るか伝える。
- 公式アプリ・ベンダー SDK・ベンダー文書・逆コンパイル結果・実機ログ（周囲の機器の MAC を含む）をコミットしない。
- 「完了」は実機で確かめてから。テストが通っただけなら「実機未確認」と書く。
- 変更後は `./gradlew :app:testDebugUnitTest` を通す。
