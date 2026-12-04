package com.roadlens.app.domain.util

import com.roadlens.app.data.local.entity.ReviewActionEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Unit tests for chronological audit sorting and human-readable timeline formatting.
 * Strictly under 150 lines per project engineering rules.
 */
class ReviewAuditFormatterTest {

    @Test
    fun sortChronological_ordersOldestToNewest_withActionIdTieBreaker() {
        val late = ReviewActionEntity(actionId = 3L, eventId = 1L, action = "CONFIRMED", actionAt = 3000L)
        val earlySecond = ReviewActionEntity(actionId = 2L, eventId = 1L, action = "SEVERITY_UPDATED", actionAt = 1000L)
        val earlyFirst = ReviewActionEntity(actionId = 1L, eventId = 1L, action = "RELABELLED", actionAt = 1000L)

        val sorted = ReviewAuditFormatter.sortChronological(listOf(late, earlySecond, earlyFirst))
        assertEquals(listOf(1L, 2L, 3L), sorted.map { it.actionId })
    }

    @Test
    fun format_allSupportedActions_produceReadableDescriptionsWithoutRawActionEnums() {
        val relabel = ReviewAuditFormatter.format(
            ReviewActionEntity(
                actionId = 1L, eventId = 1L, action = "RELABELLED",
                previousClassId = 0, previousClassName = "Longitudinal Crack (D00)",
                newClassId = 3, newClassName = "Pothole (D40)",
                reviewerLabel = "Inspector-A", actionAt = 1000L
            )
        )
        assertEquals("Classification Updated", relabel.title)
        assertEquals("Classification changed from D00 to D40.", relabel.description)
        assertEquals("Inspector-A", relabel.reviewerLabel)

        val sevAssigned = ReviewAuditFormatter.format(
            ReviewActionEntity(
                actionId = 2L, eventId = 1L, action = "SEVERITY_UPDATED",
                previousSeverity = null, newSeverity = "MEDIUM", actionAt = 2000L
            )
        )
        assertEquals("Severity assigned: MEDIUM.", sevAssigned.description)

        val sevChanged = ReviewAuditFormatter.format(
            ReviewActionEntity(
                actionId = 3L, eventId = 1L, action = "SEVERITY_UPDATED",
                previousSeverity = "MEDIUM", newSeverity = "HIGH", actionAt = 3000L
            )
        )
        assertEquals("Severity changed from MEDIUM to HIGH.", sevChanged.description)

        val sevCleared = ReviewAuditFormatter.format(
            ReviewActionEntity(
                actionId = 4L, eventId = 1L, action = "SEVERITY_UPDATED",
                previousSeverity = "HIGH", newSeverity = null, actionAt = 4000L
            )
        )
        assertEquals("Severity cleared (was HIGH).", sevCleared.description)

        val noteSaved = ReviewAuditFormatter.format(
            ReviewActionEntity(
                actionId = 5L, eventId = 1L, action = "NOTE_UPDATED",
                note = "Near school crossing", actionAt = 5000L
            )
        )
        assertEquals("Note Updated", noteSaved.title)
        assertEquals("Note saved: \"Near school crossing\"", noteSaved.description)

        val noteCleared = ReviewAuditFormatter.format(
            ReviewActionEntity(actionId = 6L, eventId = 1L, action = "NOTE_UPDATED", note = null, actionAt = 6000L)
        )
        assertEquals("Note Cleared", noteCleared.title)
        assertEquals("Reviewer notes cleared.", noteCleared.description)

        val confirmed = ReviewAuditFormatter.format(
            ReviewActionEntity(actionId = 7L, eventId = 1L, action = "CONFIRMED", actionAt = 7000L)
        )
        assertEquals("Defect Confirmed", confirmed.title)
        assertEquals("Defect confirmed.", confirmed.description)

        val dismissed = ReviewAuditFormatter.format(
            ReviewActionEntity(actionId = 8L, eventId = 1L, action = "DISMISSED", actionAt = 8000L)
        )
        assertEquals("Defect Dismissed", dismissed.title)
        assertEquals("Defect dismissed.", dismissed.description)

        val reopened = ReviewAuditFormatter.format(
            ReviewActionEntity(actionId = 9L, eventId = 1L, action = "REOPENED", reviewerLabel = "   ", actionAt = 9000L)
        )
        assertEquals("Review Reopened", reopened.title)
        assertEquals("Defect reopened for review.", reopened.description)
        assertNull(reopened.reviewerLabel)

        listOf(relabel, sevAssigned, sevChanged, sevCleared, noteSaved, noteCleared, confirmed, dismissed, reopened).forEach {
            assertFalse(it.title.contains("_"))
            assertFalse(it.description.contains("SEVERITY_UPDATED"))
            assertFalse(it.description.contains("NOTE_UPDATED"))
        }
    }
}
