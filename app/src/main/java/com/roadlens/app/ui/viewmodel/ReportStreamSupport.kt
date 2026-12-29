package com.roadlens.app.ui.viewmodel

import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ReviewActionEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import com.roadlens.app.data.mode.DemoSessionManager
import com.roadlens.app.data.mode.ModeContext
import com.roadlens.app.data.repository.RoadInspectionDataSource
import com.roadlens.app.domain.model.SessionDetailReport
import com.roadlens.app.domain.model.SessionReportItem
import com.roadlens.app.domain.util.effectiveClassId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

internal enum class ReportStreamKind(val defaultMessage: String) {
    SESSIONS("Failed to load inspection sessions."),
    EVENTS("Failed to load inspection detections."),
    REVIEW_ACTIONS("Failed to load review actions.")
}

internal data class ReportStreamErrorsState(
    val generationId: Long,
    val sessionsError: String? = null,
    val eventsError: String? = null,
    val reviewActionsError: String? = null
) {
    val activeError: String? get() = sessionsError ?: eventsError ?: reviewActionsError
    fun withError(kind: ReportStreamKind, msg: String?): ReportStreamErrorsState = when (kind) {
        ReportStreamKind.SESSIONS -> copy(sessionsError = msg)
        ReportStreamKind.EVENTS -> copy(eventsError = msg)
        ReportStreamKind.REVIEW_ACTIONS -> copy(reviewActionsError = msg)
    }
}

