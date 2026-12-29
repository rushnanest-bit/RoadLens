package com.roadlens.app.ui.viewmodel

import com.roadlens.app.data.mode.LeasedModeContext
import com.roadlens.app.data.mode.ModeLeaseInvalidException
import com.roadlens.app.data.mode.ModeTransitionInProgressException
import com.roadlens.app.data.repository.DemoRepositoryRetiredException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

/**
 * Launches the lazy single-consumer coroutine and handles idempotent shutdown draining
 * for [SessionPersistenceQueue].
 */
internal fun launchPersistenceConsumer(
    scope: CoroutineScope,
    channel: Channel<PersistenceCommand>,
    executor: SessionPersistenceExecutor,
    cancelScopeOnDrain: Boolean,
    onCommandFinished: (Long) -> Unit,
    onShutdownDrain: (CancellationException?) -> Unit,
): Job {
    val job = scope.launch(start = CoroutineStart.LAZY) {
        var cancelCause: CancellationException? = null
        try {
            for (cmd in channel) {
                try {
                    try {
                        executor.execute(cmd)
                        cmd.ack?.complete(Unit)
                    } catch (e: CancellationException) {
                        cancelCause = e
                        (cmd as? PersistenceCommand.Start)?.deliver(Result.failure(e))
                        cmd.ack?.cancel(e)
                        throw e
                    } catch (_: Exception) {
                        cmd.ack?.complete(Unit)
                    }
                } finally {
                    onCommandFinished(cmd.attemptId)
                }
            }
        } catch (e: CancellationException) {
            cancelCause = e
            throw e
        } finally {
            onShutdownDrain(cancelCause)
            if (cancelScopeOnDrain) scope.coroutineContext[Job]?.cancel()
        }
    }
    job.invokeOnCompletion { cause ->
        if (cause != null) {
            onShutdownDrain((cause as? CancellationException) ?: CancellationException("Persistence cancelled", cause))
        }
    }
    return job
}

internal fun drainPersistenceChannelOnShutdown(
    lock: Any,
    channel: Channel<PersistenceCommand>,
    attempts: SessionAttemptBookkeeping,
    state: SessionQueueDrainState,
    executor: SessionPersistenceExecutor,
    cancelCause: CancellationException?,
) {
    if (!synchronized(lock) { state.tryBeginShutdown(channel) }) return
    val cause = cancelCause ?: CancellationException("Persistence queue closed")
    val leasesToClose = mutableListOf<LeasedModeContext>()
    val callbacksToNotify = mutableListOf<() -> Unit>()
    while (true) {
        val remaining = channel.tryReceive().getOrNull() ?: break
        synchronized(lock) {
            check(state.pendingCommands > 0) { "Pending command count underflow during shutdown" }
            state.pendingCommands -= 1
            attempts.decrementPendingOnShutdown(remaining.attemptId)
            if (remaining is PersistenceCommand.Start) {
                attempts.removeStartOnShutdown(remaining)?.let { leasesToClose += it }
            }
        }
        if (remaining is PersistenceCommand.Start) remaining.deliver(Result.failure(cause))
        remaining.ack?.cancel(cause)
    }
    val signal = synchronized(lock) {
        attempts.clearAllAndDrainLeases(leasesToClose, callbacksToNotify)
        executor.clearRecords()
        state.takeIdleIfQuiescent()
    }
    leasesToClose.forEach { it.close() }
    signal?.complete(Unit)
    notifyDrainCallbacksSafely(callbacksToNotify)
}

internal fun notifyDrainCallbacksSafely(callbacks: List<() -> Unit>) {
    var firstCancellation: CancellationException? = null
    for (callback in callbacks) {
        try {
            callback()
        } catch (ce: CancellationException) {
            if (firstCancellation == null) firstCancellation = ce
        } catch (_: Exception) {
        }
    }
    firstCancellation?.let { throw it }
}

/**
 * Queue drain and pending-count state guarded externally by [SessionPersistenceQueue]'s lock.
 */
internal class SessionQueueDrainState {
    var pendingCommands = 0
    var idleSignal: CompletableDeferred<Unit>? = null
    var closed = false
    private var shutdownFinalized = false

    fun decrementAndTakeIdle(): CompletableDeferred<Unit>? {
        check(pendingCommands > 0) { "Pending command count underflow" }
        pendingCommands -= 1
        return if (pendingCommands == 0) idleSignal.also { idleSignal = null } else null
    }

    fun takeIdleIfQuiescent(): CompletableDeferred<Unit>? =
        if (pendingCommands == 0) idleSignal.also { idleSignal = null } else null

    fun tryBeginShutdown(channel: Channel<PersistenceCommand>): Boolean {
        if (shutdownFinalized) return false
        shutdownFinalized = true
        closed = true
        channel.close()
        return true
    }
}

internal fun SessionTelemetrySnapshot.isOlderThan(baseline: SessionTelemetrySnapshot): Boolean {
    if (totalAnalyzedFrames != baseline.totalAnalyzedFrames) {
        return totalAnalyzedFrames < baseline.totalAnalyzedFrames
    }
    if (validGpsFixCount != baseline.validGpsFixCount) {
        return validGpsFixCount < baseline.validGpsFixCount
    }
    return distanceM < baseline.distanceM
}

internal fun Throwable?.isRetirementFailure(): Boolean =
    (this is ModeTransitionInProgressException) ||
        (this is ModeLeaseInvalidException) ||
        (this is DemoRepositoryRetiredException)
