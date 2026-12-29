package com.roadlens.app.ui.viewmodel

import com.roadlens.app.data.demo.DemoVideoReplayConfig
import com.roadlens.app.data.demo.DemoVideoReplayState
import com.roadlens.app.data.demo.DemoVideoSelection
import com.roadlens.app.data.demo.DemoVideoSource
import com.roadlens.app.data.mode.AppDataMode
import com.roadlens.app.data.mode.ModeContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DemoVideoReplayViewModelTest {

    @Test
    fun initialState_isCoordinatorIdleFlow() = runTest {
        val coordinatorState = MutableStateFlow<DemoVideoReplayState>(DemoVideoReplayState.Idle)
        val viewModel = createViewModel(coordinatorState)

        assertSame(coordinatorState, viewModel.replayState)
        assertEquals(DemoVideoReplayState.Idle, viewModel.replayState.value)
    }

    @Test
    fun coordinatorState_isObservedAsRunning() = runTest {
        assertStateObserved(
            DemoVideoReplayState.Running("sample.mp4", "session-1", 1, 3, 1_000L, 3_000L, 2)
        )
    }

    @Test
    fun coordinatorState_isObservedAsCompleted() = runTest {
        assertStateObserved(
            DemoVideoReplayState.Completed("sample.mp4", "session-1", 3, 3, 3_000L, 5)
        )
    }

    @Test
    fun coordinatorState_isObservedAsCancelled() = runTest {
        assertStateObserved(
            DemoVideoReplayState.Cancelled("sample.mp4", "session-1", 1, 3, 2, "User cancelled.")
        )
    }

    @Test
    fun coordinatorState_isObservedAsFailed() = runTest {
        assertStateObserved(
            DemoVideoReplayState.Failed("sample.mp4", null, 0, 0, 0, "Unsupported video.")
        )
    }

    @Test
    fun startReplay_rejectsDuplicateUntilCoordinatorJobCompletes() = runTest {
        var requests = 0
        var currentJob = Job()
        val viewModel = createViewModel(
            startReplay = { _, _ ->
                requests++
                currentJob
            }
        )
        val source = DemoVideoSource.BundledAsset("sample.mp4")

        assertTrue(viewModel.startReplay(source))
        assertFalse(viewModel.startReplay(source))
        assertEquals(1, requests)

        currentJob.complete()
        currentJob = Job()
        assertTrue(viewModel.startReplay(source, DemoVideoReplayConfig(sampleIntervalMs = 500L)))
        assertEquals(2, requests)
        currentJob.complete()
    }

    @Test
    fun startReplay_rejectsStartWhenCoordinatorStateIsAlreadyRunning() = runTest {
        val state = MutableStateFlow<DemoVideoReplayState>(
            DemoVideoReplayState.Running("sample.mp4", "s1", 1, 4, 1_000L, 4_000L, 0)
        )
        var requests = 0
        val viewModel = createViewModel(state = state, startReplay = { _, _ -> requests++; Job() })

        assertFalse(viewModel.startReplay(DemoVideoSource.BundledAsset("sample.mp4")))
        assertEquals(0, requests)
    }

    @Test
    fun startReplay_propagatesCancellationAndReleasesDuplicateGuard() = runTest {
        var firstRequest = true
        val viewModel = createViewModel(
            startReplay = { _, _ ->
                if (firstRequest) {
                    firstRequest = false
                    throw CancellationException("Request cancelled.")
                }
                Job().also { it.complete() }
            }
        )
        val source = DemoVideoSource.BundledAsset("sample.mp4")

        assertThrows(CancellationException::class.java) { viewModel.startReplay(source) }
        assertTrue(viewModel.startReplay(source))
    }

    @Test
    fun startSelectedReplay_withMissingSelection_returnsFalseSafelyWithoutStarting() = runTest {
        var requests = 0
        val viewModel = createViewModel(startReplay = { _, _ -> requests++; Job() })

        assertFalse(viewModel.startSelectedReplay())
        assertEquals(0, requests)
        assertEquals("Select a video before starting replay.", viewModel.videoSelection.value.errorMessage)
        assertNull(viewModel.videoSelection.value.selection)
    }

    @Test
    fun startSelectedReplay_withValidSelection_delegatesConfigDefaultsAndClearsError() = runTest {
        var capturedSource: DemoVideoSource? = null
        var capturedConfig: DemoVideoReplayConfig? = null
        val job = Job()
        val viewModel = createViewModel(
            startReplay = { source, config ->
                capturedSource = source
                capturedConfig = config
                job
            },
            contentSourceFactory = { selection -> DemoVideoSource.BundledAsset("mapped/${selection.displayName}", selection.displayName) }
        )
        val selection = DemoVideoSelection("content://provider/doc/highway.mp4", "highway.mp4", "video/mp4")
        viewModel.selectVideo(selection)
        viewModel.showVideoSelectionError("Stale error")

        assertTrue(viewModel.startSelectedReplay())
        assertEquals("highway.mp4", capturedSource?.label)
        assertEquals(DemoVideoReplayConfig(), capturedConfig)
        assertNull(viewModel.videoSelection.value.errorMessage)
        assertFalse(viewModel.startSelectedReplay())
        job.complete()
    }

    @Test
    fun startSelectedReplay_whenUriCannotBeOpened_preservesValidSelection() = runTest {
        var requests = 0
        val viewModel = createViewModel(
            startReplay = { _, _ -> requests++; Job() },
            contentSourceFactory = { null }
        )
        val selection = DemoVideoSelection("content://provider/doc/road.mp4", "road.mp4", "video/mp4")
        viewModel.selectVideo(selection)

        assertFalse(viewModel.startSelectedReplay())
        assertEquals(0, requests)
        assertEquals(selection, viewModel.videoSelection.value.selection)
        assertEquals("This video source cannot be opened.", viewModel.videoSelection.value.errorMessage)
    }

    @Test
    fun startSelectedReplay_whenLaunchFails_preservesSelectionAndAllowsRetry() = runTest {
        var attempts = 0
        val viewModel = createViewModel(
            startReplay = { _, _ ->
                attempts++
                if (attempts == 1) throw IllegalStateException("Coordinator unavailable")
                Job().also { it.complete() }
            },
            contentSourceFactory = { selection -> DemoVideoSource.BundledAsset(selection.uri, selection.displayName) }
        )
        val selection = DemoVideoSelection("content://provider/doc/road.mp4", "road.mp4", "video/mp4")
        viewModel.selectVideo(selection)

        assertFalse(viewModel.startSelectedReplay())
        assertEquals(selection, viewModel.videoSelection.value.selection)
        assertEquals("Coordinator unavailable", viewModel.videoSelection.value.errorMessage)

        assertTrue(viewModel.startSelectedReplay())
        assertEquals(2, attempts)
        assertNull(viewModel.videoSelection.value.errorMessage)
    }

    @Test
    fun cancelReplay_delegatesReasonToCoordinator() = runTest {
        var receivedReason: String? = null
        val viewModel = createViewModel(cancelReplay = { receivedReason = it })

        viewModel.cancelReplay("Stop replay")

        assertEquals("Stop replay", receivedReason)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun startSelectedReplay_inNewGenerationBeforeCollectorResumes_clearsStaleSelectionAndRejectsStart() = runTest {
        val mainDispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(mainDispatcher)
        try {
            val modeContext = MutableStateFlow(ModeContext(AppDataMode.DEMO, generationId = 2L, demoRunId = "run-1"))
            var starts = 0
            val viewModel = createViewModel(
                startReplay = { _, _ -> starts++; Job().also { it.complete() } },
                contentSourceFactory = { sel -> DemoVideoSource.BundledAsset("mapped/${sel.displayName}", sel.displayName) },
                modeContextSource = modeContext
            )
            viewModel.selectVideo(DemoVideoSelection("content://provider/doc/old.mp4", "old.mp4", "video/mp4"))
            runCurrent()

            modeContext.value = ModeContext(AppDataMode.LIVE, generationId = 3L, demoRunId = null)
            modeContext.value = ModeContext(AppDataMode.DEMO, generationId = 4L, demoRunId = "run-2")

            // Even before viewModelScope collector ticks, startSelectedReplay syncs generation and clears stale video
            assertFalse(viewModel.startSelectedReplay())
            assertEquals(0, starts)
            assertNull(viewModel.videoSelection.value.selection)
            assertEquals("Select a video before starting replay.", viewModel.videoSelection.value.errorMessage)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun newGenerationLaunchGuard_allowsStartWhileOldJobUnwinds_rejectsOldCompletionOverwrite_andBlocksSameGenerationDuplicates() = runTest {
        val mainDispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(mainDispatcher)
        try {
            val modeContext = MutableStateFlow(ModeContext(AppDataMode.DEMO, generationId = 2L, demoRunId = "run-1"))
            val oldJob = Job()
            val newJob = Job()
            val thirdJob = Job()
            val jobs = ArrayDeque(listOf(oldJob, newJob, thirdJob))
            var launchCount = 0
            val viewModel = createViewModel(
                startReplay = { _, _ ->
                    launchCount++
                    jobs.removeFirst()
                },
                modeContextSource = modeContext
            )
            val source = DemoVideoSource.BundledAsset("sample.mp4")

            // 1. Old generation starts and blocks duplicate starts within the same generation
            assertTrue(viewModel.startReplay(source))
            assertFalse(viewModel.startReplay(source))
            assertEquals(1, launchCount)

            // 2. Exit + enter new Demo generation BEFORE oldJob finishes unwinding
            modeContext.value = ModeContext(AppDataMode.LIVE, generationId = 3L, demoRunId = null)
            modeContext.value = ModeContext(AppDataMode.DEMO, generationId = 4L, demoRunId = "run-2")
            runCurrent()

            // 3. New generation starts immediately without waiting for oldJob, and blocks same-gen duplicates
            assertTrue(viewModel.startReplay(source))
            assertEquals(2, launchCount)
            assertFalse(viewModel.startReplay(source))

            // 4. Completing oldJob must NOT clear newJob's in-flight launch guard
            oldJob.complete()
            assertFalse(viewModel.startReplay(source))
            assertEquals(2, launchCount)

            // 5. Completing newJob releases the guard for the next launch in the same generation
            newJob.complete()
            assertTrue(viewModel.startReplay(source))
            assertEquals(3, launchCount)
            thirdJob.complete()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun startSampleDemoReplay_startsBundledAssetWithoutRequiringContentSelection_andBlocksDuplicates() = runTest {
        var capturedSource: DemoVideoSource? = null
        var capturedConfig: DemoVideoReplayConfig? = null
        var requests = 0
        val job = Job()
        val viewModel = DemoVideoReplayViewModel(
            replayStateSource = MutableStateFlow(DemoVideoReplayState.Idle),
            startReplayRequest = { source, config ->
                requests++
                capturedSource = source
                capturedConfig = config
                job
            },
            cancelReplayRequest = {}
        )
        val personalSelection = DemoVideoSelection("content://provider/doc/personal.mp4", "personal.mp4", "video/mp4")
        viewModel.selectVideo(personalSelection)
        viewModel.showVideoSelectionError("Stale error")

        assertFalse(viewModel.isLaunchInFlight.value)
        assertTrue(viewModel.startSampleDemoReplay())

        assertEquals(DemoVideoSource.BundledAsset("Demo/sample_video.mp4"), capturedSource)
        assertEquals("sample_video.mp4", capturedSource?.label)
        assertEquals(DemoVideoReplayConfig(), capturedConfig)
        assertTrue(viewModel.isLaunchInFlight.value)
        assertNull(viewModel.videoSelection.value.errorMessage)
        assertEquals(personalSelection, viewModel.videoSelection.value.selection)

        // Duplicate sample or selected starts blocked while launch is in flight
        assertFalse(viewModel.startSampleDemoReplay())
        assertFalse(viewModel.startSelectedReplay())
        assertEquals(1, requests)

        // Picker cancellation while launch is in flight preserves existing selection
        viewModel.onVideoPickerResult(null)
        assertEquals(personalSelection, viewModel.videoSelection.value.selection)

        job.complete()
        assertFalse(viewModel.isLaunchInFlight.value)
    }

    @Test
    fun startSampleDemoReplay_rejectsWhenAlreadyRunning_andSurfacesLaunchFailureForRetry() = runTest {
        val state = MutableStateFlow<DemoVideoReplayState>(
            DemoVideoReplayState.Running("sample_video.mp4", "s1", 1, 15, 1_000L, 15_000L, 0)
        )
        var attempts = 0
        val viewModel = DemoVideoReplayViewModel(
            replayStateSource = state,
            startReplayRequest = { _, _ ->
                attempts++
                if (attempts == 1) throw IllegalStateException("Sample unavailable")
                Job().also { it.complete() }
            },
            cancelReplayRequest = {}
        )

        assertFalse(viewModel.startSampleDemoReplay())
        assertEquals(0, attempts)

        state.value = DemoVideoReplayState.Idle
        assertFalse(viewModel.startSampleDemoReplay())
        assertFalse(viewModel.isLaunchInFlight.value)
        assertEquals("Sample unavailable", viewModel.videoSelection.value.errorMessage)

        assertTrue(viewModel.startSampleDemoReplay())
        assertEquals(2, attempts)
        assertNull(viewModel.videoSelection.value.errorMessage)
        assertFalse(viewModel.isLaunchInFlight.value)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun ensureSampleDemoAnalysisStarted_autoStartsOnce_skipsWhenCompletedForGeneration_andResetsOnNewGeneration() = runTest {
        val mainDispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(mainDispatcher)
        try {
            val modeContext = MutableStateFlow(ModeContext(AppDataMode.DEMO, generationId = 2L, demoRunId = "run-1"))
            val state = MutableStateFlow<DemoVideoReplayState>(DemoVideoReplayState.Idle)
            val timeline = MutableStateFlow<com.roadlens.app.data.demo.DemoVideoAnalysisTimeline?>(null)
            var starts = 0
            val job = Job()
            val viewModel = DemoVideoReplayViewModel(
                replayStateSource = state,
                startReplayRequest = { _, _ ->
                    starts++
                    job
                },
                cancelReplayRequest = {},
                modeContextSource = modeContext,
                analysisTimelineSource = timeline
            )

            // 1. Entry when Idle auto-starts once; duplicate entry while in-flight/Running does not restart
            assertTrue(viewModel.ensureSampleDemoAnalysisStarted())
            assertFalse(viewModel.ensureSampleDemoAnalysisStarted())
            assertEquals(1, starts)

            // 2. Completing analysis for current Demo generation skips re-analysis and preserves seek position across dispose
            job.complete()
            val sampleSource = DemoVideoSource.BundledAsset(DemoVideoReplayViewModel.SAMPLE_DEMO_ASSET_PATH)
            state.value = DemoVideoReplayState.Completed("sample_video.mp4", "s1", 3, 3, 3_000L, 1)
            timeline.value = com.roadlens.app.data.demo.DemoVideoAnalysisTimeline(
                source = sampleSource,
                generationId = 2L,
                sampleIntervalMs = 1_000L,
                durationMs = 3_000L,
                videoWidth = 960,
                videoHeight = 540,
                frames = emptyList()
            )
            assertFalse(viewModel.ensureSampleDemoAnalysisStarted())
            assertEquals(1, starts)

            viewModel.playbackController.onPrepared(3_000L, 3_000L)
            viewModel.playbackController.togglePlayPause(3_000L)
            viewModel.playbackController.commitSeek(1_500L, 3_000L)
            viewModel.playbackController.onSeekCompleted(1_500L)
            assertEquals(1_500L, viewModel.playbackState.value.positionMs)

            viewModel.playbackController.onPlayerDisposed(1_500L)
            assertFalse(viewModel.playbackState.value.isPlaying)
            assertEquals(1_500L, viewModel.playbackState.value.positionMs)

            // 3. New Demo generation resets playback position and triggers fresh analysis
            modeContext.value = ModeContext(AppDataMode.LIVE, generationId = 3L, demoRunId = null)
            modeContext.value = ModeContext(AppDataMode.DEMO, generationId = 4L, demoRunId = "run-2")
            state.value = DemoVideoReplayState.Idle
            timeline.value = null
            runCurrent()

            assertEquals(0L, viewModel.playbackState.value.positionMs)
            assertFalse(viewModel.playbackState.value.isPlaying)
            assertTrue(viewModel.ensureSampleDemoAnalysisStarted())
            assertEquals(2, starts)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun sampleDemoPlaybackController_supportsPlayPauseStepReplayFromStart_andErrorRetry() {
        var nowMs = 1_000L
        val controller = SampleDemoPlaybackController(elapsedClockMs = { nowMs })

        controller.onPrepared(10_000L, 10_000L)
        assertEquals(10_000L, controller.state.value.durationMs)
        assertFalse(controller.state.value.isPlaying)

        controller.togglePlayPause(10_000L)
        assertTrue(controller.state.value.isPlaying)

        controller.stepBy(3_000L, 10_000L)
        assertEquals(3_000L, controller.state.value.positionMs)
        // Hold window protects position from stale tick before seek completes, then releases
        controller.onPositionTick(500L, true)
        assertEquals(3_000L, controller.state.value.positionMs)
        nowMs += 500L
        controller.onPositionTick(3_200L, true)
        assertEquals(3_200L, controller.state.value.positionMs)

        controller.onPlaybackCompleted(10_000L)
        assertFalse(controller.state.value.isPlaying)
        assertTrue(controller.state.value.isCompleted)
        assertEquals(10_000L, controller.state.value.positionMs)

        // Tapping primary play/replay at completion restarts from 0
        controller.togglePlayPause(10_000L)
        assertTrue(controller.state.value.isPlaying)
        assertFalse(controller.state.value.isCompleted)
        assertEquals(0L, controller.state.value.positionMs)

        controller.onPlaybackError("Codec failure")
        assertFalse(controller.state.value.isPlaying)
        assertEquals("Codec failure", controller.state.value.errorMessage)
        val prevRetry = controller.state.value.retryNonce
        controller.retryPlayback()
        assertNull(controller.state.value.errorMessage)
        assertEquals(prevRetry + 1, controller.state.value.retryNonce)
    }

    @Test
    fun sampleDemoPlaybackController_commitPendingSeek_usesLatestPendingSeekWithoutStaleCapture() {
        var nowMs = 2_000L
        val controller = SampleDemoPlaybackController(elapsedClockMs = { nowMs })
        controller.onPrepared(10_000L, 10_000L)

        // Rapid scrub preview + immediate commit (simulating tap or single-frame drag-release)
        controller.previewSeek(7_500L, 10_000L)
        assertTrue(controller.state.value.isSeeking)
        assertEquals(7_500L, controller.state.value.pendingSeekMs)
        assertFalse(controller.state.value.seekImmediate)
        val seqAfterPreview = controller.state.value.seekRequestSeq

        controller.commitPendingSeek(10_000L)
        val afterCommit = controller.state.value
        assertEquals(7_500L, afterCommit.positionMs)
        assertEquals(7_500L, afterCommit.pendingSeekMs)
        assertFalse(afterCommit.isSeeking)
        assertTrue(afterCommit.seekImmediate)
        assertEquals(seqAfterPreview + 1L, afterCommit.seekRequestSeq)
        assertEquals(nowMs + 400L, afterCommit.seekHoldUntilElapsedMs)

        // Stale tick during hold window cannot regress committed seek position
        controller.onPositionTick(100L, true)
        assertEquals(7_500L, controller.state.value.positionMs)

        // When pendingSeekMs was already cleared by seek completion, commitPendingSeek retains live positionMs
        controller.onSeekCompleted(7_500L)
        assertNull(controller.state.value.pendingSeekMs)
        controller.commitPendingSeek(10_000L)
        assertEquals(7_500L, controller.state.value.positionMs)
        assertEquals(7_500L, controller.state.value.pendingSeekMs)
        assertTrue(controller.state.value.seekImmediate)

        // Out-of-bounds preview clamps on commit and marks completed when paused at end
        controller.previewSeek(14_000L, 10_000L)
        controller.commitPendingSeek(10_000L)
        assertEquals(10_000L, controller.state.value.positionMs)
        assertTrue(controller.state.value.isCompleted)

        // Disposal while seeking, pending seek, or unprepared (null) preserves live controller position
        controller.previewSeek(6_000L, 10_000L)
        controller.onPlayerDisposed(0L)
        assertEquals(6_000L, controller.state.value.positionMs)
        assertNull(controller.state.value.pendingSeekMs)

        controller.commitSeek(4_500L, 10_000L)
        controller.onPlayerDisposed(null)
        assertEquals(4_500L, controller.state.value.positionMs)
        assertNull(controller.state.value.pendingSeekMs)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun TestScope.assertStateObserved(state: DemoVideoReplayState) {
        val coordinatorState = MutableStateFlow<DemoVideoReplayState>(DemoVideoReplayState.Idle)
        val viewModel = createViewModel(coordinatorState)
        val observed = mutableListOf<DemoVideoReplayState>()
        backgroundScope.launch { viewModel.replayState.collect { observed += it } }
        runCurrent()

        coordinatorState.value = state
        runCurrent()

        assertEquals(listOf(DemoVideoReplayState.Idle, state), observed)
        assertSame(coordinatorState, viewModel.replayState)
    }

    private fun createViewModel(
        state: MutableStateFlow<DemoVideoReplayState> = MutableStateFlow(DemoVideoReplayState.Idle),
        startReplay: (DemoVideoSource, DemoVideoReplayConfig) -> Job = { _, _ -> Job().also { it.complete() } },
        cancelReplay: (String) -> Unit = {},
        contentSourceFactory: (DemoVideoSelection) -> DemoVideoSource? = { null },
        modeContextSource: MutableStateFlow<ModeContext>? = null
    ) = DemoVideoReplayViewModel(state, startReplay, cancelReplay, contentSourceFactory, modeContextSource)
}
