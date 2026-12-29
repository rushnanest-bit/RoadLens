package com.roadlens.app.ui.viewmodel

import com.roadlens.app.data.mode.LeasedModeContext
import kotlinx.coroutines.CompletableDeferred

/**
 * Execution/admission outcome for a queued session persistence command.
 */
internal enum class PersistenceCommandOutcome {
    PERSISTED,
    REJECTED_ADMISSION,
    ABORTED_RETIRED,
    FAILED_PERSISTENCE
}

/**
 * Internal FIFO command models keyed by monotonic [attemptId].
 */
internal sealed interface PersistenceCommand {
    val attemptId: Long
    val ack: CompletableDeferred<Unit>?

    data class Start(
        override val attemptId: Long,
        val token: Long,
        val vehicle: String,
        val route: String,
        val startLocation: String,
        val operator: String?,
        val onResult: (Result<String>) -> Unit,
        override val ack: CompletableDeferred<Unit>? = null,
    ) : PersistenceCommand {
        private var delivered = false
        fun deliver(res: Result<String>) {
            if (!delivered) {
                delivered = true
                onResult(res)
            }
        }
    }

    data class Telemetry(
        override val attemptId: Long,
        val snapshot: SessionTelemetrySnapshot,
        override val ack: CompletableDeferred<Unit>? = null,
    ) : PersistenceCommand

    data class Pause(
        override val attemptId: Long,
        val snapshot: SessionTelemetrySnapshot,
        override val ack: CompletableDeferred<Unit>? = null,
    ) : PersistenceCommand

    data class Resume(
        override val attemptId: Long,
        override val ack: CompletableDeferred<Unit>? = null,
    ) : PersistenceCommand

    data class Stop(
        override val attemptId: Long,
        val token: Long,
        val snapshot: SessionTelemetrySnapshot,
        val stopLocation: String,
        override val ack: CompletableDeferred<Unit>? = null,
    ) : PersistenceCommand
}

internal data class SessionPersistenceRecord(
    var sessionId: String? = null,
    var completed: Boolean = false,
    var persistedFinalState: Boolean = false,
    var lastOutcome: PersistenceCommandOutcome? = null,
    var lastPersisted: SessionTelemetrySnapshot? = null,
)

/**
 * Attempt-keyed bookkeeping guarded externally by [SessionPersistenceQueue]'s lock.
 */
internal class SessionAttemptBookkeeping {
    private val activeAttempts = HashMap<Long, Long>()
    private val tokenAttempts = HashMap<Long, Long>()
    private val attemptTokens = HashMap<Long, Long>()
    private val pendingByAttempt = HashMap<Long, Int>()
    private val drainCallbacks = HashMap<Long, MutableList<() -> Unit>>()
    private val stoppedAttempts = HashSet<Long>()
    private val sessionLeases = HashMap<Long, LeasedModeContext>()
    private val latestEnqueued = HashMap<Long, SessionTelemetrySnapshot>()
    private var nextAttemptId = 1L

    fun hasActiveToken(token: Long): Boolean = token in activeAttempts
    fun activeCount(): Int = activeAttempts.size
    fun attemptFor(token: Long): Long? = activeAttempts[token]
    fun isStopped(attemptId: Long): Boolean = attemptId in stoppedAttempts
    fun latestSnapshot(attemptId: Long): SessionTelemetrySnapshot? = latestEnqueued[attemptId]
    fun leaseFor(attemptId: Long): LeasedModeContext? = sessionLeases[attemptId]
    fun tokenForAttempt(attemptId: Long): Long? = attemptTokens[attemptId]

    fun reserveStart(token: Long, parentLease: LeasedModeContext?): Long {
        val attemptId = nextAttemptId++
        activeAttempts[token] = attemptId
        tokenAttempts[token] = attemptId
        attemptTokens[attemptId] = token
        pendingByAttempt[attemptId] = 1
        parentLease?.let { sessionLeases[attemptId] = it }
        return attemptId
    }

    fun rollbackStart(token: Long, attemptId: Long): LeasedModeContext? {
        activeAttempts.remove(token, attemptId)
        tokenAttempts.remove(token, attemptId)
        attemptTokens.remove(attemptId)
        pendingByAttempt.remove(attemptId)
        drainCallbacks.remove(attemptId)
        return sessionLeases.remove(attemptId)
    }

    fun recordEnqueued(attemptId: Long, snapshot: SessionTelemetrySnapshot?, markStopped: Boolean) {
        if (markStopped) stoppedAttempts.add(attemptId)
        pendingByAttempt[attemptId] = (pendingByAttempt[attemptId] ?: 0) + 1
        snapshot?.let { latestEnqueued[attemptId] = it }
    }

    fun rollbackEnqueued(attemptId: Long, prev: SessionTelemetrySnapshot?, unmarkStopped: Boolean) {
        if (unmarkStopped) stoppedAttempts.remove(attemptId)
        val next = ((pendingByAttempt[attemptId] ?: 0) - 1).coerceAtLeast(0)
        if (next == 0) pendingByAttempt.remove(attemptId) else pendingByAttempt[attemptId] = next
        if (prev == null) latestEnqueued.remove(attemptId) else latestEnqueued[attemptId] = prev
    }

    fun releaseAttempt(attemptId: Long, token: Long): LeasedModeContext? {
        activeAttempts.remove(token, attemptId)
        stoppedAttempts.remove(attemptId)
        latestEnqueued.remove(attemptId)
        return sessionLeases.remove(attemptId)
    }

    fun decrementPendingOnShutdown(attemptId: Long) {
        val next = ((pendingByAttempt[attemptId] ?: 0) - 1).coerceAtLeast(0)
        if (next == 0) pendingByAttempt.remove(attemptId) else pendingByAttempt[attemptId] = next
    }

    fun decrementAttemptPending(attemptId: Long): List<() -> Unit>? {
        val next = ((pendingByAttempt[attemptId] ?: 0) - 1).coerceAtLeast(0)
        if (next == 0) pendingByAttempt.remove(attemptId) else pendingByAttempt[attemptId] = next
        if (next == 0 && !activeAttempts.containsValue(attemptId)) {
            attemptTokens.remove(attemptId)?.let { tok -> tokenAttempts.remove(tok, attemptId) }
            return drainCallbacks.remove(attemptId)
        }
        return null
    }

    fun registerDrainCallback(token: Long, callback: () -> Unit): Boolean {
        val attemptId = tokenAttempts[token] ?: return false
        if (!activeAttempts.containsKey(token) && (pendingByAttempt[attemptId] ?: 0) == 0) {
            tokenAttempts.remove(token, attemptId)
            attemptTokens.remove(attemptId)
            return false
        }
        drainCallbacks.getOrPut(attemptId) { mutableListOf() }.add(callback)
        return true
    }

    fun removeStartOnShutdown(cmd: PersistenceCommand.Start): LeasedModeContext? =
        releaseAttempt(cmd.attemptId, cmd.token)

    fun clearAllAndDrainLeases(outLeases: MutableList<LeasedModeContext>, outCallbacks: MutableList<() -> Unit>) {
        outLeases.addAll(sessionLeases.values)
        drainCallbacks.values.forEach { outCallbacks.addAll(it) }
        sessionLeases.clear()
        activeAttempts.clear()
        tokenAttempts.clear()
        attemptTokens.clear()
        pendingByAttempt.clear()
        drainCallbacks.clear()
        stoppedAttempts.clear()
        latestEnqueued.clear()
    }
}
