package dev.dpvr.g5.ui.ai

import android.app.Application
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import dev.dpvr.g5.ai.AiRuntime
import dev.dpvr.g5.ai.ChatSessionState
import dev.dpvr.g5.ai.HermesProfile
import dev.dpvr.g5.ai.HermesSession
import dev.dpvr.g5.ai.LiveTranscriptFragment
import dev.dpvr.g5.ai.LiveVoiceState
import dev.dpvr.g5.ai.VoiceTurnState
import dev.dpvr.g5.core.AiMode
import dev.dpvr.g5.core.SettingsRepository
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * AI 画面の ViewModel。実体（[ConversationStore]・[VoiceTurn]・[LiveVoice]）は常駐サービスの
 * [AiRuntime] が所有するので、ここは同じ StateFlow を購読して操作を委譲するだけ
 * （画面が無くなってもウェイクワード・INVOKE_AI が動く）。
 */
class AiViewModel(private val app: Application) : AndroidViewModel(app) {
    private val repository = SettingsRepository.get(app)

    val configured: StateFlow<Boolean> = AiRuntime.configured
    val aiMode: StateFlow<AiMode> = AiRuntime.aiMode
    val chat: StateFlow<ChatSessionState> = AiRuntime.chat
    val voice: StateFlow<VoiceTurnState> = AiRuntime.voice
    val live: StateFlow<LiveVoiceState> = AiRuntime.live
    val captions: StateFlow<List<LiveTranscriptFragment>> = AiRuntime.captions
    val muted: StateFlow<Boolean> = AiRuntime.muted

    /** 会話相手のプロファイル名（空 = Hermes の既定プロファイル）。 */
    /** 会話相手の表示名（Hermes はプロファイル、OpenAI 互換はモデル名）。 */
    val profile: StateFlow<String> = repository.settings.map(::partnerLabel)
        .stateIn(viewModelScope, SharingStarted.Eagerly, partnerLabel(repository.settings.value))

    /** Hermes 方式か（ライブ・プロファイル切替・ID コピーは Hermes だけ）。 */
    val hermes: StateFlow<Boolean> = repository.settings.map { it.effectiveAiProvider == dev.dpvr.g5.core.AiProvider.HERMES }
        .stateIn(viewModelScope, SharingStarted.Eagerly, repository.settings.value.effectiveAiProvider == dev.dpvr.g5.core.AiProvider.HERMES)

    private fun partnerLabel(s: dev.dpvr.g5.core.Settings): String =
        if (s.effectiveAiProvider == dev.dpvr.g5.core.AiProvider.HERMES) s.hermesProfile else s.openAiModel

    init {
        // 常駐サービスが未起動でも画面から使えるようにする（二重起動は無害）
        AiRuntime.start(app)
    }

    fun newSession() = AiRuntime.newSession()

    fun resume(storedId: String, title: String) = AiRuntime.resume(storedId, title)

    fun send(text: String) = AiRuntime.send(text)

    fun attachImage() = AiRuntime.attachImage()

    /** 添付画像の指定位置を取り除く。 */
    fun removePendingImageAt(index: Int) = AiRuntime.removePendingImageAt(index)

    /** 添付画像の取消（§3 U10-④）。 */
    fun clearPendingImage() = AiRuntime.clearPendingImage()

    /** モードチップの押下で `音声入力` ⇔ `ライブ` を切替え、設定へ永続化する（§3 U10-②）。 */
    fun toggleAiMode() {
        val next = if (aiMode.value == AiMode.LIVE) AiMode.CHAINED else AiMode.LIVE
        viewModelScope.launch { repository.setAiMode(next) }
    }

    /** プロファイル選択用。失敗は null。 */
    suspend fun profiles(): List<HermesProfile>? = AiRuntime.profiles()

    /** 会話相手を切り替える（保存すると AiRuntime が作り直され、新しい会話になる）。 */
    fun setProfile(name: String) {
        viewModelScope.launch { repository.setHermesProfile(name) }
    }

    /** 履歴シート用。失敗は null。 */
    suspend fun history(): List<HermesSession>? = AiRuntime.history()

    /** コピー対象の永続セッション ID。 */
    fun storedId(): String? = AiRuntime.storedId()

    fun clearError() = AiRuntime.clearError()

    fun voiceToggle() = AiRuntime.voiceToggle()

    fun stopPlayback() = AiRuntime.stopPlayback()

    fun liveStart() = AiRuntime.liveStart()

    fun liveStop() = AiRuntime.liveStop()

    fun liveToggle() = AiRuntime.liveToggle()

    fun liveMute(muted: Boolean) = AiRuntime.liveMute(muted)

    companion object {
        fun factory(context: Context): ViewModelProvider.Factory = viewModelFactory {
            initializer { AiViewModel(context.applicationContext as Application) }
        }
    }
}
