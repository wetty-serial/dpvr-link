package dev.dpvr.g5.core

import android.content.Context
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

enum class AuthMode { SESSION_TOKEN, BEARER }
enum class AiMode { CHAINED, LIVE }
enum class StreamProtocol { RTMP, RTSP, SRT }

/** 配信先。key は保存時に Keystore で暗号化する。 */
data class StreamProfile(val name: String, val protocol: StreamProtocol, val url: String, val key: String)

data class Settings(
    val hermesBaseUrl: String = "",
    val hermesToken: String = "",
    val authMode: AuthMode = AuthMode.SESSION_TOKEN,
    val hermesProfile: String = "",
    val aiMode: AiMode = AiMode.CHAINED,
    /** AI の接続先。既定は OpenAI 互換 API。Hermes は上級者向け（既に Hermes を設定済みなら移行で HERMES）。 */
    val aiProvider: AiProvider = AiProvider.OPENAI,
    val openAiBaseUrl: String = "",
    val openAiKey: String = "",
    val openAiModel: String = "",
    val openAiSttModel: String = "whisper-1",
    val streamProfiles: List<StreamProfile> = emptyList(),
    val actionMap: Map<String, GlassAction> = emptyMap(),
    /** ライブ映像の回転（時計回り、0/90/180/270）。未設定は null（機種の縦横撮影設定から決める）。 */
    val liveRotation: Int? = null,
    /** ライブプレビューの暗所補正（表示だけ。録画・配信の画は変えない）。 */
    val liveLowLight: Boolean = false,
    /** ライブの鮮明化（表示・録画・配信）。録画・配信はスマホで再エンコードする */
    val liveEnhance: Boolean = true,
    /** ライブ録画の後処理（手振れ補正＋ノイズ除去）。 */
    val liveStabilize: Boolean = true,
    /** ライブの音声（グラスのマイク音をスマホで鳴らす）。次のプレビュー開始時にも引き継ぐ */
    val liveAudio: Boolean = false,
    /** タップ割当（グラスのタップを MediaSession で受け取る。音楽アプリと競合する）。 */
    val tapCapture: Boolean = false,
    /** 写真の自動取得（充電開始時・未装着が続いたとき）。 */
    val autoSyncPhotos: Boolean = true,
    /** 動画も自動取得する（充電中のときだけ）。 */
    val autoSyncVideos: Boolean = true,
    /** 取得・録画したメディアを複製する SAF フォルダ（ツリー URI）。空なら複製しない。 */
    val exportTreeUri: String = "",
    /** 自動撮影（間隔写真）の間隔（秒）。 */
    val autoPhotoIntervalSec: Int = 60,
    /** 自動撮影（間隔動画）の間隔（秒）。 */
    val autoVideoIntervalSec: Int = 300,
    /** 自動撮影（間隔動画）の 1 本の長さ（秒）。 */
    val autoVideoClipSec: Int = 60,
    /** 自動撮影（無限録画）の合計時間（秒、0 = 無制限）。 */
    val autoInfiniteTotalSec: Int = 0,
    /** 自動撮影（無限録音）の区切り長（秒）。 */
    val autoAudioSegmentSec: Int = 1800,
    /** 自動撮影の電池停止しきい値（%、0 = 解除。1% 以下は常に停止）。 */
    val autoCaptureMinBatteryPercent: Int = 20,
    /** グラス本体のメディア音量（0〜16）。消音中も値を覚えておく。 */
    val glassVolumeMedia: Int = 8,
    /** グラス本体の通知音（シャッター音・ビープ。0〜15）。消音中も値を覚えておく。 */
    val glassVolumeNotify: Int = 1,
    /** グラス本体を消音（メディア音量 0 を維持）する。 */
    val glassVolumeMuted: Boolean = false,
    /** 撮影位置（GPS）の記録とメタデータ書き込み。 */
    val locationLog: Boolean = false,
    /** MCP 連携サーバーの有効／無効（既定 OFF）。 */
    val mcpEnabled: Boolean = false,
    /** MCP 連携の Bearer トークン（保存時は CryptoStore で暗号化）。 */
    val mcpToken: String = "",
    /** 上級者向け機能（AI連携・MCP連携・入力テスト・診断ログ）を表示する。 */
    val advancedEnabled: Boolean = false,
    /** 初回セットアップを完了した。 */
    val firstRunDone: Boolean = false,
    /** 初回セットアップを途中まで進めた（ホームのバナーから再開）。 */
    val firstRunStarted: Boolean = false,
) {
    /** 実際に使う AI の接続先。Hermes は上級者向けスイッチが ON のときだけ。 */
    val effectiveAiProvider: AiProvider
        get() = if (advancedEnabled) aiProvider else AiProvider.OPENAI
}

