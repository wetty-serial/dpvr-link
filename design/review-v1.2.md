# DPVR Link (`dev.dpvr.g5`) v1.2 全体コードレビュー報告書

- **対象**: `~/dsh-projects/dpvr-g5`（`app/src/main/java/dev/dpvr/g5/**` 約 19,500 行、Manifest / ProGuard / res 含む）
- **対象環境**: Android 13–17（`minSdk = 33`, `targetSdk = 35`）、実機 Nothing Phone（Android 17, release R8 ビルド）
- **参照正本**: `docs/SPEC.md`、`docs/ARCHITECTURE.md`
- **重大度集計**: **P0 = 33 件**（クラッシュ / データ破損 / 深刻なリーク・デッドロック・セキュリティ）、**P1 = 44 件**（機能不全 / 仕様逸脱 / 並行性・ANR）、**P2 = 25 件**（品質 / M3 規範 / 日本語ラベル）

---

## 1. 実機クラッシュ 2 件の確定原因と再発防止策

### 1.1 実機クラッシュ #1: AGSL 予約語クラッシュ（全シェーダ監査結果＋再発防止）

- **全シェーダ精査結果**:
  - `edit/LiveLowLightShader.kt`: `flat` → `gray` 修正済み。予約語衝突は残存なし。ただし **`RuntimeShader(AGSL)` に `try/catch` がなく**（`LiveScreen.kt:696-698`）、`liveLowLight = true` が DataStore に永続化されるため失敗時にライブ画面クラッシュループとなる（**P0-04**）。また `pow(max(float3(src.rgb), float3(0.0)), float3(0.68))` は黒画素 `0.0` で一部モバイル GPU（`exp2(y*log2(x))` 実装）の未定義動作（NaN）を招く。
  - `edit/PhotoShader.kt`（`DENOISE_SHADER` / `TONE_SHARPEN_SHADER`）: 全識別子を 1 行ずつ精査し、`flat / smooth / filter / sample / input / output / active / common / patch` 等の GLSL/SkSL/AGSL 予約語衝突・uniform 名不一致・暗黙型変換エラーは **残存なし**。ただし AGSL の `coord` は正規化 UV ではなくピクセル座標なのに `texelSize = (1/w, 1/h)` を渡しているため **ノイズ除去・シャープが GPU 上で完全に無効**（**P1-24**）、かつ `applyFilter` が `filterGain` に `strength` を掛けておらず CPU 実装と乖離している（**P1-25**）。
  - `stream/RotatingTranscoder.kt`（GLSL ES 2.0 `VERTEX_SHADER` / `FRAGMENT_SHADER`）: 予約語・型不一致なし。ただし `RotationMath.matrix()` が OpenGL ES NDC（+Y 上向き）に対して逆向きで 90°/270° 回転が 180° 上下反転する（**P1-14**）。
- **再発防止策（Task 4 で実装）**:
  1. **JVM 静的検査テスト (`AgslShaderStaticTest.kt`) の常設**: `app/src/main/java` から `RuntimeShader` / `AGSL` / `*_SHADER` 定数を自動収集し、以下を機械検証する:
     - GLSL ES 3.00 / SkSL / AGSL 全予約語一覧（`flat`, `smooth`, `noperspective`, `centroid`, `patch`, `sample`, `filter`, `input`, `output`, `active`, `common`, `partition`, `asm`, `class`, `union`, `enum`, `typedef`, `template`, `this`, `goto`, `inline`, `noinline`, `volatile`, `public`, `static`, `extern`, `external`, `interface`, `long`, `short`, `double`, `fixed`, `unsigned`, `superp`, `hvec2/3/4`, `fvec2/3/4`, `half*`/`float*` 予約型等）が識別子（変数名・関数名・引数名・uniform 名）に使われていないこと。
     - `pow(` の第 1 引数が `0.0` を取り得ないガード（例 `1e-5`）を持つこと。
     - `uniform` 宣言名と Kotlin 側の `setFloatUniform`/`setIntUniform`/`createRuntimeShaderEffect` 文字列リテラルが 1 対 1 で一致すること。
  2. **実行時フェイルセーフ**: 全 `RuntimeShader(...)` 生成を `runCatching` で囲み、失敗時は `null`（エフェクト無効化）へフォールバック＋`G5BleTransport.log` に詳細記録。`LiveLowLightShader` は生成失敗時にクラッシュループを防ぐため自動で効果オフ扱いにする。
  3. **可能なら機器テスト（`androidTest`）に全シェーダの `RuntimeShader(src)` スモークテストを 1 本追加**し、実機 GPU ドライバ差分をリリース前ゲートで検出する。

### 1.2 実機クラッシュ #2: `NetworkOnMainThreadException`（全ネットワーク I/O 監査結果）

- **直接原因（確定）**:
  - `ai/HermesClient.kt:131-133` および `ai/HermesWsClient.kt:134-138` ともに、OkHttp の `httpClient.newCall(request).execute()` だけを `withContext(Dispatchers.IO)` で囲み、**直後の `response.use { reply -> reply.body?.string() }` を `withContext(Dispatchers.IO)` の外（呼び出し元の `Dispatchers.Main` / `AndroidUiDispatcher` 上）で実行している**（**P0-01**）。
  - OkHttp の `execute()` はレスポンスヘッダ受信までしか行わないため、`reply.body?.string()` が `SocketInputStream.read()` をメインスレッド上で実行し、`AiSettingsScreen` の「接続テスト」だけでなく `HistorySheet`（履歴取得）・`ConversationStore`（`AiRuntime.scope` が `Dispatchers.Main.immediate` のため `mintTicket()`）の **全 Hermes REST / WS 接続で 100% `NetworkOnMainThreadException` が発生する**。
- **その他ネットワーク・ブロッキング I/O 監査**:
  - `G5WifiClient.kt` / `G5RtspClient.kt` は独自ワーカースレッド上で実行されるが、`LiveController.recoverRtsp()`（`Dispatchers.Default` 上でブロッキング HTTP + `Thread.join`、**P2-12**）や、`G5ConnectionService`（BLE Binder スレッドで `writeBytes`）、`GalleryScreen`（Main スレッドで `file.delete()`）、`LiveController`（Main スレッドで `RotatingTranscoder.stop()` 2 秒 join / `MediaMuxer.stop()` / `GlassAudioMonitor.release()`）にブロッキング I/O が残存している。

---

## 2. 指摘一覧

### P0（クラッシュ / データ破損 / 深刻なリーク・デッドロック・セキュリティ）— 33 件

#### AI・ネットワーク

- **[P0-01] `HermesClient` / `HermesWsClient` のレスポンス本文読込が Main スレッドで実行され `NetworkOnMainThreadException`（実機クラッシュ #2）**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/ai/HermesClient.kt:131-144`、`app/src/main/java/dev/dpvr/g5/ai/HermesWsClient.kt:134-159`
  - **何が起きるか**: `withContext(Dispatchers.IO)` が `execute()` だけを包んでおり、`response.use { reply.body?.string() }` が呼び出し元の `AndroidUiDispatcher` / `Dispatchers.Main.immediate` 上で実行される。接続テスト・履歴取得・WS チケット発行（会話開始）のいずれでも `SocketInputStream.read` が Main スレッドで走り即クラッシュする。
  - **直し方**: `httpClient.newCall(request).execute().use { reply -> ... }` 全体を `withContext(Dispatchers.IO)` の中に入れ、ボディ読込とクローズを IO ディスパッチャ上で完結させる。`transcribe()` の Base64 エンコード（最大 25MB）や `speak()` の Base64 デコードも `Dispatchers.Default` / `IO` へ逃がす。

- **[P0-02] トークンに非 ASCII・改行文字が含まれると OkHttp `header()` が未捕捉 `IllegalArgumentException` でクラッシュ**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/ai/HermesClient.kt:124-129`、`app/src/main/java/dev/dpvr/g5/ai/HermesWsClient.kt:123-132`、`app/src/main/java/dev/dpvr/g5/ui/settings/AiSettingsScreen.kt:126,134-156`
  - **何が起きるか**: `Request.Builder.header(...)` は値に制御文字や非 ASCII 文字が含まれると `IllegalArgumentException` を投げるが `try/catch` の外にある。全角文字や改行を誤ペーストして接続テストや会話送信を行うとクラッシュする。また `AiSettingsScreen` の `runTest` に `try/finally` がないためキャンセル・例外時に `testing = false` へ戻らずボタンが永久無効化する（`token.trim()` も抜けている）。
  - **直し方**: `Request.Builder` 構築（`.authorize()` 含む）全体を `try/catch (IllegalArgumentException)` に入れ `HermesErrorKind.PROTOCOL` として返す。`AiSettingsScreen` は `token.trim()` を使い `try { ... } finally { testing = false }` にする。

- **[P0-03] `LiveVoice` の `close()` / `runSession()` / `finish()` 競合による WebRTC ネイティブ二重解放・use-after-dispose（SIGABRT/SIGSEGV）**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/ai/LiveVoice.kt:120,124-132,143-199,281-318,429-458`
  - **何が起きるか**:
    1. `close()` が進行中の `job`（`runSession()`）をキャンセルせず `finish()` を呼ぶため、SCO 待機・ICE 収集・HTTP 応答待ちの間に閉じると `finish()` で破棄後に `runSession()` が再開して解放済み `PeerConnection`/`Factory` にアクセス（または破棄後に新規生成してネイティブリーク＋SCO 固定）。
    2. `runSession()` が `CancellationException` を捕捉しても `finish()` を呼ばず再スローするため `adm`/`factory`/`peer`/`audioManager(MODE_IN_COMMUNICATION)`/`onMicActive(true)` がリークする。
    3. `finish()` の `if (finalized) return; finalized = true` が非アトミック（`AtomicBoolean` でない）ため、`close()`・`onIceConnectionChange`・`disposeRuntime()` が同時到達すると WebRTC の `dispose()` が二重実行され JNI クラッシュする。
    4. `audioManager = setUpSco()` が完了後にしか代入されないため、SCO 待機中のキャンセルで `MODE_IN_COMMUNICATION` が元に戻らない。
  - **直し方**: `finalized` を `AtomicBoolean` にして `compareAndSet(false, true)` で 1 回実行を保証する。`close()` で `job?.cancel()` と進行中の `delegationJob?.cancel()` を行い、`runSession()` の `CancellationException` でも `finish()` を呼ぶ。`setUpSco()` 冒頭で `audioManager` を代入し、WebRTC 初期化/解放は単一スレッド（`Dispatchers.IO.limitedParallelism(1)` 等）に閉じ込める。

#### AGSL・写真/動画編集・手ブレ補正

- **[P0-04] `LiveLowLightShader` の `RuntimeShader` 例外未捕捉（永続クラッシュループ）と `pow(0.0, 0.68)` 未定義動作**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/edit/LiveLowLightShader.kt:24,30,35`、`app/src/main/java/dev/dpvr/g5/ui/live/LiveScreen.kt:696-698`
  - **何が起きるか**: `LiveLowLightShader.createRenderEffect()` と呼び出し元 `LiveScreen.kt:697` に `try/catch` がなく、`RuntimeShader(AGSL)` が失敗すると即クラッシュする。しかも `liveLowLight = true` が DataStore に保存済みのため、以後ライブ画面を開くたびにクラッシュループとなる。また 24 行 `pow(max(float3(src.rgb), float3(0.0)), float3(0.68))` は黒画素 `0.0` でモバイル GPU の `exp2(y*log2(x))` 実装が NaN を生み得る。
  - **直し方**: 24 行の下限を `float3(1e-5)` にする。`LiveLowLightShader.createRenderEffectOrNull(): RenderEffect?`（`runCatching { ... }.onFailure { G5BleTransport.log(...) }.getOrNull()`）を用意し、`LiveScreen.kt:696-698` は `runCatching` 経由で `null` フォールバックする。

- **[P0-05] Media3 `Contrast` の値域誤り（`[-1, 1]` に `[0, 2]` を渡して 100% クラッシュ）**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/edit/VideoExportWorker.kt:220,227,238,245`
  - **何が起きるか**: `media3-effect-1.9.2` の `Contrast(float)` は `[-1f, 1f]`（`0f` が無変化）を強制する（実バイトコード確認済）。実装は `var contrast = 1f + request.contrast * 0.6f` で `VIVID`/`CINEMA` 時に `*= 1.10f` / `1.05f` し `Contrast(contrast.coerceIn(0f, 2f))` を渡しているため、**コントラストをプラスにした場合と `VIVID`/`CINEMA` 選択時は 100% `IllegalArgumentException` で書出が落ちる**。マイナス指定時も `+0.7f` 等になり逆効果になる。
  - **直し方**: `var contrast = request.contrast * 0.6f` とし、`VIVID` で `+= 0.10f`、`CINEMA` で `+= 0.05f`、`if (contrast != 0f) out += Contrast(contrast.coerceIn(-1f, 1f))` に修正する。

