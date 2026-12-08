package com.roadlens.app.ui.viewmodel

import com.roadlens.app.data.repository.RoadInspectionRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

/**
 * Single-consumer FIFO command queue serializing scan session lifecycle and telemetry writes.
 * Closing stops accepting new commands while draining already-accepted commands cleanly.
 */
internal class SessionPersistenceQueue(
    private val scope: CoroutineScope,
    private val repository: RoadInspectionRepository?,
    private val cancelScopeOnDrain: Boolean = false
) {
    private sealed interface Command {
        val token: Long
        val ack: CompletableDeferred<Unit>?

        data class Start(
            override val token: Long, val vehicle: String, val route: String, val startLocation: String,
            val operator: String?, val onResult: (Result<String>) -> Unit, override val ack: CompletableDeferred<Unit>? = null
        ) : Command {
            var delivered = false
            fun deliver(res: Result<String>) { if (!delivered) { delivered = true; onResult(res) } }
        }

        data class Telemetry(override val token: Long, val snapshot: SessionTelemetrySnapshot, override val ack: CompletableDeferred<Unit>? = null) : Command
        data class Pause(override val token: Long, val snapshot: SessionTelemetrySnapshot, override val ack: CompletableDeferred<Unit>? = null) : Command
        data class Resume(override val token: Long, override val ack: CompletableDeferred<Unit>? = null) : Command
        data class Stop(override val token: Long, val snapshot: SessionTelemetrySnapshot, val stopLocation: String, override val ack: CompletableDeferred<Unit>? = null) : Command
    }

    private data class SessionRecord(var sessionId: String? = null, var completed: Boolean = false, var lastPersisted: SessionTelemetrySnapshot? = null)

    private val channel = Channel<Command>(Channel.UNLIMITED)
    private val lock = Any()
    private val stoppedTokens = HashSet<Long>()
    private val latestEnqueued = HashMap<Long, SessionTelemetrySnapshot>()
    private val records = HashMap<Long, SessionRecord>()
    private var closed = false
    private var consumerJob: Job? = null

    fun enqueueStart(vehicle: String, route: String, startLocation: String, operator: String?, token: Long, onResult: (Result<String>) -> Unit): Job {
        val ack = CompletableDeferred<Unit>()
        val cmd = Command.Start(token, vehicle, route, startLocation, operator, onResult, ack)
        val jobToStart = synchronized(lock) {
            if (closed || !channel.trySend(cmd).isSuccess) {
                cmd.deliver(Result.failure(IllegalStateException("Persistence queue closed")))
                ack.complete(Unit); return ack
            }
            ensureConsumerLocked()
        }
        jobToStart?.start()
        return ack
    }

    fun enqueueTelemetry(token: Long, snapshot: SessionTelemetrySnapshot): Boolean {
        val jobToStart = synchronized(lock) {
            if (closed || token in stoppedTokens) return false
            val prev = latestEnqueued[token]
            if (prev != null && isOlderThan(snapshot, prev)) return false
            if (!channel.trySend(Command.Telemetry(token, snapshot)).isSuccess) return false
            latestEnqueued[token] = snapshot
            ensureConsumerLocked()
        }
        jobToStart?.start()
        return true
    }

    fun enqueuePause(token: Long, snapshot: SessionTelemetrySnapshot): Job =
        enqueueAcked(token, snapshot, markStopped = false) { ack -> Command.Pause(token, snapshot, ack) }

    fun enqueueResume(token: Long): Job =
        enqueueAcked(token, null, markStopped = false) { ack -> Command.Resume(token, ack) }

    fun enqueueStop(token: Long, snapshot: SessionTelemetrySnapshot, stopLocation: String): Job =
        enqueueAcked(token, snapshot, markStopped = true) { ack -> Command.Stop(token, snapshot, stopLocation, ack) }

    private inline fun enqueueAcked(token: Long, snapshot: SessionTelemetrySnapshot?, markStopped: Boolean, build: (CompletableDeferred<Unit>) -> Command): Job {
        val ack = CompletableDeferred<Unit>()
        val jobToStart = synchronized(lock) {
            if (closed || token in stoppedTokens) { ack.complete(Unit); return ack }
            if (!channel.trySend(build(ack)).isSuccess) { ack.complete(Unit); return ack }
            if (markStopped) stoppedTokens.add(token)
            if (snapshot != null) {
                val prev = latestEnqueued[token]
                if (markStopped || prev == null || !isOlderThan(snapshot, prev)) latestEnqueued[token] = snapshot
            }
            ensureConsumerLocked()
        }
        jobToStart?.start()
        return ack
    }

    fun close(): Job = synchronized(lock) {
        if (!closed) { closed = true; channel.close() }
        consumerJob ?: CompletableDeferred(Unit)
    }

    private fun ensureConsumerLocked(): Job? {
        if (consumerJob != null) return null
        val job = scope.launch(start = CoroutineStart.LAZY) {
            var cancelCause: CancellationException? = null
            try {
                for (cmd in channel) {
                    try {
                        execute(cmd); cmd.ack?.complete(Unit)
                    } catch (e: CancellationException) {
                        cancelCause = e
                        if (cmd is Command.Start) cmd.deliver(Result.failure(e))
                        cmd.ack?.cancel(e); throw e
                    } catch (_: Throwable) {
                        cmd.ack?.complete(Unit)
                    }
                }
            } catch (e: CancellationException) {
                cancelCause = e; throw e
            } finally {
                drainRemainingOnShutdown(cancelCause)
                if (cancelScopeOnDrain) scope.coroutineContext[Job]?.cancel()
            }
        }
        job.invokeOnCompletion { cause ->
            if (cause != null) drainRemainingOnShutdown(cause as? CancellationException ?: CancellationException("Persistence cancelled", cause))
        }
        consumerJob = job
        return job
    }

    private fun drainRemainingOnShutdown(cancelCause: CancellationException?) {
        synchronized(lock) { closed = true; channel.close() }
        val cause = cancelCause ?: CancellationException("Persistence queue closed")
        while (true) {
            val remaining = channel.tryReceive().getOrNull() ?: break
            if (remaining is Command.Start) remaining.deliver(Result.failure(cause))
            remaining.ack?.cancel(cause)
        }
    }

    private suspend fun execute(cmd: Command) {
        when (cmd) {
            is Command.Start -> {
                val res = try {
                    Result.success(repository?.startSession(cmd.vehicle, cmd.route, "CAMERA", cmd.startLocation, cmd.operator) ?: "camera-session")
                } catch (e: CancellationException) { throw e } catch (t: Throwable) { Result.failure(t) }
                res.onSuccess { sid -> records[cmd.token] = SessionRecord(sessionId = sid) }
                cmd.deliver(res)
            }
            is Command.Telemetry -> {
                val rec = records[cmd.token] ?: return; val sid = rec.sessionId ?: return
                if (!rec.completed) persistTelemetryIfFresh(rec, sid, cmd.snapshot)
            }
            is Command.Pause -> {
                val rec = records[cmd.token] ?: return; val sid = rec.sessionId ?: return
                if (rec.completed) return
                persistTelemetryIfFresh(rec, sid, cmd.snapshot)
                runSafely { repository?.updateSessionStatus(sid, "PAUSED") }
            }
            is Command.Resume -> {
                val rec = records[cmd.token] ?: return; val sid = rec.sessionId ?: return
                if (!rec.completed) runSafely { repository?.updateSessionStatus(sid, "ACTIVE") }
            }
            is Command.Stop -> {
                val rec = records[cmd.token] ?: return; val sid = rec.sessionId ?: return
                if (rec.completed) return
                val prev = rec.lastPersisted
                val snap = if (prev != null && isOlderThan(cmd.snapshot, prev)) prev else cmd.snapshot
                runSafely {
                    repository?.finishSessionWithTelemetry(sid, snap.distanceM, snap.validGpsFixCount, snap.totalAnalyzedFrames, cmd.stopLocation)
                    rec.lastPersisted = snap
                }
                rec.completed = true; records.remove(cmd.token)
            }
        }
    }

    private suspend fun persistTelemetryIfFresh(rec: SessionRecord, sid: String, snapshot: SessionTelemetrySnapshot) {
        val prev = rec.lastPersisted
        if (prev != null && isOlderThan(snapshot, prev)) return
        runSafely {
            val rows = repository?.updateSessionTelemetry(sid, snapshot.distanceM, snapshot.validGpsFixCount, snapshot.totalAnalyzedFrames) ?: 1
            if (rows > 0) rec.lastPersisted = snapshot
        }
    }

    private suspend inline fun runSafely(block: suspend () -> Unit) {
        try { block() } catch (e: CancellationException) { throw e } catch (_: Throwable) { }
    }
    private fun isOlderThan(candidate: SessionTelemetrySnapshot, baseline: SessionTelemetrySnapshot): Boolean {
        if (candidate.totalAnalyzedFrames != baseline.totalAnalyzedFrames) return candidate.totalAnalyzedFrames < baseline.totalAnalyzedFrames
        if (candidate.validGpsFixCount != baseline.validGpsFixCount) return candidate.validGpsFixCount < baseline.validGpsFixCount
        return candidate.distanceM < baseline.distanceM
    }
}