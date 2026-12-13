package dev.dpvr.g5.media

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import dev.dpvr.g5.ai.VoiceAudio
import dev.dpvr.g5.ai.VoicePlayer
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * TTS 音声の再生。SCO を解放して MODE_NORMAL に戻してから A2DP で鳴らす（設計 §7.4-4）。
 * 0x51・停止ボタン・画面離脱で [stop] すると即座に止める。
 *
 * [play] は Main、[stop] は BLE 通知スレッドからも来る。状態は [lock] で直列化し、
 * 古い MediaPlayer の完了リスナが新しい再生を止めないよう `player === mp` を確認する。
 */
class MediaAudioPlayer(private val context: Context) : VoicePlayer {
    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var player: MediaPlayer? = null
    private var file: File? = null
    private var playToken = 0L

    @Volatile private var playing = false

    override val isPlaying: Boolean get() = playing

    override fun play(audio: VoiceAudio, onDone: () -> Unit) {
        stop()
        releaseCommunicationDevice()
        val token = synchronized(lock) { ++playToken }
        playing = true
        // ファイル書き出しは IO へ逃がし、prepareAsync でメインスレッドを塞がない
        scope.launch {
            val target = File(context.cacheDir, "tts-${System.currentTimeMillis()}-$token.${extension(audio.mimeType)}")
            var created: MediaPlayer? = null
            try {
                target.writeBytes(audio.bytes)
                if (synchronized(lock) { playToken != token }) {
                    runCatching { target.delete() }
                    return@launch
                }
                val mp = MediaPlayer()
                created = mp
                // 準備中に stop() されたら負けたと分かるよう、先に現在の再生として登録しておく
                val accepted = synchronized(lock) {
                    if (playToken != token) {
                        false
                    } else {
                        player = mp
                        file = target
                        true
                    }
                }
                if (!accepted) {
                    runCatching { mp.release() }
                    runCatching { target.delete() }
                    return@launch
                }
                mp.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                mp.setDataSource(target.absolutePath)
                mp.setOnPreparedListener { readyMp ->
                    // 準備中に stop() されたら鳴らさずに解放する
                    if (synchronized(lock) { player !== readyMp || playToken != token }) {
                        runCatching { readyMp.release() }
                        runCatching { target.delete() }
                        return@setOnPreparedListener
                    }
                    try {
                        readyMp.start()
                    } catch (_: Exception) {
                        if (synchronized(lock) { player === readyMp }) {
                            playing = false
                            stop()
                        }
                        onDone()
                    }
                }
                mp.setOnCompletionListener {
                    if (synchronized(lock) { player === mp }) {
                        playing = false
                        stop()
                    }
                    onDone()
                }
                mp.setOnErrorListener { _, _, _ ->
                    if (synchronized(lock) { player === mp }) {
                        playing = false
                        stop()
                    }
                    onDone()
                    true
                }
                mp.prepareAsync()
            } catch (_: Exception) {
                runCatching { created?.release() }
                runCatching { target.delete() }
                if (synchronized(lock) { playToken == token }) {
                    playing = false
                    stop()
                    onDone()
                }
            }
        }
    }

    override fun stop() {
        val mp: MediaPlayer?
        val f: File?
        synchronized(lock) {
            playToken++
            mp = player
            f = file
            player = null
            file = null
        }
        playing = false
        try { if (mp?.isPlaying == true) mp.stop() } catch (_: Exception) {}
        try { mp?.release() } catch (_: Exception) {}
        runCatching { f?.delete() }
    }

    /** SCO を解放して A2DP へ戻す。再生前に必ず通す。 */
    private fun releaseCommunicationDevice() {
        val am = context.getSystemService(AudioManager::class.java)
        try { am.clearCommunicationDevice() } catch (_: Exception) {}
        try { am.mode = AudioManager.MODE_NORMAL } catch (_: Exception) {}
    }

    private fun extension(mimeType: String): String = when {
        mimeType.contains("mpeg") || mimeType.contains("mp3") -> "mp3"
        mimeType.contains("ogg") -> "ogg"
        mimeType.contains("wav") -> "wav"
        mimeType.contains("flac") -> "flac"
        mimeType.contains("mp4") || mimeType.contains("aac") -> "m4a"
        else -> "mp3"
    }
}
