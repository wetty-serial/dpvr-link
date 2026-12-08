# DPVR Link — unofficial Android app for DPVR G5 smart glasses

An unofficial, open-source Android companion app for the **DPVR G5** AI smart glasses.
It talks to the glasses directly over BLE / Wi-Fi Direct (no vendor SDK, no cloud account):
photo / video / audio capture, file transfer, RTSP live view, RTMP/RTSP/SRT streaming,
and optional AI voice assistant integration via a self-hosted [Hermes Agent](https://github.com/NousResearch/hermes-agent) dashboard.

- Protocol notes (reverse-engineered, verified on a real device): [docs/SPEC.md](docs/SPEC.md)
- Architecture: [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) / device test procedure: [docs/VERIFY.md](docs/VERIFY.md)
- Documentation is mostly in Japanese.

> **Disclaimer**: This project is not affiliated with, endorsed by, or sponsored by DPVR.
> "DPVR" is a trademark of its owner. Use at your own risk — sending the wrong BLE command
> can change device settings or start a firmware update. See the safety classes in docs/SPEC.md §5.

---

# DPVR Link（dev.dpvr.g5）

DPVR G5 スマートグラスと Android を BLE でつなぎ、撮影・録画・録音・Wi-Fi 転送・ライブ配信・
Hermes AI 連携を 1 つのアプリで行う。配信先 URL・ドメイン・トークンは同梱せず、すべて設定画面で入力する
（トークンとストリームキーは Android Keystore で暗号化して保存）。

## 対応機器

- DPVR G5（S 系）: 全機能（撮影・録画・録音・Wi-Fi 転送・ライブ・AI 連携）。
- その他の DPVR: 接続時に読む版・案件名・能力（0x55 / 0x64 / 0x48 / 0x45 など）から、
  実際に使える機能だけを表示する。カメラが無い機種ではライブ・ギャラリーを隠す。

## インストール

JDK 17 以上と Android SDK（compileSdk 35）が要る。端末は Android 13 以上・arm64-v8a。

```sh
export JAVA_HOME=<JDK のパス>
export ANDROID_HOME=<Android SDK のパス>
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

デバッグビルドは固定の `~/.android/debug.keystore` で署名する。既存インストールの関連付け・
Bluetooth ボンドを壊さないため、証明書を変えないこと。

## 初回ペアリング

1. グラスを **5 秒以上長押し**してペアリングモードに入れる（LE 広告は出ず、クラシック探索にだけ現れる）。
2. アプリ起動 →「設定 → 機器 → 関連付け」。OS の関連付け画面で `DPVR…` を選ぶ。ボンドまで OS が行う。
3. 関連付け後は常駐サービスが自動接続する。解除は「機器 → 解除」から Android の Bluetooth 設定を開いて行う
   （アプリからはボンドを解除できない）。

## Hermes 接続

アプリの AI 機能は Hermes ダッシュボード（**既定ポート 9119**）に接続する。

1. Hermes サーバー側で `HERMES_DASHBOARD_SESSION_TOKEN` に**固定値**を設定する
   （未設定だと起動ごとに変わり、アプリから接続できない）。
2. 外部から使う場合は Tailscale か Cloudflare Tunnel で `https://<host>:9119` を到達可能にする。
3. 独自ドメインで公開する場合は Hermes 側の `dashboard.public_url` をそのドメインに設定する
   （DNS rebinding 対策の Host ヘッダ検査を通すため）。
4. アプリの「設定 → AI」に接続先 URL とトークンを入れ、認証方式を選ぶ。
   - `セッショントークン`（既定）: `X-Hermes-Session-Token: <token>`
   - `Bearer`: `Authorization: Bearer <token>`（リバースプロキシが Authorization を使う場合）
5. 「接続テスト」で `/api/profiles` と GPT-Live 状態を確認する。成功後にプロファイル一覧から
   使用プロファイルを選ぶ。音声モードは `音声入力`（連鎖）と `ライブ`（GPT-Live）から選ぶ。

## 配信

設定 → 配信先にプロファイル（名称 / 方式 / URL / ストリームキー）を登録し、ライブ画面の `配信` で開始する。

- **Cloudflare Stream Live**: ダッシュボードで Live Input を作成し、発行された RTMPS URL
  （`rtmps://live.cloudflare.com:443/live/` 形式）とストリームキーを登録する。SRT でも可。
- **自前サーバー（MediaMTX など）**: Tailscale 内またはポート開放した `rtmp://` / `rtsp://` / `srt://` を登録する。
- **PC 版 Discord のカメラとして使う**: MediaMTX などで受信し、OBS のメディアソース → 仮想カメラ出力を経由する。
- **スマホの Discord**: ライブ画面の `全画面` にして画面共有する。Android は root 無しでは
  グラスの映像をシステムカメラとして公開できないため、カメラ入力としては使えない。

## 開発

- 単体テスト: `./gradlew :app:testDebugUnitTest`（禁止コマンドを定義していないかの検査 `G5CommandsSafetyTest` を含む）
- 実機検証: debug ビルドの adb 検証口（`am broadcast -a dev.dpvr.g5.DEBUG`）。手順と合格条件は docs/VERIFY.md
- `tools/ble_scan.py`: PC から周囲の BLE 広告を一覧する（`pip install bleak`）

### AI エージェント向けスキル

`.agents/skills/` に開発用の [Agent Skills](https://agentskills.io) を同梱している（`.claude/skills` は同じ場所へのリンク）。

| スキル | 用途 |
|---|---|
| `g5-dev` | ビルド・実機導入・adb 検証口での検証、実機の落とし穴（`scripts/g5.py`, `scripts/find_adb.py`） |
| `g5-protocol` | BLE コマンドの安全区分・フレーム・コマンド追加の手順 |

エージェントへの共通指示は [AGENTS.md](AGENTS.md)。

## ライセンス

GPL-3.0-or-later（[LICENSE](LICENSE)）。録画の手振れ補正に GPL 版の ffmpeg-kit（vid.stab）を使うため、ビルドした APK も GPL の条件で配布する。

使用ライブラリ: RootEncoder / OkHttp / Coil / stream-webrtc-android / AndroidX / Media3（Apache-2.0）、ffmpeg-kit-min-gpl（GPL-3.0）。
アプリ内の「設定 → 情報」にも一覧を表示する。