- **[P0-06] EXIF Orientation 未適用のまま `ORIENTATION_NORMAL` で上書き保存（回転写真の恒久破損）**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/edit/PhotoExporter.kt:196-223,255`
  - **何が起きるか**: `decode()` が `BitmapFactory.decodeFile()` のみで EXIF Orientation（6/8/3 等）を適用しないため回転付き写真が横倒しで編集され、さらに `copyExif()`（255 行）が無条件に `TAG_ORIENTATION = ORIENTATION_NORMAL` を書くため、保存した JPEG が恒久的に横向き/逆さまに破損する。
  - **直し方**: `decode()` で `ExifInterface(source.absolutePath).getAttributeInt(TAG_ORIENTATION, ORIENTATION_NORMAL)` を読み取り、2〜8 の場合は回転・反転 `Matrix` を適用した Bitmap を生成して元を `recycle()` する。

- **[P0-07] フル解像度写真書出時の高確率 OOM（CPU フォールバック時 432〜603MB 確保）**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/edit/PhotoExporter.kt:63-93,136-141`、`app/src/main/java/dev/dpvr/g5/edit/CpuPhotoProcessor.kt:53-55,85-87,269,303`
  - **何が起きるか**: `export()` は `transform()` 完了後も `decoded`（3000×4000 で 48MB）を `finally` まで解放せず、無変換時も全画素コピーを作る。GPU 失敗で `CpuPhotoProcessor` に入ると `decoded` + `transformed` + `IntArray` + `FloatArray×6` が同時生存し 3000×4000 で約 432MB、4096×4096 で約 603MB 消費して OOM する。
  - **直し方**: 幾何無変換時は `decoded` を再利用し、変換時は `transform()` 直後に `decoded.recycle()` する。`CpuPhotoProcessor` は水平ストリップ（例: 256 行＋上下 2px オーバーラップ）分割処理に変更する。

- **[P0-08] `HardwareRenderer` / `ImageReader` の破棄順序誤りと `RenderNode` 解放漏れ**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/edit/PhotoExporter.kt:157-190`
  - **何が起きるか**: `finally`（188–189 行）で `reader?.close()` を `renderer?.destroy()` より先に呼び、かつ `renderer.setSurface(null)` と `node.discardDisplayList()` が欠落。RenderThread が使用中の Surface の BufferQueue を先に閉じるためネイティブクラッシュや `syncAndDraw()` 失敗を誘発する。
  - **直し方**: `wrapped?.recycle()` → `buffer?.close()` → `image?.close()` → `renderer?.setSurface(null)` → `renderer?.destroy()` → `node?.discardDisplayList()` → `reader?.close()` の順に修正し、`syncAndDraw()` の戻り値検査と失敗ログを追加する。

- **[P0-09] `VideoMotionEstimator` の非単調 PTS で手ブレ補正 Pass 2 がクラッシュ**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/edit/stabilize/VideoMotionEstimator.kt:139-140,258-259`、`app/src/main/java/dev/dpvr/g5/edit/stabilize/StabilizeMatrixTransformation.kt:47-49`
  - **何が起きるか**: B フレームや不整 MP4 で PTS が 1 回でも逆行すると、258 行が無検査で `pts += key` し、Pass 2 の `StabilizeNdcMatrix.init`（48 行）の `require(pts[i] >= pts[i - 1])` が GL スレッドで `IllegalArgumentException` を投げる。139–140 行の `getInteger(KEY_WIDTH/HEIGHT)` もキー欠落時 NPE になる。
  - **直し方**: `val monoKey = if (pts.isEmpty()) key else maxOf(key, pts.last())`（または逆行フレームスキップ）で単調非減少を保証する。`KEY_WIDTH/HEIGHT` は `intOr` 経由にし `<= 0` は早期終了する。

- **[P0-10] `durationMs == 0L` 時に `ClippingConfiguration.setEndPositionMs(0L)` で 0ms 出力またはクラッシュ**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/edit/VideoExportWorker.kt:106-108,180-185`、`app/src/main/java/dev/dpvr/g5/edit/VideoEditRequest.kt:61-62`
  - **何が起きるか**: メタデータ取得で尺が取れず `durationMs == 0L` の場合、`trimRangeMs(0L)` が `(startMs, 0L)` を返し `.setEndPositionMs(0L)` を指定する。`startMs == 0` なら 0ms の空動画、`startMs > 0` なら `ClippingConfiguration.build()` が `IllegalArgumentException` でクラッシュする。
  - **直し方**: 実際にトリムが有効な場合のみ `ClippingConfiguration` を設定し、`endMs` は `endMs > 0L && (durationMs <= 0L || endMs < durationMs)` のときだけ `.setEndPositionMs(endMs)` を呼ぶ（未指定なら `C.TIME_END_OF_SOURCE`）。

- **[P0-11] 動画書出キャンセル時の `temp.delete()` と `Transformer.cancel()`/`start()` 競合**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/edit/VideoExportWorker.kt:154-158,309-329`
  - **何が起きるか**: `invokeOnCancellation` が `handler.post { transformer?.cancel(); finish() }` を非同期投入して即戻るため、155 行の `temp.delete()` が `Transformer` 停止前（あるいは `start()` 前）に走り、後から `.tmp_*.mp4` が再作成されて永久残留する。
  - **直し方**: 309 行先頭に `if (!cont.isActive) { finish(); return@post }` を追加し、キャンセル時の `temp.delete()` は `Transformer.cancel()` 完了後（または `CountDownLatch` で停止を待った後）に実行する。

#### ライブ配信・RTSP・音声

- **[P0-12] 回転配信で `deferVideo = true` が完全に無視され、未回転 SPS/PPS で即時接続される**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/stream/LiveStreamer.kt:60,105,110-116`、`app/src/main/java/dev/dpvr/g5/stream/LiveController.kt:299-305`
  - **何が起きるか**: `LiveController.kt:300` が回転配信時（`deferVideo = true`）にも非 null の `client.sps, client.pps` を渡し、`LiveStreamer.start()` は `val hasVideo = sps != null && pps != null` だけで 105・110 行を分岐している。結果、未回転（640×480）の SPS/PPS で即接続してしまい、後から回転後（480×640）フレームが流れて配信映像が破綻する。
  - **直し方**: `LiveStreamer.start()` で `val immediate = !deferVideo && sps != null && pps != null` を使い、`LiveController.kt:300` も `rotate == true` なら `sps = null, pps = null` を渡す。

- **[P0-13] `csd-0` に SPS+PPS を連結出力する HW エンコーダで回転配信が必ず失敗する**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/stream/RotatingTranscoder.kt:341-349`
  - **何が起きるか**: `emitVideoInfo()` が `csd-0` と `csd-1` の両方が非 null であることを要求し、片方 null で `IllegalStateException("encoder csd missing")` を投げる。Qualcomm (`c2.qti.avc.encoder`) 等のハードウェア AVC エンコーダは `csd-0` に SPS+PPS を連結して `csd-1 = null` とするため回転配信が一切動かない。
  - **直し方**: `csd-1 == null` のときは `csd-0` を Annex-B スタートコード（`00 00 00 01` / `00 00 01`）で分割し、NAL type 7（SPS）と NAL type 8（PPS）を抽出する（`BUFFER_FLAG_CODEC_CONFIG` 出力からの抽出フォールバックも併設）。

- **[P0-14] `RotatingTranscoder` の `Surface`/デコーダリーク、終了順競合（use-after-release）、デコーダデッドロック・無言死**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/stream/RotatingTranscoder.kt:135,161-162,231-267,301-308,443-481`
  - **何が起きるか**:
    1. `createEncoder()` が生成した入力 `Surface` がローカル変数のみで `release()` でも `catch` でも解放されず毎回リーク。`createDecoder()` の `configure()` 失敗時も `MediaCodec` がリーク。
    2. `finally` で `decoderThread.join(500)` の**後**に `release()`（`updateTexImage()` + `decoder.stop()/release()`）を呼んでおり、デコーダが `releaseOutputBuffer` で詰まっているとタイムアウト後に別スレッドから同時 `release()` してネイティブクラッシュ。
    3. `runDecoder()`（249–252 行）で入力バッファ満杯時に `drainDecoder()` を呼ばず `continue` するため出力詰まりと相互デッドロック。260 行 `input.put(au.data)` の容量未確認で `BufferOverflowException`、264 行で全例外を握り潰すため映像が永久フリーズする。
  - **直し方**: `encoderSurface` をフィールド保持して `eglDestroySurface` 直後に解放し、各 `catch` でも `Surface`/`MediaCodec` を解放。`finally` は `running = false` → `updateTexImage()` → `decoderThread.join()` → `decoder.stop()/release()` の順にする。`dequeueInputBuffer < 0` / `poll == null` でも `drainDecoder()` を呼び、`au.data.size > input.capacity()` は破棄し、`running == true` 時のデコーダ例外は `onFailure` へ伝播する。

- **[P0-15] `G5RtspClient` FU-A デパケットの `ArrayIndexOutOfBoundsException` とパケロス時 NAL 破損**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/media/G5RtspClient.kt:272-273,293,312-320`
  - **何が起きるか**: 293 行が `len <= off` しか弾かず、ペイロード 1 バイト（`len == off + 1`）で `pkt[off + 1]` / `len - off - 2` が `ArrayIndexOutOfBoundsException`。また `S=1` 欠損後の `E=1` で空配列を `feed()` し 273 行 `nal[0]` でクラッシュ、さらに `E=1` 後に `fu.reset()` せず後続断片が結合破損する。
  - **直し方**: FU-A 分岐先頭で `if (off + 2 > len) continue` を確認し `var fuActive = false` を導入。`S=1` で `fu.reset(); fuActive = true`、継続は `if (!fuActive) continue`、`E=1` で `if (fuActive && fu.size() > 0) feed(...); fu.reset(); fuActive = false` とする。

- **[P0-16] `G5RtspClient.decode()` / `GlassAudioMonitor.feed()` の未捕捉 `MediaCodec` 例外で RTSP セッション全体が終了**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/media/G5RtspClient.kt:260,425-431`、`app/src/main/java/dev/dpvr/g5/media/GlassAudioMonitor.kt:25-35`
  - **何が起きるか**: 画面回転や全画面切替直後の Surface 破棄による `CodecException`/`IllegalStateException`、あるいは `data.size > inputBuffer.capacity()` の `BufferOverflowException`（427 行の `getInputBuffer == null` 時の `queueInputBuffer` 含む）が未捕捉で RTSP 受信ループごと落ち、動作中の配信・録画まで停止する。
  - **直し方**: `decode()` と `GlassAudioMonitor.feed()` を `try/catch (Exception)` で包み、バッファ容量超過チェックと `null` チェックを入れ、例外時はデコーダのみ再構築（`releaseCodec()` / `release()`）して RTSP 受信を継続する。

- **[P0-17] `G5AudioCapture` の例外時 SCO/AudioRecord リーク＋`running` 永久固定、`rec.read() < 0` 時 CPU 100% 無限ループ**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/media/G5AudioCapture.kt:31-70,79-92,108-114,123-129`
  - **何が起きるか**:
    1. `record()` に `try/finally` が無く `rec.state == STATE_INITIALIZED` 検査も無いため、例外発生時に `rec`/`raf`/`clearCommunicationDevice()` が漏れ、`running = true` 固定で以後の録音が永久に `"MIC busy"` 拒否される。
    2. `captureVadAsync()` の 109–110 行 `if (n <= 0) continue` は、BT SCO 切断等で `ERROR_DEAD_OBJECT(-6)` 等の負エラーが続くと `vad.feed()` が呼ばれず `maxMs` も効かない **CPU 100% 無限ループ** になる。80–92 行が `try/finally` 外のため例外で `onResult(null)` 未呼出→永久ハング、126 行 `clearCommunicationDevice()` の例外で `running = false` と `onResult` が飛ぶ。
  - **直し方**: 両メソッドともスレッド先頭から `try/finally` で囲み、`n < 0` は即 `break`、`finally` の各解放を個別に `runCatching` で包んで `running = false` と `onResult(wav)` を絶対保証する。

