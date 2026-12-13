package dev.dpvr.g5.wifi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** [ClipMerger.groupConsecutive] のグループ判定テスト。 */
class ClipMergerTest {

    private fun clip(
        name: String,
        startSec: Long,
        durationSec: Long,
        width: Int = 1920,
        height: Int = 1080,
    ) = ClipInfo(name, startSec * 1000, durationSec * 1000, width, height)

    @Test
    fun consecutiveClipsGroupAndSort() {
        val groups = ClipMerger.groupConsecutive(
            listOf(
                clip("IMAG0003", 19, 10),
                clip("IMAG0001", 0, 10),
                clip("IMAG0002", 10, 10),
            ),
        )
        assertEquals(1, groups.size)
        assertEquals(listOf("IMAG0001", "IMAG0002", "IMAG0003"), groups[0].map { it.name })
    }

    @Test
    fun largeGapSplits() {
        val groups = ClipMerger.groupConsecutive(
            listOf(clip("IMAG0001", 0, 10), clip("IMAG0002", 20, 10)),
        )
        assertTrue(groups.isEmpty())
    }

    @Test
    fun gapOverFiveSecondsSplits() {
        val groups = ClipMerger.groupConsecutive(
            listOf(clip("IMAG0001", 0, 10), clip("IMAG0002", 16, 10)),
        )
        assertTrue(groups.isEmpty())
    }

    @Test
    fun resolutionChangeSplits() {
        val groups = ClipMerger.groupConsecutive(
            listOf(
                clip("IMAG0001", 0, 10, width = 1920, height = 1080),
                clip("IMAG0002", 10, 10, width = 1280, height = 720),
            ),
        )
        assertTrue(groups.isEmpty())
    }

    @Test
    fun singleClipIsNotGrouped() {
        val groups = ClipMerger.groupConsecutive(listOf(clip("IMAG0001", 0, 10)))
        assertTrue(groups.isEmpty())
    }
}
