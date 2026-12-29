package com.roadlens.app.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ReviewActionEntity
import com.roadlens.app.data.mode.DemoSessionManager
import com.roadlens.app.data.repository.RoadInspectionDataSource
import com.roadlens.app.domain.model.MapDefectFilter
import com.roadlens.app.domain.model.MapStatusFilter
import com.roadlens.app.domain.model.ReviewStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * ViewModel managing hazard map markers, category filtering, and pin inspections.
 * Strictly <= 200 lines per project engineering rules.
 */
class MapViewModel(
    private val repository: RoadInspectionDataSource,
    private val sessionManager: DemoSessionManager? = null
) : ViewModel() {

    private val stateLock = Any()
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

    private var trackedGenerationId: Long = ViewModelGenerationHelper.currentGenerationId(sessionManager)
    private var selectedGenerationId: Long? = null
    private var selectedHazardSnapshot: DetectionEventEntity? = null
    private var latestEvents: List<DetectionEventEntity> = emptyList()
    private var latestEventsGenerationId: Long = trackedGenerationId
    private var latestReviewActions: List<ReviewActionEntity> = emptyList()
    private var latestActionsGenerationId: Long = trackedGenerationId
    private val pendingOptimisticStatuses = mutableMapOf<OptimisticStatusKey, String>()

    init {
        sessionManager?.let { mgr ->
            viewModelScope.launch { mgr.modeContext.collect { ctx -> ensureGeneration(ctx.generationId) } }
        }
        viewModelScope.launch {
            ViewModelGenerationHelper.generationScopedFlow(sessionManager, ::ensureGeneration) { repository.getAllEvents() }
                .collect { (emissionGen, allEvents) ->
                    val activeGen = ensureCurrentGeneration()
                    val projection = synchronized(stateLock) {
                        if (emissionGen != activeGen || trackedGenerationId != activeGen) return@synchronized null
                        latestEvents = allEvents; latestEventsGenerationId = emissionGen
                        val current = selectedHazardSnapshot
                        if (selectedGenerationId != emissionGen || current == null) {
                            selectedGenerationId = null; selectedHazardSnapshot = null; SelectionProjection.EMPTY
                        } else {
                            val actions = if (latestActionsGenerationId == emissionGen) latestReviewActions else emptyList()
                            ViewModelGenerationHelper.resolveSelection(
                                current, allEvents, actions, pendingOptimisticStatuses[OptimisticStatusKey(emissionGen, current.eventId)]
                            ).also { selectedHazardSnapshot = it.hazard }
                        }
                    }
                    projection?.let(::publishSelection)
                }
        }
        viewModelScope.launch {
            ViewModelGenerationHelper.generationScopedFlow(sessionManager, ::ensureGeneration) { repository.getAllReviewActions() }
                .collect { (emissionGen, actions) ->
                    val activeGen = ensureCurrentGeneration()
                    val filteredActions = synchronized(stateLock) {
                        if (emissionGen != activeGen || trackedGenerationId != activeGen) return@synchronized null
                        latestReviewActions = actions; latestActionsGenerationId = emissionGen
                        if (selectedGenerationId == emissionGen) ViewModelGenerationHelper.filterActionsFor(selectedHazardSnapshot, actions) else emptyList()
                    }
                    filteredActions?.let { _selectedReviewActions.value = it }
                }
        }
    }

    private val modeEvents: Flow<ModeEventsSnapshot> =
        ViewModelGenerationHelper.modeEventsFlow(sessionManager, ::ensureGeneration) { repository.getAllEvents() }

    val hazards: StateFlow<List<DetectionEventEntity>> = combine(modeEvents, _defectFilter, _statusFilter) { snapshot, currentDefect, currentStatus ->
        ViewModelGenerationHelper.filterMapHazards(snapshot.events, currentDefect, currentStatus, snapshot.isDemo)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    fun setDefectFilter(newFilter: MapDefectFilter) { _defectFilter.value = newFilter }
    fun setFilter(newFilter: MapDefectFilter) { _defectFilter.value = newFilter }
    fun setStatusFilter(newFilter: MapStatusFilter) { _statusFilter.value = newFilter }

    fun selectHazard(hazard: DetectionEventEntity?) {
        val activeGen = ensureCurrentGeneration()
        val projection = synchronized(stateLock) {
            if (hazard == null) {
                selectedGenerationId = null; selectedHazardSnapshot = null; SelectionProjection.EMPTY
            } else {
                selectedGenerationId = activeGen
                val events = if (latestEventsGenerationId == activeGen) latestEvents else emptyList()
                val actions = if (latestActionsGenerationId == activeGen) latestReviewActions else emptyList()
                ViewModelGenerationHelper.resolveSelection(
                    hazard, events, actions, pendingOptimisticStatuses[OptimisticStatusKey(activeGen, hazard.eventId)]
                ).also { selectedHazardSnapshot = it.hazard }
            }
        }
        publishSelection(projection)
    }

    fun updateReview(eventId: Long, status: String) {
        val normalizedStatus = ReviewStatus.fromDbValue(status)?.name ?: return
        val expectedGen = ensureCurrentGeneration()
        val acq = ViewModelGenerationHelper.tryAcquireLease(sessionManager)
        if (acq !is GenerationLeaseAcquisition.Acquired) return
        val (capturedGen, lease) = acq
        if (capturedGen != expectedGen) { lease?.close(); ensureGeneration(capturedGen); return }
        val key = OptimisticStatusKey(capturedGen, eventId)
        val optimisticPrep = synchronized(stateLock) {
            if (trackedGenerationId != capturedGen) return@synchronized null
            val prev = selectedHazardSnapshot?.takeIf { selectedGenerationId == capturedGen && it.eventId == eventId }
            pendingOptimisticStatuses[key] = normalizedStatus
            val updatedSel = prev?.copy(reviewStatus = normalizedStatus)
            if (updatedSel != null) selectedHazardSnapshot = updatedSel
            prev to updatedSel
        }
        if (optimisticPrep == null) { lease?.close(); ensureCurrentGeneration(); return }
        val (previousSelected, optimisticSelected) = optimisticPrep
        if (optimisticSelected != null) _selectedHazard.value = optimisticSelected
        val started = AtomicBoolean(false)
        val job = viewModelScope.launch {
            if (!started.compareAndSet(false, true)) return@launch
            ViewModelGenerationHelper.holdRootLease(lease) {
                var succeeded = false
                try {
                    ViewModelGenerationHelper.withActiveLeaseContext(lease) { repository.updateReview(eventId, normalizedStatus) }
                    succeeded = true
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {
                    succeeded = false
                } finally {
                    synchronized(stateLock) { pendingOptimisticStatuses.remove(key) }
                    if (!succeeded) reconcileAfterReview(capturedGen, eventId, false, normalizedStatus, previousSelected)
                }
                reconcileAfterReview(capturedGen, eventId, true, normalizedStatus, previousSelected)
            }
        }
        ViewModelGenerationHelper.attachLeaseCleanup(job, lease) {
            if (started.compareAndSet(false, true)) {
                synchronized(stateLock) { pendingOptimisticStatuses.remove(key) }
                reconcileAfterReview(capturedGen, eventId, false, normalizedStatus, previousSelected)
            }
        }
    }

    private fun reconcileAfterReview(
        capturedGen: Long, eventId: Long, succeeded: Boolean, normalizedStatus: String, previousSelected: DetectionEventEntity?
    ) {
        if (ensureCurrentGeneration() != capturedGen) return
        val committed = synchronized(stateLock) {
            if (trackedGenerationId != capturedGen || selectedGenerationId != capturedGen || selectedHazardSnapshot?.eventId != eventId) return@synchronized null
            val latest = if (latestEventsGenerationId == capturedGen) latestEvents.firstOrNull { it.eventId == eventId } else null
            val next = if (succeeded) latest ?: selectedHazardSnapshot?.copy(reviewStatus = normalizedStatus) else latest ?: previousSelected ?: selectedHazardSnapshot
            selectedHazardSnapshot = next; next
        }
        if (committed != null) _selectedHazard.value = committed
    }

    private fun ensureCurrentGeneration(): Long = ensureGeneration(ViewModelGenerationHelper.currentGenerationId(sessionManager))

    private fun ensureGeneration(targetGenId: Long): Long {
        val reset = synchronized(stateLock) {
            if (trackedGenerationId != targetGenId) {
                trackedGenerationId = targetGenId; selectedGenerationId = null; selectedHazardSnapshot = null
                latestEvents = emptyList(); latestEventsGenerationId = targetGenId
                latestReviewActions = emptyList(); latestActionsGenerationId = targetGenId
                pendingOptimisticStatuses.clear(); true
            } else false
        }
        if (reset) publishSelection(SelectionProjection.EMPTY)
        return targetGenId
    }

    private fun publishSelection(p: SelectionProjection) {
        _selectedHazard.value = p.hazard; _selectedRelatedEvents.value = p.related; _selectedReviewActions.value = p.actions
    }
}
