package com.roadlens.app.ui.viewmodel

import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ReviewActionEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import com.roadlens.app.data.mode.DemoSessionManager
import com.roadlens.app.data.mode.ModeContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class ReportGenerationMeta(val generationId: Long, val isDemo: Boolean)

internal data class ReportGenerationSnapshot(
    val generationId: Long,
    val isDemo: Boolean,
    val sessions: List<ScanSessionEntity> = emptyList(),
    val events: List<DetectionEventEntity> = emptyList(),
    val reviewActions: List<ReviewActionEntity> = emptyList(),
    val sessionsLoaded: Boolean = false
)

internal data class ReportExportOwnership(
    val generationId: Long,
    val isDemo: Boolean,
    val tokenId: Long,
    val capturedContext: ModeContext? = null
)

internal data class ReportExportUiState(
    val isExporting: Boolean = false,
    val exportError: String? = null,
    val exportSuccessMessage: String? = null,
    val activeExport: ReportExportOwnership? = null
)

internal data class ReportCoordinatorState(
    val snapshot: ReportGenerationSnapshot,
    val selectedSession: ScanSessionEntity? = null,
    val exportState: ReportExportUiState = ReportExportUiState(),
    val loadError: String? = null
)

/**
 * Synchronized generation-tracking, atomic snapshot, reset, and export-ownership coordinator
 * for reporting ViewModel/export operations (<= 200 lines).
 */
