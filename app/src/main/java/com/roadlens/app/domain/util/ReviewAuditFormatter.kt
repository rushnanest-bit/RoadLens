package com.roadlens.app.domain.util

import com.roadlens.app.data.local.entity.ReviewActionEntity
import com.roadlens.app.domain.model.DefectSeverity
import com.roadlens.app.domain.model.RoadDefectClass

/**
 * UI-ready formatted audit timeline entry derived from [ReviewActionEntity].
 */
data class FormattedReviewAuditItem(
    val actionId: Long,
    val actionType: String,
    val title: String,
    val description: String,
    val reviewerLabel: String?,
    val actionAt: Long
)

/**
 * Chronological ordering and human-readable formatting for defect review audit actions.
 * Strictly under 120 lines per project engineering rules.
 */
object ReviewAuditFormatter {

    fun sortChronological(actions: List<ReviewActionEntity>): List<ReviewActionEntity> =
        actions.sortedWith(compareBy<ReviewActionEntity> { it.actionAt }.thenBy { it.actionId })

    fun format(action: ReviewActionEntity): FormattedReviewAuditItem {
        val (title, description) = when (action.action) {
            "CONFIRMED" -> "Defect Confirmed" to "Defect confirmed."
            "DISMISSED" -> "Defect Dismissed" to "Defect dismissed."
            "REOPENED" -> "Review Reopened" to "Defect reopened for review."
            "RELABELLED" -> "Classification Updated" to formatClassificationChange(action)
            "SEVERITY_UPDATED" -> "Severity Updated" to formatSeverityChange(action)
            "NOTE_UPDATED" -> formatNoteChange(action)
            else -> "Review Updated" to "Review state updated."
        }
        return FormattedReviewAuditItem(
            actionId = action.actionId,
            actionType = action.action,
            title = title,
            description = description,
            reviewerLabel = action.reviewerLabel?.takeIf { it.isNotBlank() },
            actionAt = action.actionAt
        )
    }

    private fun formatClassificationChange(action: ReviewActionEntity): String {
        val prev = RoadDefectClass.fromClassId(action.previousClassId)?.code
            ?: action.previousClassName?.takeIf { it.isNotBlank() }
        val next = RoadDefectClass.fromClassId(action.newClassId)?.code
            ?: action.newClassName?.takeIf { it.isNotBlank() }
        return when {
            prev != null && next != null -> "Classification changed from $prev to $next."
            next != null -> "Classification set to $next."
            else -> "Classification updated."
        }
    }

    private fun formatSeverityChange(action: ReviewActionEntity): String {
        val prev = DefectSeverity.fromDbValue(action.previousSeverity)?.name
        val next = DefectSeverity.fromDbValue(action.newSeverity)?.name
        return when {
            prev != null && next != null -> "Severity changed from $prev to $next."
            prev == null && next != null -> "Severity assigned: $next."
            prev != null && next == null -> "Severity cleared (was $prev)."
            else -> "Severity cleared."
        }
    }

    private fun formatNoteChange(action: ReviewActionEntity): Pair<String, String> {
        val cleaned = action.note?.takeIf { it.isNotBlank() }
        return if (cleaned == null) {
            "Note Cleared" to "Reviewer notes cleared."
        } else {
            "Note Updated" to "Note saved: \"$cleaned\""
        }
    }
}
