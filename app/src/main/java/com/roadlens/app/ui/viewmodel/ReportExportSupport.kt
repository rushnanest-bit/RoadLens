package com.roadlens.app.ui.viewmodel

import com.roadlens.app.data.local.entity.ScanSessionEntity
import com.roadlens.app.data.mode.DemoSessionManager
import com.roadlens.app.data.repository.RoadInspectionDataSource
import com.roadlens.app.domain.model.ExportDataSnapshot
import com.roadlens.app.domain.util.DemoExportLabeling
import com.roadlens.app.domain.util.SessionOriginalImagesZipExporter
import com.roadlens.app.domain.util.SessionZipExportOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean

private sealed interface ReportExportOutcome {
    data class Success(val message: String? = null) : ReportExportOutcome
    data class Failure(val message: String) : ReportExportOutcome
    data object Empty : ReportExportOutcome
}

/**
 * Coordinates generation-leased report exports, ownership tokens, and UI status publication (<= 140 lines).
 */
internal class ReportExportSupport(
    private val sessionManager: DemoSessionManager?,
    private val coordinator: ReportGenerationCoordinator,
    private val repository: RoadInspectionDataSource,
    private val ioDispatcher: CoroutineDispatcher
) {
    private val exportLock = Any()
    private val _isExporting = MutableStateFlow(false)
    val isExporting: StateFlow<Boolean> = _isExporting.asStateFlow()
    private val _exportError = MutableStateFlow<String?>(null)
    val exportError: StateFlow<String?> = _exportError.asStateFlow()
    private val _exportSuccessMessage = MutableStateFlow<String?>(null)
    val exportSuccessMessage: StateFlow<String?> = _exportSuccessMessage.asStateFlow()

    fun syncFromCoordinator() = synchronized(exportLock) { coordinator.ensureCurrentGeneration(); publishFromCoordinatorLocked() }
    fun clearExportError() = synchronized(exportLock) { coordinator.ensureCurrentGeneration(); if (coordinator.clearExportError()) publishFromCoordinatorLocked() }
    fun clearExportSuccess() = synchronized(exportLock) { coordinator.ensureCurrentGeneration(); if (coordinator.clearExportSuccess()) publishFromCoordinatorLocked() }

    fun <T> exportFleetPayload(
        scope: CoroutineScope, fallbackError: String, subject: String,
        onReady: suspend (T, String, String) -> Unit, build: (ExportDataSnapshot, Boolean) -> T
    ) = exportPayload(scope, "No inspection data available to export.", fallbackError, onReady) { ownership ->
        ReportExportCoordinator.loadFleetPayload(repository, ioDispatcher, ownership.isDemo, { coordinator.isExportOwner(ownership) }, build)
            ?.let { Triple(it, DemoExportLabeling.fleetFilePrefix(ownership.isDemo), DemoExportLabeling.fleetShareSubject(subject, ownership.isDemo)) }
    }

    fun <T> exportSessionPayload(
        scope: CoroutineScope, sessionId: String, fallbackError: String, subjectSuffix: String,
        onReady: suspend (T, String, String) -> Unit, build: (ScanSessionEntity, ExportDataSnapshot, Boolean) -> T
    ) = exportPayload(scope, "Session is no longer available to export.", fallbackError, onReady) { ownership ->
        ReportExportCoordinator.loadSessionPayload(repository, ioDispatcher, sessionId, subjectSuffix, ownership.isDemo, { coordinator.isExportOwner(ownership) }, build)
    }

    fun exportSessionOriginalImagesZip(
        scope: CoroutineScope, sessionId: String, imageValidator: (File) -> Boolean,
        onWriteZip: suspend (fileName: String, writeZip: (OutputStream) -> Unit) -> Unit
    ) = launchExport(scope, "No original evidence images are available for this session.", "Failed to export original images ZIP.") { ownership ->
        when (val outcome = ReportExportCoordinator.runSessionImagesZipExport(
            repository, ioDispatcher, sessionId, imageValidator, ownership.isDemo, { coordinator.isExportOwner(ownership) }, onWriteZip
        )) {
            is SessionZipExportOutcome.Success -> ReportExportOutcome.Success(SessionOriginalImagesZipExporter.formatSuccessMessage(outcome.result))
            is SessionZipExportOutcome.Failure -> ReportExportOutcome.Failure(outcome.message)
        }
    }

    private fun <T> exportPayload(
        scope: CoroutineScope, emptyMessage: String, fallbackError: String,
        onReady: suspend (T, String, String) -> Unit, load: suspend (ReportExportOwnership) -> Triple<T, String, String>?
    ) = launchExport(scope, emptyMessage, fallbackError) { ownership ->
        val (data, prefix, subject) = load(ownership) ?: return@launchExport ReportExportOutcome.Empty
        currentCoroutineContext().ensureActive()
        if (!coordinator.isExportOwner(ownership)) throw CancellationException("Export ownership invalidated.")
        onReady(data, prefix, subject)
        currentCoroutineContext().ensureActive()
        if (!coordinator.isExportOwner(ownership)) throw CancellationException("Export ownership invalidated.")
        ReportExportOutcome.Success(null)
    }

    private fun launchExport(
        scope: CoroutineScope, emptyMessage: String, fallbackError: String,
        block: suspend (ReportExportOwnership) -> ReportExportOutcome
    ) {
        if (!scope.isActive) return
        val acq = ViewModelGenerationHelper.tryAcquireLease(sessionManager) as? GenerationLeaseAcquisition.Acquired
            ?: run { syncFromCoordinator(); return }
        val (capturedGen, lease) = acq; val capturedCtx = lease?.context
        val ownership = synchronized(exportLock) {
            val meta = coordinator.ensureGeneration(capturedGen, capturedCtx?.isDemo ?: false)
            if (meta.generationId != capturedGen || !coordinator.isGenerationActive(capturedGen, capturedCtx)) null
            else coordinator.tryBeginExport(capturedGen, capturedCtx)?.also { publishFromCoordinatorLocked() }
        } ?: run { lease?.close(); syncFromCoordinator(); return }

        val started = AtomicBoolean(false)
        val job = scope.launch {
            if (!started.compareAndSet(false, true)) return@launch
            ViewModelGenerationHelper.holdRootLease(lease) {
                try {
                    val outcome = ViewModelGenerationHelper.withActiveLeaseContext(lease) { block(ownership) }
                    synchronized(exportLock) {
                        val changed = when (outcome) {
                            is ReportExportOutcome.Success -> coordinator.completeExportSuccess(ownership, outcome.message)
                            is ReportExportOutcome.Failure -> coordinator.completeExportFailure(ownership, outcome.message)
                            ReportExportOutcome.Empty -> coordinator.completeExportFailure(ownership, emptyMessage)
                        }
                        if (changed) publishFromCoordinatorLocked()
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    synchronized(exportLock) {
                        if (coordinator.completeExportFailure(ownership, t.message?.takeIf { it.isNotBlank() } ?: fallbackError)) publishFromCoordinatorLocked()
                    }
                } finally {
                    synchronized(exportLock) { if (coordinator.finishExport(ownership)) publishFromCoordinatorLocked() }
                }
            }
        }
        ViewModelGenerationHelper.attachLeaseCleanup(job, lease) {
            if (started.compareAndSet(false, true)) {
                synchronized(exportLock) { if (coordinator.finishExport(ownership)) publishFromCoordinatorLocked() }
            }
        }
    }

    private fun publishFromCoordinatorLocked() {
        val ui = coordinator.state.value.exportState
        _isExporting.value = ui.isExporting; _exportError.value = ui.exportError; _exportSuccessMessage.value = ui.exportSuccessMessage
    }
}