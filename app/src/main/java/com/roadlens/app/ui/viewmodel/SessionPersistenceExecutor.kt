package com.roadlens.app.ui.viewmodel

import com.roadlens.app.data.mode.ActiveModeLease
import com.roadlens.app.data.mode.DemoSessionManager
import com.roadlens.app.data.mode.LeasedModeContext
import com.roadlens.app.data.mode.ModeLeaseInvalidException
import com.roadlens.app.data.repository.RoadInspectionDataSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext

/**
 * Executes dequeued [PersistenceCommand] instances against the session's pinned generation lease.
 */
internal class SessionPersistenceExecutor(
    private val repository: RoadInspectionDataSource?,
    private val sessionManager: DemoSessionManager?,
    private val resolveLease: (Long) -> LeasedModeContext?,
    private val releaseAttempt: (Long, Long) -> Unit,
    private val onCommandOutcome: ((PersistenceCommandOutcome) -> Unit)?,
    private val onAttemptOutcome: ((Long, PersistenceCommandOutcome) -> Unit)? = null,
) {
    private val records = HashMap<Long, SessionPersistenceRecord>()

    fun clearRecords() = records.clear()

    private fun emitOutcome(attemptId: Long, outcome: PersistenceCommandOutcome) {
        onAttemptOutcome?.invoke(attemptId, outcome)
        onCommandOutcome?.invoke(outcome)
    }

    suspend fun execute(cmd: PersistenceCommand) {
        when (cmd) {
            is PersistenceCommand.Start -> executeStart(cmd)
            is PersistenceCommand.Telemetry -> executeTelemetry(cmd)
            is PersistenceCommand.Pause -> executePause(cmd)
            is PersistenceCommand.Resume -> executeResume(cmd)
            is PersistenceCommand.Stop -> executeStop(cmd)
        }
    }

    private suspend fun executeStart(cmd: PersistenceCommand.Start) {
        val res = try {
            val sid = withSessionLease(cmd.attemptId) { ds ->
                ds?.startSession(cmd.vehicle, cmd.route, "CAMERA", cmd.startLocation, cmd.operator) ?: "camera-session"
            }
            Result.success(sid)
        } catch (e: CancellationException) {
            releaseAttempt(cmd.attemptId, cmd.token)
            throw e
        } catch (e: Exception) {
            releaseAttempt(cmd.attemptId, cmd.token)
            Result.failure(e)
        }
        val outcome = if (res.isSuccess) {
            records[cmd.attemptId] = SessionPersistenceRecord(
                sessionId = res.getOrThrow(),
                lastOutcome = PersistenceCommandOutcome.PERSISTED
            )
            PersistenceCommandOutcome.PERSISTED
        } else if (res.exceptionOrNull().isRetirementFailure()) {
            PersistenceCommandOutcome.ABORTED_RETIRED
        } else {
            PersistenceCommandOutcome.FAILED_PERSISTENCE
        }
        cmd.deliver(res)
        emitOutcome(cmd.attemptId, outcome)
    }

    private suspend fun executeTelemetry(cmd: PersistenceCommand.Telemetry) {
        val rec = records[cmd.attemptId] ?: return
        val sid = rec.sessionId ?: return
        if (!rec.completed) {
            persistTelemetryIfFresh(cmd.attemptId, rec, sid, cmd.snapshot)?.let {
                rec.lastOutcome = it
                emitOutcome(cmd.attemptId, it)
            }
        }
    }

    private suspend fun executePause(cmd: PersistenceCommand.Pause) {
        val rec = records[cmd.attemptId] ?: return
        val sid = rec.sessionId ?: return
        if (rec.completed) return
        val telOutcome = persistTelemetryIfFresh(cmd.attemptId, rec, sid, cmd.snapshot)
        val outcome = if (telOutcome == PersistenceCommandOutcome.ABORTED_RETIRED) {
            telOutcome
        } else {
            runRepoSafely { withSessionLease(cmd.attemptId) { it?.updateSessionStatus(sid, "PAUSED") } }
        }
        rec.lastOutcome = outcome
        emitOutcome(cmd.attemptId, outcome)
    }

    private suspend fun executeResume(cmd: PersistenceCommand.Resume) {
        val rec = records[cmd.attemptId] ?: return
        val sid = rec.sessionId ?: return
        if (rec.completed) return
        val outcome = runRepoSafely { withSessionLease(cmd.attemptId) { it?.updateSessionStatus(sid, "ACTIVE") } }
        rec.lastOutcome = outcome
        emitOutcome(cmd.attemptId, outcome)
    }

    private suspend fun executeStop(cmd: PersistenceCommand.Stop) {
        var outcome: PersistenceCommandOutcome? = null
        try {
            val rec = records[cmd.attemptId]
            val sid = rec?.sessionId
            if ((rec == null) || (sid == null) || rec.completed) return
            val prev = rec.lastPersisted
            val snap = if (prev != null && cmd.snapshot.isOlderThan(prev)) prev else cmd.snapshot
            outcome = runRepoSafely {
                withSessionLease(cmd.attemptId) {
                    it?.finishSessionWithTelemetry(sid, snap.distanceM, snap.validGpsFixCount, snap.totalAnalyzedFrames, cmd.stopLocation)
                }
                rec.lastPersisted = snap
                rec.persistedFinalState = true
            }
            rec.lastOutcome = outcome
            rec.completed = true
        } finally {
            records.remove(cmd.attemptId)
            releaseAttempt(cmd.attemptId, cmd.token)
            outcome?.let { emitOutcome(cmd.attemptId, it) }
        }
    }

    private suspend fun persistTelemetryIfFresh(
        attemptId: Long,
        rec: SessionPersistenceRecord,
        sid: String,
        snapshot: SessionTelemetrySnapshot
    ): PersistenceCommandOutcome? {
        val prev = rec.lastPersisted
        if (prev != null && snapshot.isOlderThan(prev)) return null
        var updated = false
        val outcome = runRepoSafely {
            val rows = withSessionLease(attemptId) {
                it?.updateSessionTelemetry(sid, snapshot.distanceM, snapshot.validGpsFixCount, snapshot.totalAnalyzedFrames) ?: 1
            }
            updated = rows > 0
            if (updated) rec.lastPersisted = snapshot
        }
        return if (outcome == PersistenceCommandOutcome.PERSISTED && !updated) {
            PersistenceCommandOutcome.FAILED_PERSISTENCE
        } else {
            outcome
        }
    }

    private suspend fun <T> withSessionLease(attemptId: Long, block: suspend (RoadInspectionDataSource?) -> T): T {
        val mgr = sessionManager ?: return block(repository)
        val (context, parentLease) = resolveLease(attemptId) ?: throw ModeLeaseInvalidException(-1L)
        val child = parentLease.tryAcquireChild() ?: throw ModeLeaseInvalidException(context.generationId)
        return child.use { lease ->
            withContext(ActiveModeLease(context, lease)) {
                mgr.withRepository { ds -> block(ds) }
            }
        }
    }

    private suspend inline fun runRepoSafely(block: suspend () -> Unit): PersistenceCommandOutcome = try {
        block()
        PersistenceCommandOutcome.PERSISTED
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        if (e.isRetirementFailure()) PersistenceCommandOutcome.ABORTED_RETIRED else PersistenceCommandOutcome.FAILED_PERSISTENCE
    }
}