- **[P0-18] `LiveController.startPreview()` ごとに `G5WifiClient.transfer` 購読コルーチンが永久リーク**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/stream/LiveController.kt:127-134`
  - **何が起きるか**: 起動した `scope.launch { G5WifiClient.transfer.drop(1).collect { ... } }` の `Job` を保持・キャンセルしていないため、プレビュー開始のたびにコルーチンと旧 `G5RtspClient` がプロセス終了までリークし続ける。
  - **直し方**: `private var wifiJob: Job? = null` に保存し、`stopPreview()` および次回 `startPreview()` 前に必ず `cancel()` する。

- **[P0-19] 初期化途中例外でのネイティブリソース（`MediaPlayer`/`MediaCodec`/`AudioTrack`/`MediaMuxer`）解放漏れ**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/media/AudioPlayback.kt:27-57`、`app/src/main/java/dev/dpvr/g5/media/GlassAudioMonitor.kt:52-83`、`app/src/main/java/dev/dpvr/g5/stream/LiveRecorder.kt:71-97`、`app/src/main/java/dev/dpvr/g5/media/OpusDecoder.kt:28-43`
  - **何が起きるか**: いずれもローカル変数で生成後に `configure()`/`prepare()`/`start()`/`addTrack()`/`play()` が完了してからフィールドへ代入しているため、途中で例外が発生すると `catch` 内で `release()` が呼ばれずネイティブリソースがリークする。
  - **直し方**: `try` 外に `var created: X? = null` を置き生成直後に代入、`catch` で `runCatching { created?.release() }` を必ず呼ぶ。

- **[P0-20] `OpusDecoder` の `csd-1` が Android `MediaCodec` 仕様違反（`OpusTags` を渡している）＋ 48kHz 出力を 16kHz WAV 扱い**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/media/OpusDecoder.kt:29-32,55-60,83,104,124`、`app/src/main/java/dev/dpvr/g5/media/OpusHead.kt:31-39`
  - **何が起きるか**: Android の `audio/opus` デコーダは `csd-1` に 8 バイト native-order `Long` の pre-skip（ns）、`csd-2` に 8 バイトの seek pre-roll（ns）を要求する。23 バイトの `"OpusTags..."` を渡すと構成失敗または巨大 pre-skip 誤認で PCM が全破棄される。また Android Opus デコーダは 48kHz PCM を出力するのに `INFO_OUTPUT_FORMAT_CHANGED` を無視して 16kHz WAV ヘッダを書くため 1/3 速の破損音声になる。`feed()` の `buffer.put(packet)` も容量未検証・未保護。
  - **直し方**: `csd-1` / `csd-2` を 8 バイト native-order ns 値に修正し、`INFO_OUTPUT_FORMAT_CHANGED` から実出力 `KEY_SAMPLE_RATE` / `KEY_CHANNEL_COUNT` を取得して WAV 出力（または 16kHz リサンプル）へ反映する。`feed()` 全体を `try/catch`＋容量検証する。

#### BLE・Service・Core・Input・Debug

- **[P0-21] Release APK で `G5AdbReceiver` が `exported="true"` 無認証公開（バックドア）＋不正 Intent で即クラッシュ**
  - **ファイル**: `app/src/main/AndroidManifest.xml:57-59`、`app/src/main/java/dev/dpvr/g5/debug/G5AdbReceiver.kt:11-52`、`app/src/main/java/dev/dpvr/g5/service/G5ConnectionService.kt:117,119`
  - **何が起きるか**: `G5AdbReceiver` が `main` マニフェストに `exported="true"` で残っており、`release/mapping.txt` にも含まれる。同一端末の無権限アプリが `dev.dpvr.g5.DEBUG` を送るだけで無断録音・撮影・ライブ録画・全メディア取得が可能。さらに `mode` に `0x30/0x31` 以外を送ると `G5Commands.photo()` が `IllegalArgumentException` で Main スレッドクラッシュ、`sec = Int.MAX_VALUE` で `(sec + 1) * 1000L` がオーバーフローする。
  - **直し方**: `G5AdbReceiver.kt` と `<receiver>` 宣言を `app/src/debug/` ソースセットへ移動し release から完全除外する。`action` 検証、`mode` 事前検査、`sec.coerceIn(1, 300)` かつ `Long` 演算、`i?.getIntExtra("sec", 5) ?: 5` を適用する。

- **[P0-22] `BLUETOOTH_CONNECT` / `BLUETOOTH_SCAN` 未チェックによる初回起動・権限剥奪時の即 `SecurityException` クラッシュ**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/ble/G5Pairing.kt:16,25-26,33,59,88,100-110`、`app/src/main/java/dev/dpvr/g5/ble/G5BleTransport.kt:26,62-113`、`app/src/main/java/dev/dpvr/g5/service/G5BootReceiver.kt:13,20`、`app/src/main/java/dev/dpvr/g5/ui/home/HomeScreen.kt:185,200,211`、`app/src/main/java/dev/dpvr/g5/ui/MainActivity.kt:46-47`、`app/src/main/java/dev/dpvr/g5/ui/settings/SettingsScreen.kt:148`、`app/src/main/java/dev/dpvr/g5/ui/settings/DeviceSettingsScreen.kt:54,59`
  - **何が起きるか**: `minSdk = 33` で起動時一括権限要求を廃止しているのに、初回描画の `HomeScreen.kt:200` が無条件で `G5Pairing.bonded(context)`（`bondedDevices`）を呼ぶため即 `SecurityException` クラッシュする。`MainActivity.kt:46`、`SettingsScreen`、`DeviceSettingsScreen`、`G5BootReceiver.kt:20`（他 BT 機器接続時）も同様に権限未付与/剥奪で落ちる。
  - **直し方**: `G5Pairing`・`G5BleTransport`・`G5BootReceiver` の全入口で `checkSelfPermission(BLUETOOTH_CONNECT / BLUETOOTH_SCAN) == PERMISSION_GRANTED` を確認し、未付与時は `null` / 早期リターンにする。`MainActivity.kt:46-47` も権限チェックを先に行う。

- **[P0-23] Android 14/15/17 FGS type 要件違反＆`startForeground` 失敗時の 5 秒後強制クラッシュ**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/service/G5ConnectionService.kt:112-120,141-157,159-168`、`app/src/main/java/dev/dpvr/g5/service/G5BootReceiver.kt:16-21`、`app/src/main/java/dev/dpvr/g5/service/G5PresenceService.kt:10-13`
  - **何が起きるか**: `G5BootReceiver` が権限・CDM 関連付けを確認せず `startForegroundService()` を呼ぶ。Android 14+（targetSdk 35）では `BLUETOOTH_CONNECT` 未付与で `FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE` が `SecurityException`、バックグラウンドからの `MICROPHONE` 昇格や `RECORD_AUDIO` 未付与も拒否される。`startForegroundWithTypes()` のフォールバックまで失敗しても `stopSelf()` せず `START_STICKY` を返すため、5 秒後に OS が `ForegroundServiceDidNotStartInTimeException` で強制クラッシュさせる。
  - **直し方**: `G5BootReceiver` / `G5PresenceService` / `G5ConnectionService.start` で `BLUETOOTH_CONNECT` と関連付け/ボンドを事前確認する。`startForegroundWithTypes()` がフォールバックも含め失敗したら必ず `stopSelf()` し `START_NOT_STICKY` で抜ける。`MICROPHONE` 付与前に `RECORD_AUDIO` を確認し、失敗時は `aiMicActive`/`recordMicActive` を `false` に戻す。

- **[P0-24] `G5FileSync` の境界チェック欠如によるクラッシュ（`IllegalArgumentException` / `ArrayIndexOutOfBoundsException` / `NegativeArraySizeException` / OOM）**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/proto/G5FileSync.kt:25-28,37-46`
  - **何が起きるか**: BLE Binder スレッドで呼ばれる `feed()` において、破損 `len <= 2` で `copyOfRange(start + 5, end - 1)` が `IllegalArgumentException`、破損 `total < 0` で `NegativeArraySizeException`、巨大 `total` で OOM、`0x98` で `body.size < 4` / `addr < 0` / `addr + n` 32bit オーバーフローにより `System.arraycopy` が `ArrayIndexOutOfBoundsException` を投げる。
  - **直し方**: `end - 1 >= start + 5` と CHK を検証、`total in 1..4_000_000` の上限を設け、`0x98` で `body.size >= 4 && addr >= 0 && n > 0 && addr.toLong() + n.toLong() <= file.size.toLong()` を確認する。

- **[P0-25] `G5BleTransport` の GATT 戻り値無視による永久デッドロック＆古い GATT コールバックによる新接続破壊**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/ble/G5BleTransport.kt:32,54,61-135`
  - **何が起きるか**:
    1. `writeCharacteristic`（78 行）、`readCharacteristic`（83 行）、`writeDescriptor`（99 行）、`requestMtu`（108 行）、`discoverServices`（113 行）の失敗戻り値を無視しているため、コールバックが来ず `busy = true` 永久デッドロックまたは `READY` 未到達になる。
    2. `gatt` が非 `@Volatile` で `connect()` は呼び出しスレッド、`reset()`/`onConnectionStateChange` は `h.post` で操作し競合。110 行 `onConnectionStateChange(STATE_DISCONNECTED)` が `if (gatt === g)` を `gatt = null` にしか掛けないため、古い死んだ GATT の切断通知で新しい接続の `ready`/`busy`/`ops`/`_link` を破壊し `onDisconnected` を二重発火させる。129 行の 300ms 遅延も切断時にキャンセルされない。
    3. `listeners`（32 行）が非スレッドセーフ、`onFrame`/`onImage`/`onDisconnected` も非 `@Volatile`。
  - **直し方**: 全 GATT 状態遷移を単一 `Handler`＋世代 ID `connId` に統一し、`g !== gatt` のコールバック・遅延 Runnable を全破棄。全 GATT API の失敗戻り値で即エラー処理＋`done()` し op タイムアウト（5 秒）を設ける。`listeners` を `CopyOnWriteArrayList`、コールバック参照を `@Volatile` にする。

- **[P0-26] `CryptoStore.encrypt()` 例外未捕捉によるクラッシュ＆鍵破損時の永久保存不能**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/core/CryptoStore.kt:22-27,45-60`
  - **何が起きるか**: `decrypt()` と異なり `encrypt()`/`key()` に例外処理がない。OS 更新や TEE 鍵失効（`KeyPermanentlyInvalidatedException` / `UnrecoverableKeyException` 等）が起きると設定保存でクラッシュし、壊れた鍵エントリが消されないため以後永久に保存できなくなる。
  - **直し方**: `encrypt()` で鍵系例外を捕捉したら `synchronized(lock)` 内で `ks.deleteEntry(ALIAS)` して鍵を再生成し 1 回リトライする。

- **[P0-27] `InputEvents` / `GlassInputTracker` の BLE Binder スレッド vs Main スレッド `HashMap` 競合破壊**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/input/InputEvents.kt:44-64,139-154,331-352`、`app/src/main/java/dev/dpvr/g5/input/GlassInputTracker.kt:14-31,65-70`
  - **何が起きるか**: `InputEvents.onFrame`（BLE Binder スレッド）が `glassInput.onFrame()`（非スレッドセーフな `HashMap` 読み書き）を直接呼ぶ一方、`release()`（Main スレッド）が `glassInput.reset()`（`HashMap.clear()`）を呼ぶため、同時実行で `HashMap` 破損・`ConcurrentModificationException` が起きる。
  - **直し方**: `onFrame` 内の処理を `handler.post { handleFrame(cmd, data) }` で Main スレッドへ統一し、全状態変数を単一スレッド（またはロック保護）に閉じ込める。

#### Wi-Fi・ギャラリー・UI

- **[P0-28] `NEARBY_WIFI_DEVICES` 実行時権限がアプリ全体で一度も要求されない**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/wifi/G5WifiClient.kt:36-37,112,144,186,339,359`、`app/src/main/java/dev/dpvr/g5/ui/home/HomeScreen.kt:104-108`、`app/src/main/java/dev/dpvr/g5/ui/live/LiveScreen.kt:203-209`
  - **何が起きるか**: Manifest に `NEARBY_WIFI_DEVICES` を宣言しつつ、コードのどこでも実行時リクエストしていない。新規端末（Android 13–17）では P2P の `discoverPeers`/`connect`/`requestPeers` が `SecurityException` または常時失敗となり、ライブ・Wi-Fi 転送が全滅する。
  - **直し方**: `SETUP_PERMISSIONS`（およびライブ/転送開始前の権限チェック）に `Manifest.permission.NEARBY_WIFI_DEVICES` を追加し、`G5WifiClient` 冒頭でも `checkSelfPermission`＋`SecurityException` 捕捉で安全終了させる。

