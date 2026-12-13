package dev.dpvr.g5.ai

import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import dev.dpvr.g5.media.Wav
import io.github.wettyserial.g5.G5Log
import java.io.File
import java.util.Locale
import java.util.UUID
import kotlin.coroutines.resume
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/** API の文字起こし（/audio/transcriptions）。使えない接続先では [fallback]（端末の音声認識）へ。 */
class OpenAiTranscriber(
    private val client: OpenAiClient,
    private val fallback: VoiceTranscriber?,
) : VoiceTranscriber {
    override suspend fun transcribe(wav: ByteArray): String {
        val result = client.transcribe(wav)
        result.getOrNull()?.let { return it }
        val reason = result.exceptionOrNull()?.message ?: "文字起こしに失敗"
        G5Log.i("AI stt fallback: $reason")
        return fallback?.transcribe(wav) ?: throw IllegalStateException(reason)
    }
}

/** 端末の音声認識に、録った WAV をそのまま流し込む（Android 13 以上の EXTRA_AUDIO_SOURCE）。 */
class AndroidTranscriber(private val context: Context) : VoiceTranscriber {
    override suspend fun transcribe(wav: ByteArray): String = withContext(Dispatchers.Main) {
        val recognizer = if (SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) {
            SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
        } else {
            SpeechRecognizer.createSpeechRecognizer(context)
        }
        val (read, write) = ParcelFileDescriptor.createPipe()
        try {
            // 端末内認識（Soda）は音声ファイル入力だと最終結果が空のことがある（実機 2026-12-13）。途中結果の最後を控える
            var lastPartial = ""
            suspendCancellableCoroutine { cont ->
                recognizer.setRecognitionListener(object : RecognitionListener {
                    override fun onResults(results: Bundle?) {
                        val final = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                        val text = final.ifBlank { lastPartial }
                        G5Log.i("AI device stt final=${final.length} partial=${lastPartial.length}")
                        if (cont.isActive) cont.resume(text)
                    }

                    override fun onError(error: Int) {
                        G5Log.i("AI device stt error=$error")
                        // 7 = 聞き取れない（発話なし）。空文字で返す
                        if (cont.isActive) cont.resume(lastPartial)
                    }

                    override fun onReadyForSpeech(params: Bundle?) = Unit
                    override fun onBeginningOfSpeech() = Unit
                    override fun onRmsChanged(rmsdB: Float) = Unit
                    override fun onBufferReceived(buffer: ByteArray?) = Unit
                    override fun onEndOfSpeech() = Unit
                    override fun onPartialResults(partialResults: Bundle?) {
                        partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                            ?.takeIf { it.isNotBlank() }?.let { lastPartial = it }
                    }
                    override fun onSegmentResults(segmentResults: Bundle) {
                        G5Log.i("AI device stt segment")
                    }
                    override fun onEvent(eventType: Int, params: Bundle?) = Unit
                })
                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ja-JP")
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, read)
                    putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                    putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                    putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, Wav.RATE)
                }
                recognizer.startListening(intent)
                // PCM（WAV ヘッダの後ろ）を別スレッドで書いて閉じる＝音声の終わり
                Thread {
                    runCatching {
                        ParcelFileDescriptor.AutoCloseOutputStream(write).use { out ->
                            out.write(wav, Wav.HEADER_BYTES.coerceAtMost(wav.size), (wav.size - Wav.HEADER_BYTES).coerceAtLeast(0))
                        }
                    }
                }.start()
                cont.invokeOnCancellation { recognizer.cancel() }
            }
        } finally {
            recognizer.destroy()
            runCatching { read.close() }
        }
    }
}

/** 端末の読み上げ（TextToSpeech）で WAV を作る。 */
class AndroidSynthesizer(private val context: Context) : VoiceSynthesizer {
    private var tts: TextToSpeech? = null
    private var ready: CompletableDeferred<Boolean>? = null

    private suspend fun engine(): TextToSpeech? = withContext(Dispatchers.Main) {
        val wait = ready ?: CompletableDeferred<Boolean>().also { d ->
            ready = d
            tts = TextToSpeech(context.applicationContext) { status ->
                d.complete(status == TextToSpeech.SUCCESS)
            }
        }
        if (wait.await()) tts?.also { it.language = Locale.JAPAN } else null
    }

    override suspend fun speak(text: String): VoiceAudio? {
        if (text.isBlank()) return null
        val engine = engine() ?: return null
        val file = File(context.cacheDir, "tts-${UUID.randomUUID()}.wav")
        val id = UUID.randomUUID().toString()
        val ok = suspendCancellableCoroutine { cont ->
            engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) = Unit
                override fun onDone(utteranceId: String?) {
                    if (utteranceId == id && cont.isActive) cont.resume(true)
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    if (utteranceId == id && cont.isActive) cont.resume(false)
                }

                override fun onError(utteranceId: String?, errorCode: Int) {
                    if (utteranceId == id && cont.isActive) cont.resume(false)
                }
            })
            if (engine.synthesizeToFile(text, null, file, id) != TextToSpeech.SUCCESS && cont.isActive) cont.resume(false)
            cont.invokeOnCancellation { engine.stop() }
        }
        return withContext(Dispatchers.IO) {
            try {
                if (ok && file.length() > 0) VoiceAudio(file.readBytes(), "audio/wav") else null
            } finally {
                file.delete()
            }
        }
    }

    fun shutdown() {
        tts?.shutdown()
        tts = null
        ready = null
    }
}

/** 音声入力の 1 ターンを会話の相手（[ChatBackend]）へ送る。 */
class BackendVoiceChat(private val backend: ChatBackend) : VoiceChat {
    override suspend fun submit(text: String, onDelta: (String) -> Unit): String =
        backend.submitVoice(text, onDelta)
            ?: throw IllegalStateException(backend.state.value.error ?: "turn failed")
}
