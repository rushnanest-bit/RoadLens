package com.roadlens.app.ui.viewmodel

import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.mode.DemoSessionManager
import com.roadlens.app.data.mode.LeasedModeContext
import com.roadlens.app.data.mode.ModeContext
import com.roadlens.app.domain.model.ReviewStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

private data class PreparedReviewSave(
    val key: GenerationEventKey,
    val lease: LeasedModeContext?,
    val capturedContext: ModeContext?,
    val targetStatus: String?
)

/**
 * Synchronized generation-isolation and leased-mutation coordinator for ReviewViewModel (<= 200 lines).
 */
internal class ReviewGenerationCoordinator(
    private val sessionManager: DemoSessionManager?,
    private val uiState: MutableStateFlow<ReviewUiState>
) {
    private val stateLock = Any()
    private var trackedGenerationId: Long = ViewModelGenerationHelper.currentGenerationId(sessionManager)
    private val _allEvents = MutableStateFlow(GenerationEventsSnapshot(trackedGenerationId, null))
    val allEvents: StateFlow<GenerationEventsSnapshot> = _allEvents.asStateFlow()
    private val _selectedTarget = MutableStateFlow(GenerationSelection(trackedGenerationId, null))
    val selectedTarget: StateFlow<GenerationSelection> = _selectedTarget.asStateFlow()
    private var selectedSnapshot: DetectionEventEntity? = null
    private var pendingNavigation: GenerationEventKey? = null
    private val savingKeys = mutableSetOf<GenerationEventKey>()

    fun ensureCurrentGeneration(): Long = synchronized(stateLock) { ensureCurrentGenerationLocked() }
    fun ensureGeneration(targetGenId: Long): Long = synchronized(stateLock) { ensureGenerationLocked(targetGenId) }
    fun activeSelectedEventId(): Long? = synchronized(stateLock) {
        val activeGen = ensureCurrentGenerationLocked()
        selectedSnapshot?.takeIf { _selectedTarget.value == GenerationSelection(activeGen, it.eventId) }?.eventId
    }
    fun selectEvent(eventId: Long) = synchronized(stateLock) {
        val activeGen = ensureCurrentGenerationLocked(); pendingNavigation = null; selectEventLocked(activeGen, eventId)
    }
    fun openDefectForReview(eventId: Long) = synchronized(stateLock) {
        val activeGen = ensureCurrentGenerationLocked(); val current = selectedSnapshot
        if (_selectedTarget.value == GenerationSelection(activeGen, eventId) && current?.eventId == eventId) {
            pendingNavigation = null
            uiState.update { it.copy(errorMessage = null, feedbackMessage = ReviewQueueHelper.resolveNavigationNotice(current)) }
        } else {
            pendingNavigation = GenerationEventKey(activeGen, eventId); selectEventLocked(activeGen, eventId)
        }
    }
    fun clearSelection() = synchronized(stateLock) {
        val activeGen = ensureCurrentGenerationLocked()
        selectedSnapshot = null; pendingNavigation = null; _selectedTarget.value = GenerationSelection(activeGen, null)
        uiState.update { it.copy(selectedEvent = null, selectedSession = null, sameFrameDetections = emptyList(), auditHistory = emptyList(), isDetailLoading = false, isAuditLoading = false, errorMessage = null, feedbackMessage = null) }
    }
    fun clearMessages() = synchronized(stateLock) { ensureCurrentGenerationLocked(); uiState.update { it.copy(errorMessage = null, feedbackMessage = null) } }
    fun retryQueueLoad(reloadTrigger: MutableStateFlow<Int>) = synchronized(stateLock) {
        ensureCurrentGenerationLocked(); uiState.update { it.copy(isQueueLoading = true, errorMessage = null) }; reloadTrigger.value += 1
    }

    fun applyAllEventsResult(emissionGen: Long, result: Result<List<DetectionEventEntity>>) {
        synchronized(stateLock) {
            if (ensureCurrentGenerationLocked() != emissionGen) return
            result.onSuccess { events ->
                _allEvents.value = GenerationEventsSnapshot(emissionGen, events)
                uiState.update {
                    it.copy(
                        pendingCount = events.count { ev -> ev.reviewStatus == ReviewStatus.PENDING.name },
                        confirmedCount = events.count { ev -> ev.reviewStatus == ReviewStatus.CONFIRMED.name },
                        dismissedCount = events.count { ev -> ev.reviewStatus == ReviewStatus.DISMISSED.name }
                    )
                }
            }.onFailure { e -> uiState.update { it.copy(isQueueLoading = false, errorMessage = e.message ?: "Failed to load detections.") } }
        }
    }

    fun applyFilteredQueueResult(emissionGen: Long, payload: ReviewQueuePayload) {
        synchronized(stateLock) {
            if (ensureCurrentGenerationLocked() != emissionGen) return
            val f = payload.filters
            payload.result.onSuccess { filtered ->
                uiState.update { it.copy(statusFilter = f.first, classFilter = f.second, severityFilter = f.third, queue = filtered, isQueueLoading = false) }
            }.onFailure { e ->
                uiState.update { it.copy(statusFilter = f.first, classFilter = f.second, severityFilter = f.third, queue = emptyList(), isQueueLoading = false, errorMessage = e.message ?: "Failed to load review queue.") }
            }
        }
    }

    fun applySelectedDetectionResult(emissionGen: Long, payload: ReviewSelectionPayload) {
        synchronized(stateLock) {
            if (ensureCurrentGenerationLocked() != emissionGen || payload.selGen != emissionGen) return
            if (_selectedTarget.value != GenerationSelection(emissionGen, payload.requestedId)) return
            payload.result.onSuccess { snap ->
                val targetKey = pendingNavigation
                val isNavCheck = targetKey != null && targetKey.generationId == emissionGen && (snap.requestedId == targetKey.eventId || snap.event?.eventId == targetKey.eventId)
                if (isNavCheck) pendingNavigation = null
                if (snap.requestedId != null && snap.event == null) _selectedTarget.value = GenerationSelection(emissionGen, null)
                selectedSnapshot = snap.event
                val navMsg = if (isNavCheck) ReviewQueueHelper.resolveNavigationNotice(snap.event) else null
                uiState.update { it.copy(selectedEvent = snap.event, selectedSession = snap.session, sameFrameDetections = snap.sameFrame, isDetailLoading = false, isAuditLoading = snap.event != null && it.isAuditLoading, feedbackMessage = navMsg ?: it.feedbackMessage) }
            }.onFailure { e ->
                selectedSnapshot = null
                if (payload.requestedId != null && pendingNavigation == GenerationEventKey(emissionGen, payload.requestedId)) pendingNavigation = null
                _selectedTarget.value = GenerationSelection(emissionGen, null)
                uiState.update { it.copy(selectedEvent = null, selectedSession = null, sameFrameDetections = emptyList(), auditHistory = emptyList(), isDetailLoading = false, isAuditLoading = false, errorMessage = e.message ?: "Failed to load detection.") }
            }
        }
    }

    fun applyAuditHistoryResult(emissionGen: Long, payload: ReviewAuditPayload) {
        synchronized(stateLock) {
            if (ensureCurrentGenerationLocked() != emissionGen || payload.selGen != emissionGen) return
            if (_selectedTarget.value != GenerationSelection(emissionGen, payload.requestedId)) return
            payload.result.onSuccess { actions -> uiState.update { it.copy(auditHistory = actions, isAuditLoading = false) } }
                .onFailure { e -> uiState.update { it.copy(auditHistory = emptyList(), isAuditLoading = false, errorMessage = e.message ?: "Failed to load audit history.") } }
        }
    }

    fun launchSave(scope: CoroutineScope, eventId: Long?, successMessage: String, requiresTargetStatus: Boolean, block: suspend (Long, String?) -> Unit) {
        val prep = prepareSave(eventId, requiresTargetStatus) ?: return
        val started = AtomicBoolean(false)
        val job = scope.launch {
            if (!started.compareAndSet(false, true)) return@launch
            ViewModelGenerationHelper.holdRootLease(prep.lease) {
                try {
                    ViewModelGenerationHelper.withActiveLeaseContext(prep.lease) { block(prep.key.eventId, prep.targetStatus) }
                    onSaveOutcome(prep.key.generationId, prep.capturedContext) { it.copy(feedbackMessage = successMessage) }
                } catch (ce: CancellationException) { throw ce }
                catch (e: Exception) { onSaveOutcome(prep.key.generationId, prep.capturedContext) { it.copy(errorMessage = e.message ?: "Failed to save review update.") } }
                finally { onSaveFinished(prep.key) }
            }
        }
        ViewModelGenerationHelper.attachLeaseCleanup(job, prep.lease) { if (started.compareAndSet(false, true)) onSaveFinished(prep.key) }
    }

    private fun prepareSave(eventId: Long?, requiresTargetStatus: Boolean): PreparedReviewSave? {
        val expectedGen = ensureCurrentGeneration()
        val acq = ViewModelGenerationHelper.tryAcquireLease(sessionManager)
        if (acq !is GenerationLeaseAcquisition.Acquired) return null
        val (capturedGen, lease) = acq; val capturedContext = lease?.context
        if (capturedGen != expectedGen) { lease?.close(); ensureGeneration(capturedGen); return null }
        if (eventId == null) { lease?.close(); onSaveOutcome(capturedGen, capturedContext) { it.copy(errorMessage = "No detection selected.") }; return null }
        val prep = synchronized(stateLock) {
            if (ensureCurrentGenerationLocked() != capturedGen || !isContextStillActive(capturedContext)) return@synchronized null
            val targetStatus = if (requiresTargetStatus) resolveTargetStatusLocked(capturedGen, eventId) else null
            if (requiresTargetStatus && targetStatus == null) { uiState.update { it.copy(errorMessage = "Detection not found.") }; return@synchronized null }
            val key = GenerationEventKey(capturedGen, eventId)
            if (!savingKeys.add(key)) return@synchronized null
            uiState.update { it.copy(isSaving = savingKeys.any { k -> k.generationId == capturedGen }, errorMessage = null, feedbackMessage = null) }
            PreparedReviewSave(key, lease, capturedContext, targetStatus)
        }
        if (prep == null) lease?.close()
        return prep
    }

    private fun onSaveOutcome(capturedGen: Long, capturedContext: ModeContext?, transform: (ReviewUiState) -> ReviewUiState) = synchronized(stateLock) {
        if (ensureCurrentGenerationLocked() != capturedGen || !isContextStillActive(capturedContext)) return
        uiState.update(transform)
    }

    private fun onSaveFinished(key: GenerationEventKey) = synchronized(stateLock) {
        savingKeys.remove(key)
        val activeGen = ensureCurrentGenerationLocked()
        if (activeGen == key.generationId) uiState.update { it.copy(isSaving = savingKeys.any { k -> k.generationId == activeGen }) }
    }

    private fun selectEventLocked(activeGen: Long, eventId: Long) {
        if (_selectedTarget.value == GenerationSelection(activeGen, eventId) && selectedSnapshot?.eventId == eventId) return
        selectedSnapshot = null
        uiState.update { it.copy(selectedEvent = null, selectedSession = null, sameFrameDetections = emptyList(), auditHistory = emptyList(), isDetailLoading = true, isAuditLoading = true, errorMessage = null, feedbackMessage = null) }
        _selectedTarget.value = GenerationSelection(activeGen, eventId)
    }

    private fun resolveTargetStatusLocked(genId: Long, eventId: Long): String? =
        selectedSnapshot?.takeIf { _selectedTarget.value == GenerationSelection(genId, eventId) && it.eventId == eventId }?.reviewStatus
            ?: _allEvents.value.takeIf { it.generationId == genId }?.events?.firstOrNull { it.eventId == eventId }?.reviewStatus

    private fun ensureCurrentGenerationLocked(): Long = ensureGenerationLocked(ViewModelGenerationHelper.currentGenerationId(sessionManager))
    private fun ensureGenerationLocked(targetGenId: Long): Long {
        if (targetGenId > trackedGenerationId) {
            trackedGenerationId = targetGenId; selectedSnapshot = null; pendingNavigation = null; savingKeys.clear()
            _allEvents.value = GenerationEventsSnapshot(targetGenId, null); _selectedTarget.value = GenerationSelection(targetGenId, null)
            uiState.update { it.resetForGenerationSwitch() }
        }
        return trackedGenerationId
    }

    private fun isContextStillActive(capturedContext: ModeContext?): Boolean = capturedContext == null || sessionManager?.isContextActive(capturedContext) != false
}
