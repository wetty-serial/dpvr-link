package dev.dpvr.g5.ui.settings

import io.github.wettyserial.g5.state.ConnectionState
import org.junit.Assert.assertEquals
import org.junit.Test

class CameraStopPlanTest {
    @Test
    fun disabledUnlessBleReady() {
        for (state in listOf(ConnectionState.DISCONNECTED, ConnectionState.CONNECTING)) {
            assertEquals(false, cameraStopPlan(state, recording = false, streaming = false).enabled)
            assertEquals(false, cameraStopPlan(state, recording = true, streaming = true).enabled)
        }
        assertEquals(true, cameraStopPlan(ConnectionState.READY, recording = false, streaming = false).enabled)
    }

    @Test
    fun idleReadyStopsWithoutConfirm() {
        assertEquals(
            CameraStopPlan(enabled = true, needsConfirm = false),
            cameraStopPlan(ConnectionState.READY, recording = false, streaming = false),
        )
    }

    @Test
    fun recordingOrStreamingNeedsConfirm() {
        assertEquals(true, cameraStopPlan(ConnectionState.READY, recording = true, streaming = false).needsConfirm)
        assertEquals(true, cameraStopPlan(ConnectionState.READY, recording = false, streaming = true).needsConfirm)
        assertEquals(true, cameraStopPlan(ConnectionState.READY, recording = true, streaming = true).needsConfirm)
    }
}