- **[P0-29] `G5WifiClient` の `BroadcastReceiver` 未解除リーク・停止後の意図しない再接続発火（＋`RECEIVER_EXPORTED`）**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/wifi/G5WifiClient.kt:85,318-323,355-374,505-521`
  - **何が起きるか**: 322 行で登録した `rx` を `unregisterReceiver` する箇所が存在しない。停止後に遅延・他アプリの `WIFI_P2P_CONNECTION_CHANGED_ACTION` が届くと 367 行から `onLinked()`→`g5-wifi` スレッドが勝手に起動する。システム保護ブロードキャストなのに `RECEIVER_EXPORTED` にもなっている。
  - **直し方**: `RECEIVER_NOT_EXPORTED` に変更し、`teardownLink()` で `if (registered) { runCatching { app.unregisterReceiver(rx) }; registered = false }` を実行。`rx.onReceive` 先頭でもアクティブセッション確認を行う。

- **[P0-30] `G5WifiClient` の `WifiLock` 永久リーク・`onConnectFailed` 無限リトライ・`0x44` 未送信（ISP 電源残留）**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/wifi/G5WifiClient.kt:106-140,177-189,224-241,298-309,336-348,384-388`
  - **何が起きるか**:
    1. `onConnectFailed()`（129 行）が `h.removeCallbacks(retry)` でタイマーを消して 3 秒後に再接続するため、`retry` 内にしか無い `if (attempts >= 8)` に永久に到達せず無限リトライする。
    2. `begin()` に `0x25` 待ちタイムアウトがなく、`startDiscovery()` にも探索タイムアウトなし＆上限到達時（344 行）に `fail()` を呼ばない。
    3. `g5-wifi` スレッド（384–388 行）に `try/catch` がなく未捕捉例外で `finish()` が走らない。`release()`（309 行）も単一 `runCatching` のため `wifiLock.release()` 例外時に `wakeLock.release()` が飛ぶ。
    4. いずれも `WifiLock` 永久保持・`wifiTransferActive = true` 固定・`SPEC.md §5` 必須の `0x44` 未送信（グラス ISP 電源残留）を起こす。
  - **直し方**: `connectTo()` 先頭で `if (attempts >= 8) { fail("接続失敗"); return }` を判定。`0x25` 待ち・探索待ちにタイムアウトを追加し、344 行で `fail()` を呼ぶ。`g5-wifi` スレッド全体を `try/catch` で囲み例外時は必ず `fail()`。`wifiLock`/`wakeLock` は個別に `if (isHeld) runCatching { release() }` する。

- **[P0-31] Wi-Fi 転送の XML `<NAME>` パストラバーサル、Range 再開破損・416 永久失敗、`stop()` 後の状態上書き＆次セッション破壊**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/wifi/FileListParser.kt:37-42,51-58`、`app/src/main/java/dev/dpvr/g5/wifi/G5WifiClient.kt:451-503,531-535`
  - **何が起きるか**:
    1. `<NAME>` に `/`, `\`, `..`, 先頭 `.` の検証がなく `File(dir, f.name)` で任意パスへ書込可能。
    2. `local.length() > f.size` だと `Range: bytes=$from-` が HTTP 416 で全ラウンド永久失敗。`code != 200 && code != 206` のエラー応答でも既存ファイルを上書き破壊し、206 時の `Content-Range` 一致検証もない。最終パス直書きのため DL 途中ファイルがギャラリーに破損露出する。
    3. `stop()` が実行中の `HttpURLConnection` を切断せず `download()` ループも `generation` を見ないため、停止後に `Idle` を `Downloading`/`Failed` で上書きし、`0x44` 二重送信や開始済み新セッションの強制終了を起こす。
  - **直し方**: 単一ファイル名検証＋`canonicalFile` 境界確認を追加。`.${f.name}.part` へ DL してサイズ検証後に `renameTo` で確定し、416 / `from >= f.size` 時は `.part` 削除して再取得、HTTP 200 または `Content-Range` 一致の 206 のみ受理する。実行中 `HttpURLConnection` を `@Volatile` 保持して `stop()` で `disconnect()` し、`download()`/`downloadFiles()` に `gen != generation` チェックを入れる。

- **[P0-32] Coil `ImageLoader` の多重生成・未 `shutdown()` によるメモリリークとディスクキャッシュ競合**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/ui/MediaThumbnail.kt:34-40`、`app/src/main/java/dev/dpvr/g5/ui/gallery/GalleryScreen.kt:151,320`、`app/src/main/java/dev/dpvr/g5/ui/home/HomeScreen.kt:293`
  - **何が起きるか**: `rememberMediaImageLoader()` が呼ばれるたびに新規 `ImageLoader` を生成して一度も `shutdown()` せず、さらに `GalleryScreen` と `GalleryContent` で二重生成している。同一の既定ディスクキャッシュを複数インスタンスが同時操作して競合し、タブ切替のたびにメモリキャッシュとスコープがリークする。
  - **直し方**: `applicationContext` ベースのアプリ単一シングルトン `ImageLoader` を 1 回だけ生成して共有し、`GalleryContent` 側の重複呼び出しも削除する。

- **[P0-33] ライブ全画面の向き変更→Activity 再生成→`onDispose` 解除による無限再生成ループ**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/ui/live/LiveScreen.kt:186,773-786`、`app/src/main/AndroidManifest.xml:32`
  - **何が起きるか**: 縦持ちで全画面を押すと `fullscreen = true`（`rememberSaveable`）→`FullscreenLive` の `DisposableEffect` が `SCREEN_ORIENTATION_SENSOR_LANDSCAPE` を設定→`MainActivity` に `configChanges` がないため Activity 再生成→破棄時の `onDispose` が `SCREEN_ORIENTATION_UNSPECIFIED` に戻す→縦へ再構成→再び横指定…と再生成ループになる。
  - **直し方**: `onDispose` では `if (activity?.isChangingConfigurations != true)` のときだけ `SCREEN_ORIENTATION_UNSPECIFIED` に戻す（または全画面退出コールバック側で戻す）。

---

### P1（機能不全 / 仕様逸脱 / 並行性・ANR）— 44 件

#### AI

- **[P1-01] `AiRuntime` の `OkHttpClient` リーク・`ConversationStore` コルーチンリーク・非同期スレッド競合**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/ai/AiRuntime.kt:39-45,128-130,151-165,170-266`、`app/src/main/java/dev/dpvr/g5/ai/ConversationStore.kt:59-61,187-190`、`app/src/main/java/dev/dpvr/g5/ui/settings/AiSettingsScreen.kt:135`
  - **何が起きるか**: `rebuild()` ごとに `HermesClient`・`HermesWsClient` がそれぞれ新規 `OkHttpClient` を生成し破棄せず（`AiSettingsScreen` も同様）、さらに `ConversationStore.init` の `ws.events.collect` が `AiRuntime.scope` 上に永続リークする。また `runtime`/`liveVoice` が非 `@Volatile` かつ BLE スレッドからの `invoke()`/`wakeStarted()` と `rebuild()`/`stop()` が競合する。
  - **直し方**: 共有 `OkHttpClient` 1 インスタンスを使い回し、`ConversationStore` のイベント購読 `Job` を保持して `close()` で必ず `cancel()` する。`AiRuntime` の入口はすべて `scope.launch`（`Main.immediate`）または単一ロックで直列化する。

- **[P1-02] `HermesWsClient` の `idCounter` 競合・接続失敗/キャンセル時の `socket` 残留**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/ai/HermesWsClient.kt:75,100-112,176,298`
  - **何が起きるか**: `++idCounter` が Caller スレッドと `Dispatchers.IO` の `keepaliveJob` から無同期で更新される。`connectLocked()` で `opened.await()` がキャンセル/タイムアウトした際に `socket` がキャンセル済み `webSocket` を指したまま残る（`CancellationException` で `webSocket.cancel()` も呼ばれない）。
  - **直し方**: `idCounter` を `AtomicInteger` にし、`opened.await()` の `catch (e: CancellationException)` でも `webSocket.cancel(); if (socket === webSocket) socket = null` を実行する。

- **[P1-03] `ConversationStore.clearPendingImage()` がサーバー側の添付画像を取り消さない**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/ai/ConversationStore.kt:136-157`
  - **何が起きるか**: `attachGlassImage()` 時点で `ws.imageAttachBytes()` を送信済みのため、UI で添付取消（×）を押して `pendingImage = null` にしても次ターンに取消済み画像が送信される。
  - **直し方**: ローカル保持に留め、`runTurn()` 直前で `pendingImage` がある場合のみ `ws.imageAttachBytes()` を送る（またはサーバーの添付解除 RPC を呼ぶ）。

- **[P1-04] `VoiceTurn` の `wakeListening` 無限待機・スレッド競合・`LiveVoice` での `RECORD_AUDIO` 事前検査欠落**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/ai/VoiceTurn.kt:78-110,130-170`、`app/src/main/java/dev/dpvr/g5/ai/LiveVoice.kt:138,146-156,287-317`
  - **何が起きるか**: `0x97` 受信後にグラス切断等で `0x99` が届かないと `wakeListening = true` / `Listening` のまま `setMicActive(true)` が永久解除されない。`VoiceTurn.cancel()` も `capture.stop()` を呼ばない。`LiveVoice` はバックグラウンド起動時に `RECORD_AUDIO` 権限未チェック、かつ `eventCounter` が非アトミック。
  - **直し方**: `onWakeStarted()` にタイムアウト（例: 35 秒）を張り、`cancel()` で `capture.stop()` も呼ぶ。`LiveVoice.start()` で `RECORD_AUDIO` 権限を確認し、`eventCounter` を `AtomicInteger` にする。

#### BLE・Service・Core・Input

- **[P1-05] SPEC §4/§7 逸脱: `GlassRepository` の `0x48` スイッチ応答解析が実機プロトコルと不一致（常に空＆毎回 2 秒遅延）**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/core/GlassRepository.kt:172-173,182-194,226-232`
  - **何が起きるか**: 実機の `0x48` 応答は項目別 CMD（`0x01, 0x02, 0x04, ..., 0x61`）の連続フレームだが、`when (frame.cmd)` が `0x48` しか見ない。毎回 2 秒タイムアウトし、`portraitShot (0x61)` が常に `null` で縦/横撮り自動判定が機能しない。
  - **直し方**: `0x48` 送信後は一定時間（例 500ms）複数フレームを収集し、`SWITCH_ITEM_CMDS` を `ProbeBuilder` へ取り込み、`cmd == 0x61` の先頭バイトから `portraitShot` を確定する。

- **[P1-06] SPEC §6 逸脱: `GlassRepository` が `0x53` (`BATTERY_STATUS`) 自発通知を無視**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/core/GlassRepository.kt:108-112,147-157`
  - **何が起きるか**: 接続中の充電変化・残量変化通知 `0x53 [充電, 残量]` を処理していないため、接続後に電池残量・充電表示が更新されない。
  - **直し方**: `apply()` に `G5Commands.BATTERY_STATUS` 分岐を追加し、`_battery.value` を更新する。

- **[P1-07] `GlassRepository` 切断時のプローブ未キャンセル・状態未リセット・`pollUsers`/`pending` 競合**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/core/GlassRepository.kt:58,79-81,90-106,138-145,159-164,182-191`
  - **何が起きるか**: 切断時に進行中 `probeDevice()` をキャンセルせず `probeMutex` を最大 14 秒保持。`_capture`/`_wear` も未リセットのため再接続後に録画トグルが逆動作する。`pollUsers`/`pollJob`/`pending` が無同期で、`scope` に `CoroutineExceptionHandler` がない。
  - **直し方**: `probeJob` を `DISCONNECTED` でキャンセルし `_capture`/`_wear` をリセット。`pollUsers`/`pending` を同期化し、`CoroutineExceptionHandler` を付与する。

- **[P1-08] `CaptureController` の未接続 (`!READY`) チェック欠落**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/core/CaptureController.kt:12-57`
  - **何が起きるか**: 切断中に撮影・録画・録音を呼ぶと送信キューに滞留して再接続時に突然発火し、`_capture` も誤反転する。`takePhoto()` が戻り値なしのため UI が失敗時にも「撮影指示送信」を出す。
  - **直し方**: 全入口で `GlassRepository.connection.value == ConnectionState.READY` を検査し、`takePhoto()` は成否 `Boolean` を返す。

- **[P1-09] `Capabilities.kt` の T 系判定が `contains("T")` で SPEC §9 逸脱**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/core/Capabilities.kt:94-96`
  - **何が起きるか**: SPEC §9 は「`"T"` で始まる機種だけ AP」だが `contains("T")` になっており、途中に `T` を含む S 系を AP と誤判定する。
  - **直し方**: `startsWith("T")` / `startsWith("SK")` に変更する。

