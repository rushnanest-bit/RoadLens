package com.roadlens.app.domain.util

import com.roadlens.app.data.local.entity.DetectionEventEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [HazardTriageEvaluator] deterministic triage escalation rules and explanations.
 * Strictly under 150 lines per project engineering rules.
 */
class HazardTriageEvaluatorTest {

    private fun event(
        id: Long = 1L,
        sessionId: String = "s1",
        classId: Int = 0,
        className: String = "Longitudinal Crack (D00)",
        confidence: Float = 0.72f,
        reviewStatus: String = "PENDING",
        severity: String? = null,
        finalClassId: Int? = null,
        reviewerClass: String? = null
    ) = DetectionEventEntity(
        eventId = id, sessionId = sessionId, capturedAt = 1000L + id,
        classId = classId, className = className, confidence = confidence,
        left = 0f, top = 0f, right = 10f, bottom = 10f,
        latitude = 12.9716, longitude = 77.5946, locationSource = "GPS",
        reviewStatus = reviewStatus, severity = severity,
        finalClassId = finalClassId, reviewerClass = reviewerClass
    )

    @Test
    fun singlePendingLightCrack_isLowTriage() {
        val result = HazardTriageEvaluator.evaluate("Longitudinal Crack (D00)", listOf(event(classId = 0)))
        assertEquals(HazardTriageEvaluator.TRIAGE_LOW, result.level)
        assertTrue(result.reason.contains("LOW"))
    }

    @Test
    fun singlePendingPothole_orRepeatSameSessionCrack_isMediumTriage() {
        val singlePothole = HazardTriageEvaluator.evaluate(
            "Pothole (D40)",
            listOf(event(id = 1, classId = 3, className = "Pothole (D40)"))
        )
        assertEquals(HazardTriageEvaluator.TRIAGE_MEDIUM, singlePothole.level)

        val repeatCrackSameSession = HazardTriageEvaluator.evaluate(
            "Longitudinal Crack (D00)",
            listOf(event(id = 1, sessionId = "s1", classId = 0), event(id = 2, sessionId = "s1", classId = 0))
        )
        assertEquals(HazardTriageEvaluator.TRIAGE_MEDIUM, repeatCrackSameSession.level)
        assertTrue(repeatCrackSameSession.reason.contains("2 total detections"))
    }

    @Test
    fun repeatSessionPotholeOrAlligatorCrack_escalatesToHighWithExplainableReason() {
        val repeatPothole = HazardTriageEvaluator.evaluate(
            "Pothole (D40)",
            listOf(
                event(id = 1, sessionId = "s1", classId = 3, className = "Pothole (D40)"),
                event(id = 2, sessionId = "s2", classId = 3, className = "Pothole (D40)")
            )
        )
        assertEquals(HazardTriageEvaluator.TRIAGE_HIGH, repeatPothole.level)
        assertTrue(repeatPothole.reason.contains("2 distinct sessions"))

        val repeatAlligator = HazardTriageEvaluator.evaluate(
            "Alligator Crack (D20)",
            listOf(
                event(id = 1, sessionId = "s1", classId = 2, className = "Alligator Crack (D20)"),
                event(id = 2, sessionId = "s2", classId = 2, className = "Alligator Crack (D20)")
            )
        )
        assertEquals(HazardTriageEvaluator.TRIAGE_HIGH, repeatAlligator.level)
    }

    @Test
    fun threeDistinctSessionsOrReviewerHighSeverity_escalatesToHigh() {
        val threePasses = HazardTriageEvaluator.evaluate(
            "Transverse Crack (D10)",
            listOf(
                event(id = 1, sessionId = "s1", classId = 1),
                event(id = 2, sessionId = "s2", classId = 1),
                event(id = 3, sessionId = "s3", classId = 1)
            )
        )
        assertEquals(HazardTriageEvaluator.TRIAGE_HIGH, threePasses.level)

        val highSeverity = HazardTriageEvaluator.evaluate(
            "Transverse Crack (D10)",
            listOf(event(id = 1, classId = 1, severity = "HIGH"))
        )
        assertEquals(HazardTriageEvaluator.TRIAGE_HIGH, highSeverity.level)
        assertTrue(highSeverity.reason.contains("severity HIGH"))
    }

    @Test
    fun canonicalDamageClass_usesEffectiveRelabelledClass() {
        val ev = event(classId = 0, className = "Longitudinal Crack (D00)", finalClassId = 3, reviewerClass = "Pothole (D40)")
        assertEquals("Pothole (D40)", HazardTriageEvaluator.canonicalDamageClass(ev))
    }
}
