package com.roadlens.app.ui.viewmodel

import kotlinx.coroutines.CompletableDeferred

/**
 * Authoritative camera-scan lifecycle states owned by [ScanAdmissionCoordinator].
 */
internal enum class CameraScanLifecycleState {
    ACTIVE_SCANNING,
    STOPPING_DRAINING,
    IDLE
}

/**
 * Immutable generation-scoped drain outcome snapshot shared across concurrent waiters.
 */
internal data class DrainAggregateSnapshot(
    val generationId: Long,
    val hasPersistenceFailure: Boolean,
    val contributedAttemptCount: Int
)

/**
 * Result of stopping/draining active Demo camera-scan work prior to leaving Demo Mode.
 */
internal sealed interface ScanDrainResult {
    data class Drained(val snapshot: DrainAggregateSnapshot) : ScanDrainResult
    data class StopRequestFailed(val message: String) : ScanDrainResult
    data class DrainTimedOut(val message: String) : ScanDrainResult
}

/**
 * Generation-scoped accumulator recording each finalized [ScanAdmissionTracker] once by attempt token.
 */
internal class GenerationDrainAccumulator(val generationId: Long) {
    private val contributedTokens = HashSet<Long>()
    private var anyPersistenceFailure = false

    fun record(attemptToken: Long, persistenceFailed: Boolean) {
        if (contributedTokens.add(attemptToken) && persistenceFailed) {
            anyPersistenceFailure = true
        }
    }

    fun snapshot(): DrainAggregateSnapshot =
        DrainAggregateSnapshot(generationId, anyPersistenceFailure, contributedTokens.size)
}

internal class GenerationDrainWaiter(
    val generationId: Long,
    val signal: CompletableDeferred<DrainAggregateSnapshot> = CompletableDeferred()
)

/**
 * Coordinates generation-scoped drain accumulators and waiter delivery under [ScanAdmissionCoordinator]'s lock.
 */
internal class DrainAggregationRegistry(initialGenerationId: Long = 0L) {
    var currentGenerationId: Long = initialGenerationId
        private set

    private val accumulators = HashMap<Long, GenerationDrainAccumulator>()
    private val waiters = mutableListOf<GenerationDrainWaiter>()

    fun onGenerationChanged(
        newGenerationId: Long,
        hasLiveTrackersForGen: (Long) -> Boolean
    ) {
        if (newGenerationId == currentGenerationId) return
        currentGenerationId = newGenerationId
        accumulators.getOrPut(newGenerationId) { GenerationDrainAccumulator(newGenerationId) }
        pruneOldGenerations(hasLiveTrackersForGen)
    }

    fun takeImmediateSnapshotIfIdle(
        targetGenerationId: Long,
        hasLiveTrackersForGen: (Long) -> Boolean
    ): DrainAggregateSnapshot? {
        if (hasLiveTrackersForGen(targetGenerationId)) return null
        return accumulators[targetGenerationId]?.snapshot()
            ?: DrainAggregateSnapshot(targetGenerationId, hasPersistenceFailure = false, contributedAttemptCount = 0)
    }

    fun registerWaiter(targetGenerationId: Long): GenerationDrainWaiter =
        GenerationDrainWaiter(targetGenerationId).also { waiters.add(it) }

    fun removeWaiter(
        waiter: GenerationDrainWaiter,
        hasLiveTrackersForGen: (Long) -> Boolean
    ) {
        waiters.remove(waiter)
        pruneGenerationIfUnused(waiter.generationId, hasLiveTrackersForGen)
    }

    fun recordTrackerDrained(
        trackerGenerationId: Long,
        attemptToken: Long,
        persistenceFailed: Boolean,
        hasLiveTrackersForGen: (Long) -> Boolean
    ): List<Pair<GenerationDrainWaiter, DrainAggregateSnapshot>> {
        val acc = accumulators.getOrPut(trackerGenerationId) { GenerationDrainAccumulator(trackerGenerationId) }
        acc.record(attemptToken, persistenceFailed)
        if (hasLiveTrackersForGen(trackerGenerationId)) return emptyList()

        val snap = acc.snapshot()
        val ready = waiters.filter { it.generationId == trackerGenerationId }
        if (ready.isNotEmpty()) waiters.removeAll(ready)
        if (trackerGenerationId != currentGenerationId) accumulators.remove(trackerGenerationId)
        return ready.map { it to snap }
    }

    private fun pruneOldGenerations(hasLiveTrackersForGen: (Long) -> Boolean) {
        val stale = accumulators.keys.filter { genId ->
            genId != currentGenerationId &&
                !hasLiveTrackersForGen(genId) &&
                waiters.none { it.generationId == genId }
        }
        stale.forEach { accumulators.remove(it) }
    }

    private fun pruneGenerationIfUnused(
        generationId: Long,
        hasLiveTrackersForGen: (Long) -> Boolean
    ) {
        if (
            generationId != currentGenerationId &&
            !hasLiveTrackersForGen(generationId) &&
            waiters.none { it.generationId == generationId }
        ) {
            accumulators.remove(generationId)
        }
    }
}