internal class ReportGenerationCoordinator(
    private val sessionManager: DemoSessionManager? = null
) {
    private val stateLock = Any()
    private var trackedGenerationId: Long
    private var trackedIsDemo: Boolean
    private var nextExportTokenId: Long = 0L
    private val _state: MutableStateFlow<ReportCoordinatorState>
    val state: StateFlow<ReportCoordinatorState>

    init {
        val initialCtx = sessionManager?.currentContext
        trackedGenerationId = initialCtx?.generationId ?: 0L
        trackedIsDemo = initialCtx?.isDemo ?: false
        _state = MutableStateFlow(ReportCoordinatorState(snapshot = ReportGenerationSnapshot(trackedGenerationId, trackedIsDemo)))
        state = _state.asStateFlow()
    }

    fun currentMeta(): ReportGenerationMeta = synchronized(stateLock) { ensureCurrentGenerationLocked() }
    fun currentSnapshot(): ReportGenerationSnapshot = synchronized(stateLock) {
        ensureCurrentGenerationLocked()
        _state.value.snapshot
    }
    fun ensureCurrentGeneration(): ReportGenerationMeta = synchronized(stateLock) { ensureCurrentGenerationLocked() }
    fun ensureGeneration(context: ModeContext): ReportGenerationMeta = synchronized(stateLock) { ensureGenerationLocked(context.generationId, context.isDemo) }
    fun ensureGeneration(targetGenId: Long, isDemo: Boolean = false): ReportGenerationMeta = synchronized(stateLock) { ensureGenerationLocked(targetGenId, isDemo) }

    fun isGenerationActive(generationId: Long, capturedContext: ModeContext? = null): Boolean = synchronized(stateLock) {
        val active = ensureCurrentGenerationLocked()
        active.generationId == generationId && (capturedContext == null || sessionManager == null || sessionManager.isContextActive(capturedContext))
    }

    fun selectSession(session: ScanSessionEntity?, expectedGenerationId: Long? = null): Boolean = synchronized(stateLock) {
        val active = ensureCurrentGenerationLocked()
        if (expectedGenerationId != null && active.generationId != expectedGenerationId) return@synchronized false
        _state.value = _state.value.copy(selectedSession = session)
        true
    }

    fun clearSelectionIfMatches(generationId: Long, sessionId: String): Boolean = synchronized(stateLock) {
        val active = ensureCurrentGenerationLocked()
        val current = _state.value
        if (active.generationId != generationId || current.selectedSession?.sessionId != sessionId) return@synchronized false
        _state.value = current.copy(selectedSession = null)
        true
    }

    fun applySessions(emissionGen: Long, sessions: List<ScanSessionEntity>): Boolean =
        updateSnapshot(emissionGen) { it.copy(sessions = sessions.toList(), sessionsLoaded = true) }

    fun applyEvents(emissionGen: Long, events: List<DetectionEventEntity>): Boolean =
        updateSnapshot(emissionGen) { it.copy(events = events.toList()) }

    fun applyReviewActions(emissionGen: Long, reviewActions: List<ReviewActionEntity>): Boolean =
        updateSnapshot(emissionGen) { it.copy(reviewActions = reviewActions.toList()) }

    fun reportFlowError(emissionGen: Long, message: String): Boolean = synchronized(stateLock) {
        if (ensureCurrentGenerationLocked().generationId != emissionGen) return@synchronized false
        _state.value = _state.value.copy(loadError = message)
        true
    }

    fun tryBeginExport(expectedGenerationId: Long? = null, capturedContext: ModeContext? = null): ReportExportOwnership? = synchronized(stateLock) {
        val active = ensureCurrentGenerationLocked()
        if (expectedGenerationId != null && expectedGenerationId != active.generationId) return@synchronized null
        if (capturedContext != null) {
            if (capturedContext.generationId != active.generationId) return@synchronized null
            if (sessionManager != null && !sessionManager.isContextActive(capturedContext)) return@synchronized null
        }
        val current = _state.value
        if (current.exportState.isExporting || current.exportState.activeExport != null) return@synchronized null
        val token = ReportExportOwnership(active.generationId, active.isDemo, ++nextExportTokenId, capturedContext)
        _state.value = current.copy(exportState = ReportExportUiState(isExporting = true, activeExport = token))
        token
    }

    fun isExportOwner(ownership: ReportExportOwnership): Boolean = synchronized(stateLock) { isExportOwnerLocked(ownership) }

    fun completeExportSuccess(ownership: ReportExportOwnership, successMessage: String? = null): Boolean = synchronized(stateLock) {
        if (!isExportOwnerLocked(ownership)) return@synchronized false
        _state.value = _state.value.copy(exportState = ReportExportUiState(isExporting = false, exportSuccessMessage = successMessage))
        true
    }

    fun completeExportFailure(ownership: ReportExportOwnership, errorMessage: String): Boolean = synchronized(stateLock) {
        if (!isExportOwnerLocked(ownership)) return@synchronized false
        _state.value = _state.value.copy(exportState = ReportExportUiState(isExporting = false, exportError = errorMessage))
        true
    }

    fun finishExport(ownership: ReportExportOwnership): Boolean = synchronized(stateLock) {
        ensureCurrentGenerationLocked()
        val current = _state.value
        if (current.exportState.activeExport != ownership) return@synchronized false
        _state.value = current.copy(exportState = current.exportState.copy(isExporting = false, activeExport = null))
        true
    }

    fun clearExportError(): Boolean = clearExportMessage({ it.exportError != null }) { it.copy(exportError = null) }
    fun clearExportSuccess(): Boolean = clearExportMessage({ it.exportSuccessMessage != null }) { it.copy(exportSuccessMessage = null) }

    private inline fun clearExportMessage(hasMessage: (ReportExportUiState) -> Boolean, clear: (ReportExportUiState) -> ReportExportUiState): Boolean =
        synchronized(stateLock) {
            ensureCurrentGenerationLocked()
            val current = _state.value
            if (!hasMessage(current.exportState)) return@synchronized false
            _state.value = current.copy(exportState = clear(current.exportState))
            true
        }

    private fun updateSnapshot(
        emissionGen: Long,
        transform: (ReportGenerationSnapshot) -> ReportGenerationSnapshot
    ): Boolean = synchronized(stateLock) {
        if (ensureCurrentGenerationLocked().generationId != emissionGen) return@synchronized false
        val current = _state.value
        _state.value = current.copy(snapshot = transform(current.snapshot), loadError = null)
        true
    }

    private fun isExportOwnerLocked(ownership: ReportExportOwnership): Boolean {
        val active = ensureCurrentGenerationLocked()
        val current = _state.value
        if (active.generationId != ownership.generationId || current.exportState.activeExport != ownership) return false
        val ctx = ownership.capturedContext
        return ctx == null || sessionManager == null || sessionManager.isContextActive(ctx)
    }

    private fun ensureCurrentGenerationLocked(): ReportGenerationMeta {
        val ctx = sessionManager?.currentContext ?: return ReportGenerationMeta(trackedGenerationId, trackedIsDemo)
        return advanceGenerationLocked(ctx.generationId, ctx.isDemo)
    }

    private fun ensureGenerationLocked(targetGenId: Long, targetIsDemo: Boolean): ReportGenerationMeta {
        val authoritative = sessionManager?.currentContext
        return if (authoritative != null && authoritative.generationId >= targetGenId) {
            advanceGenerationLocked(authoritative.generationId, authoritative.isDemo)
        } else {
            advanceGenerationLocked(targetGenId, targetIsDemo)
        }
    }

    private fun advanceGenerationLocked(targetGenId: Long, targetIsDemo: Boolean): ReportGenerationMeta {
        if (targetGenId > trackedGenerationId) {
            trackedGenerationId = targetGenId
            trackedIsDemo = targetIsDemo
            _state.value = ReportCoordinatorState(snapshot = ReportGenerationSnapshot(targetGenId, targetIsDemo))
        }
        return ReportGenerationMeta(trackedGenerationId, trackedIsDemo)
    }
}
