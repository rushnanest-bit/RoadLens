package com.roadlens.app.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import com.roadlens.app.data.repository.RoadInspectionRepository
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
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * ViewModel managing the defect review queue, filters, selection context,
 * same-frame siblings, audit history, and repository-backed review actions.
 * Maintained strictly under 200 lines per project engineering rules.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ReviewViewModel(private val repository: RoadInspectionRepository) : ViewModel() {

    private val _uiState = MutableStateFlow(ReviewUiState())
    val uiState: StateFlow<ReviewUiState> = _uiState.asStateFlow()

    private val _allEvents = MutableStateFlow<List<DetectionEventEntity>?>(null)
    private val _statusFilter = MutableStateFlow(ReviewFilter.PENDING)
    private val _classFilter = MutableStateFlow<RoadDefectClass?>(null)
    private val _severityFilter = MutableStateFlow<DefectSeverity?>(null)
    private val _selectedEventId = MutableStateFlow<Long?>(null)
    private val _reloadTrigger = MutableStateFlow(0)
    private val savingEventIds = mutableSetOf<Long>()
    private var pendingReviewNavigationEventId: Long? = null

    init {
        observeAllEventsAndCounts()
        observeFilteredQueue()
        observeSelectedDetection()
        observeAuditHistory()
    }

    private fun observeAllEventsAndCounts() = viewModelScope.launch {
        _reloadTrigger.flatMapLatest {
            repository.getAllEvents().catch { e ->
                if (e is CancellationException) throw e
                _uiState.update { it.copy(isQueueLoading = false, errorMessage = e.message ?: "Failed to load detections.") }
            }
        }.collect { events ->
            _allEvents.value = events
            _uiState.update {
                it.copy(
                    pendingCount = events.count { ev -> ev.reviewStatus == ReviewStatus.PENDING.name },
                    confirmedCount = events.count { ev -> ev.reviewStatus == ReviewStatus.CONFIRMED.name },
                    dismissedCount = events.count { ev -> ev.reviewStatus == ReviewStatus.DISMISSED.name }
                )
            }
        }
    }

    private fun observeFilteredQueue() = viewModelScope.launch {
        combine(_statusFilter, _classFilter, _severityFilter, _reloadTrigger) { s, c, sev, _ -> Triple(s, c, sev) }
            .flatMapLatest { filters ->
                val source = filters.first.toReviewStatusOrNull()?.let { repository.getEventsByReviewStatus(it) }
                    ?: repository.getAllEvents()
                source.catch { e ->
                    if (e is CancellationException) throw e
                    _uiState.update { it.copy(isQueueLoading = false, errorMessage = e.message ?: "Failed to load review queue.") }
                    emit(emptyList())
                }.map { events -> filters to ReviewQueueHelper.filterAndSort(events, filters.second, filters.third) }
            }.collect { (filters, filtered) ->
                _uiState.update {
                    it.copy(statusFilter = filters.first, classFilter = filters.second, severityFilter = filters.third, queue = filtered, isQueueLoading = false)
                }
            }
    }

    private data class SelectionSnapshot(
        val requestedId: Long?,
        val event: DetectionEventEntity?,
        val session: ScanSessionEntity?,
        val sameFrame: List<DetectionEventEntity>
    )

    private fun observeSelectedDetection() = viewModelScope.launch {
        _selectedEventId.flatMapLatest { eventId ->
            if (eventId == null) return@flatMapLatest flowOf(SelectionSnapshot(null, null, null, emptyList()))
            var cachedSessionId: String? = null
            var cachedSession: ScanSessionEntity? = null
            combine(repository.getEventByIdFlow(eventId), _allEvents) { event, all -> event to (all ?: emptyList()) }
                .map { (event, allEvents) ->
                    if (event == null) SelectionSnapshot(eventId, null, null, emptyList()) else {
                        if (cachedSessionId != event.sessionId) { cachedSessionId = event.sessionId; cachedSession = safeGetSession(event.sessionId) }
                        SelectionSnapshot(eventId, event, cachedSession, ReviewQueueHelper.resolveSameFrameDetections(event, allEvents))
                    }
                }.catch { e ->
                    if (e is CancellationException) throw e
                    if (eventId == _selectedEventId.value) {
                        if (pendingReviewNavigationEventId == eventId) pendingReviewNavigationEventId = null
                        _selectedEventId.value = null
                        _uiState.update { it.copy(selectedEvent = null, selectedSession = null, sameFrameDetections = emptyList(), auditHistory = emptyList(), isDetailLoading = false, isAuditLoading = false, errorMessage = e.message ?: "Failed to load detection.") }
                    }
                }
        }.collect { (requestedId, event, session, sameFrame) ->
            if (requestedId != _selectedEventId.value) return@collect
            val targetId = pendingReviewNavigationEventId
            val isNavCheck = (targetId != null) && (requestedId == targetId || event?.eventId == targetId)
            if (isNavCheck) pendingReviewNavigationEventId = null
            if (requestedId != null && event == null) _selectedEventId.value = null
            val navMsg = if (isNavCheck) ReviewQueueHelper.resolveNavigationNotice(event) else null
            _uiState.update {
                it.copy(
                    selectedEvent = event, selectedSession = session, sameFrameDetections = sameFrame,
                    isDetailLoading = false, isAuditLoading = event != null && it.isAuditLoading,
                    feedbackMessage = navMsg ?: it.feedbackMessage
                )
            }
        }
    }

    private fun observeAuditHistory() = viewModelScope.launch {
        _selectedEventId.flatMapLatest { eventId ->
            if (eventId == null) flowOf(null to emptyList())
            else repository.getReviewActionsForEvent(eventId).map { eventId to it }.catch { e ->
                if (e is CancellationException) throw e
                if (eventId == _selectedEventId.value) _uiState.update { it.copy(isAuditLoading = false, errorMessage = e.message ?: "Failed to load audit history.") }
                emit(eventId to emptyList())
            }
        }.collect { (requestedId, actions) ->
            if (requestedId == _selectedEventId.value) _uiState.update { it.copy(auditHistory = actions, isAuditLoading = false) }
        }
    }

    fun setStatusFilter(filter: ReviewFilter) { _statusFilter.value = filter }
    fun setClassFilter(defectClass: RoadDefectClass?) { _classFilter.value = defectClass }
    fun setSeverityFilter(severity: DefectSeverity?) { _severityFilter.value = severity }
    fun clearFilters() { _statusFilter.value = ReviewFilter.PENDING; _classFilter.value = null; _severityFilter.value = null }
    fun retryQueueLoad() { _uiState.update { it.copy(isQueueLoading = true, errorMessage = null) }; _reloadTrigger.value += 1 }
    fun selectEvent(eventId: Long) { pendingReviewNavigationEventId = null; selectEventInternal(eventId) }

    fun openDefectForReview(eventId: Long) {
        val current = _uiState.value.selectedEvent
        if (_selectedEventId.value == eventId && current?.eventId == eventId) {
            pendingReviewNavigationEventId = null
            _uiState.update { it.copy(errorMessage = null, feedbackMessage = ReviewQueueHelper.resolveNavigationNotice(current)) }
        } else {
            pendingReviewNavigationEventId = eventId; selectEventInternal(eventId)
        }
    }

    private fun selectEventInternal(eventId: Long) {
        if (_selectedEventId.value == eventId && _uiState.value.selectedEvent?.eventId == eventId) return
        _uiState.update { it.copy(selectedEvent = null, selectedSession = null, sameFrameDetections = emptyList(), auditHistory = emptyList(), isDetailLoading = true, isAuditLoading = true, errorMessage = null, feedbackMessage = null) }
        _selectedEventId.value = eventId
    }

    fun clearSelection() {
        pendingReviewNavigationEventId = null; _selectedEventId.value = null
        _uiState.update { it.copy(selectedEvent = null, selectedSession = null, sameFrameDetections = emptyList(), auditHistory = emptyList(), isDetailLoading = false, isAuditLoading = false, errorMessage = null, feedbackMessage = null) }
    }
    fun clearMessages() = _uiState.update { it.copy(errorMessage = null, feedbackMessage = null) }

    fun confirmDetection(eventId: Long? = _uiState.value.selectedEvent?.eventId, reviewerLabel: String? = null) =
        launchSave(eventId, "Detection confirmed.") { repository.updateReview(it, ReviewStatus.CONFIRMED.name, reviewerLabel = reviewerLabel) }
    fun dismissDetection(eventId: Long? = _uiState.value.selectedEvent?.eventId, reviewerLabel: String? = null) =
        launchSave(eventId, "Detection dismissed.") { repository.updateReview(it, ReviewStatus.DISMISSED.name, reviewerLabel = reviewerLabel) }
    fun reopenDetection(eventId: Long? = _uiState.value.selectedEvent?.eventId, reviewerLabel: String? = null) =
        launchSave(eventId, "Detection reopened for review.") { repository.updateReview(it, ReviewStatus.PENDING.name, reviewerLabel = reviewerLabel) }
    fun relabelDetection(defectClass: RoadDefectClass, eventId: Long? = _uiState.value.selectedEvent?.eventId, reviewerLabel: String? = null) =
        launchSave(eventId, "Classification updated to ${defectClass.code}.") { repository.updateReview(it, resolveTargetStatus(it), reviewerClass = defectClass.label, finalClassId = defectClass.classId, reviewerLabel = reviewerLabel) }
    fun assignSeverity(severity: DefectSeverity, eventId: Long? = _uiState.value.selectedEvent?.eventId, reviewerLabel: String? = null) =
        launchSave(eventId, "Severity set to ${severity.label}.") { repository.updateSeverity(it, severity.name, reviewerLabel = reviewerLabel) }
    fun clearSeverity(eventId: Long? = _uiState.value.selectedEvent?.eventId, reviewerLabel: String? = null) =
        launchSave(eventId, "Severity cleared.") { repository.updateReview(it, resolveTargetStatus(it), clearSeverity = true, reviewerLabel = reviewerLabel) }
    fun updateNotes(notes: String, eventId: Long? = _uiState.value.selectedEvent?.eventId, reviewerLabel: String? = null) =
        launchSave(eventId, if (notes.isBlank()) "Notes cleared." else "Notes saved.") { repository.updateReview(it, resolveTargetStatus(it), notes = notes, reviewerLabel = reviewerLabel) }
    fun clearNotes(eventId: Long? = _uiState.value.selectedEvent?.eventId, reviewerLabel: String? = null) =
        launchSave(eventId, "Notes cleared.") { repository.updateReview(it, resolveTargetStatus(it), notes = "", reviewerLabel = reviewerLabel) }

    private suspend fun safeGetSession(sessionId: String): ScanSessionEntity? = try { repository.getSessionById(sessionId) } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
    private fun resolveTargetStatus(eventId: Long): String = _uiState.value.selectedEvent?.takeIf { it.eventId == eventId }?.reviewStatus ?: _allEvents.value?.firstOrNull { it.eventId == eventId }?.reviewStatus ?: throw IllegalStateException("Detection not found.")

    private fun launchSave(eventId: Long?, successMessage: String, block: suspend (Long) -> Unit) {
        if (eventId == null) { _uiState.update { it.copy(errorMessage = "No detection selected.") }; return }
        if (!savingEventIds.add(eventId)) return
        _uiState.update { it.copy(isSaving = true, errorMessage = null, feedbackMessage = null) }
        viewModelScope.launch {
            try { block(eventId); _uiState.update { it.copy(feedbackMessage = successMessage) } }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { _uiState.update { it.copy(errorMessage = e.message ?: "Failed to save review update.") } }
            finally { savingEventIds.remove(eventId); _uiState.update { it.copy(isSaving = savingEventIds.isNotEmpty()) } }
        }
    }
}
