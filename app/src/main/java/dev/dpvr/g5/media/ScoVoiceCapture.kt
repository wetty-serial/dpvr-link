package dev.dpvr.g5.media

import android.content.Context
import dev.dpvr.g5.ai.VoiceCapture
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/** [VoiceCapture] の実体: グラス SCO（無ければ端末マイク）＋ VAD で WAV を取る。 */
class ScoVoiceCapture(private val context: Context) : VoiceCapture {
    override suspend fun capture(): ByteArray? = suspendCancellableCoroutine { cont ->
        // コルーチンがキャンセルされたら SCO 録音も止める（止めないと最大 30 秒マイクが開いたまま）
        cont.invokeOnCancellation { G5AudioCapture.stop() }
        G5AudioCapture.captureVadAsync(context) { wav ->
            if (cont.isActive) cont.resume(wav)
        }
    }

    override fun stop() {
        G5AudioCapture.stop()
    }
}
