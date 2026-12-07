package com.roadlens.app.domain.util

import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ReviewActionEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Unit tests for ReportExportHelper CSV generation, severity, and review audit formatting.
 * Strictly under 220 lines per project engineering rules.
 * Covers positive, negative, and boundary condition scenarios.
 */
class ReportExportHelperTest {

    private val sampleSession = ScanSessionEntity(
        sessionId = "sess-01",
        vehicleLabel = "PATROL-07",
        routeLabel = "Main Expressway",
        startedAt = 1000L
    )

    private val sampleEvent = DetectionEventEntity(
        eventId = 101,
        sessionId = "sess-01",
        capturedAt = 1700000000000L,
        classId = 3,
        className = "Pothole (D40)",
        confidence = 0.8876f,
        left = 10f,
        top = 20f,
        right = 50f,
        bottom = 60f,
        latitude = 12.9716,
        longitude = 77.5946,
        gpsAccuracyM = 4.5f,
        locationSource = "GPS",
        reviewStatus = "CONFIRMED"
    )

    private val expectedHeader =
        "Event ID,Session ID,Vehicle,Route,Timestamp,Hazard Type,Confidence,Latitude,Longitude," +
            "GPS Accuracy (m),Location Source,Review Status,Severity,Reviewer Class,Original Class ID," +
            "Final Class ID,Final Classification,Notes,Reviewed At,Audit Action Count,Last Audit Action," +
            "Last Reviewer,Audit Trail,BBox Left,BBox Top,BBox Right,BBox Bottom,Evidence Path,Original Evidence Path"

    @Test
    fun generateCsv_withValidSessionAndEvent_formatsAllFieldsIncludingSeverityAndAudit() {
        val reviewedAt = 1700000500000L
        val expectedReviewedAt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(reviewedAt))
        val enrichedEvent = sampleEvent.copy(
            reviewerClass = "Pothole (D40)",
            notes = "Deep edge break",
            severity = "HIGH",
            reviewedAt = reviewedAt,
            evidencePath = "/ev/ann_1.jpg",
            originalEvidencePath = "/ev/orig_1.jpg"
        )
        val actions = listOf(
            ReviewActionEntity(
                actionId = 2L,
                eventId = 101L,
                action = "SEVERITY_UPDATED",
                previousSeverity = null,
                newSeverity = "HIGH",
                reviewerLabel = "Supervisor-B",
                actionAt = 1700000500000L
            ),
            ReviewActionEntity(
                actionId = 1L,
                eventId = 101L,
                action = "CONFIRMED",
                reviewerLabel = "Supervisor-A",
                actionAt = 1700000400000L
            )
        )

        val csv = ReportExportHelper.generateCsv(listOf(sampleSession), listOf(enrichedEvent), actions)
        val lines = csv.trim().split("\n")

        assertEquals(2, lines.size)
        assertEquals(expectedHeader, lines[0].trim())

