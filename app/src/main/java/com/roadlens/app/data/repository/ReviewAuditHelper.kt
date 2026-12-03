package com.roadlens.app.data.repository

import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ReviewActionEntity
import com.roadlens.app.domain.model.ReviewStatus
import com.roadlens.app.domain.model.RoadDefectClass
import com.roadlens.app.domain.util.effectiveClassId
import com.roadlens.app.domain.util.effectiveClassName

/**
 * Computed review field resolution and non-duplicating audit actions for a review update.
 * Strictly under 150 lines per project engineering rules.
 */
internal data class ReviewUpdatePlan(
    val status: String,
    val finalClassId: Int?,
    val reviewerClass: String?,
    val notes: String?,
    val severity: String?,
    val severityChanged: Boolean,
    val hasEventChanges: Boolean,
    val actions: List<ReviewActionEntity>
)

internal object ReviewAuditHelper {

    fun validateClassificationInputs(
        finalClassId: Int?,
        reviewerClass: String?
    ): RoadDefectClass? {
        val classFromId = finalClassId?.let { RoadDefectClass.requireValidClassId(it) }
        val classFromName = reviewerClass?.let { RoadDefectClass.requireValidClassName(it) }
        if (classFromId != null && classFromName != null && classFromId != classFromName) {
            throw IllegalArgumentException(
                "Mismatched finalClassId ($finalClassId) and reviewerClass ($reviewerClass)"
            )
        }
        return classFromId ?: classFromName
    }

    fun createSeverityAction(
        existing: DetectionEventEntity,
        newSeverity: String?,
        reviewerLabel: String?,
        note: String?,
        reviewedAt: Long
    ): ReviewActionEntity {
        val clsId = existing.effectiveClassId
        val clsName = existing.effectiveClassName
        return ReviewActionEntity(
            eventId = existing.eventId,
            action = "SEVERITY_UPDATED",
            previousClassId = clsId,
            previousClassName = clsName,
            newClassId = clsId,
            newClassName = clsName,
            reviewerLabel = reviewerLabel,
            actionAt = reviewedAt,
            note = note,
            previousSeverity = existing.severity,
            newSeverity = newSeverity
        )
    }

    fun planUpdate(
        existing: DetectionEventEntity,
        normalizedStatus: String,
        reviewerClass: String?,
        notes: String?,
        finalClassId: Int?,
        reviewerLabel: String?,
        reviewedAt: Long,
        normalizedSeverity: String?,
        clearSeverity: Boolean = false
    ): ReviewUpdatePlan {
        if (clearSeverity && normalizedSeverity != null) {
            throw IllegalArgumentException("Cannot provide severity while clearSeverity is true")
        }
        val requestedClass = validateClassificationInputs(finalClassId, reviewerClass)
        val prevClassId = existing.effectiveClassId
        val prevClassName = existing.effectiveClassName
        val resolvedFinalClassId = requestedClass?.classId ?: existing.finalClassId
        val resolvedReviewerClass = requestedClass?.label ?: existing.reviewerClass

        val nextClassId = resolvedFinalClassId ?: existing.classId
        val nextClassName = resolvedReviewerClass?.takeIf { it.isNotBlank() } ?: existing.className
        val resolvedNotes = when {
            notes == null -> existing.notes
            notes.isBlank() -> null
            else -> notes
        }
        val resolvedSeverity = if (clearSeverity) null else (normalizedSeverity ?: existing.severity)

        val statusChanged = normalizedStatus != existing.reviewStatus
        val classChanged = nextClassId != prevClassId || nextClassName != prevClassName
        val severityChanged = if (clearSeverity) {
            existing.severity != null
        } else {
            normalizedSeverity != null && normalizedSeverity != existing.severity
        }
        val noteChanged = resolvedNotes != existing.notes
        val actionNote = if (noteChanged) resolvedNotes else null

        val actions = buildList {
            if (classChanged) {
                add(
                    ReviewActionEntity(
                        eventId = existing.eventId, action = "RELABELLED",
                        previousClassId = prevClassId, previousClassName = prevClassName,
                        newClassId = nextClassId, newClassName = nextClassName,
                        reviewerLabel = reviewerLabel, actionAt = reviewedAt, note = actionNote,
                        previousSeverity = existing.severity, newSeverity = existing.severity
                    )
                )
            }
            if (statusChanged) {
                val statusAction = when (normalizedStatus) {
                    ReviewStatus.CONFIRMED.name -> "CONFIRMED"
                    ReviewStatus.DISMISSED.name -> "DISMISSED"
                    ReviewStatus.PENDING.name ->
                        if (existing.reviewStatus == ReviewStatus.CONFIRMED.name ||
                            existing.reviewStatus == ReviewStatus.DISMISSED.name
                        ) "REOPENED" else null
                    else -> null
                }
                if (statusAction != null) {
                    add(
                        ReviewActionEntity(
                            eventId = existing.eventId, action = statusAction,
                            previousClassId = nextClassId, previousClassName = nextClassName,
                            newClassId = nextClassId, newClassName = nextClassName,
                            reviewerLabel = reviewerLabel, actionAt = reviewedAt, note = actionNote,
                            previousSeverity = existing.severity, newSeverity = existing.severity
                        )
                    )
                }
            }
            if (severityChanged) {
                add(
                    ReviewActionEntity(
                        eventId = existing.eventId, action = "SEVERITY_UPDATED",
                        previousClassId = nextClassId, previousClassName = nextClassName,
                        newClassId = nextClassId, newClassName = nextClassName,
                        reviewerLabel = reviewerLabel, actionAt = reviewedAt, note = actionNote,
                        previousSeverity = existing.severity, newSeverity = resolvedSeverity
                    )
                )
            }
            if (noteChanged) {
                add(
                    ReviewActionEntity(
                        eventId = existing.eventId, action = "NOTE_UPDATED",
                        previousClassId = nextClassId, previousClassName = nextClassName,
                        newClassId = nextClassId, newClassName = nextClassName,
                        reviewerLabel = reviewerLabel, actionAt = reviewedAt, note = resolvedNotes,
                        previousSeverity = resolvedSeverity, newSeverity = resolvedSeverity
                    )
                )
            }
        }

        return ReviewUpdatePlan(
            status = normalizedStatus,
            finalClassId = resolvedFinalClassId,
            reviewerClass = resolvedReviewerClass,
            notes = resolvedNotes,
            severity = resolvedSeverity,
            severityChanged = severityChanged,
            hasEventChanges = statusChanged || classChanged || severityChanged || noteChanged,
            actions = actions
        )
    }
}