- **[P1-10] `SettingsRepository` の DataStore 破損クラッシュ＆`allowBackup` 既定 `true` による Keystore 鍵不整合**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/core/SettingsRepository.kt:53-55,139`、`app/src/main/AndroidManifest.xml:27-31`
  - **何が起きるか**: `ReplaceFileCorruptionHandler` と `.catch` がなくファイル破損でクラッシュ。`allowBackup` 未指定（既定 `true`）のため機種変更で暗号化済み設定だけ復元され全トークン・配信キーが復号不能になる。
  - **直し方**: `ReplaceFileCorruptionHandler { emptyPreferences() }` と `.catch` を追加し、Manifest に `android:allowBackup="false"`（または DataStore 除外ルール）を設定する。

- **[P1-11] `G5ConnectionService` の `onDestroy` リーク多数・`scope` 例外未捕捉・`RECEIVER_EXPORTED`・Binder スレッド書込**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/service/G5ConnectionService.kt:67,90-93,103,119,123,127-132,226-234`
  - **何が起きるか**: `onDestroy()` で `h.removeCallbacksAndMessages(null)`・`G5BleTransport.onImage = null`・`AppActionSink.unregister`×4・`btRegistered = false` が漏れて Service が強参照リーク。`scope` に例外ハンドラなし。`btRx` が `RECEIVER_EXPORTED`。123 行 `f.writeBytes(data)` が Binder スレッドで同期書込＆無制限蓄積。119 行の `ACTION_MIC` 終了タイマーが連続呼出で競合。
  - **直し方**: `onDestroy()` で全リスナー・ハンドラ・フックを解除。`btRx` を `RECEIVER_NOT_EXPORTED` 化。`scope` に `CoroutineExceptionHandler` 付与、`writeBytes` は `Dispatchers.IO` へ逃がし、マイク終了 Runnable は差し替え管理する。

- **[P1-12] `G5Pairing` の `BroadcastReceiver` 永久リーク・`createBond()` 失敗デッドロック・`BOND_NONE` 時 `name == null`**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/ble/G5Pairing.kt:19-20,30,45-49,60,71-78,101-116`、`app/src/main/java/dev/dpvr/g5/service/G5PresenceService.kt:9-17`
  - **何が起きるか**: 登録した `rx` が一度も解除されず `RECEIVER_EXPORTED`。`d.createBond()` が `false` でも `bonding = true` のまま詰まる。`BOND_NONE` 時に `d.name == null` になる端末で `bonding` が解除されない。`cdm(ctx)` 非 null 安全、非推奨 `startIntentSenderForResult` が未保護（Android 16/17 では `startObservingDevicePresence(mac)` も非推奨）。
  - **直し方**: `RECEIVER_NOT_EXPORTED` 化し、ボンド完了/タイムアウト/停止で `unregisterReceiver`。`if (!d.createBond()) bonding = false` とし、ボンド対象は MAC アドレスで照合。`ActivityResultContracts.StartIntentSenderForResult` へ移行する。

- **[P1-13] `G5BleTransport` の `CONNECTING` 未遷移・`auto=true` 切断詰まり・CCCD 失敗無視**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/ble/G5BleTransport.kt:61-67,114-126`
  - **何が起きるか**: `connect()` が `CONNECTING` へ遷移しない。`auto=true` 待機中の `disconnect()` で切断コールバックが来ない端末では `gatt != null` が残り再接続不能。`onDescriptorWrite` が `st != 0` でも `READY` にして通知不能になる。
  - **直し方**: `connect()` で `CONNECTING` 遷移、`disconnect()` の未接続状態は即 `close()`+`null`、CCCD 書込失敗時はエラー切断・再試行する。

- **[P1-14] `InputEvents` の `AudioTrack`/`AudioFocus` リーク・`0x22`/`0x34` 応答での自己再帰・`CLAIM_STATE` 不足・`TapDetector` 誤爆**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/input/InputEvents.kt:205-245,266-280,337-338,383-391`、`app/src/main/java/dev/dpvr/g5/input/MediaKeyMap.kt:12-21`、`app/src/main/java/dev/dpvr/g5/input/TapDetector.kt:35-55`
  - **何が起きるか**: `playClaimClip()` 途中で例外が出ると `AudioTrack`/`AudioFocus` が永久リーク。アプリ自身の `0x22 0x31`（AI 撮影）や `0x34 00`（録音停止）応答でも `GLASS_PHOTO`/`GLASS_AUDIO_REC` が発火し自己再帰する。`CLAIM_STATE` に `SKIP_TO_NEXT`/`SKIP_TO_PREVIOUS` 欠落。`HEADSETHOOK_*` がデッドコード化。`TapDetector` は `ACTION_UP` 欠落後に次回短押しを `LONG` 誤判定。
  - **直し方**: `playClaimClip()` を `try/catch`＋先行 `abandonFocus()` で保護。アプリ送信直後の `0x22`/`0x34` 応答抑止と `data[0] == 1` 判定を追加。`CLAIM_STATE` に次曲/前曲を追加し、`TapDetector.down()` で古い未完 `down` を時間経過で破棄する。

- **[P1-15] `InputProbe` の `last45` スレッド競合・`RECEIVER_EXPORTED`・不正 `seconds`**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/input/InputProbe.kt:41,49,53,66,78,128-143`
  - **何が起きるか**: `onFrame()`（Binder スレッド）と `start()`/`stop()`（Main スレッド）が `last45` に無同期アクセス。`volumeRx` が `RECEIVER_EXPORTED`。`seconds <= 0` 未検証。
  - **直し方**: `onFrame()` を `h.post` で Main へ寄せ、`RECEIVER_NOT_EXPORTED` と `seconds.coerceIn(1, 600)` を適用する。

- **[P1-16] `G5FileSync` のヘッダ分断ドロップ・チェックサム未検証・再送/欠損時の切り落とし**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/proto/G5FileSync.kt:20-29,43-47`
  - **何が起きるか**: `52 58` が BLE 通知境界で分断されると末尾 `0x52` が破棄されフレーム欠損。CHK 未検証。再送・欠損があると `received += n` が狂い `file.copyOf(received)` で JPEG 末尾が切れる。
  - **直し方**: `start < 0` 時に末尾 1 バイトが `0x52` なら保持してリセット。CHK 検証と書き込み終端 `maxEnd` 管理に変更する。

- **[P1-17] `network_security_config.xml` の全ホスト平文 HTTP 許可（SPEC §9 逸脱）**
  - **ファイル**: `app/src/main/res/xml/network_security_config.xml:4`
  - **何が起きるか**: SPEC §9 はグラス IP のみ許可だが全ホスト許可になっており、`hermesToken` も無警告で平文送信可能。
  - **直し方**: グラス IP の `domain-config` に限定するか、Tailscale/LAN の平文 Hermes を許すなら UI 警告＋仕様書へ明記する。

#### ライブ配信・RTSP・音声

- **[P1-18] 回転配信の回転行列が OpenGL ES NDC に対し逆向き（90°/270° が 180° 上下反転）**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/stream/TranscodePolicy.kt:29-39`、`app/src/main/java/dev/dpvr/g5/stream/RotatingTranscoder.kt:511-540`
  - **何が起きるか**: OpenGL ES NDC は +Y 上向きのため、現行の `RotationMath.matrix(90)` は反時計回り 90° になり、G5 既定 `rotation = 270` が時計回り 90°（プレビュー・録画と 180° 上下逆さま）で配信される。
  - **直し方**: Y 上向き NDC に合わせて `-rad`（`col0 = (c, -s, 0, 0)`, `col1 = (s, c, 0, 0)`）へ修正し、`TranscodePolicyTest.kt` の左上座標も `(-1, +1)` 基準へ修正する。

- **[P1-19] プレビュー失敗後の「再試行」が完全に無反応＆P2P/ロック解放漏れ**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/stream/LiveController.kt:72-73,188-199`、`app/src/main/java/dev/dpvr/g5/ui/live/LiveScreen.kt:203-204,259,482-484`
  - **何が起きるか**: `failPreview()` が `rtsp` を解放せず `client.stop()` / `G5WifiClient.stop()` も呼ばないため、再試行（`startPreview()`）が `if (rtsp != null) return` で空振りし、`WifiLock`/`WakeLock` も残留する。Wi-Fi 失敗時は逆に「停止」ボタンが `startPreview()` を呼ぶ矛盾も起きる。
  - **直し方**: `failPreview()` 内で `rtsp` 解放・Job キャンセル・`client.stop()`・`G5WifiClient.stop()` を完結させる。`LiveScreen` の `previewRunning` は `Connecting || Playing` に限定し、`onRetry` は `stopPreview(); startPreview()` とする。

- **[P1-20] 画面未表示（Surface 未接続）ではボタン割当からの配信・ライブ録画が永遠に開始しない**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/media/G5RtspClient.kt:412,470-490`、`app/src/main/java/dev/dpvr/g5/stream/LiveController.kt:91-103,231-281`
  - **何が起きるか**: `State.Playing` がプレビューデコーダの `INFO_OUTPUT_FORMAT_CHANGED` でしか発行されないため、`surface == null`（画面を閉じた状態でグラスボタンから配信/録画開始）では永遠に `Playing` にならず開始しない。
  - **直し方**: SPS NAL から幅・高さを取得して最初の映像 AU 受信時に `State.Playing` を発行する。

- **[P1-21] RTSP 自動復帰時の PTS 0 逆行＆配信失敗時のトランスコーダ居残り**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/stream/LiveController.kt:162-185,294-340`、`app/src/main/java/dev/dpvr/g5/stream/LiveStreamer.kt:83-95`
  - **何が起きるか**: `recoverRtsp()` で `videoClock`/`audioClock` が 0 に戻るのに稼働中の `LiveStreamer`/`RotatingTranscoder` を再起動しないため大幅な PTS 逆行が発生する。また `LiveStreamer` の失敗コールバックが `active = false`・`ticker` 停止を行わず、`LiveController` も `stopTranscoder()` しないため GPU 再エンコードが回り続ける。
  - **直し方**: `recoverRtsp()` 開始時に配信中なら `pendingProfile` へ退避して停止→復帰後に再接続。`LiveStreamer` の失敗/予期せぬ切断で `fail()` を呼び、`LiveController` が `State.Failed` を検知したら `stopTranscoder()` する。

- **[P1-22] Main スレッドでのブロッキング停止（ANR）＆RTSP 受信スレッドの音声ブロック**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/stream/LiveController.kt:137-156,218-222,283-288`、`app/src/main/java/dev/dpvr/g5/stream/RotatingTranscoder.kt:116-123`、`app/src/main/java/dev/dpvr/g5/stream/LiveRecorder.kt:54-98,131-155`、`app/src/main/java/dev/dpvr/g5/media/GlassAudioMonitor.kt:24-43,95`
  - **何が起きるか**: UI スレッドから直接 `RotatingTranscoder.stop()`（最大 2 秒 join）、`MediaMuxer.stop()`（fsync）、`GlassAudioMonitor.release()`（RTSP スレッドの `AudioTrack.write` とロック競合）を呼んでいる。また `AudioTrack.write` が既定ブロッキングのため音声詰まりで RTSP 映像受信まで止まる。
  - **直し方**: 停止/開始のブロッキング処理を `Dispatchers.IO`（単一シリアル実行）へオフロードし、`GlassAudioMonitor` の `AudioTrack.write` を `WRITE_NON_BLOCKING` にする。

- **[P1-23] `ScoVoiceCapture` キャンセル未伝播＆`G5AudioCapture` SCO 待機・Android 14+ モード不備**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/media/ScoVoiceCapture.kt:10-14`、`app/src/main/java/dev/dpvr/g5/media/G5AudioCapture.kt:35-49,83-103`
  - **何が起きるか**: `ScoVoiceCapture` に `invokeOnCancellation { G5AudioCapture.stop() }` が無くキャンセル後も最大 30 秒 SCO 録音が残る。SCO 待機ループも `running` を見ず `setCommunicationDevice == false` でも 3 秒待ち、`MODE_IN_COMMUNICATION` 設定/復元も欠落。
  - **直し方**: `invokeOnCancellation` を追加し、待機ループに `&& running`、`ok == false` 時即フォールバック、SCO 使用時の `MODE_IN_COMMUNICATION` 設定と `finally` での `MODE_NORMAL` 復元を入れる。

- **[P1-24] `LiveStreamer` の音声なし `setOnlyVideo(true)` 漏れ・接続前音声送信・`ticker` TOCTOU 競合**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/stream/LiveStreamer.kt:106,170-176,189-191`、`app/src/main/java/dev/dpvr/g5/stream/LiveRecorder.kt:169-171`
  - **何が起きるか**: 音声なし配信で `setOnlyVideo(true)` を呼ばないため RootEncoder が偽の 32kHz ステレオトラックを宣言する。`sendAudio()` が `pendingUrl != null` を無視して接続前に送信する。`ticker` の `_state.value` 更新が TOCTOU で `stop()`/`fail()` を上書きし得る。
  - **直し方**: `audioSampleRate <= 0` で `setOnlyVideo(true)`、`sendAudio()` に `pendingUrl != null` ガード、`_state.update { ... }` による原子的更新へ変更する。

