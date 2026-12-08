package dev.dpvr.g5.ai

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull

/** aa15 で組み立て終わった画像（種別 1/2/3）。 */
data class GlassImage(val type: Int, val data: ByteArray)

/**
 * 0x22 0x31 で撮らせた aa15 画像を、aa15 組み立て（G5FileSync）から AI 添付へ渡すバス。
 * G5ConnectionService が [publish] し、ConversationStore が [awaitJpeg] で待つ。
 */
object GlassImageBus {
    private val channel = Channel<GlassImage>(capacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** 組み立て済み画像を流す（aa15 種別 2 = HD 画像）。 */
    fun publish(type: Int, data: ByteArray) {
        channel.trySend(GlassImage(type, data))
    }

    /** 撮影要求の直前に呼び、前回の取りこぼしを捨てる。 */
    fun clearBuffered() {
        while (channel.tryReceive().isSuccess) Unit
    }

    /** 種別 2 の JPEG が届くまで待つ。タイムアウト・破棄で null。 */
    suspend fun awaitJpeg(timeoutMs: Long = 15_000): ByteArray? = withTimeoutOrNull(timeoutMs) {
        var found: ByteArray? = null
        while (found == null) {
            val image = channel.receive()
            if (image.type == 2 && isJpeg(image.data)) found = image.data
        }
        found
    }

    private fun isJpeg(data: ByteArray): Boolean =
        data.size > 2 && data[0] == 0xFF.toByte() && data[1] == 0xD8.toByte()
}
