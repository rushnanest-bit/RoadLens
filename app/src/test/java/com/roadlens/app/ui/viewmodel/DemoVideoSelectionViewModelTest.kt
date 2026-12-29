package com.roadlens.app.ui.viewmodel

import com.roadlens.app.data.demo.DemoVideoReplayState
import com.roadlens.app.data.demo.DemoVideoSelection
import com.roadlens.app.data.demo.DemoVideoSelectionResult
import com.roadlens.app.data.demo.DemoVideoSource
import com.roadlens.app.data.mode.AppDataMode
import com.roadlens.app.data.mode.ModeContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DemoVideoSelectionViewModelTest {
    private val replayState = MutableStateFlow<DemoVideoReplayState>(DemoVideoReplayState.Idle)
    private val mainDispatcher = UnconfinedTestDispatcher()

    @Before
    fun setUpDispatcher() {
        Dispatchers.setMain(mainDispatcher)
    }

    @After
    fun tearDownDispatcher() {
        Dispatchers.resetMain()
    }

    @Test
    fun validVideoSelection_isRetainedWithoutStartingReplay() {
        var starts = 0
        val viewModel = createViewModel { starts++ }

        viewModel.onVideoPickerResult(DemoVideoSelectionResult.Valid(selection("drive-a.mp4")))

        assertEquals(selection("drive-a.mp4"), viewModel.videoSelection.value.selection)
        assertNull(viewModel.videoSelection.value.errorMessage)
        assertEquals(DemoVideoReplayState.Idle, viewModel.replayState.value)
        assertEquals(0, starts)
    }

    @Test
    fun pickerCancellationWithoutSelection_leavesSelectionAndReplayUntouched() {
        val viewModel = createViewModel()

        viewModel.onVideoPickerResult(null)

        assertNull(viewModel.videoSelection.value.selection)
        assertNull(viewModel.videoSelection.value.errorMessage)
        assertEquals(DemoVideoReplayState.Idle, viewModel.replayState.value)
    }

    @Test
    fun pickerCancellationWithSelection_preservesSelectionAndReplayState() {
        val viewModel = createViewModel()
        val selected = selection("kept.mp4")
        viewModel.selectVideo(selected)
        replayState.value = DemoVideoReplayState.Completed("old.mp4", "session", 1, 1, 1000L, 2)
        val replayBefore = replayState.value
        val selectionBefore = viewModel.videoSelection.value

        viewModel.onVideoPickerResult(null)

        assertEquals(selectionBefore, viewModel.videoSelection.value)
        assertSame(replayBefore, viewModel.replayState.value)
    }

    @Test
    fun invalidUri_isRejectedAndExistingSelectionIsPreserved() {
        val viewModel = createViewModel()
        val previous = selection("previous.mp4")
        viewModel.selectVideo(previous)

        viewModel.selectVideo(previous.copy(uri = "file:///private/video.mp4"))

        assertEquals(previous, viewModel.videoSelection.value.selection)
        assertEquals("This video source cannot be opened.", viewModel.videoSelection.value.errorMessage)
    }

    @Test
    fun inaccessibleUri_reportsErrorAndPreservesExistingSelection() {
        val viewModel = createViewModel()
        val previous = selection("previous.mp4")
        viewModel.selectVideo(previous)

        viewModel.onVideoPickerResult(
            DemoVideoSelectionResult.Invalid("RoadLens cannot access this video. Select it again.")
        )

        assertEquals(previous, viewModel.videoSelection.value.selection)
        assertEquals("RoadLens cannot access this video. Select it again.", viewModel.videoSelection.value.errorMessage)
    }

    @Test
    fun unsupportedMimeType_isRejected() {
        val viewModel = createViewModel()

        viewModel.selectVideo(selection("image.jpg", mimeType = "image/jpeg"))

        assertNull(viewModel.videoSelection.value.selection)
        assertEquals("Choose a supported video file.", viewModel.videoSelection.value.errorMessage)
    }

    @Test
    fun selectingAnotherVideo_replacesThePreviousVideo() {
        val viewModel = createViewModel()
        viewModel.selectVideo(selection("first.mp4"))

        viewModel.selectVideo(selection("second.webm", mimeType = "video/webm"))

        assertEquals(selection("second.webm", mimeType = "video/webm"), viewModel.videoSelection.value.selection)
        assertNull(viewModel.videoSelection.value.errorMessage)
    }

    @Test
    fun unknownNullMimeType_isAcceptedInSelection() {
        val viewModel = createViewModel()

        viewModel.onVideoPickerResult(DemoVideoSelectionResult.Valid(selection("road.bin", mimeType = null)))

        assertEquals(selection("road.bin", mimeType = null), viewModel.videoSelection.value.selection)
        assertNull(viewModel.videoSelection.value.errorMessage)
    }

    @Test
    fun latePickerCallbacksAndSelectionChanges_areRejectedWhileRunning() {
        val viewModel = createViewModel()
        val active = selection("active.mp4")
        viewModel.selectVideo(active)
        replayState.value = DemoVideoReplayState.Running("active.mp4", "session-1", 1, 5, 1_000L, 5_000L, 0)

        viewModel.onVideoPickerResult(DemoVideoSelectionResult.Valid(selection("replacement.mp4")))
        viewModel.onVideoPickerResult(DemoVideoSelectionResult.Invalid("Late picker error"))
        viewModel.selectVideo(selection("other.mp4"))

        assertEquals(active, viewModel.videoSelection.value.selection)
        assertNull(viewModel.videoSelection.value.errorMessage)

        replayState.value = DemoVideoReplayState.Completed("active.mp4", "session-1", 5, 5, 5_000L, 2)
        viewModel.selectVideo(selection("next.mp4"))
        assertEquals(selection("next.mp4"), viewModel.videoSelection.value.selection)
    }

    @Test
    fun exitDemoMode_clearsSelectedVideoAndError_andNewDemoGenerationStartsClean() {
        val modeContext = MutableStateFlow(ModeContext(AppDataMode.DEMO, generationId = 2L, demoRunId = "run-1"))
        val viewModel = createViewModel(modeContextSource = modeContext)

        viewModel.selectVideo(selection("session1.mp4"))
        viewModel.showVideoSelectionError("Previous error")
        assertEquals(selection("session1.mp4"), viewModel.videoSelection.value.selection)
        assertEquals("Previous error", viewModel.videoSelection.value.errorMessage)

        // Same generation emission preserves selection
        modeContext.value = ModeContext(AppDataMode.DEMO, generationId = 2L, demoRunId = "run-1")
        assertEquals(selection("session1.mp4"), viewModel.videoSelection.value.selection)

        // Exiting Demo clears both selection and error immediately
        modeContext.value = ModeContext(AppDataMode.LIVE, generationId = 3L, demoRunId = null)
        assertEquals(DemoVideoSelectionState(), viewModel.videoSelection.value)

        // Entering next Demo generation stays clean without leaking prior generation selection
        modeContext.value = ModeContext(AppDataMode.DEMO, generationId = 4L, demoRunId = "run-2")
        assertNull(viewModel.videoSelection.value.selection)
        assertNull(viewModel.videoSelection.value.errorMessage)
    }

    @Test
    fun sameGenerationContextUpdate_preservesSelectionAndInFlightDuplicateGuard() {
        val modeContext = MutableStateFlow(ModeContext(AppDataMode.DEMO, generationId = 2L, demoRunId = "run-1"))
        val activeJob = Job()
        var starts = 0
        val viewModel = DemoVideoReplayViewModel(
            replayStateSource = replayState,
            startReplayRequest = { _: DemoVideoSource, _ -> starts++; activeJob },
            cancelReplayRequest = {},
            modeContextSource = modeContext
        )

        viewModel.selectVideo(selection("recreated.mp4"))
        org.junit.Assert.assertTrue(viewModel.startReplay(DemoVideoSource.BundledAsset("recreated.mp4")))
        assertEquals(1, starts)

        // Same generation emission (e.g., Activity recreation / tab switch) preserves both selection & guard
        modeContext.value = ModeContext(AppDataMode.DEMO, generationId = 2L, demoRunId = "run-1")
        assertEquals(selection("recreated.mp4"), viewModel.videoSelection.value.selection)
        org.junit.Assert.assertFalse(viewModel.startReplay(DemoVideoSource.BundledAsset("recreated.mp4")))
        assertEquals(1, starts)

        activeJob.complete()
    }

    private fun createViewModel(
        modeContextSource: MutableStateFlow<ModeContext>? = null,
        onStart: () -> Unit = {}
    ): DemoVideoReplayViewModel =
        DemoVideoReplayViewModel(
            replayStateSource = replayState,
            startReplayRequest = { _: DemoVideoSource, _ -> onStart(); Job() },
            cancelReplayRequest = {},
            modeContextSource = modeContextSource
        )

    private fun selection(name: String, mimeType: String? = "video/mp4") =
        DemoVideoSelection("content://provider/document/$name", name, mimeType)
}
