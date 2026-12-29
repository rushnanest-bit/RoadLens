package com.roadlens.app.ui.viewmodel

import com.roadlens.app.data.mode.DemoSessionManager
import com.roadlens.app.data.mode.LeasedModeContext
import com.roadlens.app.data.mode.ModeTransitionInProgressException
import com.roadlens.app.data.repository.RoadInspectionDataSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel

/**
 * Single-consumer FIFO command queue serializing scan session lifecycle and telemetry writes
 * under generation-pinned leases and non-closing drain tracking.
 */
internal class SessionPersistenceQueue(
    private val scope: CoroutineScope,
    repository: RoadInspectionDataSource?,
    private val cancelScopeOnDrain: Boolean = false,
    private val sessionManager: DemoSessionManager? = null,
    private val channel: Channel<PersistenceCommand> = Channel(Channel.UNLIMITED),
    private val onCommandOutcome: ((PersistenceCommandOutcome) -> Unit)? = null,
    private val onAttemptOutcome: ((Long, PersistenceCommandOutcome) -> Unit)? = null,
) {
    private val lock = Any()
    private val attempts = SessionAttemptBookkeeping()
    private val state = SessionQueueDrainState()
    private var consumerJob: Job? = null

    private val executor = SessionPersistenceExecutor(
        repository = repository,
        sessionManager = sessionManager,
        resolveLease = { attemptId -> synchronized(lock) { attempts.leaseFor(attemptId) } },
        releaseAttempt = ::releaseSessionAttempt,
        onCommandOutcome = onCommandOutcome,
        onAttemptOutcome = ::emitExecutorAttemptOutcome
    )

    fun hasPendingWork(): Boolean = synchronized(lock) { state.pendingCommands > 0 }
    internal fun activeAttemptCount(): Int = synchronized(lock) { attempts.activeCount() }
    internal fun pendingCommandCount(): Int = synchronized(lock) { state.pendingCommands }

    suspend fun awaitIdle() {
        while (true) {
            val waiter = synchronized(lock) {
                if (state.pendingCommands == 0) return
                state.idleSignal ?: CompletableDeferred<Unit>().also { state.idleSignal = it }
            }
            waiter.await()
        }
    }

    fun enqueueStart(
        vehicle: String, route: String, startLocation: String, operator: String?, token: Long,
        onResult: (Result<String>) -> Unit,
    ): Job {
        val ack = CompletableDeferred<Unit>()
        val parentLeased = sessionManager?.tryAcquireLease()
        if ((sessionManager != null) && (parentLeased == null)) {
            emitTokenRejection(token)
            onResult(Result.failure(ModeTransitionInProgressException()))
            ack.complete(Unit)
            return ack
        }
        var rejectionError: Exception? = null
        var leaseToRelease: LeasedModeContext? = null
        var jobToStart: Job? = null
        synchronized(lock) {
            if (state.closed || attempts.hasActiveToken(token)) {
                rejectionError = IllegalStateException(if (state.closed) "Persistence queue closed" else "Duplicate session token $token")
                leaseToRelease = parentLeased
            } else {
                val attemptId = attempts.reserveStart(token, parentLeased)
                val cmd = PersistenceCommand.Start(attemptId, token, vehicle, route, startLocation, operator, onResult, ack)
                state.pendingCommands += 1
                if (channel.trySend(cmd).isSuccess) {
                    jobToStart = ensureConsumerLocked()
                } else {
                    state.pendingCommands -= 1
                    leaseToRelease = attempts.rollbackStart(token, attemptId) ?: parentLeased
                    rejectionError = IllegalStateException("Persistence queue closed")
                }
            }
        }
        leaseToRelease?.close()
        rejectionError?.let { err ->
            emitTokenRejection(token)
        onResult(Result.failure(err)); ack.complete(Unit); return ack
        }
        jobToStart?.start()
        return ack
    }

    fun enqueueTelemetry(token: Long, snapshot: SessionTelemetrySnapshot): Boolean =
        enqueueFollowUp(token, snapshot, markStopped = false, requireFresh = true) { id -> PersistenceCommand.Telemetry(id, snapshot) }

    fun enqueuePause(token: Long, snapshot: SessionTelemetrySnapshot): Job =
        enqueueAckedFollowUp(token, snapshot, markStopped = false) { id, ack -> PersistenceCommand.Pause(id, snapshot, ack) }

    fun enqueueResume(token: Long): Job =
        enqueueAckedFollowUp(token, null, markStopped = false) { id, ack -> PersistenceCommand.Resume(id, ack) }

    fun enqueueStop(token: Long, snapshot: SessionTelemetrySnapshot, stopLocation: String): Job =
        enqueueAckedFollowUp(token, snapshot, markStopped = true) { id, ack -> PersistenceCommand.Stop(id, token, snapshot, stopLocation, ack) }

    private inline fun enqueueAckedFollowUp(
        token: Long, snapshot: SessionTelemetrySnapshot?, markStopped: Boolean,
        build: (Long, CompletableDeferred<Unit>) -> PersistenceCommand,
    ): Job {
        val ack = CompletableDeferred<Unit>()
        if (!enqueueFollowUp(token, snapshot, markStopped, requireFresh = false) { id -> build(id, ack) }) ack.complete(Unit)
        return ack
    }

    private inline fun enqueueFollowUp(
        token: Long, snapshot: SessionTelemetrySnapshot?, markStopped: Boolean, requireFresh: Boolean,
        build: (Long) -> PersistenceCommand,
    ): Boolean {
        var accepted = false
        var jobToStart: Job? = null
        synchronized(lock) {
            val attemptId = attempts.attemptFor(token)
            val prev = attemptId?.let { attempts.latestSnapshot(it) }
            val freshOk = !requireFresh || (snapshot != null && (prev == null || !snapshot.isOlderThan(prev)))
            if (!state.closed && attemptId != null && !attempts.isStopped(attemptId) && freshOk) {
                val nextSnap = snapshot?.takeIf { markStopped || prev == null || !it.isOlderThan(prev) }
                attempts.recordEnqueued(attemptId, nextSnap, markStopped)
                state.pendingCommands += 1
                if (channel.trySend(build(attemptId)).isSuccess) {
                    accepted = true
                    jobToStart = ensureConsumerLocked()
                } else {
                    state.pendingCommands -= 1
                    attempts.rollbackEnqueued(attemptId, prev, unmarkStopped = markStopped)
                }
            }
        }
        if (!accepted) {
            emitTokenRejection(token)
            return false
        }
        jobToStart?.start()
        return true
    }

    fun whenAttemptDrained(token: Long, onDrained: () -> Unit) {
        val registered = synchronized(lock) { attempts.registerDrainCallback(token, onDrained) }
        if (!registered) onDrained()
    }

    fun close(): Job = synchronized(lock) {
        if (!state.closed) { state.closed = true; channel.close() }
        consumerJob ?: CompletableDeferred(Unit)
    }

    private fun ensureConsumerLocked(): Job? {
        if (consumerJob != null) return null
        return launchPersistenceConsumer(scope, channel, executor, cancelScopeOnDrain, ::completePendingCommand, ::drainRemainingOnShutdown).also { consumerJob = it }
    }

    private fun completePendingCommand(attemptId: Long) {
        var idleSignal: CompletableDeferred<Unit>? = null
        var callbacks: List<() -> Unit>? = null
        synchronized(lock) {
            idleSignal = state.decrementAndTakeIdle()
            callbacks = attempts.decrementAttemptPending(attemptId)
        }
        idleSignal?.complete(Unit)
        callbacks?.let(::notifyDrainCallbacksSafely)
    }

    internal fun drainRemainingOnShutdown(cancelCause: CancellationException? = null) {
        drainPersistenceChannelOnShutdown(lock, channel, attempts, state, executor, cancelCause)
    }

    private fun releaseSessionAttempt(attemptId: Long, token: Long) {
        synchronized(lock) { attempts.releaseAttempt(attemptId, token) }?.close()
    }

    private fun emitExecutorAttemptOutcome(attemptId: Long, outcome: PersistenceCommandOutcome) {
        val callback = onAttemptOutcome ?: return
        val token = synchronized(lock) { attempts.tokenForAttempt(attemptId) } ?: return
        callback(token, outcome)
    }

    private fun emitTokenRejection(token: Long) {
        onCommandOutcome?.invoke(PersistenceCommandOutcome.REJECTED_ADMISSION)
        onAttemptOutcome?.invoke(token, PersistenceCommandOutcome.REJECTED_ADMISSION)
    }
}
