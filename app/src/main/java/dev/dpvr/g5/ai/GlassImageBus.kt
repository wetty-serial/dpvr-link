package dev.dpvr.g5.ai

import dev.dpvr.g5.core.CaptureController
import io.github.wettyserial.g5.G5Log
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull

/** aa15 で組み立て終わった画像（種別 1/2/3）。[complete] が false ならデータ通知が抜けている。 */
data class GlassImage(val type: Int, val data: ByteArray, val complete: Boolean = true)

/**
 * 0x22 0x31 で撮らせた aa15 画像を、aa15 組み立て（G5FileSync）から AI 添付・MCP へ渡すバス。
 * G5ConnectionService が [publish] し、AI・MCP が [capture] で撮って待つ。
 */
object GlassImageBus {
    private val channel = Channel<GlassImage>(capacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** 組み立て済み画像を流す（aa15 種別 2 = HD 画像）。 */
    fun publish(type: Int, data: ByteArray, complete: Boolean = true) {
        channel.trySend(GlassImage(type, data, complete))
    }

    /**
     * 0x22 0x31 で撮らせて種別 2 の JPEG を待つ。グラスは再送しないので、抜けのある画像は撮り直す
     * （0x31 はグラスに保存しないため撮り直しで何も増えない）。[attempts] 回とも抜けたら最後の画像を返す。
     * 撮影コマンドを送れない・タイムアウトで null。
     */
    suspend fun capture(timeoutMs: Long = 15_000, attempts: Int = 3): GlassImage? {
        var last: GlassImage? = null
        repeat(attempts) { i ->
            while (channel.tryReceive().isSuccess) Unit
            if (!CaptureController.photoForAi()) return last
            val img = awaitJpeg(timeoutMs) ?: return last
            if (img.complete) return img
            G5Log.i("AA15 incomplete jpeg bytes=${img.data.size} attempt=${i + 1}/$attempts")
            last = img
        }
        return last
    }

    private suspend fun awaitJpeg(timeoutMs: Long): GlassImage? = withTimeoutOrNull(timeoutMs) {
        var found: GlassImage? = null
        while (found == null) {
            val image = channel.receive()
            if (image.type == 2 && isJpeg(image.data)) found = image
        }
        found
    }

    private fun isJpeg(data: ByteArray): Boolean =
        data.size > 2 && data[0] == 0xFF.toByte() && data[1] == 0xD8.toByte()
}
