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
import com.roadlens.app.domain.util.SessionOriginalImagesZipExporter
import com.roadlens.app.domain.util.SessionZipExportOutcome
import com.roadlens.app.domain.util.SessionZipExportResult
import com.roadlens.app.domain.util.effectiveClassId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.OutputStream

/**
 * ViewModel managing fleet inspection session reports, detail inspection views, and snapshot-backed CSV/PDF/ZIP exports.
 * Strictly under 200 lines per project engineering rules.
 */
class ReportViewModel(
    private val repository: RoadInspectionRepository,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) : ViewModel() {

    private val _selectedSession = MutableStateFlow<ScanSessionEntity?>(null)
    private val _isExporting = MutableStateFlow(false)
    val isExporting: StateFlow<Boolean> = _isExporting.asStateFlow()
    private val _exportError = MutableStateFlow<String?>(null)
    val exportError: StateFlow<String?> = _exportError.asStateFlow()
    private val _exportSuccessMessage = MutableStateFlow<String?>(null)
    val exportSuccessMessage: StateFlow<String?> = _exportSuccessMessage.asStateFlow()

    private val loadedSessions: StateFlow<List<ScanSessionEntity>?> = repository.getAllSessions()
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)
    val rawSessions: StateFlow<List<ScanSessionEntity>> = loadedSessions
        .map { it ?: emptyList() }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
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

    val selectedSessionDetail: StateFlow<SessionDetailReport?> = combine(_selectedSession, loadedSessions, rawEvents) { selected, sessions, events ->
        if (selected == null) null
        else {
            val latestSession = if (sessions == null) selected else sessions.firstOrNull { it.sessionId == selected.sessionId }
            latestSession?.let { session -> SessionDetailReport.from(session, events.filter { it.sessionId == session.sessionId }) }
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val sessionReports: StateFlow<List<SessionReportItem>> = combine(loadedSessions, rawEvents) { sessions, events ->
        val eventsBySession = events.groupBy { it.sessionId }
        (sessions ?: emptyList()).map { session ->
            val activeEvents = (eventsBySession[session.sessionId] ?: emptyList()).filter { it.reviewStatus != "DISMISSED" }
            val potholes = activeEvents.count { it.effectiveClassId == 3 }
            val cracks = activeEvents.count { it.effectiveClassId in listOf(0, 1, 2) }
            val snapshots = activeEvents.mapNotNull { it.evidencePath ?: it.originalEvidencePath }.distinct().size
            SessionReportItem(session, activeEvents.size, potholes, cracks, activeEvents.size - (potholes + cracks), snapshots)
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    fun selectSession(session: ScanSessionEntity?) { _selectedSession.value = session }
    fun clearExportError() { _exportError.value = null }
    fun clearExportSuccess() { _exportSuccessMessage.value = null }
    fun deleteSession(sessionId: String) {
        viewModelScope.launch {
            repository.deleteSession(sessionId)
            if (_selectedSession.value?.sessionId == sessionId) _selectedSession.value = null
        }
    }

    fun generateAllSessionsCsv(): String? =
        if (rawSessions.value.isEmpty() && rawEvents.value.isEmpty()) null
        else ReportExportHelper.generateCsv(rawSessions.value, rawEvents.value, rawReviewActions.value)

    fun generateSessionCsv(session: ScanSessionEntity): String =
        ReportExportHelper.generateSessionCsv(session, rawEvents.value.filter { it.sessionId == session.sessionId }, rawReviewActions.value)

    fun buildAllSessionsPdfReport(generatedAtMs: Long = System.currentTimeMillis()): PdfReportDocumentData? =
        if (rawSessions.value.isEmpty() && rawEvents.value.isEmpty()) null
        else ReportPdfFormatter.buildDocument(rawSessions.value, rawEvents.value, rawReviewActions.value, targetSession = null, generatedAtMs = generatedAtMs)

    fun buildSessionPdfReport(session: ScanSessionEntity, generatedAtMs: Long = System.currentTimeMillis()): PdfReportDocumentData =
        ReportPdfFormatter.buildDocument(rawSessions.value, rawEvents.value, rawReviewActions.value, targetSession = session, generatedAtMs = generatedAtMs)

    fun exportFleetCsv(onReady: suspend (csv: String, fileNamePrefix: String, subject: String) -> Unit) =
        launchExport("No inspection data available to export.", "Failed to export CSV report.") {
            val payload = withContext(ioDispatcher) {
                val snapshot = repository.getFleetExportSnapshot()
                if (snapshot.sessions.isEmpty() && snapshot.events.isEmpty()) null
                else ReportExportHelper.generateCsv(snapshot.sessions, snapshot.events, snapshot.reviewActions)
            }
            payload?.let { onReady(it, "roadlens_inspection_report", "RoadLens Road Inspection Report") } != null
        }

    fun exportSessionCsv(sessionId: String, onReady: suspend (csv: String, fileNamePrefix: String, subject: String) -> Unit) =
        launchExport("Session is no longer available to export.", "Failed to export session CSV report.") {
            val payload = withContext(ioDispatcher) {
                val snapshot = repository.getSessionExportSnapshot(sessionId) ?: return@withContext null
                val session = snapshot.sessions.firstOrNull() ?: return@withContext null
                Triple(
                    ReportExportHelper.generateSessionCsv(session, snapshot.events, snapshot.reviewActions),
                    ReportExportHelper.sessionFilePrefix(session),
                    ReportExportHelper.sessionShareSubject(session)
                )
            }
            payload?.let { (csv, prefix, subject) -> onReady(csv, prefix, subject) } != null
        }

    fun exportFleetPdf(generatedAtMs: Long = System.currentTimeMillis(), onReady: suspend (PdfReportDocumentData, String, String) -> Unit) =
        launchExport("No inspection data available to export.", "Failed to export PDF report.") {
            val payload = withContext(ioDispatcher) {
                val snapshot = repository.getFleetExportSnapshot()
                if (snapshot.sessions.isEmpty() && snapshot.events.isEmpty()) null
                else ReportPdfFormatter.buildDocument(snapshot.sessions, snapshot.events, snapshot.reviewActions, null, generatedAtMs)
            }
            payload?.let { onReady(it, "roadlens_inspection_report", "RoadLens Road Inspection Report (PDF)") } != null
        }

    fun exportSessionPdf(sessionId: String, generatedAtMs: Long = System.currentTimeMillis(), onReady: suspend (PdfReportDocumentData, String, String) -> Unit) =
        launchExport("Session is no longer available to export.", "Failed to export session PDF report.") {
            val payload = withContext(ioDispatcher) {
                val snapshot = repository.getSessionExportSnapshot(sessionId) ?: return@withContext null
                val session = snapshot.sessions.firstOrNull() ?: return@withContext null
                Triple(
                    ReportPdfFormatter.buildDocument(snapshot.sessions, snapshot.events, snapshot.reviewActions, session, generatedAtMs),
                    ReportExportHelper.sessionFilePrefix(session),
                    "${ReportExportHelper.sessionShareSubject(session)} (PDF)"
                )
            }
            payload?.let { (pdf, prefix, subject) -> onReady(pdf, prefix, subject) } != null
        }

    fun exportSessionOriginalImagesZip(sessionId: String, onWriteZip: suspend (fileName: String, writeZip: (OutputStream) -> Unit) -> Unit) =
        exportSessionOriginalImagesZip(sessionId, SessionOriginalImagesZipExporter::isValidReadableImage, onWriteZip)

    internal fun exportSessionOriginalImagesZip(
        sessionId: String,
        imageValidator: (File) -> Boolean,
        onWriteZip: suspend (fileName: String, writeZip: (OutputStream) -> Unit) -> Unit
    ) = launchExport("No original evidence images are available for this session.", "Failed to export original images ZIP.") {
        val outcome = withContext(ioDispatcher) {
            val snapshot = repository.getSessionExportSnapshot(sessionId) ?: return@withContext SessionZipExportOutcome.Failure("Session is no longer available to export.")
            val prepared = SessionOriginalImagesZipExporter.prepare(sessionId, snapshot.events, imageValidator)
            if (prepared.validFiles.isEmpty()) return@withContext SessionZipExportOutcome.Failure(SessionOriginalImagesZipExporter.formatNoImagesError(prepared.skippedCount))
            val fileName = SessionOriginalImagesZipExporter.buildZipFileName(sessionId)
            val job = coroutineContext[Job]
            var exportedCount = 0
            onWriteZip(fileName) { out -> exportedCount = SessionOriginalImagesZipExporter.writePreparedZip(prepared, out) { job?.ensureActive() } }
            SessionZipExportOutcome.Success(SessionZipExportResult(fileName, exportedCount, prepared.skippedCount + (prepared.validFiles.size - exportedCount).coerceAtLeast(0)))
        }
        when (outcome) {
            is SessionZipExportOutcome.Success -> { _exportSuccessMessage.value = SessionOriginalImagesZipExporter.formatSuccessMessage(outcome.result); true }
            is SessionZipExportOutcome.Failure -> { _exportError.value = outcome.message; false }
        }
    }

    private fun launchExport(emptyMessage: String, fallbackError: String, block: suspend () -> Boolean) {
        if (_isExporting.value) return
        _isExporting.value = true
        _exportError.value = null
        _exportSuccessMessage.value = null
        viewModelScope.launch {
            try { if (!block() && _exportError.value == null) _exportError.value = emptyMessage }
            catch (ce: CancellationException) { throw ce }
            catch (t: Throwable) { _exportError.value = t.message?.takeIf { it.isNotBlank() } ?: fallbackError }
            finally { _isExporting.value = false }
        }
    }
}
