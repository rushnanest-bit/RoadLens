package com.roadlens.app.data.demo

import com.roadlens.app.data.mode.ModeContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.concurrent.atomic.AtomicLong

internal sealed interface RunRegistrationResult {
    data class Registered(val supersededJob: Job?) : RunRegistrationResult
    data object RejectedStale : RunRegistrationResult
}

/**
 * Thread-safe run-registration and generation-fencing state for [DemoVideoReplayCoordinator].
 * Ensures delayed completions, failures, or cancellations from retired Demo generations cannot
 * overwrite newer Demo generation state or publish timelines into LIVE mode.
 */
internal class DemoReplayRunRegistry(
    initialContext: ModeContext,
    private val replayState: MutableStateFlow<DemoVideoReplayState>,
    private val currentContextProvider: () -> ModeContext,
    private val analysisTimeline: MutableStateFlow<DemoVideoAnalysisTimeline?> = MutableStateFlow(null)
) {
    private data class ActiveRun(
        val runId: Long,
        val generationId: Long,
        val job: Job,
        var terminalPublished: Boolean = false
    )

    private val lock = Any()
    private val runSequence = AtomicLong(0L)
    private var activeRun: ActiveRun? = null
    private var latestDemoGenerationId: Long? = initialContext.takeIf { it.isDemo }?.generationId
    private val retiredDemoGenerationIds = HashSet<Long>()

    fun nextRunId(): Long = runSequence.incrementAndGet()
    fun activeJob(): Job? = synchronized(lock) { activeRun?.job }

    fun jobForRetiredContext(retired: ModeContext): Job? = synchronized(lock) {
        if (retired.isDemo) {
            retiredDemoGenerationIds.add(retired.generationId)
            analysisTimeline.value = null
        }
        activeRun?.takeIf { it.generationId == retired.generationId }?.job
    }

    fun registerActiveRun(runId: Long, capturedContext: ModeContext, job: Job): RunRegistrationResult = synchronized(lock) {
        val liveContext = currentContextProvider()
        if (isStaleRegistrationLocked(capturedContext, liveContext)) return@synchronized RunRegistrationResult.RejectedStale
        if (liveContext.isDemo) latestDemoGenerationId = liveContext.generationId
        val previousJob = activeRun?.job
        activeRun = ActiveRun(runId, capturedContext.generationId, job)
        analysisTimeline.value = null
        RunRegistrationResult.Registered(previousJob)
    }

    fun resetForNewDemoGeneration(next: ModeContext): Job? {
        if (!next.isDemo) {
            synchronized(lock) { analysisTimeline.value = null }
            return null
        }
        return synchronized(lock) {
            if (next.generationId == latestDemoGenerationId) return@synchronized null
            latestDemoGenerationId = next.generationId
            retiredDemoGenerationIds.removeAll { it < next.generationId }
            val staleJob = activeRun?.takeIf { it.generationId != next.generationId }?.job
            activeRun = null
            analysisTimeline.value = null
            replayState.value = DemoVideoReplayState.Idle
            staleJob
        }
    }

    fun publish(
        runId: Long,
        generationId: Long,
        state: DemoVideoReplayState,
        completedTimeline: DemoVideoAnalysisTimeline? = null
    ): DemoVideoReplayState? = synchronized(lock) {
        val currentContext = currentContextProvider()
        if (isStaleRunLocked(generationId, currentContext)) return@synchronized null
        val current = activeRun?.takeIf { it.runId == runId && it.generationId == generationId } ?: return@synchronized null
        if (current.terminalPublished) return@synchronized null
        val isRetiredOrLive = isRetiredOrNonDemoLocked(generationId, currentContext)
        if (state is DemoVideoReplayState.Running && isRetiredOrLive) return@synchronized null
        if ((state is DemoVideoReplayState.Completed || completedTimeline != null) && isRetiredOrLive) {
            analysisTimeline.value = null
            val cancelled = DemoVideoReplayState.Cancelled(
                sourceLabel = (state as? DemoVideoReplayState.Completed)?.sourceLabel ?: "",
                sessionId = (state as? DemoVideoReplayState.Completed)?.sessionId,
                processedFrames = (state as? DemoVideoReplayState.Completed)?.processedFrames ?: 0,
                totalFrames = (state as? DemoVideoReplayState.Completed)?.totalFrames ?: 0,
                detectionsPersisted = (state as? DemoVideoReplayState.Completed)?.detectionsPersisted ?: 0,
                reason = "Demo mode exited."
            )
            replayState.value = cancelled
            current.terminalPublished = true
            return@synchronized cancelled
        }
        if (state is DemoVideoReplayState.Completed) {
            analysisTimeline.value = completedTimeline
        } else if (state !is DemoVideoReplayState.Running) {
            analysisTimeline.value = null
        }
        replayState.value = state
        if (state !is DemoVideoReplayState.Running) current.terminalPublished = true
        state
    }

    fun completeRunIfMatching(runId: Long, generationId: Long, sourceLabel: String, cause: Throwable?) {
        synchronized(lock) {
            val currentContext = currentContextProvider()
            val current = activeRun?.takeIf { it.runId == runId && it.generationId == generationId } ?: return
            if (!isStaleRunLocked(generationId, currentContext) && !current.terminalPublished && cause is CancellationException) {
                val reason = cause.message?.takeIf { it.isNotBlank() } ?: "Video replay cancelled."
                analysisTimeline.value = null
                replayState.value = DemoVideoReplayState.Cancelled(sourceLabel, null, 0, 0, 0, reason)
                current.terminalPublished = true
            }
            activeRun = null
        }
    }

    private fun isStaleRegistrationLocked(capturedContext: ModeContext, liveContext: ModeContext): Boolean {
        if (capturedContext.generationId != liveContext.generationId) return true
        if (capturedContext.isDemo != liveContext.isDemo) return true
        if (capturedContext.isDemo && retiredDemoGenerationIds.contains(capturedContext.generationId)) return true
        val latestDemo = latestDemoGenerationId
        return latestDemo != null && capturedContext.generationId < latestDemo
    }

    private fun isStaleRunLocked(generationId: Long, currentContext: ModeContext): Boolean {
        val latestDemo = latestDemoGenerationId
        if (latestDemo != null && generationId < latestDemo) return true
        if (currentContext.isDemo && currentContext.generationId != generationId) return true
        return false
    }

    private fun isRetiredOrNonDemoLocked(generationId: Long, currentContext: ModeContext): Boolean =
        retiredDemoGenerationIds.contains(generationId) || !currentContext.isDemo || currentContext.generationId != generationId
}

internal fun resolveReplayPrecheckError(
    startCtx: ModeContext,
    startGenerationId: Long,
    detectorLoaded: Boolean
): String? = when {
    !startCtx.isDemo -> "AI Video Replay requires active Demo Mode."
    startCtx.generationId != startGenerationId -> "Demo mode exited."
    !detectorLoaded -> "Detection model is not loaded."
    else -> null
}
