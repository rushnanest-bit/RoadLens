package com.roadlens.app.ui.viewmodel

import com.roadlens.app.data.mode.DemoSessionManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Coordinates per-attempt [ScanAdmissionTracker] lifecycles, generation-scoped drain aggregation,
 * and lifecycle-independent evidence completion across [ScanViewModel] scans and [ScanViewModel.onCleared].
 */
internal class ScanAdmissionCoordinator(
    externalEvidenceScope: CoroutineScope?,
    initialGenerationId: Long = 0L,
) {
    private val lock = Any()
    private val ownEvidenceScope: CoroutineScope? =
        if (externalEvidenceScope == null) CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate) else null
    private val evidenceScope: CoroutineScope = externalEvidenceScope ?: ownEvidenceScope!!
    private var activeTracker: ScanAdmissionTracker? = null
    private val liveTrackers = HashMap<Long, ScanAdmissionTracker>()
    private val drainRegistry = DrainAggregationRegistry(initialGenerationId)
    private var cleared: Boolean = false
    private var startingAttempt: Boolean = false
    private var nextAttemptToken: Long = 0L

    fun currentTrackerFor(sessionToken: Long): ScanAdmissionTracker? = synchronized(lock) {
        activeTracker?.takeIf { it.attemptToken == sessionToken && !it.isDraining() }
    }

    fun hasActiveOrDrainingWork(): Boolean = synchronized(lock) { liveTrackers.isNotEmpty() }

    fun lifecycleState(): CameraScanLifecycleState = synchronized(lock) {
        when {
            activeTracker != null || startingAttempt -> CameraScanLifecycleState.ACTIVE_SCANNING
            liveTrackers.isNotEmpty() -> CameraScanLifecycleState.STOPPING_DRAINING
            else -> CameraScanLifecycleState.IDLE
        }
    }

    fun onGenerationChanged(generationId: Long) = synchronized(lock) {
        drainRegistry.onGenerationChanged(generationId) { gen -> hasLiveTrackersLocked(gen) }
    }

    fun recordAttemptOutcome(attemptToken: Long, outcome: PersistenceCommandOutcome) {
        if (outcome != PersistenceCommandOutcome.FAILED_PERSISTENCE) return
        val tracker = synchronized(lock) { liveTrackers[attemptToken] } ?: return
        tracker.recordPersistenceFailure()
    }

    fun tryBeginAttempt(sessionManager: DemoSessionManager?): AttemptAdmissionResult {
        val sessionToken = synchronized(lock) {
            if (cleared || activeTracker != null || startingAttempt) return AttemptAdmissionResult.RejectedDuplicateOrCleared
            startingAttempt = true
            (++nextAttemptToken)
        }
        val admissionToken = try {
            if (sessionManager != null) sessionManager.tryAcquireScanAdmission() ?: run {
                synchronized(lock) { startingAttempt = false }; return AttemptAdmissionResult.RejectedModeTransition
            } else null
        } catch (t: Throwable) { synchronized(lock) { startingAttempt = false }; throw t }
        var shouldClose = false
        val tracker = synchronized(lock) {
            startingAttempt = false
            if (cleared) { shouldClose = true; null } else {
                val trackerGen = admissionToken?.generationId ?: drainRegistry.currentGenerationId
                ScanAdmissionTracker(sessionToken, admissionToken, generationId = trackerGen, onFinalized = ::onTrackerDrained).also {
                    liveTrackers[sessionToken] = it
                    activeTracker = it
                }
            }
        }
        if (shouldClose) { admissionToken?.close(); return AttemptAdmissionResult.RejectedDuplicateOrCleared }
        return AttemptAdmissionResult.Admitted(tracker!!)
    }

    fun launchEvidence(tracker: ScanAdmissionTracker, recycleOnce: () -> Unit, block: suspend () -> Unit): Boolean =
        tracker.launchEvidence(evidenceScope, recycleOnce, block)

    fun drainAttempt(tracker: ScanAdmissionTracker, queue: SessionPersistenceQueue) {
        synchronized(lock) { if (activeTracker === tracker) activeTracker = null }
        tracker.markDraining()
        queue.whenAttemptDrained(tracker.attemptToken) { tracker.markQueueDrained() }
    }

    suspend fun awaitAllDrained(
        expectedGenerationId: Long? = null,
        timeoutMs: Long = DemoSessionManager.DEFAULT_DRAIN_TIMEOUT_MS,
    ): DrainAggregateSnapshot? {
        val waiter = synchronized(lock) {
            val targetGen = expectedGenerationId ?: drainRegistry.currentGenerationId
            drainRegistry.takeImmediateSnapshotIfIdle(targetGen) { hasLiveTrackersLocked(it) }?.let { return it }
            drainRegistry.registerWaiter(targetGen)
        }
        return try {
            withTimeoutOrNull(timeoutMs) { waiter.signal.await() }
        } finally {
            synchronized(lock) { drainRegistry.removeWaiter(waiter) { hasLiveTrackersLocked(it) } }
        }
    }

    fun onCleared(queue: SessionPersistenceQueue) {
        val current = synchronized(lock) { cleared = true; activeTracker.also { activeTracker = null } }
        current?.markDraining()
        queue.close()
        if (current != null) queue.whenAttemptDrained(current.attemptToken) { current.markQueueDrained() }
        if (synchronized(lock) { cleared && liveTrackers.isEmpty() }) ownEvidenceScope?.cancel()
    }

    private fun onTrackerDrained(tracker: ScanAdmissionTracker, persistenceFailed: Boolean) {
        val (readyWaiters, shouldCancel) = synchronized(lock) {
            liveTrackers.remove(tracker.attemptToken)
            val ready = drainRegistry.recordTrackerDrained(tracker.generationId, tracker.attemptToken, persistenceFailed) { hasLiveTrackersLocked(it) }
            ready to (cleared && liveTrackers.isEmpty())
        }
        readyWaiters.forEach { (waiter, snapshot) -> waiter.signal.complete(snapshot) }
        if (shouldCancel) ownEvidenceScope?.cancel()
    }

    private fun hasLiveTrackersLocked(generationId: Long): Boolean =
        liveTrackers.values.any { it.generationId == generationId }
}
