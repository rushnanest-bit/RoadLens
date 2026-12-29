package com.roadlens.app.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.roadlens.app.data.demo.DemoVideoAnalysisTimeline
import com.roadlens.app.data.demo.DemoVideoReplayConfig
import com.roadlens.app.data.demo.DemoVideoReplayCoordinator
import com.roadlens.app.data.demo.DemoVideoReplayState
import com.roadlens.app.data.demo.DemoVideoSelection
import com.roadlens.app.data.demo.DemoVideoSelectionResult
import com.roadlens.app.data.demo.DemoVideoSource
import com.roadlens.app.data.mode.ModeContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicReference

/**
 * Activity-scoped UI adapter for the application-owned [DemoVideoReplayCoordinator].
 */
class DemoVideoReplayViewModel internal constructor(
    private val replayStateSource: StateFlow<DemoVideoReplayState>,
    private val startReplayRequest: (DemoVideoSource, DemoVideoReplayConfig) -> Job,
    private val cancelReplayRequest: (String) -> Unit,
    private val contentSourceFactory: (DemoVideoSelection) -> DemoVideoSource? = ::createContentUriSource,
    private val modeContextSource: StateFlow<ModeContext>? = null,
    private val analysisTimelineSource: StateFlow<DemoVideoAnalysisTimeline?> = MutableStateFlow(null)
) : ViewModel() {

    private class InFlightLaunch(val generationId: Long?)

    constructor(coordinator: DemoVideoReplayCoordinator) : this(
        replayStateSource = coordinator.replayState,
        startReplayRequest = coordinator::startReplay,
        cancelReplayRequest = coordinator::cancelReplay,
        modeContextSource = coordinator.modeContext,
        analysisTimelineSource = coordinator.analysisTimeline
    )

    val replayState: StateFlow<DemoVideoReplayState> = replayStateSource
    val analysisTimeline: StateFlow<DemoVideoAnalysisTimeline?> = analysisTimelineSource
    internal val playbackController = SampleDemoPlaybackController()
    val playbackState: StateFlow<SampleDemoPlaybackState> = playbackController.state

    private val selectionLock = Any()
    private var lastObservedContext: ModeContext? = modeContextSource?.value
    private val _videoSelection = MutableStateFlow(DemoVideoSelectionState())
    val videoSelection = _videoSelection.asStateFlow()

    private val inFlightLaunch = AtomicReference<InFlightLaunch?>(null)
    private val _isLaunchInFlight = MutableStateFlow(false)
    val isLaunchInFlight: StateFlow<Boolean> = _isLaunchInFlight.asStateFlow()

    init {
        modeContextSource?.let { source ->
            viewModelScope.launch { source.collect(::onModeContextChanged) }
        }
    }

    /**
     * Automatically starts bundled Sample Demo pre-analysis unless analysis is already running,
     * launch is in flight, or completed for the current Demo generation.
     */
    fun ensureSampleDemoAnalysisStarted(config: DemoVideoReplayConfig = DemoVideoReplayConfig()): Boolean {
        syncModeContext()
        val currentState = replayState.value
        val activeTimeline = analysisTimeline.value
        val currentGenId = modeContextSource?.value?.generationId
        val sampleSource = DemoVideoSource.BundledAsset(SAMPLE_DEMO_ASSET_PATH)
        val completedForGen = currentState is DemoVideoReplayState.Completed &&
            activeTimeline != null &&
            activeTimeline.source == sampleSource &&
            (currentGenId == null || activeTimeline.generationId == currentGenId)
        if (completedForGen || currentState is DemoVideoReplayState.Running || _isLaunchInFlight.value) return false
        return startSampleDemoReplay(config)
    }

    /** Starts replay of the verified bundled sample video without altering personal selection. */
    fun startSampleDemoReplay(config: DemoVideoReplayConfig = DemoVideoReplayConfig()): Boolean {
        syncModeContext()
        if (replayState.value is DemoVideoReplayState.Running) return false
        return launchWithErrorHandling { startReplay(DemoVideoSource.BundledAsset(SAMPLE_DEMO_ASSET_PATH), config) }
    }

    /** Starts replay from the currently selected video using [DemoVideoReplayConfig] defaults. */
    fun startSelectedReplay(config: DemoVideoReplayConfig = DemoVideoReplayConfig()): Boolean {
        syncModeContext()
        if (replayState.value is DemoVideoReplayState.Running) return false
        val selection = _videoSelection.value.selection ?: return showVideoSelectionError("Select a video before starting replay.").let { false }
        val source = contentSourceFactory(selection) ?: return showVideoSelectionError("This video source cannot be opened.").let { false }
        return launchWithErrorHandling { startReplay(source, config) }
    }

    /** Starts one replay request; blocks duplicate launches in the same Demo generation. */
    fun startReplay(source: DemoVideoSource, config: DemoVideoReplayConfig = DemoVideoReplayConfig()): Boolean {
        val launchToken = synchronized(selectionLock) {
            modeContextSource?.value?.let(::onModeContextChangedLocked)
            if (replayState.value is DemoVideoReplayState.Running) return false
            val token = InFlightLaunch(modeContextSource?.value?.generationId)
            if (!inFlightLaunch.compareAndSet(null, token)) return false
            _isLaunchInFlight.value = true
            playbackController.reset()
            token
        }
        return try {
            val job = startReplayRequest(source, config)
            job.invokeOnCompletion { clearInFlightLaunch(launchToken) }
            true
        } catch (failure: Throwable) {
            clearInFlightLaunch(launchToken)
            throw failure
        }
    }

    fun cancelReplay(reason: String = "Video replay cancelled.") = cancelReplayRequest(reason)

    fun onVideoPickerResult(result: DemoVideoSelectionResult?) {
        syncModeContext()
        if (replayState.value is DemoVideoReplayState.Running || _isLaunchInFlight.value) return
        when (result) {
            null -> Unit
            is DemoVideoSelectionResult.Valid -> selectVideo(result.selection)
            is DemoVideoSelectionResult.Invalid -> showVideoSelectionError(result.message)
        }
    }

    fun selectVideo(selection: DemoVideoSelection) {
        syncModeContext()
        if (replayState.value is DemoVideoReplayState.Running || _isLaunchInFlight.value) return
        val error = when {
            !selection.uri.startsWith("content://", ignoreCase = true) -> "This video source cannot be opened."
            selection.displayName.isBlank() -> "The selected video has no readable name."
            (selection.mimeType != null) && !selection.mimeType.startsWith("video/", ignoreCase = true) ->
                "Choose a supported video file."
            else -> null
        }
        if (error != null) showVideoSelectionError(error)
        else synchronized(selectionLock) { _videoSelection.value = DemoVideoSelectionState(selection = selection) }
    }

    fun showVideoSelectionError(message: String) {
        synchronized(selectionLock) { _videoSelection.value = _videoSelection.value.copy(errorMessage = message) }
    }

    private inline fun launchWithErrorHandling(block: () -> Boolean): Boolean = try {
        val started = block()
        if (started) synchronized(selectionLock) { _videoSelection.value = _videoSelection.value.copy(errorMessage = null) }
        started
    } catch (ce: CancellationException) {
        throw ce
    } catch (t: Throwable) {
        showVideoSelectionError(t.message?.takeIf { it.isNotBlank() } ?: "Could not start video replay.")
        false
    }

    private fun clearInFlightLaunch(token: InFlightLaunch) {
        synchronized(selectionLock) { if (inFlightLaunch.compareAndSet(token, null)) _isLaunchInFlight.value = false }
    }

    private fun syncModeContext() { modeContextSource?.value?.let(::onModeContextChanged) }
    private fun onModeContextChanged(current: ModeContext) { synchronized(selectionLock) { onModeContextChangedLocked(current) } }

    private fun onModeContextChangedLocked(current: ModeContext) {
        val previous = lastObservedContext ?: run { lastObservedContext = current; return }
        if ((previous.generationId == current.generationId) && (previous.isDemo == current.isDemo)) return
        lastObservedContext = current
        if ((previous.isDemo && !current.isDemo) || (previous.generationId != current.generationId)) {
            _videoSelection.value = DemoVideoSelectionState()
            playbackController.reset()
            val existing = inFlightLaunch.get()
            if (existing != null && existing.generationId != current.generationId) {
                if (inFlightLaunch.compareAndSet(existing, null)) _isLaunchInFlight.value = false
            }
        }
    }

    companion object {
        const val SAMPLE_DEMO_ASSET_PATH = "Demo/sample_video.mp4"
        val SAMPLE_DEMO_SOURCE_LABEL = DemoVideoSource.BundledAsset(SAMPLE_DEMO_ASSET_PATH).label
    }
}