/**
 * Coordinates generation-scoped report streams, per-stream error isolation,
 * derived report projections, and leased session selection/deletion (<= 200 lines).
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class ReportStreamSupport(
    private val sessionManager: DemoSessionManager?,
    private val coordinator: ReportGenerationCoordinator,
    private val onGenerationReset: () -> Unit = {}
) {
    private val streamLock = Any()
    private val reloadTrigger = MutableStateFlow(0)
    private var trackedGenId: Long = coordinator.currentMeta().generationId
    private var streamErrors = ReportStreamErrorsState(trackedGenId)

    private val _loadError = MutableStateFlow<String?>(null)
    val loadError: StateFlow<String?> = _loadError.asStateFlow()
    private val _rawSessions = MutableStateFlow<List<ScanSessionEntity>>(emptyList())
    val rawSessions: StateFlow<List<ScanSessionEntity>> = _rawSessions.asStateFlow()
    private val _rawEvents = MutableStateFlow<List<DetectionEventEntity>>(emptyList())
    val rawEvents: StateFlow<List<DetectionEventEntity>> = _rawEvents.asStateFlow()
    private val _rawReviewActions = MutableStateFlow<List<ReviewActionEntity>>(emptyList())
    val rawReviewActions: StateFlow<List<ReviewActionEntity>> = _rawReviewActions.asStateFlow()
    private val _totalActiveHazards = MutableStateFlow(0)
    val totalActiveHazards: StateFlow<Int> = _totalActiveHazards.asStateFlow()
    private val _totalActivePotholes = MutableStateFlow(0)
    val totalActivePotholes: StateFlow<Int> = _totalActivePotholes.asStateFlow()
    private val _selectedSessionDetail = MutableStateFlow<SessionDetailReport?>(null)
    val selectedSessionDetail: StateFlow<SessionDetailReport?> = _selectedSessionDetail.asStateFlow()
    private val _sessionReports = MutableStateFlow<List<SessionReportItem>>(emptyList())
    val sessionReports: StateFlow<List<SessionReportItem>> = _sessionReports.asStateFlow()

    fun observeStreams(scope: CoroutineScope, repository: RoadInspectionDataSource) {
        sessionManager?.let { mgr -> scope.launch { mgr.modeContext.collect { ctx -> ensureGeneration(ctx) } } }
        observeStream(scope, ReportStreamKind.SESSIONS, { repository.getAllSessions() }) { g, l -> coordinator.applySessions(g, l) }
        observeStream(scope, ReportStreamKind.EVENTS, { repository.getAllEvents() }) { g, l -> coordinator.applyEvents(g, l) }
        observeStream(scope, ReportStreamKind.REVIEW_ACTIONS, { repository.getAllReviewActions() }) { g, l -> coordinator.applyReviewActions(g, l) }
    }

    fun ensureCurrentGeneration(): Long = synchronized(streamLock) { syncGenerationLocked() }
    fun ensureGeneration(ctx: ModeContext): Long = synchronized(streamLock) { syncGenerationLocked(ctx.generationId, ctx.isDemo) }
    fun ensureGeneration(genId: Long, isDemo: Boolean = false): Long = synchronized(streamLock) { syncGenerationLocked(genId, isDemo) }
    fun currentSnapshot(): ReportGenerationSnapshot = synchronized(streamLock) { syncGenerationLocked(); coordinator.currentSnapshot() }
    fun retryLoad() { synchronized(streamLock) { syncGenerationLocked(); reloadTrigger.value += 1 } }

    fun selectSession(session: ScanSessionEntity?, expectedGenerationId: Long? = null): Boolean = synchronized(streamLock) {
        syncGenerationLocked()
        coordinator.selectSession(session, expectedGenerationId).also { if (it) publishFromCoordinatorLocked() }
    }

    fun deleteSession(scope: CoroutineScope, repository: RoadInspectionDataSource, sessionId: String) {
        val expectedGen = ensureCurrentGeneration()
        val acq = ViewModelGenerationHelper.tryAcquireLease(sessionManager) as? GenerationLeaseAcquisition.Acquired ?: return
        val (capturedGen, lease) = acq; val capturedContext = lease?.context
        if (capturedGen != expectedGen || !coordinator.isGenerationActive(capturedGen, capturedContext)) {
            lease?.close(); ensureGeneration(capturedGen, capturedContext?.isDemo ?: false); return
        }
        val job = scope.launch {
            ViewModelGenerationHelper.holdRootLease(lease) {
                try {
                    ViewModelGenerationHelper.withActiveLeaseContext(lease) { repository.deleteSession(sessionId) }
                    clearSelectionIfMatches(capturedGen, capturedContext, sessionId)
                } catch (ce: CancellationException) { throw ce } catch (_: Exception) { }
            }
        }
        ViewModelGenerationHelper.attachLeaseCleanup(job, lease)
    }

    private fun clearSelectionIfMatches(capturedGen: Long, capturedContext: ModeContext?, sessionId: String) = synchronized(streamLock) {
        syncGenerationLocked()
        if (coordinator.isGenerationActive(capturedGen, capturedContext) && coordinator.clearSelectionIfMatches(capturedGen, sessionId)) {
            publishFromCoordinatorLocked()
        }
    }

    private fun <T> observeStream(
        scope: CoroutineScope,
        kind: ReportStreamKind,
        source: () -> Flow<T>,
        applySuccess: (Long, T) -> Boolean
    ) = scope.launch {
        ViewModelGenerationHelper.generationScopedFlow(sessionManager, { ensureGeneration(it) }) {
            reloadTrigger.flatMapLatest {
                flow { emitAll(source()) }.map<T, Result<T>> { Result.success(it) }
                    .catch { e -> if (e is CancellationException) throw e; emit(Result.failure(e)) }
            }
        }.collect { (emissionGen, result) ->
            synchronized(streamLock) {
                if (syncGenerationLocked() != emissionGen) return@collect
                result.onSuccess { value ->
                    if (applySuccess(emissionGen, value)) {
                        streamErrors = streamErrors.withError(kind, null)
                        _loadError.value = streamErrors.activeError
                        streamErrors.activeError?.let { coordinator.reportFlowError(emissionGen, it) }
                        publishFromCoordinatorLocked()
                    }
                }.onFailure { err ->
                    streamErrors = streamErrors.withError(kind, err.message?.takeIf { it.isNotBlank() } ?: kind.defaultMessage)
                    _loadError.value = streamErrors.activeError
                    coordinator.reportFlowError(emissionGen, streamErrors.activeError!!)
                }
            }
        }
    }

    private fun syncGenerationLocked(targetGenId: Long? = null, isDemo: Boolean = false): Long {
        val meta = if (targetGenId != null) coordinator.ensureGeneration(targetGenId, isDemo) else coordinator.ensureCurrentGeneration()
        if (meta.generationId > trackedGenId) {
            trackedGenId = meta.generationId; streamErrors = ReportStreamErrorsState(meta.generationId); _loadError.value = null
            onGenerationReset(); publishFromCoordinatorLocked()
        }
        return meta.generationId
    }

    private fun publishFromCoordinatorLocked() {
        val state = coordinator.state.value; val snap = state.snapshot
        _rawSessions.value = snap.sessions; _rawEvents.value = snap.events; _rawReviewActions.value = snap.reviewActions
        _totalActiveHazards.value = snap.events.count { it.reviewStatus != "DISMISSED" }
        _totalActivePotholes.value = snap.events.count { it.effectiveClassId == 3 && it.reviewStatus != "DISMISSED" }
        _selectedSessionDetail.value = buildSelectedDetail(state.selectedSession, snap)
        _sessionReports.value = buildSessionReports(snap)
    }

    private fun buildSelectedDetail(selected: ScanSessionEntity?, snap: ReportGenerationSnapshot): SessionDetailReport? {
        if (selected == null) return null
        val latest = if (!snap.sessionsLoaded) selected else snap.sessions.firstOrNull { it.sessionId == selected.sessionId }
        return latest?.let { SessionDetailReport.from(it, snap.events.filter { ev -> ev.sessionId == it.sessionId }) }
    }

    private fun buildSessionReports(snap: ReportGenerationSnapshot): List<SessionReportItem> {
        if (!snap.sessionsLoaded) return emptyList()
        val eventsBySession = snap.events.groupBy { it.sessionId }
        return snap.sessions.map { session ->
            val active = (eventsBySession[session.sessionId] ?: emptyList()).filter { it.reviewStatus != "DISMISSED" }
            val potholes = active.count { it.effectiveClassId == 3 }
            val cracks = active.count { it.effectiveClassId in listOf(0, 1, 2) }
            val snapshots = active.mapNotNull { it.evidencePath ?: it.originalEvidencePath }.distinct().size
            SessionReportItem(session, active.size, potholes, cracks, active.size - (potholes + cracks), snapshots)
        }
    }
}