- **[P1-25] 複数 AAC-AU の PTS 重複、`RtpClock` 逆行時の永久凍結、録画 A/V 非同期**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/media/G5RtspClient.kt:323-328`、`app/src/main/java/dev/dpvr/g5/media/RtpClock.kt:21-35`、`app/src/main/java/dev/dpvr/g5/stream/LiveRecordLogic.kt:19-33`
  - **何が起きるか**: 1 RTP パケット内複数 AAC AU に同一 PTS が付く。`RtpClock` は初回より小さいタイムスタンプ 1 件で +13.25 時間跳ねて以後永久凍結（1 周超過時も凍結）。映像と音声の到着時刻差が録画音ズレになる。
  - **直し方**: AAC 各 AU に `i * 1024L * 1_000_000L / audioSampleRate` を加算。`RtpClock` は前回との 32bit 符号付き差分を 64bit 累積する方式へ変更。A/V 初期到着時刻差（`elapsedRealtimeNanos`）でオフセット補正する。

- **[P1-26] 配信中の回転角変更が配信側に反映されない**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/stream/LiveController.kt:294-340`
  - **何が起きるか**: 配信中に回転ボタンを押してもプレビューしか回らず、視聴者映像と向きが食い違う。
  - **直し方**: `liveRotation` 変化時に配信を再構成するか、配信中は回転ボタンを無効化する。

- **[P1-27] `WakeAudio` / `MediaAudioPlayer` のスレッド競合＆Main スレッド 500ms ブロック**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/media/WakeAudio.kt:18-70`、`app/src/main/java/dev/dpvr/g5/media/AudioPlayback.kt:15-68`
  - **何が起きるか**: `WakeAudio` が BLE Binder スレッドと Main スレッドから無同期で `OpusDecoder` を叩き、`discard()`/`wav()` で最大 500ms ブロックする。`MediaAudioPlayer` も `play()`/`stop()`/リスナが競合し、旧 `MediaPlayer` 完了リスナが新再生を誤停止し得る。
  - **直し方**: 両クラスをロック保護（`WakeAudio` は専用シリアル実行、`discard()` は EOS 待ちなし即解放）。`MediaAudioPlayer` リスナは `if (player === mp)` かつ `prepare()` 後の停止フラグ確認を入れる。

- **[P1-28] `G5RtspClient` の `skipBytes()` フレームずれ・RTP X/P ビット未対応、`GlassAudioMonitor` の `info.offset` 無視**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/media/G5RtspClient.kt:287,291-293,359`、`app/src/main/java/dev/dpvr/g5/media/GlassAudioMonitor.kt:91-96`
  - **何が起きるか**: `skipBytes()` は短読みで返るため TCP interleaved 境界がずれる。RTP 拡張/パディング付きパケットが壊れる。`GlassAudioMonitor` が `buf.position(info.offset)` せず `info.size > buffer.size` 分を切り捨てる。
  - **直し方**: `skipFully` ヘルパー導入、RTP `X`/`P` ビット処理追加、`GlassAudioMonitor` で `position`/`limit` 設定とループ書出しを行う。

#### 写真・動画編集

- **[P1-29] AGSL `texelSize` に `1f/w, 1f/h` を渡しておりノイズ除去・シャープが GPU で完全に無効**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/edit/PhotoShader.kt:23,50,83,180,199`、`app/src/main/java/dev/dpvr/g5/edit/PhotoExporter.kt:149`、`app/src/main/java/dev/dpvr/g5/ui/edit/PhotoEditScreen.kt:445,608`
  - **何が起きるか**: AGSL の `coord` はピクセル座標のため `texelSize = (1/w, 1/h)` では 5×5 / 3×3 の全タップが同一画素を読み、処理負荷だけ掛かって効果がゼロになる。
  - **直し方**: `texelSize` を `(1f, 1f)` 基準とし、外周の透明黒（`TileMode.DECAL`）混入を防ぐため `uniform float2 imageSize` で `clamp(p, float2(0.5), imageSize - float2(0.5))` または `n.a` 重み付けと出力 `src.a` 保持を行う。

- **[P1-30] AGSL `applyFilter` が `filterGain` に `strength` を掛けておらず CPU 実装と乖離**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/edit/PhotoShader.kt:131,135`
  - **何が起きるか**: `filterGain(id)` が強度 100% 固定で適用され、強度スライダが色被りに効かず CPU フォールバックとも結果が異なる。
  - **直し方**: `float3 gain = mix(float3(1.0), filterGain(id), strength);` に修正する。

- **[P1-31] 動画 90° 回転の向きがプレビューと書出で逆（左 90° と右 90° が反転）**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/edit/VideoExportWorker.kt:206-208`
  - **何が起きるか**: Compose `rotationZ` は時計回り、Media3 `setRotationDegrees` は反時計回りのため、右 90° で保存すると左 90° で書き出される。
  - **直し方**: `.setRotationDegrees(((360 - rotation) % 360).toFloat())` に変更する。

- **[P1-32] `VideoMotionEstimator` の YUV 形式・`info.offset`・`cropRect`・パディング・最小サイズ・`RigidRansac` 中心移動判定ミス**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/edit/stabilize/VideoMotionEstimator.kt:69-70,77-102,147,172,217-247`、`app/src/main/java/dev/dpvr/g5/edit/stabilize/RigidRansac.kt:90-99`
  - **何が起きるか**: `COLOR_FormatYUV420Flexible` 未指定・`cropRect`/`plane.buffer.position()`/`info.offset` 無視で G5 動画（1508×2016, ストライド 1520）の右端パディング読込や解析失敗が発生。極小動画で `analysisSize = 2` となり `OpticalFlowLk` が `IllegalArgumentException`。`RigidRansac` が中心移動量でなく左上原点並進で異常ジャンプ棄却し回転時に誤棄却する。
  - **直し方**: `COLOR_FormatYUV420Flexible` 指定、`cropRect`・`position`/`offset` 基準の縮小、`analysisSize` 下限 3、`RigidRansac` は `centerX`/`centerY` で `MAX_SHIFT_RATIO` を判定する。

- **[P1-33] `VideoExportWorker` の `runCatching` による `CancellationException` 握り潰し・Android 15 FGS 制約・`VideoExportStatus` 競合**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/edit/VideoExportWorker.kt:100,103,345,384`、`app/src/main/java/dev/dpvr/g5/edit/VideoExportStatus.kt:50-70`、`app/src/main/java/dev/dpvr/g5/ui/edit/VideoEditScreen.kt:318-320`
  - **何が起きるか**: `runCatching` が `CancellationException` を吸収し停止を妨げる。`VideoExportStatus` が `workId` 照合せず更新するため旧ジョブの `cancelled()` が新規ジョブ状態を破壊する。
  - **直し方**: `CancellationException` は必ず再スロー。`VideoExportStatus` の全更新メソッドに `workId` を渡し一致時のみ更新する。

- **[P1-34] `PhotoEditScreen` の Undo ボタン不活性・フィルタ古いクロージャ・`fitRect` 反転・クリップ漏れ・毎フレームシェーダ再コンパイル・切抜/比較バグ**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/ui/edit/PhotoEditScreen.kt:157,254-257,317,440-494,522-532,615-622,758-771`、`app/src/main/java/dev/dpvr/g5/ui/edit/CropOverlay.kt:46-72`、`app/src/main/java/dev/dpvr/g5/edit/PhotoEditGeometry.kt:134-159`
  - **何が起きるか**:
    1. `EditHistory.canUndo` が非 Compose State かつ `params` が同値のため、スライダ操作後に Undo ボタンが有効化されない。
    2. `FilterPanel` の `.pointerInput(Unit)` が初回 `params` を掴み強度変更が巻き戻る。
    3. `fitRect` の `if/else` が逆で「比較」表示が枠外へはみ出し、プレビュー Canvas もクリップ無しで枠外漏れ。
    4. `remember(params, ...)` が幾何パラメータまで含み毎フレーム `RuntimeShader` を再コンパイル。
    5. 切抜ドラッグが Undo 未記録、`CropOverlay` にゼロ除算保護なし、`resizeCrop` が `dy` 無視＆比率破壊。比較長押しに `try/finally` がなくキャンセルで固着。
  - **直し方**: `historyVersion` 状態導入、`.clickable` 化、`fitRect` 分岐修正＋`.clipToBounds()`、色調パラメータのみでの `RuntimeShader` 再利用、`CropOverlay` の `onCropCommit`/`rememberUpdatedState`/0 ガード追加、`tryAwaitRelease()` の `try/finally` 化を行う。

- **[P1-35] `VideoEditScreen` の `ExoPlayer` バックグラウンド継続再生・90° 回転潰れ・水平未反映・負の尺クラッシュ**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/ui/edit/VideoEditScreen.kt:148,169-170,213-256,405-449,515`
  - **何が起きるか**: `ON_PAUSE`/`ON_STOP` で `player.pause()` せず裏で再生＆デコーダ占有が続く。423 行 `.size(...)` で 90° 回転時に潰れる。`levelDegrees` がプレビュー未反映。破損動画の負 `duration` で 515 行 `coerceIn` が `IllegalArgumentException`。
  - **直し方**: `LifecycleEventObserver` で `ON_PAUSE`/`ON_STOP` 停止、`.requiredSize(...)`＋水平回転/自動ズーム適用、`duration.coerceAtLeast(0L)` を追加する。

#### Wi-Fi・ギャラリー・UI

- **[P1-36] `G5ApConnector` の `NET_CAPABILITY_INTERNET` 未除外・スレッド競合・`onLost` 未通知**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/wifi/G5ApConnector.kt:28-77,85-90`
  - **何が起きるか**: インターネットなしの T 系 AP に対して既定の `NET_CAPABILITY_INTERNET` 要求が残り接続失敗する。`ConnectivityThread` と Main スレッド間で二重コールバック競合、`onLost` が `G5WifiClient` へ伝わらない。
  - **直し方**: `.removeCapability(NET_CAPABILITY_INTERNET)` を追加、`AtomicBoolean` で 1 回通知化、`onLost` コールバックで `connected = false` 連動する。

- **[P1-37] `G5WifiClient` の `lateinit var app` 未初期化アクセス、スレッド競合、`onReady` 残存時の転送停止、GO 判定欠落、HTTP 未クローズ・パス無視**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/wifi/G5WifiClient.kt:80-98,149-166,177-217,253-281,367,387,405-428,468-498,537`
  - **何が起きるか**: `listFiles()`/`dir()` が `begin()` 前呼出で `UninitializedPropertyAccessException`。`onFrame`(Binder) と Main の競合、無名 `postDelayed` の `generation` 未確認、`reinitAndRetry()` の `ch` リーク、`start(LIVE)` の排他漏れ、`onReady` 残存で `Mode.FILES` 停止、自分が GO でも接続成功扱い（SPEC §9 逸脱）、`HttpURLConnection`/`InputStream` の `finally` クローズ漏れ、`GlassFile.path` 無視＆URL 未エンコード。
  - **直し方**: 全状態遷移を Main Handler に閉じ込め、`addFrameListener` 利用、全遅延処理に `gen` チェック、`if (mode == Mode.LIVE) ... else runSession()`、`!info.isGroupOwner` 判定、HTTP を `use`/`finally { disconnect() }`＋2xx 検証＋`f.path` セグメントエンコードに修正する。

- **[P1-38] `FileListParser` の `<FILELIST>` 誤マッチ＆`&amp;` 二重アンエスケープ**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/wifi/FileListParser.kt:31,46-68,82-84`
  - **何が起きるか**: `contains("<FILE")` が `<FILELIST>`/`<FILES>` に誤マッチして全ファイルの `SIZE`/`FPATH` が 1 件目に化ける。`&amp;` を先頭に置換しており `&amp;lt;` が二重展開される。
  - **直し方**: `XmlPullParser` へ置き換える（`unescape` を残す場合も `&amp;` を最後に置換）。

