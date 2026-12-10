package com.roadlens.app.ui.viewmodel

import com.roadlens.app.data.local.entity.ScanSessionEntity
import com.roadlens.app.data.repository.RoadInspectionRepository
import com.roadlens.app.domain.model.ExportDataSnapshot
import com.roadlens.app.domain.util.ReportExportHelper
import com.roadlens.app.domain.util.SessionOriginalImagesZipExporter
import com.roadlens.app.domain.util.SessionZipExportOutcome
import com.roadlens.app.domain.util.SessionZipExportResult
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.OutputStream

/**
 * Snapshot-backed IO coordinator for fleet/session CSV, PDF, GeoJSON, and ZIP exports.
 * Strictly under 100 lines per project engineering rules.
 */
internal object ReportExportCoordinator {

    suspend fun <T> loadFleetPayload(
        repository: RoadInspectionRepository,
        ioDispatcher: CoroutineDispatcher,
        build: (ExportDataSnapshot) -> T
    ): T? = withContext(ioDispatcher) {
        val snapshot = repository.getFleetExportSnapshot()
        if (snapshot.sessions.isEmpty() && snapshot.events.isEmpty()) null else build(snapshot)
    }

    suspend fun <T> loadSessionPayload(
        repository: RoadInspectionRepository,
        ioDispatcher: CoroutineDispatcher,
        sessionId: String,
        subjectSuffix: String,
        build: (ScanSessionEntity, ExportDataSnapshot) -> T
    ): Triple<T, String, String>? = withContext(ioDispatcher) {
        val snapshot = repository.getSessionExportSnapshot(sessionId) ?: return@withContext null
        val session = snapshot.sessions.firstOrNull() ?: return@withContext null
        Triple(
            build(session, snapshot),
            ReportExportHelper.sessionFilePrefix(session),
            "${ReportExportHelper.sessionShareSubject(session)}$subjectSuffix"
        )
    }

    suspend fun runSessionImagesZipExport(
        repository: RoadInspectionRepository,
        ioDispatcher: CoroutineDispatcher,
        sessionId: String,
        imageValidator: (File) -> Boolean,
        onWriteZip: suspend (fileName: String, writeZip: (OutputStream) -> Unit) -> Unit
    ): SessionZipExportOutcome = withContext(ioDispatcher) {
        val snapshot = repository.getSessionExportSnapshot(sessionId)
            ?: return@withContext SessionZipExportOutcome.Failure("Session is no longer available to export.")
        val prepared = SessionOriginalImagesZipExporter.prepare(sessionId, snapshot.events, imageValidator)
        if (prepared.validFiles.isEmpty()) {
            return@withContext SessionZipExportOutcome.Failure(
                SessionOriginalImagesZipExporter.formatNoImagesError(prepared.skippedCount)
            )
        }
        val fileName = SessionOriginalImagesZipExporter.buildZipFileName(sessionId)
        val job = coroutineContext[Job]
        var exportedCount = 0
        onWriteZip(fileName) { out ->
            exportedCount = SessionOriginalImagesZipExporter.writePreparedZip(prepared, out) { job?.ensureActive() }
        }
        val skipped = prepared.skippedCount + (prepared.validFiles.size - exportedCount).coerceAtLeast(0)
        SessionZipExportOutcome.Success(SessionZipExportResult(fileName, exportedCount, skipped))
    }
}
