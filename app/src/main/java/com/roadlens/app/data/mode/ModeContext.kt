package com.roadlens.app.data.mode

import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

enum class AppDataMode {
    LIVE,
    DEMO
}

/**
 * Immutable identity and metadata snapshot for a mode generation.
 */
data class ModeContext(
    val mode: AppDataMode,
    val generationId: Long,
    val demoRunId: String? = null
) {
    val isDemo: Boolean get() = mode == AppDataMode.DEMO
}

/**
 * Authoritative token proving an active or draining camera scan has been admitted
 * under a specific [ModeContext] generation. Releasing via [close] is thread-safe and idempotent.
 */
class ScanAdmissionToken internal constructor(
    val context: ModeContext,
    private val onRelease: (ScanAdmissionToken) -> Unit
) : AutoCloseable {
    val generationId: Long get() = context.generationId
    private val released = AtomicBoolean(false)

    fun isReleased(): Boolean = released.get()

    override fun close() {
        if (released.compareAndSet(false, true)) {
            onRelease(this)
        }
    }
}

/**
 * Pairs a captured [ModeContext] with an acquired [OperationLease] for asynchronous work.
 */
data class LeasedModeContext(
    val context: ModeContext,
    val lease: OperationLease
) : AutoCloseable {
    override fun close() = lease.release()
}

/**
 * CoroutineContext element propagating an active lease for reentrant nested operations.
 */
internal class ActiveModeLease(
    val context: ModeContext,
    val lease: OperationLease
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ActiveModeLease>
}

/**
 * Compatibility/observation hook reporting whether an external scan guard considers a scan active.
 * Authoritative scan admission is enforced by [DemoSessionManager]'s [ScanAdmissionToken] registry.
 */
interface ActiveScanGuard {
    fun hasBlockingScanActivity(): Boolean
}

sealed interface ModeTransitionResult {
    data class Switched(val context: ModeContext) : ModeTransitionResult
    data class AlreadyInMode(val context: ModeContext) : ModeTransitionResult
    data class StaleGeneration(val expectedGenerationId: Long, val currentContext: ModeContext) : ModeTransitionResult
    data class BlockedByActiveScan(val reason: String) : ModeTransitionResult
    data class TransitionFailed(val message: String, val rolledBackToLive: Boolean) : ModeTransitionResult
}

class ModeTransitionInProgressException(
    message: String = "Operation rejected because a mode transition is in progress."
) : IllegalStateException(message)

class ModeLeaseInvalidException(
    val generationId: Long,
    message: String = "Active mode lease for generation $generationId is released or retired."
) : IllegalStateException(message)

class NestedModeTransitionException(
    val generationId: Long,
    message: String = "Cannot initiate mode transition while holding an active lease for generation $generationId."
) : IllegalStateException(message)
