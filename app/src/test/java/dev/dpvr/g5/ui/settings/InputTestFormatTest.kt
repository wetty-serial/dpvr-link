package dev.dpvr.g5.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 入力テストの生キー行（"TAP key=85 action=down"）を人間向け表示に分解する。 */
class InputTestFormatTest {

    @Test
    fun downIsParsed() {
        assertEquals(RawKey(85, down = true), parseKeyLine("TAP key=85 action=down"))
    }

    @Test
    fun upIsParsed() {
        assertEquals(RawKey(126, down = false), parseKeyLine("TAP key=126 action=up"))
    }

    @Test
    fun unknownShapesAreIgnored() {
        assertNull(parseKeyLine(""))
        assertNull(parseKeyLine("TAP key=xx action=down"))
        assertNull(parseKeyLine("TAP key=85 action=cancel"))
    }
}
