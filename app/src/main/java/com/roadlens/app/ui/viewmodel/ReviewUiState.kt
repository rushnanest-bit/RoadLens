package com.roadlens.app.ui.viewmodel

import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ReviewActionEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import com.roadlens.app.domain.model.DefectSeverity
import com.roadlens.app.domain.model.ReviewStatus
import com.roadlens.app.domain.model.RoadDefectClass
import com.roadlens.app.domain.util.effectiveClassId

/**
 * Queue status filter options for the dedicated Defect Review workflow.
 */
enum class ReviewFilter(val label: String) {
    PENDING("Pending"),
    CONFIRMED("Confirmed"),
    DISMISSED("Dismissed"),
    ALL("All");

    fun toReviewStatusOrNull(): ReviewStatus? = when (this) {
        PENDING -> ReviewStatus.PENDING
        CONFIRMED -> ReviewStatus.CONFIRMED
        DISMISSED -> ReviewStatus.DISMISSED
        ALL -> null
    }
}

/**
 * Immutable UI state for the RoadLens Defect Review queue and inspection detail view.
 */
data class ReviewUiState(
    val statusFilter: ReviewFilter = ReviewFilter.PENDING,
    val classFilter: RoadDefectClass? = null,
    val severityFilter: DefectSeverity? = null,
    val queue: List<DetectionEventEntity> = emptyList(),
    val pendingCount: Int = 0,
    val confirmedCount: Int = 0,
    val dismissedCount: Int = 0,
    val selectedEvent: DetectionEventEntity? = null,
    val selectedSession: ScanSessionEntity? = null,
    val sameFrameDetections: List<DetectionEventEntity> = emptyList(),
    val auditHistory: List<ReviewActionEntity> = emptyList(),
    val isQueueLoading: Boolean = true,
    val isDetailLoading: Boolean = false,
    val isAuditLoading: Boolean = false,
    val isSaving: Boolean = false,
    val errorMessage: String? = null,
    val feedbackMessage: String? = null
)

/**
 * Pure filtering, newest-first ordering, and same-frame sibling resolution helpers for ReviewViewModel.
 */
internal object ReviewQueueHelper {

    fun filterAndSort(
        events: List<DetectionEventEntity>,
        classFilter: RoadDefectClass?,
        severityFilter: DefectSeverity?
    ): List<DetectionEventEntity> =
        events.filter { ev ->
            val classMatch = classFilter == null || ev.effectiveClassId == classFilter.classId
            val sevMatch = severityFilter == null || DefectSeverity.fromDbValue(ev.severity) == severityFilter
            classMatch && sevMatch
        }.sortedWith(compareByDescending<DetectionEventEntity> { it.capturedAt }.thenByDescending { it.eventId })

    fun resolveSameFrameDetections(
        selected: DetectionEventEntity,
        candidates: List<DetectionEventEntity>
    ): List<DetectionEventEntity> {
        val sharedOriginal = selected.originalEvidencePath?.takeIf { it.isNotBlank() }
        val sharedAnnotated = selected.evidencePath?.takeIf { it.isNotBlank() }
        val siblings = when {
            sharedOriginal != null -> candidates.filter {
                it.eventId != selected.eventId && it.sessionId == selected.sessionId && it.originalEvidencePath == sharedOriginal
            }
            sharedAnnotated != null -> candidates.filter {
                it.eventId != selected.eventId && it.sessionId == selected.sessionId &&
                    it.originalEvidencePath.isNullOrBlank() && it.evidencePath == sharedAnnotated
            }
            else -> emptyList()
        }.distinctBy { it.eventId }
        return listOf(selected) + siblings
    }

    fun resolveNavigationNotice(event: DetectionEventEntity?): String? = when {
        event == null -> "Selected defect is no longer available for review."
        event.reviewStatus != ReviewStatus.PENDING.name -> {
            val statusLabel = ReviewStatus.fromDbValue(event.reviewStatus)?.label ?: event.reviewStatus
            "This defect is already $statusLabel and is no longer pending review."
        }
        else -> null
    }
}
