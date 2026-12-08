package dev.dpvr.g5.edit

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 書出状態の競合防止（review v1.2 P1-33）。
 *
 * 旧ジョブの遅延した `cancelled()` / `fail()` が新規ジョブの状態を壊さないこと。
 */
class VideoExportStatusTest {

    @After
    fun tearDown() {
        VideoExportStatus.clear()
    }

    @Test
    fun staleJobCannotOverwriteNewJob() {
        VideoExportStatus.begin("new.mp4", "work-new")
        VideoExportStatus.publish("work-new", VideoExportPhase.EXPORTING, 42)

        // 旧ジョブ（work-old）の遅延イベント
        VideoExportStatus.cancelled("work-old")
        VideoExportStatus.fail("work-old", "old failure")
        VideoExportStatus.publish("work-old", VideoExportPhase.ANALYZING, 3)

        val state = VideoExportStatus.state.value
        assertEquals("work-new", state.workId)
        assertEquals(VideoExportPhase.EXPORTING, state.phase)
        assertEquals(42, state.percent)
        assertEquals("new.mp4", state.sourceName)
    }

    @Test
    fun matchingJobStillUpdates() {
        VideoExportStatus.begin("a.mp4", "work-a")
        VideoExportStatus.publish("work-a", VideoExportPhase.EXPORTING, 80)
        VideoExportStatus.done("work-a", "a_edit.mp4")

        val state = VideoExportStatus.state.value
        assertEquals(VideoExportPhase.DONE, state.phase)
        assertEquals(100, state.percent)
        assertEquals("a_edit.mp4", state.outputName)
    }

    @Test
    fun firstEventWithoutWorkIdIsAccepted() {
        // source not found 等、begin 前に fail する経路
        VideoExportStatus.fail("work-x", "source not found")
        val state = VideoExportStatus.state.value
        assertEquals(VideoExportPhase.FAILED, state.phase)
        assertEquals("work-x", state.workId)
    }

    @Test
    fun clearResetsEverything() {
        VideoExportStatus.begin("a.mp4", "work-a")
        VideoExportStatus.clear()
        assertEquals(VideoExportState(), VideoExportStatus.state.value)
    }
}
