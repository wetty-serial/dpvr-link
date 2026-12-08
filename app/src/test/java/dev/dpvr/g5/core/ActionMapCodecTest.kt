package dev.dpvr.g5.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ActionMapCodecTest {

    @Test
    fun roundTripKeepsEveryAction() {
        val map = GlassAction.entries.associateBy { "INPUT_${it.name}" }
        assertEquals(map, decodeActionMap(encodeActionMap(map)))
    }

    @Test
    fun explicitNoneSurvivesRoundTrip() {
        val map = mapOf("WAKE_WORD" to GlassAction.NONE)
        assertEquals(map, decodeActionMap(encodeActionMap(map)))
    }

    @Test
    fun missingOrMalformedDecodesToEmpty() {
        assertEquals(emptyMap<String, GlassAction>(), decodeActionMap(null))
        assertEquals(emptyMap<String, GlassAction>(), decodeActionMap(""))
        assertTrue(decodeActionMap("{not json").isEmpty())
        assertTrue(decodeActionMap("""{"A":"NOT_AN_ACTION"}""").isEmpty())
    }

    @Test
    fun unknownInputIdIsKept() {
        val decoded = decodeActionMap("""{"LEGACY_INPUT":"TOGGLE_STREAM"}""")
        assertEquals(mapOf("LEGACY_INPUT" to GlassAction.TOGGLE_STREAM), decoded)
    }
}
