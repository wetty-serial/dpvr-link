package dev.dpvr.g5.edit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 設計 §6 P2 完了条件②: Undo スタック上限（20 手）の単体テスト。 */
class EditHistoryTest {

    private fun params(step: Int) = PhotoEditParams(brightness = step / 100f)

    @Test
    fun startsEmptyAtDefault() {
        val history = EditHistory()
        assertEquals(PhotoEditParams.DEFAULT, history.current)
        assertFalse(history.canUndo)
        assertEquals(0, history.size)
    }

    @Test
    fun commitPushesPreviousStateAndUndoRestoresIt() {
        val history = EditHistory()
        val first = history.commit(params(1))
        history.commit(params(2))

        assertEquals(params(2), history.current)
        assertEquals(params(1), history.undo())
        assertEquals(params(1), first)
        assertTrue(history.canUndo)
    }

    @Test
    fun committingSameValueDoesNotGrowHistory() {
        val history = EditHistory()
        history.commit(params(3))
        history.commit(params(3))
        history.commit(params(3))
        assertEquals(1, history.size)
    }

    @Test
    fun keepsAtMostTwentySteps() {
        val history = EditHistory()
        for (step in 1..25) history.commit(params(step))

        assertEquals(EditHistory.MAX_STEPS, history.size)
        assertEquals(params(25), history.current)

        // 20 手戻すと、上限で捨てられた 1〜5 手は戻らず 5 手目の状態に着地する
        repeat(EditHistory.MAX_STEPS) { history.undo() }
        assertEquals(params(5), history.current)
        assertFalse(history.canUndo)
        assertEquals(0, history.size)

        // 空の履歴をさらに戻しても現状維持
        assertEquals(params(5), history.undo())

        // 最古の状態（params(0)）は上限超過で破棄済み
        assertTrue(history.current != PhotoEditParams.DEFAULT)
    }

    @Test
    fun clearResetsCurrentAndHistory() {
        val history = EditHistory()
        history.commit(params(1))
        history.commit(params(2))
        history.clear()
        assertEquals(PhotoEditParams.DEFAULT, history.current)
        assertFalse(history.canUndo)
    }
}