- **[P1-39] `GalleryScreen` の Main スレッド削除・音声再生不能・`saveToMediaStore`/`share`/`playExternal` 未捕捉例外**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/ui/gallery/GalleryScreen.kt:273,293-300,625-631,717-729,756-778`
  - **何が起きるか**: `target.file.delete()` が Main スレッド同期実行＋戻り値無視＋未接続でもグラス側削除チェック可。`AUDIO` プレビューに再生ボタンが無い。`saveToMediaStore` の `insert` が `try` 外で `openOutputStream == null` 時に `IS_PENDING=1` が残留。`share()`/`playExternal()` の `FileProvider`/`startActivity` が未保護でクラッシュ。
  - **直し方**: `withContext(Dispatchers.IO)` で削除＋成否確認、グラス側チェックは `connected && !isLocalOnly && !transferring` 時のみ有効。再生ボタンを `VIDEO || AUDIO` に拡大。`saveToMediaStore`/`share`/`playExternal` 全体を `try/catch` 保護し失敗時 `delete(uri)` する。

- **[P1-40] `MainActivity` 撮影ショートカットの画面回転再実行＆`onNewIntent` 未実装、能力確定前撮影の誤通知**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/ui/MainActivity.kt:30-34,54-62`、`app/src/main/java/dev/dpvr/g5/ui/home/HomeScreen.kt:146-148,262-265`
  - **何が起きるか**: `savedInstanceState == null` 未確認＆`intent.action` 未消費のため回転のたびに再撮影される。`launchMode` 未設定で通知・ショートカットから多重スタック。プローブ完了前に撮影するとサイレント破棄されるのに「撮影指示送信」Snackbar が出る。
  - **直し方**: `savedInstanceState == null` のみ処理して `intent.action = null`、`singleTop` + `onNewIntent` 実装。能力確定待ち＋`CaptureController.takePhoto()` の戻り値 `true` 時のみ通知する。

- **[P1-41] `LiveScreen` 全画面の RTSP 復帰デッドロック、`VideoSurface` リーク、`collectAsState`、BLE 瞬断時の操作不能、ワイド画面アスペクト崩れ**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/ui/live/LiveScreen.kt:109-115,171-176,273-280,693-729,801-809,834-837`
  - **何が起きるか**: ① `FullscreenLive` が `Playing` 時しか `VideoSurface` を出さず、RTSP 自動復帰（`Connecting`）で Surface が消えて二度と復帰不能。② `AndroidView` に `onRelease` がなく `onSurfaceTextureAvailable` で既存 `attached` を解放せず上書き。③ `collectAsState()`×7 がバックグラウンドで止まらない。④ 配信/録画中の BLE 瞬断で `LiveEmpty` になり停止ボタン消滅。⑤ ワイド画面で `weight(1.3f)` + `aspectRatio(0.75f)` が歪み、`fit()` は `maxHeight == 0` で `Infinity`。
  - **直し方**: 全画面も `Connecting || Playing` で `VideoSurface` を出し、`onRelease` 追加＆既存 Surface 解放、`collectAsStateWithLifecycle()` 統一、非 `Idle` 中は `LiveContent` 維持、ワイド画面は `BoxWithConstraints`＋`fit()` 0 ガードへ修正する。

- **[P1-42] `AppScaffold` の編集画面 Edge-to-Edge インセット二重適用＆カメラ非搭載機種のナビゲーション詰まり**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/ui/AppScaffold.kt:110-128,145-154,183,202-214`
  - **何が起きるか**: `isEdit` 時も外側 `Scaffold` が `systemBars` パディングを適用し `consumeWindowInsets` しないため、内側編集画面の `TopAppBar`/`NavigationBar` と余白が二重になる。また `UNKNOWN` 中にライブ/ギャラリーを開き直後にカメラ非搭載確定すると全ナビゲーション UI が消え脱出不能になる。
  - **直し方**: `isEdit` 時は外側 `Scaffold` に `WindowInsets(0)`（または `.consumeWindowInsets(innerPadding)`）、ワイド `NavigationRail` 時は `Start` 除外。`LaunchedEffect(tabs, route)` で無効タブになったら `Tab.Home` へ戻す。

- **[P1-43] `HomeScreen` / `InputTestScreen` の裏ポーリング継続、権限復帰後の未接続、`WearState.UNKNOWN` 誤表示・最新メディア未更新・録画時間リセット**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/ui/home/HomeScreen.kt:194-228,257-258,439-450,571-583`、`app/src/main/java/dev/dpvr/g5/ui/settings/InputTestScreen.kt:51-67`
  - **何が起きるか**: `DisposableEffect(Unit)` が `ON_STOP` で止まらずバックグラウンドで BLE ポーリング/`InputProbe` が継続。権限許可後に `onAssociated` を呼ばず未接続のまま、`permanentlyDenied` も誤判定。ギャラリー編集後にホーム最新メディアが更新されず、`WearState.UNKNOWN`/未接続でも「未装着」や旧電池を表示。録画経過時間がタブ切替で `00:00` リセット。
  - **直し方**: `LifecycleStartEffect` へ変更。権限許可後にサービス起動、拒否権限のみで `permanentlyDenied` 判定。`resumeTick` で最新メディア再読込、`UNKNOWN`/未接続は `"—"`、録画開始時刻は `GlassRepository` で保持する。

- **[P1-44] 設定画面群: 診断ログ最古 50 行表示、サービス未起動時のタップ割当未反映、画面離脱での保存キャンセル、回転時入力消失、同名配信先バグ、割当件数要約ミス**
  - **ファイル**: `app/src/main/java/dev/dpvr/g5/ui/settings/InfoSettingsScreen.kt:46`、`ActionSettingsScreen.kt:97,102,114`、`StreamSettingsScreen.kt:75-76,90-101,121-126,144-148,218-219`、`DeviceSettingsScreen.kt:55,135`、`SettingsScreen.kt:81-84`、`ui/live/LiveScreen.kt:185,595`
  - **何が起きるか**: ① `LogRing.lines` は先頭最新なのに `takeLast(50)` で最古 50 行を表示。② サービス未起動だと操作割当変更が `InputEvents` に反映されない。③ `rememberCoroutineScope()` 保存が戻る/回転でキャンセルされ、ダイアログ入力も `remember` のため回転で消失。④ 同名配信先で 2 件目以降が選択不能＆配信先 0 件時に配信中でも停止ボタン消滅。⑤ 既定割当（ウェイクワード→AI呼出）が件数要約で「0件」表示。⑥ `DeviceSettingsScreen` の「関連付け」に権限チェック・手順ダイアログ・例外処理なし。
  - **直し方**: `lines.take(50)` に変更。設定保存は `SettingsRepository` 側のアプリ寿命スコープ＋最新値更新＋`InputMapping`/`InputEvents` 即時同期へ。ダイアログ状態は `rememberSaveable`、配信先名は重複禁止、配信中は 0 件でも停止ボタン表示、件数要約は `effectiveAction` で算出、`DeviceSettingsScreen` も権限確認＋共通 `PairingDialog` を使う。

---

### P2（品質 / パフォーマンス / M3 規範 / 日本語 UI ラベル）— 25 件

1. **[P2-01] R8 (`proguard-rules.pro:7-17,29,34`)**: `@Serializable enum`（`VideoFilter`/`VideoStabilize`）のクラス名難読化非対称と過剰 keep（`dev.dpvr.g5.** { *** Companion; }` や `org.webrtc.**` / `com.pedro.**` 丸ごと保持） → 公式の `@Serializable` keep 規則へ整理。
2. **[P2-02] `G5ConnectionService.kt:184-189` / `VideoExportWorker.kt:368-373`**: 通知 `PendingIntent` に `FLAG_ACTIVITY_SINGLE_TOP or FLAG_ACTIVITY_CLEAR_TOP` がなくタップで `MainActivity` 多重起動 → フラグ付与。
3. **[P2-03] `GlassRepository.kt:33-45`**: `parseBattery` が 1 の位に `0x3A` (=10) を許容 → `tens == 10` は `ones == 0` のみ許可。
4. **[P2-04] `G5Commands.kt:36-53` / `G5Frame.kt:4`**: `name()` に実機観測済み CMD（`0x23/0x24/0x39/0x44/0x67/0x97/0x99`）不足、46 行コメントが録音/録画逆転、`Frame` の `ByteArray` `equals`/`hashCode` 未実装 → 補完・修正。
5. **[P2-05] `AndroidManifest.xml:6-7` / `InputEvents.kt:129,355-360` / `InputProbe.kt:52-57`**: `minSdk=33` なのに `TIRAMISU` 分岐や API 26 deprecated フラグ残存、不要な位置情報権限の整理 → 削除または理由明記。
6. **[P2-06] `HermesConfig.kt:44`**: IPv6 ホスト（`[::1]`）で角括弧が外れ `ws://::1:port` になる → `host.contains(':')` 時は `[host]` にする。
7. **[P2-07] `AiScreen.kt:120-122,257-264`**: 未設定時もヘッダの「新規・履歴・IDコピー」が押せてしまい失敗表示になる。また `chat.error`/`VoiceTurnState.Error` の詳細メッセージが捨てられ「エラー」固定 → 未設定時は無効化、エラー詳細を表示。
8. **[P2-08] `ConversationStore.kt:17-34`**: `ByteArray?` を持つ `data class`（`ChatMessage`/`ChatSessionState`）の `equals`/`hashCode` 未オーバーライド → オーバーライド実装。
9. **[P2-09] `RotatingTranscoder.kt:133,175-178,290-296,322-333,357`**: `KEY_PROFILE` に対する `KEY_LEVEL`・`KEY_MAX_B_FRAMES=0` 未指定、解像度偶数アライン未実施、`ptsNs == 0` の HAL 置換・非単調対策欠如、`getOutputBuffer == null` 時のゼロ送信、`eglInitialize` 失敗時の `eglDisplay` リセット漏れ → すべて補完。
10. **[P2-10] `G5RtspClient.kt:166-168,193-194,228,243,351,367,472-473`**: チャンネル付き `rtpmap`（`/16000/1`）非対応、ポート 554 固定、`//track1`、`sock!!`、`toInt()` 例外、`au` 無制限蓄積 OOM リスク、crop rect 未参照 → 修正。
11. **[P2-11] `LiveController.kt:43,72-75,168-175` / `LiveRecoveryPolicy.kt:13`**: `recoverRtsp()` が `Dispatchers.Default` 上でブロッキング HTTP + `join` を実行、`startPreview()`/`recovery.attempts` の無同期アクセス → `withContext(Dispatchers.IO)`＋同期化。
12. **[P2-12] `LiveRecorder.kt:69` / `G5AudioCapture.kt:24,39,96`**: 秒粒度ファイル名衝突（1 秒内再開で上書き）、`running` 非アトミック（`AtomicBoolean` 化）、`getMinBufferSize <= 0` チェック漏れ → 修正。
13. **[P2-13] `PhotoEditScreen.kt:156` / `VideoEditScreen.kt:147,214` / `MediaLibrary.kt:19-22,49-57` / `P2pRetryPolicy.kt:12,27`**: コンポーズ中の `mkdirs()`/`exists()` Main スレッド I/O、`MediaLibrary` 秒/ミリ秒衝突、`P2pRetryPolicy(fullResetAfter = 0)` の 0 除算 → IO 退避・連番/`createTempFile`・`require(fullResetAfter > 0)`。
14. **[P2-14] `PhotoEditScreen.kt:202-234,336-343,641-648` / `VideoEditScreen.kt:282,412-425,545-555`**: 書出中オーバーレイがタップ透過、`autoEnhance` 連打競合、`VideoEditScreen` に破棄確認ダイアログ欠落、`FilterPanel`/`TrimPanel` の毎再コンポーズ `asImageBitmap()` 再生成、無補正時恒等 `RenderEffect` 適用・`AndroidView.onRelease` 欠落 → 修正。
15. **[P2-15] `VideoExportWorker.kt:198-201,354-360` / `VideoMotionEstimator.kt:145,216` / `PhotoShader.kt:174-184`**: 進捗ごと通知チャンネル再生成、`LAYOUT_SCALE_TO_FIT` の 2px 黒帯、異常終了 `.tmp_*` 掃除なし、`KEY_MIME!!`・`gray` 余剰参照、`PhotoShader` 中心画素 `toneMap` 重複計算 → 修正。
16. **[P2-16] `AppScaffold.kt:254-264` / `EditRoutes.kt:21-29`**: Navigation Compose 自動デコード後の二重 `Uri.decode()` で `%` 含むファイル名破損、パストラバーサル未サニタイズ → 二重デコード削除＋`File(name).name`。
17. **[P2-17] `GalleryScreen.kt:149,164-177,204,360-367,412-415,468,546-566`**: 中断/失敗後に途中取得ファイル未反映、フィルタ 0 件と全件 0 件の区別なし、転送中でも `EmptyGallery` 取得ボタン有効、未接続でも再試行有効、書出中セルの `Badge` と `LinearProgressIndicator` 重なり、`filtered`/`pending` 未メモ化、`live_*.mp4` がグラス件数計算に混入 → 修正。
18. **[P2-18] `G5WifiClient.kt:179,274,391-398,434,441,457` / `G5ApConnector.kt:32,56,74`**: `waitHttp()` が停止後も最大 30 秒ブロック、日本語エラー文字列の直書き → `gen` チェック＋`InterruptedException` 終了、enum＋`strings.xml` 化。
19. **[P2-19] M3 最小タッチターゲット（48dp）違反 (`LiveScreen.kt:516`)**: 回転 `IconButton` が `Modifier.size(40.dp)` → 40dp 制約削除（48dp 維持）。
20. **[P2-20] M3 `ListItem`+`Switch` セマンティクス分離 (`ActionSettingsScreen.kt:147-156`) / `ActionDialog` 縦スクロール欠落 (`ActionSettingsScreen.kt:195-215`)**: `ListItem` に `Modifier.toggleable`、ダイアログ `Column` に `.verticalScroll`。
21. **[P2-21] M3 `TopAppBar` スクロール色残留・連打多重スタック・FAB と Snackbar 重なり (`AppScaffold.kt:108,229-246`, `StreamSettingsScreen.kt:253-301`)**: ルート遷移時に `contentOffset = 0f`、`launchSingleTop = true`、空状態 `if/else` 分岐と FAB スロット配置。
22. **[P2-22] M3 色・形状・a11y (`GalleryScreen.kt:293,334,524-526,686`, `MediaThumbnail.kt:55`, `HomeScreen.kt:605-623`, `LiveScreen.kt:422`)**: 削除確定ボタンへ `error` 色、Primary ボタン内 `Badge` 配色修正、`surfaceVariant` → `surfaceContainerHighest`、`Role.Button`/`clearAndSetSemantics`、ホーム最新メディア 1〜3 件の 1/4 幅維持、`MaterialTheme.shapes.small` / `Spacing.stroke` 統一。
23. **[P2-23] `InfoSettingsScreen.kt:74,95` / `InputTestScreen.kt:83,92` / `StreamSettingsScreen.kt:278`**: 不要な毎再コンポーズ文字列結合、`LazyColumn` `key` 欠落、生ログ文字列（`"TAP key=85 action=down"`）のそのまま表示 → `remember`・`key`・人間向け整形。
24. **[P2-24] `MainActivity.kt:76-87` / `HomeScreen.kt:207,220-224`**: `ShortcutNotice` が `HomeScreen` 限定購読のため他タブ移動で撮影結果通知を取りこぼす → `AppScaffold` 側で購読。
25. **[P2-25] 日本語 UI ラベル規約違反・表記揺れ (`app/src/main/res/values/strings.xml`)**:
    - 動詞句・和語 NG: `edit_undo` `"元に戻す"` → `"取消"`、`ai_action_close` `"閉じる"` → `"終了"`/`"完了"`、`edit_brightness` `"明るさ"` → `"明度"`、`settings_input_test_empty` `"受信待ち"` → `"受信待機"`、`settings_input_wear_off` `"取外し"` → `"未装着"`、`edit_crop` `"切抜"` → `"トリミング"`、`edit_video_exporting` `"書出"` → `"出力"`、`edit_video_export_channel` `"動画書出"` → `"動画出力"`、`glasses_side` `"グラス側"` → `"本体側同時削除"`。
    - 定着カタカナ・意味ズレ・表記揺れ: `edit_filter` `"フィルタ"` → `"フィルター"`、`edit_video_pause` `"停止"` → `"一時停止"`、`ai_snack_text_required` `"本文入力"` → `"本文未入力"`、`settings_stream_empty` `"配信先なし"` と `live_stream_empty` `"配信先未登録"` の統一、`接続済` vs `関連付け済み`/`添付済み` の `済`/`済み` 統一。

