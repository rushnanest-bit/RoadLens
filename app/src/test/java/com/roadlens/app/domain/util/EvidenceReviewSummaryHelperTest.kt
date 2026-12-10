package com.roadlens.app.domain.util

import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ReviewActionEntity
import com.roadlens.app.domain.model.ReviewStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EvidenceReviewSummaryHelperTest {

    private val baseEvent = DetectionEventEntity(
        eventId = 10L,
        sessionId = "s-1",
        capturedAt = 1_700_000_000_000L,
        classId = 0,
        className = "Longitudinal Crack (D00)",
        confidence = 0.88f,
        left = 10f,
        top = 10f,
        right = 90f,
        bottom = 90f,
        reviewStatus = "PENDING"
    )

    @Test
    fun build_pendingDefect_exposesPendingStatusWithoutFabricatedReviewerMetadata() {
        val details = EvidenceReviewSummaryHelper.build(
            event = baseEvent.copy(severity = "MEDIUM"),
            reviewActions = listOf(
                ReviewActionEntity(1L, 10L, "CONFIRMED", reviewerLabel = "Old-Reviewer", actionAt = 1_700_000_001_000L)
            )
        )

        assertEquals(ReviewStatus.PENDING, details.status)
        assertEquals("Longitudinal Crack (D00)", details.finalClassification)
        assertFalse(details.isRelabelled)
        assertEquals("Medium", details.severityLabel)
        assertNull(details.reviewerNotes)
        assertNull(details.reviewedAtMs)
        assertNull(details.reviewerIdentity)
    }

    @Test
    fun build_confirmedDefect_resolvesPersistedClassificationSeverityNotesTimestampAndReviewer() {
        val event = baseEvent.copy(
            reviewStatus = "CONFIRMED",
            finalClassId = 3,
            reviewerClass = "Pothole (D40)",
            severity = "HIGH",
            notes = "  Deep edge pothole verified  ",
            reviewedAt = 1_700_000_020_000L
        )
        val actions = listOf(
            ReviewActionEntity(1L, 10L, "RELABELLED", 0, "Longitudinal Crack (D00)", 3, "Pothole (D40)", reviewerLabel = "Tech-1", actionAt = 1_700_000_010_000L),
            ReviewActionEntity(2L, 10L, "CONFIRMED", 3, "Pothole (D40)", 3, "Pothole (D40)", reviewerLabel = "Inspector-A", actionAt = 1_700_000_020_000L),
            ReviewActionEntity(3L, 999L, "CONFIRMED", reviewerLabel = "Wrong-Event", actionAt = 1_700_000_030_000L)
        )

        val details = EvidenceReviewSummaryHelper.build(event, actions)

        assertEquals(ReviewStatus.CONFIRMED, details.status)
        assertEquals("Pothole (D40)", details.finalClassification)
        assertTrue(details.isRelabelled)
        assertEquals("High", details.severityLabel)
        assertEquals("Deep edge pothole verified", details.reviewerNotes)
        assertEquals(1_700_000_020_000L, details.reviewedAtMs)
        assertEquals("Inspector-A", details.reviewerIdentity)
    }

    @Test
    fun build_confirmedDefectWithMissingOptionalMetadata_returnsNullForMissingFields() {
        val event = baseEvent.copy(
            reviewStatus = "CONFIRMED",
            severity = null,
            notes = "   ",
            reviewedAt = null
        )
        val actions = listOf(
            ReviewActionEntity(1L, 10L, "CONFIRMED", reviewerLabel = "   ", actionAt = 0L)
        )

        val details = EvidenceReviewSummaryHelper.build(event, actions)

        assertEquals(ReviewStatus.CONFIRMED, details.status)
        assertEquals("Longitudinal Crack (D00)", details.finalClassification)
        assertNull(details.severityLabel)
        assertNull(details.reviewerNotes)
        assertNull(details.reviewedAtMs)
        assertNull(details.reviewerIdentity)
    }

    @Test
    fun build_dismissedDefect_usesActionTimestampFallbackAndIsolatesReopenCycles() {
        val event = baseEvent.copy(
            reviewStatus = "DISMISSED",
            severity = "HIGH",
            notes = "Shadow artifact",
            reviewedAt = null
        )
        val actions = listOf(
            ReviewActionEntity(1L, 10L, "CONFIRMED", reviewerLabel = "Old-Reviewer", actionAt = 1_700_000_001_000L),
            ReviewActionEntity(2L, 10L, "REOPENED", reviewerLabel = "Old-Reopener", actionAt = 1_700_000_005_000L),
            ReviewActionEntity(3L, 10L, "DISMISSED", reviewerLabel = null, actionAt = 1_700_000_050_000L, note = "Shadow artifact")
        )

        val details = EvidenceReviewSummaryHelper.build(event, actions)

        assertEquals(ReviewStatus.DISMISSED, details.status)
        assertNull(details.severityLabel)
        assertEquals("Shadow artifact", details.reviewerNotes)
        assertEquals(1_700_000_050_000L, details.reviewedAtMs)
        assertNull(details.reviewerIdentity)
    }
}