/**
 * 設定の単一ストア（DataStore Preferences）。トークンと配信キーは平文で置かず
 * CryptoStore（Android Keystore AES-256-GCM）で暗号化した値だけを保存する。
 */
class SettingsRepository private constructor(context: Context) {
    private val store = context.settingsStore
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** ファイル破損は既定値で作り直す（クラッシュさせない）。読めない間も既定値を流し続ける。 */
    val settings: StateFlow<Settings> = store.data
        .catch { emit(emptyPreferences()) }
        .map { it.toSettings() }
        .stateIn(scope, SharingStarted.Eagerly, Settings())

    /** 保存済みの値を読み切って返す（起動直後の [settings] は既定値のことがある）。 */
    suspend fun current(): Settings = store.data.catch { emit(emptyPreferences()) }.first().toSettings()

    suspend fun setHermesBaseUrl(url: String) = store.edit { it[Keys.HERMES_URL] = url }

    suspend fun setHermesToken(token: String) = store.edit {
        it[Keys.HERMES_TOKEN] = if (token.isEmpty()) "" else CryptoStore.encrypt(token)
    }

    suspend fun setAuthMode(mode: AuthMode) = store.edit { it[Keys.AUTH_MODE] = mode.name }

    suspend fun setHermesProfile(profile: String) = store.edit { it[Keys.HERMES_PROFILE] = profile }

    suspend fun setAiMode(mode: AiMode) = store.edit { it[Keys.AI_MODE] = mode.name }

    suspend fun setAiProvider(p: AiProvider) = store.edit { it[Keys.AI_PROVIDER] = p.name }

    /** OpenAI 互換 API の接続先。キーは CryptoStore で暗号化して保存する。 */
    suspend fun setOpenAi(baseUrl: String, key: String, model: String, sttModel: String) = store.edit {
        it[Keys.OPENAI_URL] = baseUrl
        it[Keys.OPENAI_KEY] = if (key.isEmpty()) "" else CryptoStore.encrypt(key)
        it[Keys.OPENAI_MODEL] = model
        it[Keys.OPENAI_STT_MODEL] = sttModel
    }

    suspend fun setStreamProfiles(profiles: List<StreamProfile>) = store.edit {
        it[Keys.STREAM_PROFILES] = profileJson.encodeToString(profiles.map { p -> p.toStored() })
    }

    suspend fun setActionMap(map: Map<String, GlassAction>) = store.edit {
        it[Keys.ACTION_MAP] = encodeActionMap(map)
    }

    suspend fun setLiveRotation(deg: Int) = store.edit {
        it[Keys.LIVE_ROTATION] = LiveRotation.normalize(deg)
    }

    suspend fun setLiveLowLight(on: Boolean) = store.edit { it[Keys.LIVE_LOW_LIGHT] = on }

    suspend fun setLiveEnhance(on: Boolean) = store.edit { it[Keys.LIVE_ENHANCE] = on }

    suspend fun setLiveStabilize(on: Boolean) = store.edit { it[Keys.LIVE_STABILIZE] = on }

    suspend fun setLiveAudio(on: Boolean) = store.edit { it[Keys.LIVE_AUDIO] = on }

    suspend fun setTapCapture(on: Boolean) = store.edit { it[Keys.TAP_CAPTURE] = on }

    suspend fun setAutoSyncPhotos(on: Boolean) = store.edit { it[Keys.AUTO_SYNC_PHOTOS] = on }

    suspend fun setAutoSyncVideos(on: Boolean) = store.edit { it[Keys.AUTO_SYNC_VIDEOS] = on }

    suspend fun setExportTreeUri(uri: String) = store.edit { it[Keys.EXPORT_TREE_URI] = uri }

    suspend fun setAutoPhotoIntervalSec(sec: Int) = store.edit { it[Keys.AUTO_PHOTO_INTERVAL_SEC] = sec }