---

## 3. 修正タスク分割（DeepSeek ワーカー 5 名並列・編集ファイル非重複）

各タスクは **1 人・半日以内** で完結し、**編集対象ファイルが一切重複しない** 設計。

> **タスク間インターフェース契約（2 点のみ）**:
> 1. Task 4 は `LiveLowLightShader` に `fun createRenderEffectOrNull(): RenderEffect?` を追加（既存 `createRenderEffect()` も安全に残すか Task 5 マージ時に統一）。
> 2. Task 2 は `CaptureController.takePhoto(): Boolean` へ変更（戻り値無視の既存呼び出しはソース互換、Task 5 で戻り値を利用）。
> 3. `strings.xml` は **Task 5 のみ** が編集する（Task 1–4 は既存リソースまたはドメイン enum / ログを利用）。

### Task 1: AI・ネットワーク I/O・WebRTC 安定化（実機クラッシュ #2 解消）
- **対応指摘**: P0-01, P0-02, P0-03, P1-01, P1-02, P1-03, P1-04, P2-06, P2-07, P2-08
- **編集ファイル（排他）**:
  - `app/src/main/java/dev/dpvr/g5/ai/**`
  - `app/src/main/java/dev/dpvr/g5/ui/settings/AiSettingsScreen.kt`
  - `app/src/main/java/dev/dpvr/g5/ui/ai/**`
  - `app/src/test/java/dev/dpvr/g5/ai/**`
- **完了条件（機械確認）**:
  1. `./gradlew :app:testDebugUnitTest --tests "dev.dpvr.g5.ai.*"` が全件 PASS（以下を新規追加: 非 ASCII/改行トークンでクラッシュせず `HermesErrorKind.PROTOCOL` を返すテスト、`HermesClient`/`HermesWsClient` のボディ読込が呼び出しスレッド＝Main をブロックせず `Dispatchers.IO` で完了するテスト、`VoiceTurn` 0x97 タイムアウトテスト、`ConversationStore.close()` 後のイベント無反応テスト）。
  2. `grep -rn "newCall(.*).execute()" app/src/main/java/dev/dpvr/g5/ai/` の全呼び出し箇所で `.use {` と `.body?.string()` が同一 `withContext(Dispatchers.IO)` ブロック内にあること。
  3. `./gradlew :app:assembleRelease` が PASS。

### Task 2: BLE・常駐サービス・Core・入力・権限基盤・Manifest/Debug 修正
- **対応指摘**: P0-21, P0-22, P0-23, P0-24, P0-25, P0-26, P0-27, P1-05〜P1-17, P2-01〜P2-05
- **編集ファイル（排他）**:
  - `app/src/main/AndroidManifest.xml`、`app/src/main/res/xml/network_security_config.xml`、`app/proguard-rules.pro`
  - `app/src/main/java/dev/dpvr/g5/debug/**` → `app/src/debug/java/dev/dpvr/g5/debug/**` + `app/src/debug/AndroidManifest.xml`
  - `app/src/main/java/dev/dpvr/g5/proto/**`、`ble/**`、`service/**`、`core/**`、`input/**`
  - `app/src/test/java/dev/dpvr/g5/proto/**`、`core/**`、`input/**`、`service/**`
- **完了条件（機械確認）**:
  1. `./gradlew :app:testDebugUnitTest --tests "dev.dpvr.g5.proto.*" --tests "dev.dpvr.g5.core.*" --tests "dev.dpvr.g5.input.*" --tests "dev.dpvr.g5.service.*"` が全件 PASS（新規追加: `G5FileSync` 破損長/負長/巨大長/オーバーフロー/ヘッダ分断テスト、`GlassRepository` `0x48` 連続別 CMD 応答・`0x53` 電池通知・`parseBattery` 異常値テスト、`Capabilities` `startsWith("T")` テスト、`TapDetector` UP 欠落復帰テスト）。
  2. `grep -rn "G5AdbReceiver" app/src/main/` が 0 件、`grep -rn "RECEIVER_EXPORTED" app/src/main/java/dev/dpvr/g5/{ble,service,input}/` が 0 件、`grep -rn "allowBackup" app/src/main/AndroidManifest.xml` が `false` を含むこと。
  3. `./gradlew :app:assembleRelease` が PASS し、生成された `release/mapping.txt` に `G5AdbReceiver` が含まれないこと。

### Task 3: ライブ配信・RTSP・音声（Stream & Media）全面修正
- **対応指摘**: P0-12〜P0-20, P1-18〜P1-28, P2-09〜P2-12
- **編集ファイル（排他）**:
  - `app/src/main/java/dev/dpvr/g5/stream/**`
  - `app/src/main/java/dev/dpvr/g5/media/**`
  - `app/src/test/java/dev/dpvr/g5/stream/**`、`media/**`
- **完了条件（機械確認）**:
  1. `./gradlew :app:testDebugUnitTest --tests "dev.dpvr.g5.stream.*" --tests "dev.dpvr.g5.media.*"` が全件 PASS（新規追加: `RotationMath.matrix` の NDC `(-1,+1)` 基準 90°/180°/270° 時計回り検証テスト、`csd-0` 連結 SPS+PPS 分割ユーティリティテスト、`LiveStreamer` `deferVideo=true` 時の遅延接続検証テスト、`RtpClock` 逆行・32bit ラップテスト、`OpusHead` 8B `csd-1`/`csd-2` テスト、`G5RtspClient` FU-A 1 バイト/S 欠損テスト）。
  2. `grep -rn "sock!!" app/src/main/java/dev/dpvr/g5/media/` が 0 件、`grep -rn "skipBytes(" app/src/main/java/dev/dpvr/g5/media/` が 0 件、`grep -rn "OpusHead.tags" app/src/main/java/dev/dpvr/g5/media/` が 0 件。
  3. `./gradlew :app:assembleRelease` が PASS。

### Task 4: 写真・動画編集・手ブレ補正・AGSL 再発防止テスト（実機クラッシュ #1 再発防止含む）
- **対応指摘**: P0-04〜P0-11, P1-29〜P1-35, P2-13（edit 関連）, P2-14, P2-15
- **編集ファイル（排他）**:
  - `app/src/main/java/dev/dpvr/g5/edit/**`（`stabilize/**` 含む）
  - `app/src/main/java/dev/dpvr/g5/ui/edit/**`
  - `app/src/test/java/dev/dpvr/g5/edit/**`（新規 `AgslShaderStaticTest.kt` 含む）
- **完了条件（機械確認）**:
  1. `./gradlew :app:testDebugUnitTest --tests "dev.dpvr.g5.edit.*"` が全件 PASS（新規追加: `AgslShaderStaticTest` が全 AGSL 文字列の予約語・`pow(0.0`・uniform 一致を検査、`VideoExportWorker` の `Contrast` 値域 `[-1, 1]` と回転方向 `360 - rot` と `durationMs == 0` クリップ境界の単体テスト、`VideoMotionEstimator` 非単調 PTS クランプと `analysisSize >= 3` のテスト、`PhotoEditGeometry.resizeCrop` 比率維持テスト）。
  2. `grep -rn "coerceIn(0f, 2f)" app/src/main/java/dev/dpvr/g5/edit/` が 0 件、`grep -rn "KEY_MIME)!!" app/src/main/java/dev/dpvr/g5/edit/` が 0 件、`grep -rn "1f / w, 1f / h" app/src/main/java/dev/dpvr/g5/edit/` が 0 件。
  3. `./gradlew :app:assembleRelease` が PASS。

### Task 5: Wi-Fi 転送・ギャラリー・ホーム/ライブ/設定 UI・ラベル統一
- **対応指摘**: P0-28〜P0-33, P1-36〜P1-44, P2-13（`MediaLibrary`/`P2pRetryPolicy`）, P2-16〜P2-25
- **編集ファイル（排他）**:
  - `app/src/main/java/dev/dpvr/g5/wifi/**`
  - `app/src/main/java/dev/dpvr/g5/ui/MediaThumbnail.kt`、`MainActivity.kt`、`AppScaffold.kt`
  - `app/src/main/java/dev/dpvr/g5/ui/gallery/GalleryScreen.kt`、`home/HomeScreen.kt`、`live/LiveScreen.kt`
  - `app/src/main/java/dev/dpvr/g5/ui/settings/**`（**`AiSettingsScreen.kt` を除く**）
  - `app/src/main/res/values/strings.xml`
  - `app/src/test/java/dev/dpvr/g5/wifi/**`、`ui/**`
- **完了条件（機械確認）**:
  1. `./gradlew :app:testDebugUnitTest --tests "dev.dpvr.g5.wifi.*" --tests "dev.dpvr.g5.ui.*"` が全件 PASS（新規追加: `FileListParser` パストラバーサル拒否・`<FILELIST>` 誤マッチ防止・`&amp;lt;` 非二重展開テスト、`P2pRetryPolicy` 0 引数拒否テスト、`SettingsScreen` 既定割当カウントテスト）。
  2. `grep -rn "RECEIVER_EXPORTED" app/src/main/java/dev/dpvr/g5/wifi/` が 0 件、`grep -rn "NEARBY_WIFI_DEVICES" app/src/main/java/dev/dpvr/g5/ui/` が 1 件以上、`grep -rn "takeLast(LOG_TAIL_LINES)" app/src/main/java/dev/dpvr/g5/ui/` が 0 件、`grep -rn "collectAsState()" app/src/main/java/dev/dpvr/g5/ui/live/` が 0 件、`grep -rn "元に戻す\|明るさ\|受信待ち" app/src/main/res/values/strings.xml` が 0 件。
  3. `./gradlew :app:assembleRelease` が PASS。
