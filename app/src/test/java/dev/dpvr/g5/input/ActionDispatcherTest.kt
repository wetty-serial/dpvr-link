package dev.dpvr.g5.input

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ActionDispatcherTest {

    private val performed = mutableListOf<String>()
    private val sink = ActionSink { performed.add(it) }
    private val noMapping = ActionMapping { emptyMap() }

    @Test
    fun defaultMappingInvokesAiForWakeWord() {
        ActionDispatcher(noMapping, sink).dispatch(InputEvent.WAKE_WORD)
        assertEquals(listOf(ActionNames.INVOKE_AI), performed)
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
            InputEvent.WAKE_WORD.id to ActionNames.TOGGLE_VIDEO,
            InputEvent.MEDIA_NEXT_DOUBLE.id to ActionNames.TAKE_PHOTO,
        )
        val d = ActionDispatcher({ table }, sink)
        d.dispatch(InputEvent.WAKE_WORD)
        d.dispatch(InputEvent.MEDIA_NEXT_DOUBLE)
        assertEquals(listOf(ActionNames.TOGGLE_VIDEO, ActionNames.TAKE_PHOTO), performed)
    }

    @Test
    fun noneActionDoesNothing() {
        val table = mapOf(InputEvent.WAKE_WORD.id to ActionNames.NONE)
        ActionDispatcher({ table }, sink).dispatch(InputEvent.WAKE_WORD)
        assertTrue(performed.isEmpty())
    }
}
