package com.roadlens.app.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ReviewActionEntity
import com.roadlens.app.data.repository.RoadInspectionRepository
import com.roadlens.app.domain.model.MapDefectFilter
import com.roadlens.app.domain.model.MapStatusFilter
import com.roadlens.app.domain.model.ReviewStatus
import com.roadlens.app.domain.util.effectiveClassId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * ViewModel managing hazard map markers, category filtering, and pin inspections.
 * Maintained well below 200 lines strictly per project engineering rules.
 */
class MapViewModel(
    private val repository: RoadInspectionRepository
) : ViewModel() {

    private val _defectFilter = MutableStateFlow(MapDefectFilter.ALL)
    val defectFilter: StateFlow<MapDefectFilter> = _defectFilter.asStateFlow()
    val filter: StateFlow<MapDefectFilter> = _defectFilter.asStateFlow()

    private val _statusFilter = MutableStateFlow(MapStatusFilter.ALL)
    val statusFilter: StateFlow<MapStatusFilter> = _statusFilter.asStateFlow()

    private val _selectedHazard = MutableStateFlow<DetectionEventEntity?>(null)
    val selectedHazard: StateFlow<DetectionEventEntity?> = _selectedHazard.asStateFlow()

    private val _selectedRelatedEvents = MutableStateFlow<List<DetectionEventEntity>>(emptyList())
    val selectedRelatedEvents: StateFlow<List<DetectionEventEntity>> = _selectedRelatedEvents.asStateFlow()

    private val _selectedReviewActions = MutableStateFlow<List<ReviewActionEntity>>(emptyList())
    val selectedReviewActions: StateFlow<List<ReviewActionEntity>> = _selectedReviewActions.asStateFlow()

    private var latestEvents: List<DetectionEventEntity> = emptyList()
    private var latestReviewActions: List<ReviewActionEntity> = emptyList()
    private val pendingOptimisticStatuses = mutableMapOf<Long, String>()

    init {
        viewModelScope.launch {
            repository.getAllEvents().collect { allEvents ->
                latestEvents = allEvents
                _selectedHazard.update { selected ->
                    selected?.let { current ->
                        val latest = allEvents.firstOrNull { it.eventId == current.eventId } ?: current
                        val optimisticStatus = pendingOptimisticStatuses[current.eventId]
                        if (optimisticStatus != null) latest.copy(reviewStatus = optimisticStatus) else latest
                    }
                }
                _selectedRelatedEvents.value = computeRelatedEvents(_selectedHazard.value, allEvents)
            }
        }
        viewModelScope.launch {
            repository.getAllReviewActions().collect { actions ->
                latestReviewActions = actions
                _selectedReviewActions.value = filterActionsFor(_selectedHazard.value, actions)
            }
        }
    }

    val hazards: StateFlow<List<DetectionEventEntity>> = combine(
        repository.getAllEvents(),
        _defectFilter,
        _statusFilter
    ) { allEvents, currentDefect, currentStatus ->
        val locatedEvents = allEvents.filter {
            it.locationSource == "GPS" && it.latitude != null && it.longitude != null
        }
        locatedEvents.filter { event ->
            val matchesDefect = when (currentDefect) {
                MapDefectFilter.ALL -> true
                MapDefectFilter.POTHOLES -> event.effectiveClassId == 3
                MapDefectFilter.CRACKS_ALL -> event.effectiveClassId in listOf(0, 1, 2)
                MapDefectFilter.ALLIGATOR -> event.effectiveClassId == 2
                MapDefectFilter.LONGITUDINAL -> event.effectiveClassId == 0
                MapDefectFilter.TRANSVERSE -> event.effectiveClassId == 1
            }
            val matchesStatus = when (currentStatus) {
                MapStatusFilter.ALL -> true
                MapStatusFilter.PENDING -> event.reviewStatus == "PENDING"
                MapStatusFilter.CONFIRMED -> event.reviewStatus == "CONFIRMED"
                MapStatusFilter.DISMISSED -> event.reviewStatus == "DISMISSED"
            }
            matchesDefect && matchesStatus
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    fun setDefectFilter(newFilter: MapDefectFilter) {
        _defectFilter.value = newFilter
    }

    fun setFilter(newFilter: MapDefectFilter) {
        _defectFilter.value = newFilter
    }

    fun setStatusFilter(newFilter: MapStatusFilter) {
        _statusFilter.value = newFilter
    }

    fun selectHazard(hazard: DetectionEventEntity?) {
        val resolved = hazard?.let { target ->
            val latest = latestEvents.firstOrNull { it.eventId == target.eventId } ?: target
            val optimisticStatus = pendingOptimisticStatuses[target.eventId]
            if (optimisticStatus != null) latest.copy(reviewStatus = optimisticStatus) else latest
        }
        _selectedHazard.value = resolved
        _selectedRelatedEvents.value = computeRelatedEvents(resolved, latestEvents)
        _selectedReviewActions.value = filterActionsFor(resolved, latestReviewActions)
    }

    private fun filterActionsFor(
        selected: DetectionEventEntity?,
        actions: List<ReviewActionEntity>
    ): List<ReviewActionEntity> =
        if (selected == null) emptyList() else actions.filter { it.eventId == selected.eventId }

    private fun computeRelatedEvents(
        selected: DetectionEventEntity?,
        allEvents: List<DetectionEventEntity>
    ): List<DetectionEventEntity> {
        if (selected == null) return emptyList()
        val orig = selected.originalEvidencePath?.takeIf { it.isNotBlank() }
        val ann = selected.evidencePath?.takeIf { it.isNotBlank() }
        if (orig == null && ann == null) return emptyList()
        return allEvents.filter { other ->
            other.eventId != selected.eventId &&
                other.sessionId == selected.sessionId &&
                ((orig != null && other.originalEvidencePath == orig) ||
                    (ann != null && other.evidencePath == ann))
        }
    }

    fun updateReview(eventId: Long, status: String) {
        val normalizedStatus = ReviewStatus.fromDbValue(status)?.name ?: return
        val previousSelected = _selectedHazard.value?.takeIf { it.eventId == eventId }
        pendingOptimisticStatuses[eventId] = normalizedStatus
        _selectedHazard.update { current ->
            if (current?.eventId == eventId) current.copy(reviewStatus = normalizedStatus) else current
        }
        viewModelScope.launch {
            val succeeded = try {
                repository.updateReview(eventId, normalizedStatus)
                true
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            } finally {
                pendingOptimisticStatuses.remove(eventId)
            }
            val latest = latestEvents.firstOrNull { it.eventId == eventId }
            _selectedHazard.update { current ->
                if (current?.eventId != eventId) {
                    current
                } else if (succeeded) {
                    latest ?: current.copy(reviewStatus = normalizedStatus)
                } else {
                    latest ?: previousSelected ?: current
                }
            }
        }
    }
}
