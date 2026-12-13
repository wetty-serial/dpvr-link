package dev.dpvr.g5.ui.edit

import androidx.lifecycle.SavedStateHandle
import dev.dpvr.g5.edit.CropRect
import dev.dpvr.g5.edit.EditHistory
import dev.dpvr.g5.edit.FilterPreset
import dev.dpvr.g5.edit.PhotoEditParams
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 写真編集 ViewModel の単体テスト（設計 §6）。
 *
 * Android の Bitmap には触れない（プレビューは画面側が IO でデコードして渡す）。
 * SavedStateHandle は端末なしで構築できるため、プロセス死からの復元も JVM で確かめる。
 */
class PhotoEditViewModelTest {

    private fun newVm(
        initialState: Map<String, Any?> = mapOf(PhotoEditViewModel.KEY_FILE_NAME to "a.jpg"),
    ) = PhotoEditViewModel(SavedStateHandle(initialState))

    private fun params(step: Int) = PhotoEditParams(brightness = step / 100f)

    @Test
    fun startsAtDefaults() {
        val vm = newVm()
        assertEquals("a.jpg", vm.fileName)
        assertEquals(PhotoEditParams.DEFAULT, vm.params)
        assertEquals(0, vm.toolIndex)
        assertFalse(vm.canUndo)
        assertFalse(vm.canRedo)
        assertFalse(vm.comparing)
        assertFalse(vm.loadFailed)
    }

    @Test
    fun commitPushesPreviousAndUndoRestoresIt() {
        val vm = newVm()
        vm.commitParams(params(1))
        vm.commitParams(params(2))

        assertEquals(params(2), vm.params)
        assertTrue(vm.canUndo)

        vm.undo()
        assertEquals(params(1), vm.params)
        vm.undo()
        assertEquals(PhotoEditParams.DEFAULT, vm.params)
        assertFalse(vm.canUndo)
    }

    @Test
    fun redoRestoresUndoneState() {
        val vm = newVm()
        vm.commitParams(params(1))
        vm.commitParams(params(2))
        vm.undo()
        assertTrue(vm.canRedo)

        vm.redo()
        assertEquals(params(2), vm.params)
        assertFalse(vm.canRedo)
        assertTrue(vm.canUndo)
    }

    @Test
    fun committingSameValueDoesNotGrowHistory() {
        val vm = newVm()
        vm.commitParams(params(3))
        vm.commitParams(params(3))
        vm.commitParams(params(3))

        vm.undo()
        assertFalse(vm.canUndo)
        assertEquals(PhotoEditParams.DEFAULT, vm.params)
    }

    @Test
    fun liveUpdateDoesNotBecomeHistoryUntilCommitted() {
        val vm = newVm()
        vm.updateParams(params(3))

        assertEquals(params(3), vm.params)
        assertFalse(vm.canUndo)

        vm.commitParams()
        assertTrue(vm.canUndo)
        vm.undo()
        assertEquals(PhotoEditParams.DEFAULT, vm.params)
    }

    @Test
    fun keepsAtMostTwentyUndoSteps() {
        val vm = newVm()
        for (step in 1..25) vm.commitParams(params(step))

        repeat(EditHistory.MAX_STEPS) { vm.undo() }
        assertEquals(params(5), vm.params)
        assertFalse(vm.canUndo)
    }

    @Test
    fun restoresParamsAndTabFromSavedStateHandle() {
        val handle = SavedStateHandle(mapOf(PhotoEditViewModel.KEY_FILE_NAME to "a.jpg"))
        val vm = PhotoEditViewModel(handle)
        val edited = PhotoEditParams(
            brightness = 0.5f,
            saturation = -0.25f,
            filter = FilterPreset.WARM,
            rotate90 = 90,
            crop = CropRect(0.1f, 0.1f, 0.9f, 0.9f),
        )
        vm.commitParams(edited)
        vm.toolIndex = 2

        // プロセス死を模して、保存された値だけから新しい SavedStateHandle を作る
        val restored = newVm(
            mapOf(
                PhotoEditViewModel.KEY_FILE_NAME to "a.jpg",
                PhotoEditViewModel.KEY_PARAMS_JSON to handle.get<String>(PhotoEditViewModel.KEY_PARAMS_JSON),
                PhotoEditViewModel.KEY_TOOL_INDEX to handle.get<Int>(PhotoEditViewModel.KEY_TOOL_INDEX),
            ),
        )

        assertEquals(edited, restored.params)
        assertEquals(2, restored.toolIndex)
        assertFalse(restored.canUndo)
        // 復元後の Undo は復元値で止まる（履歴は復元しない）
        restored.undo()
        assertEquals(edited, restored.params)
    }

    @Test
    fun brokenParamsJsonFallsBackToDefaults() {
        val vm = newVm(
            mapOf(
                PhotoEditViewModel.KEY_FILE_NAME to "a.jpg",
                PhotoEditViewModel.KEY_PARAMS_JSON to "{not json",
            ),
        )
        assertEquals(PhotoEditParams.DEFAULT, vm.params)
        assertEquals(0, vm.toolIndex)
    }
}
