package com.roadlens.app.data.demo

import android.graphics.Bitmap
import com.roadlens.app.ai.RoadDefectDetector
import com.roadlens.app.data.demo.DemoVideoReplaySupport.isDemoRetirement
import com.roadlens.app.data.mode.DemoSessionManager
import com.roadlens.app.data.mode.ModeContext
import com.roadlens.app.domain.util.LiveDetectionDeduplicator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Coordinates Demo Mode AI Video Replay using [RoadDefectDetector.detectOnly],
 * [LiveDetectionDeduplicator], [com.roadlens.app.data.storage.DemoEvidenceStorage],
 * and [DemoSessionManager] leases. Persists sessions as VIDEO and detections as UNLOCATED.
 */
class DemoVideoReplayCoordinator(
    private val detector: RoadDefectDetector,
    private val sessionManager: DemoSessionManager,
    private val frameSampler: DemoVideoFrameSampler,
    private val deduplicatorFactory: () -> LiveDetectionDeduplicator = { LiveDetectionDeduplicator() },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val inferenceDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val bitmapRecycler: (Bitmap?) -> Unit = DemoVideoReplaySupport::recycleBitmapSafely
) {
    private val _replayState = MutableStateFlow<DemoVideoReplayState>(DemoVideoReplayState.Idle)
    val replayState: StateFlow<DemoVideoReplayState> = _replayState.asStateFlow()
    private val _analysisTimeline = MutableStateFlow<DemoVideoAnalysisTimeline?>(null)
    val analysisTimeline: StateFlow<DemoVideoAnalysisTimeline?> = _analysisTimeline.asStateFlow()
    val modeContext: StateFlow<ModeContext> get() = sessionManager.modeContext

    private val replayMutex = Mutex()
    private val runRegistry = DemoReplayRunRegistry(sessionManager.currentContext, _replayState, sessionManager::currentContext, _analysisTimeline)
    @Volatile internal var onContextCapturedBeforeRegisterForTesting: ((ModeContext) -> Unit)? = null
    @Volatile internal var onBeforeTimelinePublishForTesting: (() -> Unit)? = null

    fun startReplay(source: DemoVideoSource, config: DemoVideoReplayConfig = DemoVideoReplayConfig()): Job {
        val runId = runRegistry.nextRunId()
        val startCtx = sessionManager.currentContext.also { onContextCapturedBeforeRegisterForTesting?.invoke(it) }
        val job = scope.launch(start = CoroutineStart.LAZY) { runSerializedReplay(runId, startCtx.generationId, source, config) }
        return when (val reg = runRegistry.registerActiveRun(runId, startCtx, job)) {
            is RunRegistrationResult.RejectedStale -> job.apply { cancel(CancellationException("Demo mode exited.")) }
            is RunRegistrationResult.Registered -> {
                job.invokeOnCompletion { cause -> runRegistry.completeRunIfMatching(runId, startCtx.generationId, source.label, cause) }
                reg.supersededJob?.cancel(CancellationException(SUPERSEDED_REASON))
                job.start(); job
            }
        }
    }

    fun cancelReplay(reason: String = "Video replay cancelled.") { runRegistry.activeJob()?.cancel(CancellationException(reason)) }
    fun onModeContextRetired(retired: ModeContext) { runRegistry.jobForRetiredContext(retired)?.cancel(CancellationException("Demo mode exited.")) }
    fun onModeTransitioned(next: ModeContext) { runRegistry.resetForNewDemoGeneration(next)?.cancel(CancellationException("Demo mode exited.")) }

    suspend fun replayVideo(source: DemoVideoSource, config: DemoVideoReplayConfig = DemoVideoReplayConfig()): DemoVideoReplayState = coroutineScope {
        currentCoroutineContext().ensureActive()
        val runId = runRegistry.nextRunId()
        val startCtx = sessionManager.currentContext.also { onContextCapturedBeforeRegisterForTesting?.invoke(it) }
        val job = currentCoroutineContext()[Job] ?: error("Missing Job in replayVideo coroutine context")
        var registered = false
        val handle = job.invokeOnCompletion { cause ->
            if (registered) runRegistry.completeRunIfMatching(runId, startCtx.generationId, source.label, cause)
        }
        var failureCause: Throwable? = null
        try {
            when (val reg = runRegistry.registerActiveRun(runId, startCtx, job)) {
                is RunRegistrationResult.RejectedStale -> throw CancellationException("Demo mode exited.")
                is RunRegistrationResult.Registered -> { registered = true; reg.supersededJob?.cancel(CancellationException(SUPERSEDED_REASON)) }
            }
            currentCoroutineContext().ensureActive()
            runSerializedReplay(runId, startCtx.generationId, source, config)
        } catch (t: Throwable) {
            failureCause = t; throw t
        } finally {
            handle.dispose()
            if (registered) runRegistry.completeRunIfMatching(runId, startCtx.generationId, source.label, failureCause)
        }
    }

    private suspend fun runSerializedReplay(runId: Long, startGenerationId: Long, source: DemoVideoSource, config: DemoVideoReplayConfig): DemoVideoReplayState = try {
        require(config.sampleIntervalMs > 0L) { "sampleIntervalMs must be positive" }
        require(config.maxFrameDimensionPx > 0) { "maxFrameDimensionPx must be positive" }
        replayMutex.withLock {
            currentCoroutineContext().ensureActive()
            val startCtx = sessionManager.currentContext
            val precheckError = resolveReplayPrecheckError(startCtx, startGenerationId, detector.isModelLoaded())
            if (precheckError != null) {
                DemoVideoReplayState.Failed(source.label, null, 0, 0, 0, precheckError).also { publish(runId, startGenerationId, it) }
            } else executeReplayLocked(runId, startCtx, source, config)
        }
    } catch (ce: CancellationException) {
        publish(runId, startGenerationId, DemoVideoReplayState.Cancelled(source.label, null, 0, 0, 0, ce.message?.takeIf { it.isNotBlank() } ?: "Video replay cancelled."))
        throw ce
    } catch (t: Throwable) {
        DemoVideoReplayState.Failed(source.label, null, 0, 0, 0, t.message ?: "Video replay failed before execution.").also { publish(runId, startGenerationId, it) }
    }

    private suspend fun executeReplayLocked(runId: Long, startCtx: ModeContext, source: DemoVideoSource, config: DemoVideoReplayConfig): DemoVideoReplayState {
        var frameSession: VideoFrameSession? = null; var sessionId: String? = null
        var processedFrames = 0; var decodedFrames = 0; var totalFrames = 0; var detectionsPersisted = 0
        val genId = startCtx.generationId
        try {
            return coroutineScope {
                val replayJob = currentCoroutineContext()[Job]
                val modeWatcher = launch {
                    sessionManager.modeContext.first { (it.generationId != genId) || !it.isDemo }
                    replayJob?.cancel(CancellationException("Demo mode exited."))
                }
                try {
                    val activeVideo = withContext(ioDispatcher) { frameSampler.openSession(source).also { frameSession = it } }
                    val metadata = activeVideo.metadata
                    require(metadata.hasVideoTrack != false) { "Selected file does not contain a video track." }
                    val timestampsMs = VideoFrameSamplingMath.computeSampleTimestampsMs(metadata.durationMs, config.sampleIntervalMs)
                    if (timestampsMs.isEmpty()) return@coroutineScope DemoVideoReplayState.Failed(source.label, null, 0, 0, 0, "Video has zero duration or no sampleable frames.").also { publish(runId, genId, it) }
                    totalFrames = timestampsMs.size
                    DemoVideoReplaySupport.ensureDemoActive(sessionManager, startCtx)
                    val createdSessionId = DemoVideoReplaySupport.startVideoSession(sessionManager, startCtx, source, config).also { sessionId = it }
                    val deduplicator = deduplicatorFactory().apply { reset(createdSessionId) }
                    val timelineFrames = ArrayList<SampledVideoFrameDetections>(totalFrames)
                    val baseWallMs = clockMs()
                    publish(runId, genId, DemoVideoReplayState.Running(source.label, createdSessionId, 0, totalFrames, 0L, metadata.durationMs, 0))
                    for ((index, framePosMs) in timestampsMs.withIndex()) {
                        currentCoroutineContext().ensureActive()
                        DemoVideoReplaySupport.ensureDemoActive(sessionManager, startCtx)
                        val outcome = DemoVideoReplaySupport.processSingleFrame(
                            sessionManager, startCtx, createdSessionId, activeVideo, framePosMs, config.maxFrameDimensionPx,
                            detector, deduplicator, baseWallMs + framePosMs, ioDispatcher, inferenceDispatcher, bitmapRecycler
                        )
                        if (outcome.decoded) {
                            decodedFrames += 1
                            timelineFrames.add(SampledVideoFrameDetections(framePosMs, outcome.imageWidth, outcome.imageHeight, outcome.rawDetections))
                        }
                        detectionsPersisted += outcome.detectionsPersisted; processedFrames = index + 1
                        publish(runId, genId, DemoVideoReplayState.Running(source.label, createdSessionId, processedFrames, totalFrames, framePosMs, metadata.durationMs, detectionsPersisted))
                        if ((processedFrames % TELEMETRY_INTERVAL_FRAMES == 0) && (processedFrames < totalFrames)) {
                            DemoVideoReplaySupport.updateTelemetry(sessionManager, startCtx, createdSessionId, processedFrames)
                        }
                    }
                    DemoVideoReplaySupport.ensureDemoActive(sessionManager, startCtx)
                    check(decodedFrames > 0) { "Could not decode any video frames from ${source.label}." }
                    DemoVideoReplaySupport.finishVideoSession(sessionManager, startCtx, createdSessionId, processedFrames)
                    currentCoroutineContext().ensureActive()
                    val timeline = DemoVideoAnalysisTimeline.build(source, genId, config.sampleIntervalMs, metadata, timelineFrames)
                    onBeforeTimelinePublishForTesting?.invoke()
                    val completed = DemoVideoReplayState.Completed(source.label, createdSessionId, processedFrames, totalFrames, metadata.durationMs, detectionsPersisted)
                    publish(runId, genId, completed, timeline)
                        ?: DemoVideoReplayState.Cancelled(source.label, createdSessionId, processedFrames, totalFrames, detectionsPersisted, "Demo mode exited.")
                } finally { modeWatcher.cancel() }
            }
        } catch (ce: CancellationException) {
            DemoVideoReplaySupport.finalizePartialSessionIfActive(sessionManager, startCtx, sessionId, processedFrames, "Replay Cancelled")
            publish(runId, genId, DemoVideoReplayState.Cancelled(source.label, sessionId, processedFrames, totalFrames, detectionsPersisted, ce.message ?: "Video replay cancelled."))
            throw ce
        } catch (t: Throwable) {
            if (t.isDemoRetirement()) {
                return DemoVideoReplayState.Cancelled(source.label, sessionId, processedFrames, totalFrames, detectionsPersisted, "Demo mode exited.").also { publish(runId, genId, it) }
            }
            DemoVideoReplaySupport.finalizePartialSessionIfActive(sessionManager, startCtx, sessionId, processedFrames, "Replay Failed")
            return DemoVideoReplayState.Failed(source.label, sessionId, processedFrames, totalFrames, detectionsPersisted, t.message ?: "Video replay failed.").also { publish(runId, genId, it) }
        } finally { runCatching { frameSession?.close() } }
    }

    private fun publish(runId: Long, generationId: Long, state: DemoVideoReplayState, timeline: DemoVideoAnalysisTimeline? = null) =
        runRegistry.publish(runId, generationId, state, timeline)

    companion object {
        const val SOURCE_MODE_VIDEO = "VIDEO"
        private const val TELEMETRY_INTERVAL_FRAMES = 5
        private const val SUPERSEDED_REASON = "Superseded by a new video replay."
    }
}
