package com.roadlens.app.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import com.roadlens.app.data.mode.DemoSessionManager
import com.roadlens.app.data.repository.RoadInspectionDataSource
import com.roadlens.app.domain.model.DefectSeverity
import com.roadlens.app.domain.model.ReviewStatus
import com.roadlens.app.domain.model.RoadDefectClass
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * ViewModel managing the defect review queue, filters, selection context,
 * same-frame siblings, audit history, and generation-pinned review actions.
 * Maintained strictly under 200 lines per project engineering rules.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ReviewViewModel(
    private val repository: RoadInspectionDataSource,
    private val sessionManager: DemoSessionManager? = null
) : ViewModel() {

    private val _uiState = MutableStateFlow(ReviewUiState())
    val uiState: StateFlow<ReviewUiState> = _uiState.asStateFlow()

    private val _statusFilter = MutableStateFlow(ReviewFilter.PENDING)
    private val _classFilter = MutableStateFlow<RoadDefectClass?>(null)
    private val _severityFilter = MutableStateFlow<DefectSeverity?>(null)
    private val _reloadTrigger = MutableStateFlow(0)
    private val coordinator = ReviewGenerationCoordinator(sessionManager, _uiState)

    init {
        sessionManager?.let { mgr ->
            viewModelScope.launch { mgr.modeContext.collect { ctx -> coordinator.ensureGeneration(ctx.generationId) } }
        }
        observeAllEventsAndCounts()
        observeFilteredQueue()
        observeSelectedDetection()
        observeAuditHistory()
    }

    private fun observeAllEventsAndCounts() = viewModelScope.launch {
        ViewModelGenerationHelper.generationScopedFlow(sessionManager, { coordinator.ensureCurrentGeneration() }) {
            _reloadTrigger.flatMapLatest {
                repository.getAllEvents()
                    .map<List<DetectionEventEntity>, Result<List<DetectionEventEntity>>> { Result.success(it) }
                    .catch { e -> if (e is CancellationException) throw e; emit(Result.failure(e)) }
            }
        }.collect { (emissionGen, result) -> coordinator.applyAllEventsResult(emissionGen, result) }
    }

    private fun observeFilteredQueue() = viewModelScope.launch {
        ViewModelGenerationHelper.generationScopedFlow(sessionManager, { coordinator.ensureCurrentGeneration() }) {
            combine(_statusFilter, _classFilter, _severityFilter, _reloadTrigger) { s, c, sev, _ -> Triple(s, c, sev) }
                .flatMapLatest { filters ->
                    val source = filters.first.toReviewStatusOrNull()?.let { repository.getEventsByReviewStatus(it) }
                        ?: repository.getAllEvents()
                    source.map { events -> ReviewQueuePayload(filters, Result.success(ReviewQueueHelper.filterAndSort(events, filters.second, filters.third))) }
                        .catch { e -> if (e is CancellationException) throw e; emit(ReviewQueuePayload(filters, Result.failure(e))) }
                }
        }.collect { (emissionGen, payload) -> coordinator.applyFilteredQueueResult(emissionGen, payload) }
    }

    private fun observeSelectedDetection() = viewModelScope.launch {
        ViewModelGenerationHelper.generationScopedFlow(sessionManager, { coordinator.ensureCurrentGeneration() }) {
            coordinator.selectedTarget.flatMapLatest { sel ->
                if (sessionManager != null && sel.generationId != ViewModelGenerationHelper.currentGenerationId(sessionManager)) return@flatMapLatest emptyFlow()
                val eventId = sel.eventId
                if (eventId == null) return@flatMapLatest flowOf(ReviewSelectionPayload(sel.generationId, null, Result.success(ReviewSelectionSnapshot(null, null, null, emptyList()))))
                var cachedSessionId: String? = null
                var cachedSession: ScanSessionEntity? = null
                combine(repository.getEventByIdFlow(eventId), coordinator.allEvents) { event, allSnap ->
                    event to (if (allSnap.generationId == sel.generationId) allSnap.events ?: emptyList() else emptyList())
                }.map { (event, allEvents) ->
                    val snap = if (event == null) ReviewSelectionSnapshot(eventId, null, null, emptyList()) else {
                        if (cachedSessionId != event.sessionId) { cachedSessionId = event.sessionId; cachedSession = safeGetSessionPinned(event.sessionId, sel.generationId) }
                        ReviewSelectionSnapshot(eventId, event, cachedSession, ReviewQueueHelper.resolveSameFrameDetections(event, allEvents))
                    }
                    ReviewSelectionPayload(sel.generationId, eventId, Result.success(snap))
                }.catch { e -> if (e is CancellationException) throw e; emit(ReviewSelectionPayload(sel.generationId, eventId, Result.failure(e))) }
            }
        }.collect { (emissionGen, payload) -> coordinator.applySelectedDetectionResult(emissionGen, payload) }
    }

    private fun observeAuditHistory() = viewModelScope.launch {
        ViewModelGenerationHelper.generationScopedFlow(sessionManager, { coordinator.ensureCurrentGeneration() }) {
            coordinator.selectedTarget.flatMapLatest { sel ->
                if (sessionManager != null && sel.generationId != ViewModelGenerationHelper.currentGenerationId(sessionManager)) return@flatMapLatest emptyFlow()
                val eventId = sel.eventId
                if (eventId == null) flowOf(ReviewAuditPayload(sel.generationId, null, Result.success(emptyList())))
                else repository.getReviewActionsForEvent(eventId)
                    .map { ReviewAuditPayload(sel.generationId, eventId, Result.success(it)) }
                    .catch { e -> if (e is CancellationException) throw e; emit(ReviewAuditPayload(sel.generationId, eventId, Result.failure(e))) }
            }
        }.collect { (emissionGen, payload) -> coordinator.applyAuditHistoryResult(emissionGen, payload) }
    }

    fun setStatusFilter(filter: ReviewFilter) { _statusFilter.value = filter }
    fun setClassFilter(defectClass: RoadDefectClass?) { _classFilter.value = defectClass }
    fun setSeverityFilter(severity: DefectSeverity?) { _severityFilter.value = severity }
    fun clearFilters() { _statusFilter.value = ReviewFilter.PENDING; _classFilter.value = null; _severityFilter.value = null }
    fun retryQueueLoad() = coordinator.retryQueueLoad(_reloadTrigger)
    fun selectEvent(eventId: Long) = coordinator.selectEvent(eventId)
    fun openDefectForReview(eventId: Long) = coordinator.openDefectForReview(eventId)
    fun clearSelection() = coordinator.clearSelection()
    fun clearMessages() = coordinator.clearMessages()

    fun confirmDetection(eventId: Long? = coordinator.activeSelectedEventId(), reviewerLabel: String? = null) =
        coordinator.launchSave(viewModelScope, eventId, "Detection confirmed.", false) { id, _ -> repository.updateReview(id, ReviewStatus.CONFIRMED.name, reviewerLabel = reviewerLabel) }
    fun dismissDetection(eventId: Long? = coordinator.activeSelectedEventId(), reviewerLabel: String? = null) =
        coordinator.launchSave(viewModelScope, eventId, "Detection dismissed.", false) { id, _ -> repository.updateReview(id, ReviewStatus.DISMISSED.name, reviewerLabel = reviewerLabel) }
    fun reopenDetection(eventId: Long? = coordinator.activeSelectedEventId(), reviewerLabel: String? = null) =
        coordinator.launchSave(viewModelScope, eventId, "Detection reopened for review.", false) { id, _ -> repository.updateReview(id, ReviewStatus.PENDING.name, reviewerLabel = reviewerLabel) }
    fun relabelDetection(defectClass: RoadDefectClass, eventId: Long? = coordinator.activeSelectedEventId(), reviewerLabel: String? = null) =
        coordinator.launchSave(viewModelScope, eventId, "Classification updated to ${defectClass.code}.", true) { id, status -> repository.updateReview(id, status!!, reviewerClass = defectClass.label, finalClassId = defectClass.classId, reviewerLabel = reviewerLabel) }
    fun assignSeverity(severity: DefectSeverity, eventId: Long? = coordinator.activeSelectedEventId(), reviewerLabel: String? = null) =
        coordinator.launchSave(viewModelScope, eventId, "Severity set to ${severity.label}.", false) { id, _ -> repository.updateSeverity(id, severity.name, reviewerLabel = reviewerLabel) }
    fun clearSeverity(eventId: Long? = coordinator.activeSelectedEventId(), reviewerLabel: String? = null) =
        coordinator.launchSave(viewModelScope, eventId, "Severity cleared.", true) { id, status -> repository.updateReview(id, status!!, clearSeverity = true, reviewerLabel = reviewerLabel) }
    fun updateNotes(notes: String, eventId: Long? = coordinator.activeSelectedEventId(), reviewerLabel: String? = null) =
        coordinator.launchSave(viewModelScope, eventId, if (notes.isBlank()) "Notes cleared." else "Notes saved.", true) { id, status -> repository.updateReview(id, status!!, notes = notes, reviewerLabel = reviewerLabel) }
    fun clearNotes(eventId: Long? = coordinator.activeSelectedEventId(), reviewerLabel: String? = null) =
        coordinator.launchSave(viewModelScope, eventId, "Notes cleared.", true) { id, status -> repository.updateReview(id, status!!, notes = "", reviewerLabel = reviewerLabel) }

    private suspend fun safeGetSessionPinned(sessionId: String, expectedGenId: Long): ScanSessionEntity? {
        val acq = ViewModelGenerationHelper.tryAcquireLease(sessionManager)
        if (acq !is GenerationLeaseAcquisition.Acquired) return null
        if (acq.generationId != expectedGenId) { acq.lease?.close(); return null }
        return try {
            ViewModelGenerationHelper.holdRootLease(acq.lease) {
                ViewModelGenerationHelper.withActiveLeaseContext(acq.lease) { repository.getSessionById(sessionId) }
            }
        } catch (ce: CancellationException) { throw ce } catch (_: Exception) { null }
    }
}
