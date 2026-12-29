package com.roadlens.app.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ReviewActionEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import com.roadlens.app.data.mode.DemoSessionManager
import com.roadlens.app.data.repository.RoadInspectionDataSource
import com.roadlens.app.domain.model.ExportDataSnapshot
import com.roadlens.app.domain.model.SessionDetailReport
import com.roadlens.app.domain.model.SessionReportItem
import com.roadlens.app.domain.util.DemoExportLabeling
import com.roadlens.app.domain.util.PdfReportDocumentData
import com.roadlens.app.domain.util.ReportExportHelper
import com.roadlens.app.domain.util.ReportGeoJsonExporter
import com.roadlens.app.domain.util.ReportPdfFormatter
import com.roadlens.app.domain.util.SessionOriginalImagesZipExporter
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.io.OutputStream

/**
 * ViewModel managing fleet inspection session reports, detail inspection views, and snapshot-backed CSV/PDF/GeoJSON/ZIP exports.
 * Strictly under 200 lines per project engineering rules.
 */
class ReportViewModel(
    private val repository: RoadInspectionDataSource,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    sessionManager: DemoSessionManager? = null
) : ViewModel() {

    private val coordinator = ReportGenerationCoordinator(sessionManager)
    private val exportSupport = ReportExportSupport(sessionManager, coordinator, repository, ioDispatcher)
    private val streamSupport = ReportStreamSupport(sessionManager, coordinator) {
        exportSupport.syncFromCoordinator()
    }

    val isExporting: StateFlow<Boolean> = exportSupport.isExporting
    val exportError: StateFlow<String?> = exportSupport.exportError
    val exportSuccessMessage: StateFlow<String?> = exportSupport.exportSuccessMessage

    val loadError: StateFlow<String?> = streamSupport.loadError
    val rawSessions: StateFlow<List<ScanSessionEntity>> = streamSupport.rawSessions
    val rawEvents: StateFlow<List<DetectionEventEntity>> = streamSupport.rawEvents
    val rawReviewActions: StateFlow<List<ReviewActionEntity>> = streamSupport.rawReviewActions
    val totalActiveHazards: StateFlow<Int> = streamSupport.totalActiveHazards
    val totalActivePotholes: StateFlow<Int> = streamSupport.totalActivePotholes
    val selectedSessionDetail: StateFlow<SessionDetailReport?> = streamSupport.selectedSessionDetail
    val sessionReports: StateFlow<List<SessionReportItem>> = streamSupport.sessionReports

    init {
        streamSupport.observeStreams(viewModelScope, repository)
    }

    fun selectSession(session: ScanSessionEntity?) { streamSupport.selectSession(session) }
    fun selectSession(session: ScanSessionEntity?, expectedGenerationId: Long): Boolean =
        streamSupport.selectSession(session, expectedGenerationId)
    fun retryLoad() = streamSupport.retryLoad()
    fun clearExportError() = exportSupport.clearExportError()
    fun clearExportSuccess() = exportSupport.clearExportSuccess()
    fun deleteSession(sessionId: String) = streamSupport.deleteSession(viewModelScope, repository, sessionId)

    fun generateAllSessionsCsv(): String? {
        val snap = streamSupport.currentSnapshot()
        return if (snap.sessions.isEmpty() && snap.events.isEmpty()) null
        else ReportExportHelper.generateCsv(snap.sessions, snap.events, snap.reviewActions, isDemo = snap.isDemo)
    }

    fun generateSessionCsv(session: ScanSessionEntity): String {
        val snap = streamSupport.currentSnapshot()
        return ReportExportHelper.generateSessionCsv(session, snap.events.filter { it.sessionId == session.sessionId }, snap.reviewActions, isDemo = snap.isDemo)
    }

    fun buildAllSessionsPdfReport(generatedAtMs: Long = System.currentTimeMillis()): PdfReportDocumentData? {
        val snap = streamSupport.currentSnapshot()
        return if (snap.sessions.isEmpty() && snap.events.isEmpty()) null
        else ReportPdfFormatter.buildDocument(snap.sessions, snap.events, snap.reviewActions, targetSession = null, generatedAtMs = generatedAtMs, isDemo = snap.isDemo)
    }

    fun buildSessionPdfReport(session: ScanSessionEntity, generatedAtMs: Long = System.currentTimeMillis()): PdfReportDocumentData {
        val snap = streamSupport.currentSnapshot()
        return ReportPdfFormatter.buildDocument(snap.sessions, snap.events, snap.reviewActions, targetSession = session, generatedAtMs = generatedAtMs, isDemo = snap.isDemo)
    }

    fun generateAllSessionsGeoJson(): String? {
        val snap = streamSupport.currentSnapshot()
        return if (snap.sessions.isEmpty() && snap.events.isEmpty()) null
        else ReportGeoJsonExporter.generateGeoJson(snap.sessions, snap.events, snap.reviewActions, isDemo = snap.isDemo)
    }

    fun generateSessionGeoJson(session: ScanSessionEntity): String {
        val snap = streamSupport.currentSnapshot()
        return ReportGeoJsonExporter.generateSessionGeoJson(session, snap.events, snap.reviewActions, isDemo = snap.isDemo)
    }

    fun exportFleetCsv(onReady: suspend (csv: String, fileNamePrefix: String, subject: String) -> Unit) =
        exportFleetPayload("Failed to export CSV report.", DemoExportLabeling.LIVE_FLEET_CSV_SUBJECT, onReady) { snap, isDemo ->
            ReportExportHelper.generateCsv(snap.sessions, snap.events, snap.reviewActions, isDemo = isDemo)
        }

    fun exportSessionCsv(sessionId: String, onReady: suspend (csv: String, fileNamePrefix: String, subject: String) -> Unit) =
        exportSessionPayload(sessionId, "Failed to export session CSV report.", "", onReady) { session, snap, isDemo ->
            ReportExportHelper.generateSessionCsv(session, snap.events, snap.reviewActions, isDemo = isDemo)
        }

    fun exportFleetGeoJson(onReady: suspend (geoJson: String, fileNamePrefix: String, subject: String) -> Unit) =
        exportFleetPayload("Failed to export GeoJSON report.", DemoExportLabeling.LIVE_FLEET_GEOJSON_SUBJECT, onReady) { snap, isDemo ->
            ReportGeoJsonExporter.generateGeoJson(snap.sessions, snap.events, snap.reviewActions, isDemo = isDemo)
        }

    fun exportSessionGeoJson(sessionId: String, onReady: suspend (geoJson: String, fileNamePrefix: String, subject: String) -> Unit) =
        exportSessionPayload(sessionId, "Failed to export session GeoJSON report.", " (GeoJSON)", onReady) { session, snap, isDemo ->
            ReportGeoJsonExporter.generateSessionGeoJson(session, snap.events, snap.reviewActions, isDemo = isDemo)
        }

    fun exportFleetPdf(generatedAtMs: Long = System.currentTimeMillis(), onReady: suspend (PdfReportDocumentData, String, String) -> Unit) =
        exportFleetPayload("Failed to export PDF report.", DemoExportLabeling.LIVE_FLEET_PDF_SUBJECT, onReady) { snap, isDemo ->
            ReportPdfFormatter.buildDocument(snap.sessions, snap.events, snap.reviewActions, null, generatedAtMs, isDemo = isDemo)
        }

    fun exportSessionPdf(sessionId: String, generatedAtMs: Long = System.currentTimeMillis(), onReady: suspend (PdfReportDocumentData, String, String) -> Unit) =
        exportSessionPayload(sessionId, "Failed to export session PDF report.", " (PDF)", onReady) { session, snap, isDemo ->
            ReportPdfFormatter.buildDocument(snap.sessions, snap.events, snap.reviewActions, session, generatedAtMs, isDemo = isDemo)
        }

    private fun <T> exportFleetPayload(
        fallbackError: String,
        subject: String,
        onReady: suspend (T, String, String) -> Unit,
        build: (ExportDataSnapshot, Boolean) -> T
    ) = exportSupport.exportFleetPayload(viewModelScope, fallbackError, subject, onReady, build)

    private fun <T> exportSessionPayload(
        sessionId: String,
        fallbackError: String,
        subjectSuffix: String,
        onReady: suspend (T, String, String) -> Unit,
        build: (ScanSessionEntity, ExportDataSnapshot, Boolean) -> T
    ) = exportSupport.exportSessionPayload(viewModelScope, sessionId, fallbackError, subjectSuffix, onReady, build)

    fun exportSessionOriginalImagesZip(sessionId: String, onWriteZip: suspend (fileName: String, writeZip: (OutputStream) -> Unit) -> Unit) =
        exportSessionOriginalImagesZip(sessionId, SessionOriginalImagesZipExporter::isValidReadableImage, onWriteZip)

    internal fun exportSessionOriginalImagesZip(
        sessionId: String,
        imageValidator: (File) -> Boolean,
        onWriteZip: suspend (fileName: String, writeZip: (OutputStream) -> Unit) -> Unit
    ) = exportSupport.exportSessionOriginalImagesZip(viewModelScope, sessionId, imageValidator, onWriteZip)
}
