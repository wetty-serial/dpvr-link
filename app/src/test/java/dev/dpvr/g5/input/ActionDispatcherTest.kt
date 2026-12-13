package dev.dpvr.g5.input

import dev.dpvr.g5.core.GlassAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ActionDispatcherTest {

    private val performed = mutableListOf<GlassAction>()
    private val sink = ActionSink { performed.add(it) }
    private val noMapping = ActionMapping { emptyMap() }

    @Test
    fun defaultMappingInvokesAiForWakeWord() {
        ActionDispatcher(noMapping, sink).dispatch(InputEvent.WAKE_WORD)
        assertEquals(listOf(GlassAction.INVOKE_AI), performed)
    }

    @Test
    fun defaultMappingLeavesOtherInputsAsNone() {
        val d = ActionDispatcher(noMapping, sink)
        d.dispatch(InputEvent.GLASS_PHOTO)
        d.dispatch(InputEvent.MEDIA_PLAY_PAUSE_SINGLE)
        d.dispatch(InputEvent.NOD)
        assertTrue(performed.isEmpty())
    }

    @Test
    fun customMappingOverridesDefault() {
        val table = mapOf(
            InputEvent.WAKE_WORD.id to GlassAction.TOGGLE_VIDEO,
            InputEvent.MEDIA_NEXT_DOUBLE.id to GlassAction.TAKE_PHOTO,
        )
        val d = ActionDispatcher({ table }, sink)
        d.dispatch(InputEvent.WAKE_WORD)
        d.dispatch(InputEvent.MEDIA_NEXT_DOUBLE)
        assertEquals(listOf(GlassAction.TOGGLE_VIDEO, GlassAction.TAKE_PHOTO), performed)
    }

    @Test
    fun noneActionDoesNothing() {
        val table = mapOf(InputEvent.WAKE_WORD.id to GlassAction.NONE)
        ActionDispatcher({ table }, sink).dispatch(InputEvent.WAKE_WORD)
        assertTrue(performed.isEmpty())
    }
}
