package dev.dpvr.g5.input

import dev.dpvr.g5.core.GlassAction
import org.junit.Assert.assertEquals
import org.junit.Test

class InputSyncTest {

    @Test
    fun tableMirrorsActionNames() {
        val table = actionTable(
            mapOf(
                InputEvent.MEDIA_NEXT_SINGLE.id to GlassAction.TAKE_PHOTO,
                InputEvent.WAKE_WORD.id to GlassAction.NONE,
            ),
        )
        assertEquals(
            mapOf(
                InputEvent.MEDIA_NEXT_SINGLE.id to "TAKE_PHOTO",
                InputEvent.WAKE_WORD.id to "NONE",
            ),
            table,
        )
    }

    @Test
    fun defaultAppliesWhenSettingIsAbsent() {
        assertEquals(GlassAction.INVOKE_AI, effectiveAction(InputEvent.WAKE_WORD, emptyMap()))
    }

    @Test
    fun explicitNoneOverridesDefault() {
        val map = mapOf(InputEvent.WAKE_WORD.id to GlassAction.NONE)
        assertEquals(GlassAction.NONE, effectiveAction(InputEvent.WAKE_WORD, map))
    }

    @Test
    fun unmappedInputIsNone() {
        assertEquals(GlassAction.NONE, effectiveAction(InputEvent.GLASS_PHOTO, emptyMap()))
        assertEquals(
            GlassAction.TOGGLE_STREAM,
            effectiveAction(InputEvent.GLASS_PHOTO, mapOf(InputEvent.GLASS_PHOTO.id to GlassAction.TOGGLE_STREAM)),
        )
    }
}
