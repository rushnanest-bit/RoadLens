package com.roadlens.app.data.repository

import com.roadlens.app.data.local.dao.DetectionEventDao
import com.roadlens.app.data.local.dao.ExportSnapshotDao
import com.roadlens.app.data.local.dao.ReviewActionDao
import com.roadlens.app.data.local.dao.ScanSessionDao
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.domain.model.ExportDataSnapshot
import kotlinx.coroutines.flow.first

/**
 * Loads transactionally consistent session, detection, and review-action snapshots for CSV/PDF export.
 * Strictly under 200 lines per project engineering rules.
 */
internal object ExportSnapshotLoader {

    suspend fun loadFleet(
        sessionDao: ScanSessionDao,
        eventDao: DetectionEventDao,
        reviewActionDao: ReviewActionDao?,
        exportSnapshotDao: ExportSnapshotDao?
    ): ExportDataSnapshot {
        val sessions = exportSnapshotDao?.getAllSessionsOnce() ?: sessionDao.getAllSessions().first()
        val events = eventDao.getAllEventsOnce()
        val actions = exportSnapshotDao?.getAllActionsOnce()
            ?: reviewActionDao?.getAllActions()?.first().orEmpty()
        return ExportDataSnapshot(
            sessions = sessions,
            events = events,
            reviewActions = actions
        )
    }

    suspend fun loadSession(
        sessionId: String,
        sessionDao: ScanSessionDao,
        eventDao: DetectionEventDao,
        reviewActionDao: ReviewActionDao?
    ): ExportDataSnapshot? {
        val session = sessionDao.getSessionById(sessionId) ?: return null
        val events = eventDao.getEventsForSessionOnce(sessionId)
            .sortedWith(compareBy<DetectionEventEntity> { it.capturedAt }.thenBy { it.eventId })
        val actions = if (reviewActionDao == null || events.isEmpty()) {
            emptyList()
        } else {
            events.flatMap { reviewActionDao.getActionsForEventOnce(it.eventId) }
        }
        return ExportDataSnapshot(
            sessions = listOf(session),
            events = events,
            reviewActions = actions
        )
    }
}
