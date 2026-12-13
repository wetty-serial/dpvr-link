package dev.dpvr.g5.ui.edit

import androidx.lifecycle.SavedStateHandle
import dev.dpvr.g5.edit.VideoEditRequest
import dev.dpvr.g5.edit.VideoFilter
import dev.dpvr.g5.edit.VideoStabilize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 動画編集 ViewModel の単体テスト（設計 §6）。
 *
 * トリム・補正・タブの保持と SavedStateHandle 復元だけを JVM で確かめる。
 * Bitmap のサムネ（[VideoEditViewModel.onMediaLoaded]）はここでは触らない。
 */
class VideoEditViewModelTest {

    private fun newVm(
        initialState: Map<String, Any?> = mapOf(VideoEditViewModel.KEY_FILE_NAME to "v.mp4"),
    ) = VideoEditViewModel(SavedStateHandle(initialState))

    @Test
    fun startsAtDefaultsForTheFile() {
        val vm = newVm()
        assertEquals("v.mp4", vm.fileName)
        assertEquals(VideoEditRequest(sourceName = "v.mp4"), vm.request)
        assertEquals(0, vm.toolIndex)
        assertFalse(vm.saving)
        assertFalse(vm.ready)
        assertFalse(vm.loadFailed)
        assertEquals(0L, vm.durationMs)
    }

    @Test
    fun keepsTrimStabilizeToneAndTab() {
        val vm = newVm()
        val edited = vm.request.copy(
            stabilize = VideoStabilize.STRONG,
            trimStartMs = 1_000L,
            trimEndMs = 5_000L,
            levelDegrees = 2.5f,
            rotate90 = 90,
            brightness = 0.2f,
            contrast = -0.3f,
            saturation = 0.4f,
            filter = VideoFilter.WARM,
        )
        vm.updateRequest(edited)
        vm.toolIndex = 2

        assertEquals(edited, vm.request)
        assertEquals(2, vm.toolIndex)
    }

    @Test
    fun restoresRequestAndTabFromSavedStateHandle() {
        val handle = SavedStateHandle(mapOf(VideoEditViewModel.KEY_FILE_NAME to "v.mp4"))
        val vm = VideoEditViewModel(handle)
        vm.updateRequest(
            vm.request.copy(
                stabilize = VideoStabilize.STANDARD,
                trimStartMs = 2_000L,
                trimEndMs = 8_000L,
                levelDegrees = -1.5f,
                rotate90 = 270,
                brightness = 0.1f,
                filter = VideoFilter.CINEMA,
            ),
        )
        vm.toolIndex = 1
        vm.saving = true

        // プロセス死を模して、保存された値だけから新しい SavedStateHandle を作る
        val restored = newVm(
            mapOf(
                VideoEditViewModel.KEY_FILE_NAME to "v.mp4",
                VideoEditViewModel.KEY_REQUEST_JSON to handle.get<String>(VideoEditViewModel.KEY_REQUEST_JSON),
                VideoEditViewModel.KEY_TOOL_INDEX to handle.get<Int>(VideoEditViewModel.KEY_TOOL_INDEX),
            ),
        )

        assertEquals(vm.request, restored.request)
        assertEquals(1, restored.toolIndex)
        assertFalse(restored.saving)
    }

    @Test
    fun brokenRequestJsonFallsBackToSourceName() {
        val vm = newVm(
            mapOf(
                VideoEditViewModel.KEY_FILE_NAME to "v.mp4",
                VideoEditViewModel.KEY_REQUEST_JSON to "not-json",
            ),
        )
        assertEquals(VideoEditRequest(sourceName = "v.mp4"), vm.request)
    }

    @Test
    fun savingFlagStaysAcrossRotationWithinTheViewModel() {
        val vm = newVm()
        vm.saving = true
        assertTrue(vm.saving)
        vm.saving = false
        assertFalse(vm.saving)
    }
}
