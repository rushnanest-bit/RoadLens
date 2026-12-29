package com.roadlens.app.ui.viewmodel

import com.roadlens.app.data.local.entity.ScanSessionEntity
import com.roadlens.app.data.repository.RoadInspectionDataSource
import com.roadlens.app.domain.model.ExportDataSnapshot
import com.roadlens.app.domain.util.ReportExportHelper
import com.roadlens.app.domain.util.SessionOriginalImagesZipExporter
import com.roadlens.app.domain.util.SessionZipExportOutcome
import com.roadlens.app.domain.util.SessionZipExportResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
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
        repository: RoadInspectionDataSource, ioDispatcher: CoroutineDispatcher,
        shouldProceed: () -> Boolean = { true }, build: (ExportDataSnapshot) -> T
    ): T? = loadFleetPayload(repository, ioDispatcher, isDemo = false, shouldProceed = shouldProceed) { snap, _ -> build(snap) }

    suspend fun <T> loadFleetPayload(
        repository: RoadInspectionDataSource, ioDispatcher: CoroutineDispatcher,
        isDemo: Boolean = false, shouldProceed: () -> Boolean = { true }, build: (ExportDataSnapshot, Boolean) -> T
    ): T? = withContext(ioDispatcher) {
        ensureActiveOwnership(shouldProceed)
        val snapshot = repository.getFleetExportSnapshot()
        ensureActiveOwnership(shouldProceed)
        if (snapshot.sessions.isEmpty() && snapshot.events.isEmpty()) return@withContext null
        build(snapshot, isDemo).also { ensureActiveOwnership(shouldProceed) }
    }

    suspend fun <T> loadSessionPayload(
        repository: RoadInspectionDataSource, ioDispatcher: CoroutineDispatcher, sessionId: String,
        subjectSuffix: String, shouldProceed: () -> Boolean = { true }, build: (ScanSessionEntity, ExportDataSnapshot) -> T
    ): Triple<T, String, String>? =
        loadSessionPayload(repository, ioDispatcher, sessionId, subjectSuffix, isDemo = false, shouldProceed = shouldProceed) { s, snap, _ -> build(s, snap) }

    suspend fun <T> loadSessionPayload(
        repository: RoadInspectionDataSource, ioDispatcher: CoroutineDispatcher, sessionId: String,
        subjectSuffix: String, isDemo: Boolean = false, shouldProceed: () -> Boolean = { true },
        build: (ScanSessionEntity, ExportDataSnapshot, Boolean) -> T
    ): Triple<T, String, String>? = withContext(ioDispatcher) {
        ensureActiveOwnership(shouldProceed)
        val snapshot = repository.getSessionExportSnapshot(sessionId)
        ensureActiveOwnership(shouldProceed)
        val session = snapshot?.sessions?.firstOrNull() ?: return@withContext null
        val payload = Triple(
            build(session, snapshot, isDemo),
            ReportExportHelper.sessionFilePrefix(session, isDemo),
            "${ReportExportHelper.sessionShareSubject(session, isDemo)}$subjectSuffix"
        )
        ensureActiveOwnership(shouldProceed)
        payload
    }

    suspend fun runSessionImagesZipExport(
        repository: RoadInspectionDataSource, ioDispatcher: CoroutineDispatcher, sessionId: String,
        imageValidator: (File) -> Boolean, isDemo: Boolean = false, shouldProceed: () -> Boolean = { true },
        onWriteZip: suspend (fileName: String, writeZip: (OutputStream) -> Unit) -> Unit
    ): SessionZipExportOutcome = withContext(ioDispatcher) {
        ensureActiveOwnership(shouldProceed)
        val snapshot = repository.getSessionExportSnapshot(sessionId)
        ensureActiveOwnership(shouldProceed)
        snapshot ?: return@withContext SessionZipExportOutcome.Failure("Session is no longer available to export.")
        val prepared = SessionOriginalImagesZipExporter.prepare(sessionId, snapshot.events, imageValidator)
        if (prepared.validFiles.isEmpty()) {
            ensureActiveOwnership(shouldProceed)
            return@withContext SessionZipExportOutcome.Failure(SessionOriginalImagesZipExporter.formatNoImagesError(prepared.skippedCount))
        }
        val fileName = SessionOriginalImagesZipExporter.buildZipFileName(sessionId, isDemo)
        val job = coroutineContext[Job]
        var exportedCount = 0
        onWriteZip(fileName) { out ->
            checkProceed(job, shouldProceed)
            exportedCount = SessionOriginalImagesZipExporter.writePreparedZip(prepared, out, isDemo, sessionId) { checkProceed(job, shouldProceed) }
        }
        ensureActiveOwnership(shouldProceed)
        val skipped = prepared.skippedCount + (prepared.validFiles.size - exportedCount).coerceAtLeast(0)
        SessionZipExportOutcome.Success(SessionZipExportResult(fileName, exportedCount, skipped))
    }

    private suspend fun ensureActiveOwnership(shouldProceed: () -> Boolean) {
        currentCoroutineContext().ensureActive()
        if (!shouldProceed()) throw CancellationException("Export ownership invalidated.")
    }

    private fun checkProceed(job: Job?, shouldProceed: () -> Boolean) {
        job?.ensureActive()
        if (!shouldProceed()) throw CancellationException("Export ownership invalidated.")
    }
}