package com.roadlens.app.domain.util

import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.domain.model.DefectSeverity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for DetectionClassificationHelper and DefectSeverity.
 * Strictly under 200 lines per project engineering rules.
 */
class DetectionClassificationHelperTest {

    private fun baseEvent(
        classId: Int = 3,
        className: String = "Pothole (D40)",
        finalClassId: Int? = null,
        reviewerClass: String? = null
    ) = DetectionEventEntity(
        eventId = 1L,
        sessionId = "sess-1",
        capturedAt = 1000L,
        classId = classId,
        className = className,
        confidence = 0.91f,
        left = 10f,
        top = 20f,
        right = 110f,
        bottom = 120f,
        finalClassId = finalClassId,
        reviewerClass = reviewerClass
    )

    @Test
    fun withoutReviewerCorrection_usesOriginalYoloFieldsAndIsNotRelabelled() {
        val event = baseEvent()

        assertEquals(3, event.effectiveClassId)
        assertEquals("Pothole (D40)", event.effectiveClassName)
        assertFalse(event.isRelabelled)
        assertNull(event.severity)
        assertEquals(3, event.classId)
        assertEquals("Pothole (D40)", event.className)
    }

    @Test
    fun withMatchingConfirmationLabel_isNotRelabelled() {
        val event = baseEvent(finalClassId = 3, reviewerClass = "Pothole (D40)")

        assertEquals(3, DetectionClassificationHelper.effectiveClassId(event))
        assertEquals("Pothole (D40)", DetectionClassificationHelper.effectiveClassName(event))
        assertFalse(DetectionClassificationHelper.isRelabelled(event))
    }

    @Test
    fun withReviewerCorrection_returnsEffectiveClassAndMarksRelabelled_withoutMutatingYoloFields() {
        val event = baseEvent(finalClassId = 2, reviewerClass = "Alligator Crack (D20)")

        assertEquals(2, event.effectiveClassId)
        assertEquals("Alligator Crack (D20)", event.effectiveClassName)
        assertTrue(event.isRelabelled)
        assertEquals(3, event.classId)
        assertEquals("Pothole (D40)", event.className)
    }

    @Test
    fun withBlankReviewerClass_fallsBackToOriginalClassNameAndIsNotRelabelled() {
        val event = baseEvent(finalClassId = null, reviewerClass = "   ")

        assertEquals(3, event.effectiveClassId)
        assertEquals("Pothole (D40)", event.effectiveClassName)
        assertFalse(event.isRelabelled)
    }

    @Test
    fun defectSeverity_supportsExpectedLevelsAndRejectsInvalidValues() {
        assertEquals(listOf("LOW", "MEDIUM", "HIGH", "CRITICAL"), DefectSeverity.entries.map { it.name })
        assertNull(DefectSeverity.normalizeOrNull(null))
        assertEquals("LOW", DefectSeverity.normalizeOrNull("low"))
        assertEquals("MEDIUM", DefectSeverity.normalizeOrNull(" Medium "))
        assertEquals("HIGH", DefectSeverity.normalizeOrNull("HIGH"))
        assertEquals("CRITICAL", DefectSeverity.normalizeOrNull("critical"))
        assertNull(DefectSeverity.fromDbValue("UNKNOWN"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun defectSeverity_normalizeOrNull_throwsOnUnsupportedValue() {
        DefectSeverity.normalizeOrNull("EXTREME")
    }
}