        val row = lines[1].trim()
        assertTrue(row.startsWith("101,sess-01,\"PATROL-07\",Main Expressway,"))
        assertTrue(
            row.contains(
                "\"Pothole (D40)\",0.89,12.9716,77.5946,4.5,GPS,CONFIRMED,HIGH,Pothole (D40),3,3,\"Pothole (D40)\",Deep edge break,\"$expectedReviewedAt\",2,SEVERITY_UPDATED,Supervisor-B,"
            )
        )
        assertTrue(row.contains("CONFIRMED: Defect confirmed. (Supervisor-A) | "))
        assertTrue(row.contains("SEVERITY_UPDATED: Severity assigned: HIGH. (Supervisor-B)"))
        assertTrue(row.endsWith(",10.0,20.0,50.0,60.0,/ev/ann_1.jpg,/ev/orig_1.jpg"))
    }

    @Test
    fun generateCsv_withRelabelledAndUnreviewedEvents_exportsOriginalAndFinalClassifications() {
        val relabelled = sampleEvent.copy(
            eventId = 103,
            classId = 0,
            className = "Longitudinal Crack (D00)",
            finalClassId = 3,
            reviewerClass = "Pothole, \"Severe\"",
            reviewStatus = "CONFIRMED",
            severity = "CRITICAL"
        )
        val unreviewed = sampleEvent.copy(
            eventId = 104,
            classId = 2,
            className = "Alligator Crack (D20)",
            finalClassId = null,
            reviewerClass = null,
            reviewStatus = "PENDING",
            severity = null
        )
        val csv = ReportExportHelper.generateCsv(listOf(sampleSession), listOf(relabelled, unreviewed))
        val lines = csv.trim().split("\n")

        assertEquals(3, lines.size)
        assertTrue(lines[1].contains("\"Longitudinal Crack (D00)\",0.89,12.9716,77.5946,4.5,GPS,CONFIRMED,CRITICAL,\"Pothole, \"\"Severe\"\"\",0,3,\"Pothole, \"\"Severe\"\"\","))
        assertTrue(lines[2].contains("\"Alligator Crack (D20)\",0.89,12.9716,77.5946,4.5,GPS,PENDING,,,2,2,\"Alligator Crack (D20)\",,,0,,,"))
    }

    @Test
    fun generateCsv_withEmptyEvents_returnsOnlyHeader() {
        val csv = ReportExportHelper.generateCsv(listOf(sampleSession), emptyList())
        val lines = csv.trim().split("\n")

        assertEquals(1, lines.size)
        assertEquals(expectedHeader, lines[0].trim())
    }

    @Test
    fun generateCsv_withUnmatchedSession_fallsBackToUnknownVehicleAndRoute() {
        val eventWithUnknownSession = sampleEvent.copy(sessionId = "non-existent-session")
        val csv = ReportExportHelper.generateCsv(listOf(sampleSession), listOf(eventWithUnknownSession))
        val lines = csv.trim().split("\n")

        assertEquals(2, lines.size)
        assertTrue(lines[1].contains("\"Unknown\",Unknown,"))
    }

    @Test
    fun generateCsv_withNullCoordinatesAndAccuracy_outputsNA() {
        val eventWithNullGps = sampleEvent.copy(latitude = null, longitude = null, gpsAccuracyM = null, locationSource = "UNLOCATED")
        val csv = ReportExportHelper.generateCsv(listOf(sampleSession), listOf(eventWithNullGps))
        val lines = csv.trim().split("\n")

        assertEquals(2, lines.size)
        assertTrue(lines[1].contains(",N/A,N/A,N/A,UNLOCATED,"))
    }

    @Test
    fun generateCsv_multipleEvents_generatesMultipleRows() {
        val event2 = sampleEvent.copy(
            eventId = 102,
            classId = 0,
            className = "Longitudinal Crack (D00)",
            confidence = 0.65f,
            latitude = 13.0827,
            longitude = 80.2707,
            reviewStatus = "PENDING"
        )

        val csv = ReportExportHelper.generateCsv(listOf(sampleSession), listOf(sampleEvent, event2))
        val lines = csv.trim().split("\n")

        assertEquals(3, lines.size)
        assertTrue(lines[1].contains("101,sess-01"))
        assertTrue(lines[2].contains("102,sess-01"))
        assertTrue(lines[2].contains("0.65,13.0827,80.2707,4.5,GPS,PENDING"))
    }

    @Test
    fun generateCsv_withEmptySessionsAndEvents_returnsHeaderOnly() {
        val csv = ReportExportHelper.generateCsv(emptyList(), emptyList())
        assertEquals("$expectedHeader\n", csv)
    }

    @Test
    fun generateCsv_escapesCommasQuotesAndNewlinesInNotesAndAuditTrailPerRfc4180() {
        val specialSession = sampleSession.copy(
            vehicleLabel = "Fleet, \"Unit 1\"",
            routeLabel = "NH-44, North"
        )
        val specialEvent = sampleEvent.copy(
            className = "Crack, \"Severe\"",
            notes = "Line1\nLine2, \"quoted\"",
            latitude = null,
            longitude = 77.5946
        )
        val actions = listOf(
            ReviewActionEntity(
                actionId = 10L,
                eventId = 101L,
                action = "NOTE_UPDATED",
                note = "Check, \"curb\" drain",
                reviewerLabel = "Ops, Lead",
                actionAt = 1700000100000L
            )
        )

        val csv = ReportExportHelper.generateCsv(listOf(specialSession), listOf(specialEvent), actions)
        assertTrue(csv.contains("\"Fleet, \"\"Unit 1\"\"\""))
        assertTrue(csv.contains("\"NH-44, North\""))
        assertTrue(csv.contains("\"Crack, \"\"Severe\"\"\""))
        assertTrue(csv.contains("\"Line1\nLine2, \"\"quoted\"\"\""))
        assertTrue(csv.contains("\"Ops, Lead\""))
        assertTrue(csv.contains("NOTE_UPDATED: Note saved: \"\"Check, \"\"curb\"\" drain\"\" (Ops, Lead)"))
        assertTrue(csv.contains(",N/A,77.5946,"))
    }

    @Test
    fun generateSessionCsv_filtersOnlySelectedSessionEventsAndAuditActions() {
        val otherEvent = sampleEvent.copy(eventId = 202, sessionId = "sess-02", className = "Alligator Crack", severity = "LOW")
        val actions = listOf(
            ReviewActionEntity(actionId = 1L, eventId = 101L, action = "CONFIRMED", actionAt = 1700000100000L),
            ReviewActionEntity(actionId = 2L, eventId = 202L, action = "DISMISSED", actionAt = 1700000200000L)
        )
        val csv = ReportExportHelper.generateSessionCsv(sampleSession, listOf(sampleEvent, otherEvent), actions)
        val lines = csv.trim().split("\n")

        assertEquals(2, lines.size)
        assertTrue(lines[1].contains("101,sess-01"))
        assertTrue(lines[1].contains("CONFIRMED: Defect confirmed."))
        assertTrue(!csv.contains("sess-02"))
        assertTrue(!csv.contains("Alligator Crack"))
        assertTrue(!csv.contains("DISMISSED"))
    }

    @Test
    fun generateSessionCsv_withNoMatchingEvents_returnsHeaderOnly() {
        val otherEvent = sampleEvent.copy(eventId = 202, sessionId = "sess-02")
        val csv = ReportExportHelper.generateSessionCsv(sampleSession, listOf(otherEvent))

        assertEquals("$expectedHeader\n", csv)
    }

    @Test
    fun sessionMetadataHelpers_formatPrefixAndSubject() {
        assertEquals("roadlens_session_sess-01", ReportExportHelper.sessionFilePrefix(sampleSession))
        assertEquals("RoadLens Session Report - PATROL-07", ReportExportHelper.sessionShareSubject(sampleSession))
    }
}
