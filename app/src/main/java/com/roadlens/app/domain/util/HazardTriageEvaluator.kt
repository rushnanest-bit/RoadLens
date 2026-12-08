package com.roadlens.app.domain.util

import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.domain.model.DefectSeverity
import com.roadlens.app.domain.model.RoadDefectClass

/**
 * Explainable triage decision for a spatial [com.roadlens.app.data.local.entity.HazardClusterEntity].
 */
data class TriageAssessment(
    val level: String, // LOW, MEDIUM, HIGH
    val reason: String
)

/**
 * Pure, deterministic triage priority rules for clustered road defects.
 * Strictly under 100 lines per project engineering rules.
 */
object HazardTriageEvaluator {

    const val TRIAGE_LOW = "LOW"
    const val TRIAGE_MEDIUM = "MEDIUM"
    const val TRIAGE_HIGH = "HIGH"

    fun canonicalDamageClass(event: DetectionEventEntity): String {
        val known = RoadDefectClass.fromClassId(event.effectiveClassId)
        return known?.label ?: event.effectiveClassName
    }

    fun evaluate(
        damageClass: String,
        activeEvents: List<DetectionEventEntity>
    ): TriageAssessment {
        if (activeEvents.isEmpty()) {
            return TriageAssessment(TRIAGE_LOW, "No active observations in cluster.")
        }

        val eventCount = activeEvents.size
        val distinctSessions = activeEvents.map { it.sessionId }.distinct().size
        val effectiveIds = activeEvents.map { it.effectiveClassId }.toSet()
        val isSevereClass = effectiveIds.any { it == RoadDefectClass.POTHOLE.classId || it == RoadDefectClass.ALLIGATOR_CRACK.classId }
        val isPothole = effectiveIds.contains(RoadDefectClass.POTHOLE.classId)
        val hasCriticalOrHighSeverity = activeEvents.any {
            it.severity == DefectSeverity.CRITICAL.name || it.severity == DefectSeverity.HIGH.name
        }
        val hasMediumSeverity = activeEvents.any { it.severity == DefectSeverity.MEDIUM.name }
        val hasConfirmed = activeEvents.any { it.reviewStatus == "CONFIRMED" }
        val maxConfidence = activeEvents.maxOfOrNull { it.confidence } ?: 0f

        val reasons = mutableListOf<String>()
        if (hasCriticalOrHighSeverity) {
            val highest = if (activeEvents.any { it.severity == DefectSeverity.CRITICAL.name }) "CRITICAL" else "HIGH"
            reasons += "reviewer severity $highest"
        }
        if (distinctSessions >= 2) {
            reasons += "observed across $distinctSessions distinct sessions"
        }
        if (eventCount >= 2) {
            reasons += "$eventCount total detections"
        }
        if (hasConfirmed) {
            reasons += "human-confirmed"
        }

        val level = when {
            hasCriticalOrHighSeverity -> TRIAGE_HIGH
            isSevereClass && distinctSessions >= 2 -> TRIAGE_HIGH
            distinctSessions >= 3 -> TRIAGE_HIGH
            isPothole && hasConfirmed && (eventCount >= 2 || maxConfidence >= 0.75f) -> TRIAGE_HIGH
            distinctSessions >= 2 || eventCount >= 2 || isSevereClass || hasMediumSeverity || hasConfirmed -> TRIAGE_MEDIUM
            else -> TRIAGE_LOW
        }

        val detail = if (reasons.isEmpty()) {
            "single observation (${(maxConfidence * 100).toInt()}% confidence)"
        } else {
            reasons.joinToString(", ")
        }
        return TriageAssessment(
            level = level,
            reason = "$level: $damageClass — $detail"
        )
    }
}
