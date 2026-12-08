package dev.dpvr.g5.ui.settings

import dev.dpvr.g5.core.GlassAction
import dev.dpvr.g5.input.InputEvent
import dev.dpvr.g5.input.effectiveAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 設定トップの要約行（割当件数）が既定割当を取りこぼさないこと。 */
class SettingsSummaryTest {

    @Test
    fun defaultAssignmentsAreCounted() {
        // 明示保存が空でも、既定割当（例: ウェイクワード→AI呼出）は効いている
        val count = assignedActionCount(emptyMap())

        assertTrue("既定割当が 0 件に見えている", count > 0)
        assertEquals(
            InputEvent.entries.count { effectiveAction(it, emptyMap()) != GlassAction.NONE },
            count,
        )
    }

    @Test
    fun explicitNoneCancelsTheDefault() {
        val withDefaults = assignedActionCount(emptyMap())
        val withoutWakeWord = assignedActionCount(mapOf(InputEvent.WAKE_WORD.id to GlassAction.NONE))

        assertEquals(withDefaults - 1, withoutWakeWord)
    }

    @Test
    fun explicitAssignmentDoesNotDoubleCount() {
        // 既定と同じ割当を明示保存しても件数は増えない
        val default = effectiveAction(InputEvent.WAKE_WORD, emptyMap())
        val map = mapOf(InputEvent.WAKE_WORD.id to default)

        assertEquals(assignedActionCount(emptyMap()), assignedActionCount(map))
    }
}