    suspend fun setAutoVideoIntervalSec(sec: Int) = store.edit { it[Keys.AUTO_VIDEO_INTERVAL_SEC] = sec }

    suspend fun setAutoVideoClipSec(sec: Int) = store.edit { it[Keys.AUTO_VIDEO_CLIP_SEC] = sec }

    suspend fun setAutoInfiniteTotalSec(sec: Int) = store.edit { it[Keys.AUTO_INFINITE_TOTAL_SEC] = sec }

    suspend fun setAutoAudioSegmentSec(sec: Int) = store.edit { it[Keys.AUTO_AUDIO_SEGMENT_SEC] = sec }

    /** 電池停止しきい値（%、0 = 解除）。UI の段階値に合わせて 0..50 に丸める。 */
    suspend fun setAutoCaptureMinBatteryPercent(percent: Int) = store.edit {
        it[Keys.AUTO_CAPTURE_MIN_BATTERY_PERCENT] = percent.coerceIn(0, 50)
    }

    /** グラスのメディア音量（0〜16）。 */
    suspend fun setGlassVolumeMedia(value: Int) = store.edit {
        it[Keys.GLASS_VOLUME_MEDIA] = value.coerceIn(0, 16)
    }

    /** グラスの通知音（シャッター音・ビープ。0〜15）。 */
    suspend fun setGlassVolumeNotify(value: Int) = store.edit {
        it[Keys.GLASS_VOLUME_NOTIFY] = value.coerceIn(0, 15)
    }

    /** グラスの消音（true の間はメディア音量と通知音を 0 に保つ）。 */
    suspend fun setGlassVolumeMuted(muted: Boolean) = store.edit { it[Keys.GLASS_VOLUME_MUTED] = muted }

    /** 撮影位置の記録とメタデータ書き込みの有効／無効。 */
    suspend fun setLocationLog(on: Boolean) = store.edit { it[Keys.LOCATION_LOG] = on }

    /** MCP 連携の有効／無効。初回 ON 時にトークン未発行なら 32 バイト乱数で生成して暗号化保存する。 */
    suspend fun setMcpEnabled(on: Boolean) = store.edit { prefs ->
        prefs[Keys.MCP_ENABLED] = on
        if (on && CryptoStore.decrypt(prefs[Keys.MCP_TOKEN].orEmpty()).isEmpty()) {
            val token = dev.dpvr.g5.mcp.McpAuth.generateToken()
            prefs[Keys.MCP_TOKEN] = CryptoStore.encrypt(token)
        }
    }

    /** MCP 連携の Bearer トークンを再発行して暗号化保存する。 */
    suspend fun regenerateMcpToken(): String {
        val token = dev.dpvr.g5.mcp.McpAuth.generateToken()
        store.edit { it[Keys.MCP_TOKEN] = CryptoStore.encrypt(token) }
        return token
    }

    /** NONE も明示的に保存する（既定割当を打ち消せるようにするため、消してしまうと既定に戻る）。 */
    suspend fun setAction(input: String, action: GlassAction) = store.edit { prefs ->
        prefs[Keys.ACTION_MAP] = encodeActionMap(prefs.actionMap() + (input to action))
    }

    /** 上級者向け機能の表示切り替え。 */
    suspend fun setAdvancedEnabled(on: Boolean) = store.edit { it[Keys.ADVANCED_ENABLED] = on }

    /** 初回セットアップの完了。完了したら再開バナーは出さない。 */
    suspend fun setFirstRunDone(done: Boolean) = store.edit { prefs ->
        prefs[Keys.FIRST_RUN_DONE] = done
        if (done) prefs[Keys.FIRST_RUN_STARTED] = false
    }

    /** 初回セットアップの途中離脱（ホームの再開バナー用）。 */
    suspend fun setFirstRunStarted(started: Boolean) = store.edit { it[Keys.FIRST_RUN_STARTED] = started }

    /**
     * 上級者向け機能の移行（1 回だけ）。既に Hermes の URL を設定している、または MCP 連携が ON の
     * 利用者は、機能を隠さないよう自動で ON にする。未設定の利用者は既定の OFF のまま。
     */
    suspend fun migrateAdvancedOnce() = store.edit { prefs ->
        if (prefs[Keys.ADVANCED_MIGRATED] == true) return@edit
        if (!prefs[Keys.HERMES_URL].isNullOrBlank() || prefs[Keys.MCP_ENABLED] == true) {
            prefs[Keys.ADVANCED_ENABLED] = true
        }
        prefs[Keys.ADVANCED_MIGRATED] = true
    }

