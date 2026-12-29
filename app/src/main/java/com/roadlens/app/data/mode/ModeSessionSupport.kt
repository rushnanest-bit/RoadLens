package com.roadlens.app.data.mode

import com.roadlens.app.data.repository.DemoInMemoryRepository
import com.roadlens.app.data.repository.DemoRepositoryRetiredException
import com.roadlens.app.data.repository.RoadInspectionDataSource
import com.roadlens.app.data.storage.DemoEvidenceStorage
import com.roadlens.app.data.storage.EvidenceStorage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal inline fun runModeSafely(block: () -> Unit) {
    try {
        block()
    } catch (ce: CancellationException) {
        throw ce
    } catch (_: Exception) {
    }
}

internal suspend fun ensureNotInsideActiveLease() {
    currentCoroutineContext()[ActiveModeLease]?.let {
        throw NestedModeTransitionException(it.context.generationId)
    }
}

internal suspend fun awaitStartupBarrierSafely(awaitStartupCleanup: suspend () -> Unit): String? = try {
    awaitStartupCleanup()
    null
} catch (ce: CancellationException) {
    if (!currentCoroutineContext().isActive) throw ce
    ce.message?.takeIf { it.isNotBlank() } ?: "Startup demo cleanup was cancelled."
} catch (t: Throwable) {
    t.message?.takeIf { it.isNotBlank() } ?: "Startup demo cleanup failed."
}

internal suspend fun awaitDrainWithinTimeout(
    drainWaiter: CompletableDeferred<Unit>?,
    drainTimeoutMs: Long
): Boolean = drainWaiter == null || (withTimeoutOrNull(drainTimeoutMs) { drainWaiter.await(); true } ?: false)

internal fun retireDemoResources(
    evidenceStorage: EvidenceStorage,
    dataSource: RoadInspectionDataSource
) {
    (evidenceStorage as? DemoEvidenceStorage)?.markRetired()
    (dataSource as? DemoInMemoryRepository)?.markRetired()
}

internal fun launchDeferredCleanup(
    cleanupScope: CoroutineScope,
    drainWaiter: CompletableDeferred<Unit>?,
    cleanup: (suspend () -> Unit)?
) {
    if (cleanup == null) return
    cleanupScope.launch {
        withContext(NonCancellable) {
            drainWaiter?.await()
            runModeSafely { cleanup() }
        }
    }
}

internal data class GenerationEntry(
    val context: ModeContext,
    val dataSource: RoadInspectionDataSource,
    val evidenceStorage: EvidenceStorage,
    val gate: GenerationGate = GenerationGate(),
    val onCleanup: (suspend () -> Unit)? = null
)

internal sealed interface AtomicGateCheck<out T> {
    data class Rejected(val result: ModeTransitionResult) : AtomicGateCheck<Nothing>
    data class Proceed<T>(val entry: T, val drainWaiter: CompletableDeferred<Unit>?) : AtomicGateCheck<T>
}

internal suspend fun awaitBarrierOrRestoreAdmission(
    awaitStartupCleanup: suspend () -> Unit,
    restoreScanAdmission: () -> Unit
): ModeTransitionResult.TransitionFailed? {
    val barrierError = try {
        awaitStartupBarrierSafely(awaitStartupCleanup)
    } catch (ce: CancellationException) {
        restoreScanAdmission()
        throw ce
    }
    if (barrierError != null) {
        restoreScanAdmission()
        return ModeTransitionResult.TransitionFailed(barrierError, rolledBackToLive = true)
    }
    return null
}

internal suspend fun rollbackEnterDemo(
    gate: GenerationGate,
    demoStorage: DemoEvidenceStorage?,
    onRestoreAdmission: () -> Unit = {}
) {
    withContext(NonCancellable) {
        gate.reopenIfNotRetired()
        onRestoreAdmission()
        demoStorage?.markRetired()
        runModeSafely { demoStorage?.cleanupDemoRun() }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal fun <T> buildModeAwareFlow(
    modeContext: StateFlow<ModeContext>,
    isContextActive: (ModeContext) -> Boolean,
    resolveActiveSource: (ModeContext) -> RoadInspectionDataSource?,
    acquirePinnedSource: (ActiveModeLease) -> Pair<RoadInspectionDataSource, OperationLease>,
    build: (RoadInspectionDataSource) -> Flow<T>
): Flow<T> = flow {
    val inherited = currentCoroutineContext()[ActiveModeLease]
    if (inherited != null) {
        val (source, childLease) = acquirePinnedSource(inherited)
        childLease.use { emitAll(build(source)) }
    } else {
        emitAll(
            modeContext.flatMapLatest { ctx ->
                val source = resolveActiveSource(ctx) ?: return@flatMapLatest emptyFlow()
                build(source).catch { e ->
                    if (e is DemoRepositoryRetiredException && !isContextActive(ctx)) {
                        // Generation retired while flatMapLatest switched to the newer mode; ignore superseded error.
                    } else {
                        throw e
                    }
                }
            }
        )
    }
}
