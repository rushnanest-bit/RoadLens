package com.roadlens.app.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ReviewActionEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import com.roadlens.app.data.repository.RoadInspectionRepository
import com.roadlens.app.domain.model.SessionDetailReport
import com.roadlens.app.domain.model.SessionReportItem
import com.roadlens.app.domain.util.PdfReportDocumentData
import com.roadlens.app.domain.util.ReportExportHelper
import com.roadlens.app.domain.util.ReportPdfFormatter
import com.roadlens.app.domain.util.effectiveClassId
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * ViewModel managing fleet inspection session reports, detail inspection views, and CSV/PDF export data.
 * Strictly under 200 lines per project engineering rules.
 */
class ReportViewModel(
    private val repository: RoadInspectionRepository
) : ViewModel() {

    private val _selectedSession = MutableStateFlow<ScanSessionEntity?>(null)

    private val loadedSessions: StateFlow<List<ScanSessionEntity>?> = repository.getAllSessions()
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val rawSessions: StateFlow<List<ScanSessionEntity>> = loadedSessions
        .map { it ?: emptyList() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val rawEvents: StateFlow<List<DetectionEventEntity>> = repository.getAllEvents()
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val rawReviewActions: StateFlow<List<ReviewActionEntity>> = repository.getAllReviewActions()
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val totalActiveHazards: StateFlow<Int> = rawEvents.map { events ->
        events.count { it.reviewStatus != "DISMISSED" }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, 0)

    val totalActivePotholes: StateFlow<Int> = rawEvents.map { events ->
        events.count { it.effectiveClassId == 3 && it.reviewStatus != "DISMISSED" }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, 0)

    val selectedSessionDetail: StateFlow<SessionDetailReport?> = combine(
        _selectedSession,
        loadedSessions,
        rawEvents
    ) { selected, sessions, events ->
        if (selected == null) {
            null
        } else {
            val latestSession = if (sessions == null) {
                selected
            } else {
                sessions.firstOrNull { it.sessionId == selected.sessionId }
            }
            latestSession?.let { session ->
                val sessionEvents = events.filter { it.sessionId == session.sessionId }
                SessionDetailReport.from(session, sessionEvents)
            }
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val sessionReports: StateFlow<List<SessionReportItem>> = combine(
        loadedSessions,
        rawEvents
    ) { sessions, events ->
        val eventsBySession = events.groupBy { it.sessionId }
        (sessions ?: emptyList()).map { session ->
            val sessionEvents = eventsBySession[session.sessionId] ?: emptyList()
            val activeEvents = sessionEvents.filter { it.reviewStatus != "DISMISSED" }
            val potholes = activeEvents.count { it.effectiveClassId == 3 }
            val cracks = activeEvents.count { it.effectiveClassId in listOf(0, 1, 2) }
            val other = activeEvents.size - (potholes + cracks)
            val snapshots = activeEvents.mapNotNull { it.evidencePath ?: it.originalEvidencePath }.distinct().size
            SessionReportItem(
                session = session,
                totalHazards = activeEvents.size,
                potholes = potholes,
                cracks = cracks,
                otherHazards = other,
                snapshotCount = snapshots
            )
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    fun selectSession(session: ScanSessionEntity?) {
        _selectedSession.value = session
    }

    fun deleteSession(sessionId: String) {
        viewModelScope.launch {
            repository.deleteSession(sessionId)
            if (_selectedSession.value?.sessionId == sessionId) {
                _selectedSession.value = null
            }
        }
    }

    fun generateAllSessionsCsv(): String? {
        val sessions = rawSessions.value
        val events = rawEvents.value
        if (sessions.isEmpty() && events.isEmpty()) return null
        return ReportExportHelper.generateCsv(sessions, events, rawReviewActions.value)
    }

    fun generateSessionCsv(session: ScanSessionEntity): String {
        val sessionEvents = rawEvents.value.filter { it.sessionId == session.sessionId }
        return ReportExportHelper.generateSessionCsv(session, sessionEvents, rawReviewActions.value)
    }

    fun buildAllSessionsPdfReport(generatedAtMs: Long = System.currentTimeMillis()): PdfReportDocumentData? {
        val sessions = rawSessions.value
        val events = rawEvents.value
        if (sessions.isEmpty() && events.isEmpty()) return null
        return ReportPdfFormatter.buildDocument(
            sessions = sessions,
            events = events,
            reviewActions = rawReviewActions.value,
            targetSession = null,
            generatedAtMs = generatedAtMs
        )
    }

    fun buildSessionPdfReport(
        session: ScanSessionEntity,
        generatedAtMs: Long = System.currentTimeMillis()
    ): PdfReportDocumentData = ReportPdfFormatter.buildDocument(
        sessions = rawSessions.value,
        events = rawEvents.value,
        reviewActions = rawReviewActions.value,
        targetSession = session,
        generatedAtMs = generatedAtMs
    )
}