    private fun Preferences.toSettings() = Settings(
        hermesBaseUrl = this[Keys.HERMES_URL].orEmpty(),
        hermesToken = CryptoStore.decrypt(this[Keys.HERMES_TOKEN].orEmpty()),
        authMode = enumOr(this[Keys.AUTH_MODE], AuthMode.SESSION_TOKEN),
        hermesProfile = this[Keys.HERMES_PROFILE].orEmpty(),
        aiMode = enumOr(this[Keys.AI_MODE], AiMode.CHAINED),
        // 未保存なら、Hermes を設定済みの人は Hermes のまま（移行）、それ以外は OpenAI 互換
        aiProvider = this[Keys.AI_PROVIDER]?.let { enumOr(it, AiProvider.OPENAI) }
            ?: if (this[Keys.HERMES_URL].isNullOrBlank()) AiProvider.OPENAI else AiProvider.HERMES,
        openAiBaseUrl = this[Keys.OPENAI_URL].orEmpty(),
        openAiKey = CryptoStore.decrypt(this[Keys.OPENAI_KEY].orEmpty()),
        openAiModel = this[Keys.OPENAI_MODEL].orEmpty(),
        openAiSttModel = this[Keys.OPENAI_STT_MODEL]?.takeIf { it.isNotBlank() } ?: "whisper-1",
        streamProfiles = decodeProfiles(this[Keys.STREAM_PROFILES]),
        actionMap = actionMap(),
        liveRotation = this[Keys.LIVE_ROTATION],
        liveLowLight = this[Keys.LIVE_LOW_LIGHT] ?: false,
        liveEnhance = this[Keys.LIVE_ENHANCE] ?: true,
        liveStabilize = this[Keys.LIVE_STABILIZE] ?: true,
        liveAudio = this[Keys.LIVE_AUDIO] ?: false,
        tapCapture = this[Keys.TAP_CAPTURE] ?: false,
        autoSyncPhotos = this[Keys.AUTO_SYNC_PHOTOS] ?: true,
        autoSyncVideos = this[Keys.AUTO_SYNC_VIDEOS] ?: true,
        exportTreeUri = this[Keys.EXPORT_TREE_URI].orEmpty(),
        autoPhotoIntervalSec = this[Keys.AUTO_PHOTO_INTERVAL_SEC] ?: 60,
        autoVideoIntervalSec = this[Keys.AUTO_VIDEO_INTERVAL_SEC] ?: 300,
        autoVideoClipSec = this[Keys.AUTO_VIDEO_CLIP_SEC] ?: 60,
        autoInfiniteTotalSec = this[Keys.AUTO_INFINITE_TOTAL_SEC] ?: 0,
        autoAudioSegmentSec = this[Keys.AUTO_AUDIO_SEGMENT_SEC] ?: 1800,
        autoCaptureMinBatteryPercent = this[Keys.AUTO_CAPTURE_MIN_BATTERY_PERCENT] ?: 20,
        glassVolumeMedia = (this[Keys.GLASS_VOLUME_MEDIA] ?: 8).coerceIn(0, 16),
        glassVolumeNotify = (this[Keys.GLASS_VOLUME_NOTIFY] ?: 1).coerceIn(0, 15),
        glassVolumeMuted = this[Keys.GLASS_VOLUME_MUTED] ?: false,
        locationLog = this[Keys.LOCATION_LOG] ?: false,
        mcpEnabled = this[Keys.MCP_ENABLED] ?: false,
        mcpToken = CryptoStore.decrypt(this[Keys.MCP_TOKEN].orEmpty()),
        advancedEnabled = this[Keys.ADVANCED_ENABLED] ?: false,
        firstRunDone = this[Keys.FIRST_RUN_DONE] ?: false,
        firstRunStarted = this[Keys.FIRST_RUN_STARTED] ?: false,
    )

    private fun Preferences.actionMap(): Map<String, GlassAction> = decodeActionMap(this[Keys.ACTION_MAP])

    private fun decodeProfiles(raw: String?): List<StreamProfile> {
        if (raw.isNullOrEmpty()) return emptyList()
        val stored = runCatching { profileJson.decodeFromString<List<StoredProfile>>(raw) }.getOrNull() ?: return emptyList()
        return stored.map { StreamProfile(it.name, it.protocol, it.url, CryptoStore.decrypt(it.keyEnc)) }
    }

