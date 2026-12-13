package dev.dpvr.g5.ai

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ConversationStoreTest {
    /** ネットワークに出ない WS クライアントと、テストが直接流せるイベント列で作る。 */
    private fun TestScope.store(events: MutableSharedFlow<HermesEvent>): ConversationStore {
        val config = HermesConfig("http://hermes.test/", "tok-123")
        return ConversationStore(
            rest = HermesClient(config),
            ws = HermesWsClient(config),
            scope = this,
            glassImage = { null },
            events = events,
        )
    }

    @Test
    fun `close stops reacting to websocket events`() = runTest {
        val events = MutableSharedFlow<HermesEvent>(extraBufferCapacity = 8)
        val store = store(events)
        runCurrent()

        events.emit(HermesEvent.SessionError("rt-1", "bang"))
        runCurrent()
        assertEquals("bang", store.state.value.error)

        store.clearError()
        store.close()
        runCurrent()
        events.emit(HermesEvent.SessionError("rt-1", "again"))
        runCurrent()

        assertNull(store.state.value.error)
    }

    @Test
    fun `chat messages compare image bytes by content`() {
        val first = ChatMessage(1, ChatRole.USER, "hi", byteArrayOf(1, 2, 3))
        val same = ChatMessage(1, ChatRole.USER, "hi", byteArrayOf(1, 2, 3))
        val other = ChatMessage(2, ChatRole.USER, "hi", byteArrayOf(1, 2, 3))

        assertEquals(first, same)
        assertEquals(first.hashCode(), same.hashCode())
        assertEquals(false, first == other)
    }

    @Test
    fun `session state compares the pending image by content`() {
        val first = ChatSessionState(title = "t", pendingImage = byteArrayOf(9, 8))
        val same = ChatSessionState(title = "t", pendingImage = byteArrayOf(9, 8))

        assertEquals(first, same)
        assertEquals(first.hashCode(), same.hashCode())
    }

    @Test
    fun `attachLocalImages and removePendingImageAt manage multiple pending images`() = runTest {
        val events = MutableSharedFlow<HermesEvent>(extraBufferCapacity = 8)
        val store = store(events)
        runCurrent()

        store.attachLocalImages(listOf(byteArrayOf(1), byteArrayOf(2), byteArrayOf(3)))
        assertEquals(3, store.state.value.allPendingImages.size)
        assertEquals(1.toByte(), store.state.value.pendingImage?.first())

        store.removePendingImageAt(0)
        assertEquals(2, store.state.value.allPendingImages.size)
        assertEquals(2.toByte(), store.state.value.pendingImage?.first())

        store.clearPendingImage()
        assertEquals(0, store.state.value.allPendingImages.size)
        assertNull(store.state.value.pendingImage)
        store.close()
    }
}
