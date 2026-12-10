package com.roadlens.app.domain.util

import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ReviewActionEntity
import com.roadlens.app.domain.model.DefectSeverity
import com.roadlens.app.domain.model.ReviewStatus

/**
 * Pure presentation summary of persisted human review metadata for EvidenceViewerDialog.
 * Strictly under 100 lines per project engineering rules.
 */
data class EvidenceReviewDetails(
    val status: ReviewStatus?,
    val rawStatus: String,
    val finalClassification: String,
    val isRelabelled: Boolean,
    val severityLabel: String?,
    val reviewerNotes: String?,
    val reviewedAtMs: Long?,
    val reviewerIdentity: String?
)

object EvidenceReviewSummaryHelper {

    fun build(
        event: DetectionEventEntity,
        reviewActions: List<ReviewActionEntity> = emptyList()
    ): EvidenceReviewDetails {
        val status = ReviewStatus.fromDbValue(event.reviewStatus)
        val orderedActions = ReviewAuditFormatter.sortChronological(
            reviewActions.filter { it.eventId == event.eventId }
        )
        val lastReopenIdx = orderedActions.indexOfLast { it.action == "REOPENED" }
        val currentCycleActions = if (lastReopenIdx >= 0) {
            orderedActions.drop(lastReopenIdx + 1)
        } else {
            orderedActions
        }

        val statusAction = when (status) {
            ReviewStatus.CONFIRMED, ReviewStatus.DISMISSED ->
                currentCycleActions.lastOrNull { it.action == status.name }
            else -> null
        }

        val reviewedAtMs = when (status) {
            ReviewStatus.CONFIRMED, ReviewStatus.DISMISSED ->
                event.reviewedAt?.takeIf { it > 0L } ?: statusAction?.actionAt?.takeIf { it > 0L }
            else -> null
        }

        val reviewerIdentity = when (status) {
            ReviewStatus.CONFIRMED, ReviewStatus.DISMISSED ->
                statusAction?.reviewerLabel?.trim()?.takeIf { it.isNotBlank() }
                    ?: currentCycleActions.lastOrNull { !it.reviewerLabel.isNullOrBlank() }?.reviewerLabel?.trim()
            else -> null
        }

        val reviewerNotes = when (status) {
            ReviewStatus.CONFIRMED, ReviewStatus.DISMISSED ->
                event.notes?.trim()?.takeIf { it.isNotBlank() }
            else -> null
        }

        val severityLabel = when (status) {
            ReviewStatus.CONFIRMED, ReviewStatus.PENDING ->
                DefectSeverity.fromDbValue(event.severity)?.label
            else -> null
        }

        return EvidenceReviewDetails(
            status = status,
            rawStatus = event.reviewStatus,
            finalClassification = event.effectiveClassName,
            isRelabelled = event.isRelabelled,
            severityLabel = severityLabel,
            reviewerNotes = reviewerNotes,
            reviewedAtMs = reviewedAtMs,
            reviewerIdentity = reviewerIdentity
        )
    }
}