    private fun StreamProfile.toStored() = StoredProfile(name, protocol, url, if (key.isEmpty()) "" else CryptoStore.encrypt(key))

    private object Keys {
        val HERMES_URL = stringPreferencesKey("hermes_base_url")
        val HERMES_TOKEN = stringPreferencesKey("hermes_token_enc")
        val AUTH_MODE = stringPreferencesKey("hermes_auth_mode")
        val HERMES_PROFILE = stringPreferencesKey("hermes_profile")
        val AI_MODE = stringPreferencesKey("ai_mode")
        val AI_PROVIDER = stringPreferencesKey("ai_provider")
        val OPENAI_URL = stringPreferencesKey("openai_base_url")
        val OPENAI_KEY = stringPreferencesKey("openai_key_enc")
        val OPENAI_MODEL = stringPreferencesKey("openai_model")
        val OPENAI_STT_MODEL = stringPreferencesKey("openai_stt_model")
        val STREAM_PROFILES = stringPreferencesKey("stream_profiles_json")
        val ACTION_MAP = stringPreferencesKey("action_map_json")
        val LIVE_ROTATION = intPreferencesKey("live_rotation")
        val LIVE_LOW_LIGHT = booleanPreferencesKey("live_low_light")
        val LIVE_ENHANCE = booleanPreferencesKey("live_enhance")
        val LIVE_STABILIZE = booleanPreferencesKey("live_stabilize")
        val LIVE_AUDIO = booleanPreferencesKey("live_audio")
        val TAP_CAPTURE = booleanPreferencesKey("tap_capture")
        val AUTO_SYNC_PHOTOS = booleanPreferencesKey("auto_sync_photos")
        val AUTO_SYNC_VIDEOS = booleanPreferencesKey("auto_sync_videos")
        val EXPORT_TREE_URI = stringPreferencesKey("export_tree_uri")
        val AUTO_PHOTO_INTERVAL_SEC = intPreferencesKey("auto_photo_interval_sec")
        val AUTO_VIDEO_INTERVAL_SEC = intPreferencesKey("auto_video_interval_sec")
        val AUTO_VIDEO_CLIP_SEC = intPreferencesKey("auto_video_clip_sec")
        val AUTO_INFINITE_TOTAL_SEC = intPreferencesKey("auto_infinite_total_sec")
        val AUTO_AUDIO_SEGMENT_SEC = intPreferencesKey("auto_audio_segment_sec")
        val AUTO_CAPTURE_MIN_BATTERY_PERCENT = intPreferencesKey("auto_capture_min_battery_percent")
        val GLASS_VOLUME_MEDIA = intPreferencesKey("glass_volume_media")
        val GLASS_VOLUME_NOTIFY = intPreferencesKey("glass_volume_notify")
        val GLASS_VOLUME_MUTED = booleanPreferencesKey("glass_volume_muted")
        val LOCATION_LOG = booleanPreferencesKey("location_log")
        val MCP_ENABLED = booleanPreferencesKey("mcp_enabled")
        val MCP_TOKEN = stringPreferencesKey("mcp_token_enc")
        val ADVANCED_ENABLED = booleanPreferencesKey("advanced_enabled")
        val ADVANCED_MIGRATED = booleanPreferencesKey("advanced_migrated")
        val FIRST_RUN_DONE = booleanPreferencesKey("first_run_done")
        val FIRST_RUN_STARTED = booleanPreferencesKey("first_run_started")
    }

    @Serializable
    private data class StoredProfile(val name: String, val protocol: StreamProtocol, val url: String, val keyEnc: String)

    companion object {
        @Volatile private var instance: SettingsRepository? = null

        fun get(context: Context): SettingsRepository =
            instance ?: synchronized(this) {
                instance ?: SettingsRepository(context.applicationContext).also { instance = it }
            }
    }
}

private val Context.settingsStore by preferencesDataStore(
    name = "settings",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)

private val profileJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

private inline fun <reified T : Enum<T>> enumOr(value: String?, default: T): T =
    value?.let { runCatching { enumValueOf<T>(it) }.getOrNull() } ?: default

/** AI の接続先。 */
enum class AiProvider { OPENAI, HERMES }
