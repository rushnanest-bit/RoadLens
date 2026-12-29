package com.roadlens.app.domain.util

import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ReviewActionEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [ReportPdfFormatter] summary aggregation, session scoping,
 * telemetry completeness, classification resolution, and review audit formatting.
 */
class ReportPdfFormatterTest {

    private val session1 = ScanSessionEntity(
        sessionId = "s-1",
        vehicleLabel = "PATROL-01",
        routeLabel = "Ring Road",
        startedAt = 1700000000000L,
        endedAt = 1700003600000L,
        status = "COMPLETED",
        startLocation = "Depot A",
        stopLocation = "Sector 9",
        distanceM = 2000f,
        validGpsFixCount = 0,
        totalAnalyzedFrames = 500
    )

    private val session2 = ScanSessionEntity(
        sessionId = "s-2",
        vehicleLabel = "VAN-02",
        routeLabel = "NH-44",
        startedAt = 1700010000000L,
        status = "ACTIVE",
        distanceM = 500f,
        validGpsFixCount = 12,
        totalAnalyzedFrames = 120
    )

    private val potholeConfirmed = DetectionEventEntity(
        eventId = 1L,
        sessionId = "s-1",
        capturedAt = 1700000100000L,
        classId = 0,
        className = "Longitudinal Crack (D00)",
        finalClassId = 3,
        reviewerClass = "Pothole (D40)",
        confidence = 0.91f,
        left = 10f,
        top = 20f,
        right = 80f,
        bottom = 90f,
        latitude = 12.97160,
        longitude = 77.59460,
        gpsAccuracyM = 4.5f,
        locationSource = "GPS",
        reviewStatus = "CONFIRMED",
        severity = "CRITICAL",
        reviewedAt = 1700000200000L,
        notes = "Deep crater near junction",
        evidencePath = "/ev/ann1.jpg",
        originalEvidencePath = "/ev/orig1.jpg"
    )

    private val crackPending = DetectionEventEntity(
        eventId = 2L,
        sessionId = "s-1",
        capturedAt = 1700000300000L,
        classId = 1,
        className = "Transverse Crack (D10)",
        confidence = 0.72f,
        left = 15f,
        top = 25f,
        right = 60f,
        bottom = 70f,
        locationSource = "UNLOCATED",
        reviewStatus = "PENDING"
    )

    private val dismissedEvent = DetectionEventEntity(
        eventId = 3L,
        sessionId = "s-2",
        capturedAt = 1700010100000L,
        classId = 2,
        className = "Alligator Crack (D20)",
        confidence = 0.55f,
        left = 5f,
        top = 5f,
        right = 20f,
        bottom = 20f,
        reviewStatus = "DISMISSED",
        severity = "LOW",
        reviewedAt = 1700010200000L,
        originalEvidencePath = "/ev/orig3.jpg"
    )

    private val actions = listOf(
        ReviewActionEntity(1L, 1L, "RELABELLED", 0, "Longitudinal Crack (D00)", 3, "Pothole (D40)", reviewerLabel = "Inspector-A", actionAt = 1700000150000L),
        ReviewActionEntity(2L, 1L, "SEVERITY_UPDATED", previousSeverity = null, newSeverity = "CRITICAL", reviewerLabel = "Supervisor-B", actionAt = 1700000200000L),
        ReviewActionEntity(3L, 3L, "DISMISSED", reviewerLabel = "Inspector-C", actionAt = 1700010200000L)
    )

    @Test
    fun buildDocument_forAllSessions_computesFleetSummaryTelemetrySeverityAndAuditCounts() {
        val doc = ReportPdfFormatter.buildDocument(
            sessions = listOf(session1, session2),
            events = listOf(potholeConfirmed, crackPending, dismissedEvent),
            reviewActions = actions,
            targetSession = null,
            generatedAtMs = 1700020000000L
        )

        assertFalse(doc.isSingleSession)
        assertEquals("RoadLens Fleet Inspection Report", doc.title)
        assertEquals(2, doc.summary.totalSessions)
        assertEquals(3, doc.summary.totalDefects)
        assertEquals(2, doc.summary.activeDefects)
        assertEquals(1, doc.summary.potholes)
        assertEquals(1, doc.summary.cracks)
        assertEquals(0, doc.summary.otherDefects)
        assertEquals(1, doc.summary.confirmedCount)
        assertEquals(1, doc.summary.pendingCount)
        assertEquals(1, doc.summary.dismissedCount)
        assertEquals(1, doc.summary.criticalCount)
        assertEquals(0, doc.summary.highCount)
        assertEquals(0, doc.summary.mediumCount)
        assertEquals(1, doc.summary.lowCount)
        assertEquals(1, doc.summary.unassignedSeverityCount)
        assertEquals(3, doc.summary.totalAuditActions)
        assertEquals("2.50 km", doc.summary.formattedTotalDistance)
        assertEquals(620, doc.summary.totalAnalyzedFrames)
        assertEquals(12, doc.summary.totalValidGpsFixes)
        assertEquals("0.8 / km", doc.summary.overallFindingsPerKmText)

        val row1 = doc.defects.first { it.eventId == 1L }
        assertTrue(row1.isRelabelled)
        assertEquals("Pothole (D40)", row1.effectiveClassification)
        assertEquals("Longitudinal Crack (D00)", row1.originalAiClassification)
        assertEquals("Pothole (D40)", row1.reviewerClass)
        assertEquals("4.5 m", row1.gpsAccuracyText)
        assertEquals("Annotated + Original", row1.evidenceAvailability)
        assertEquals("ann1.jpg", row1.evidenceReference)
        assertEquals("Critical", row1.severityText)
        assertEquals(2, row1.auditActionCount)
        assertEquals("Supervisor-B", row1.lastReviewer)
        assertTrue(row1.lastAuditSummary.contains("SEVERITY_UPDATED"))

        val row2 = doc.defects.first { it.eventId == 2L }
        assertFalse(row2.isRelabelled)
        assertEquals("Unassigned", row2.severityText)
        assertEquals("Not reviewed", row2.reviewedAtText)
        assertEquals("N/A", row2.gpsText)
        assertEquals("N/A", row2.gpsAccuracyText)
        assertEquals("Not captured", row2.evidenceAvailability)

        val row3 = doc.defects.first { it.eventId == 3L }
        assertEquals("Original only", row3.evidenceAvailability)
        assertEquals("orig3.jpg", row3.evidenceReference)

        val s2Row = doc.sessions.first { it.sessionId == "s-2" }
        assertEquals("In progress", s2Row.endedAtText)
        assertEquals("In progress", s2Row.durationText)
        assertEquals(1, s2Row.dismissedDefectCount)
        assertEquals(1, s2Row.snapshotCount)

        assertEquals(3, doc.auditEntries.size)
        assertEquals("RELABELLED", doc.auditEntries[0].actionType)
        assertEquals("SEVERITY_UPDATED", doc.auditEntries[1].actionType)
        assertEquals("DISMISSED", doc.auditEntries[2].actionType)
        assertEquals("Inspector-A", doc.auditEntries[0].reviewerLabel)
    }

    @Test
    fun buildDocument_forSingleSession_scopesSessionsEventsAndTelemetryIncludingZeroGpsFixes() {
        val sessionWithOperator = session1.copy(operatorLabel = "Operator-9", sourceMode = "CAMERA", stopLocation = null)
        val doc = ReportPdfFormatter.buildDocument(
            sessions = listOf(sessionWithOperator, session2),
            events = listOf(potholeConfirmed, crackPending, dismissedEvent),
            reviewActions = actions,
            targetSession = sessionWithOperator,
            generatedAtMs = 1700020000000L
        )

        assertTrue(doc.isSingleSession)
        assertEquals("RoadLens Session Inspection Report", doc.title)
        assertTrue(doc.subtitle.contains("PATROL-01"))
        assertEquals("Operator-9", doc.operatorSummary)
        assertTrue(doc.telemetrySummary.contains("Mode: CAMERA"))
        assertTrue(doc.telemetrySummary.contains("GPS Fixes: 0"))
        assertEquals(1, doc.sessions.size)
        val sr = doc.sessions.first()
        assertEquals("Operator-9", sr.operatorLabel)
        assertEquals("Depot A -> Not provided", sr.routePath)
        assertEquals("1h 00m 00s", sr.durationText)
        assertEquals("2.00 km", sr.formattedDistance)
        assertEquals(500, sr.totalAnalyzedFrames)
        assertEquals(0, sr.validGpsFixCount)
        assertEquals("1.0 / km", sr.findingsPerKmText)
        assertEquals(2, doc.defects.size)
        assertEquals(2, doc.summary.totalAuditActions)
        assertEquals(2, doc.auditEntries.size)
        assertEquals(0, doc.summary.dismissedCount)
        assertTrue(doc.defects.none { it.eventId == 3L })
        assertTrue(doc.auditEntries.none { it.eventId == 3L })
    }

    @Test
    fun buildDocument_forDemoFleet_setsDemoTitleFlagAndDisclosureWhilePreservingCounts() {
        val liveDoc = ReportPdfFormatter.buildDocument(
            sessions = listOf(session1, session2),
            events = listOf(potholeConfirmed, crackPending, dismissedEvent),
            reviewActions = actions,
            targetSession = null,
            generatedAtMs = 1700020000000L,
            isDemo = false
        )
        val demoDoc = ReportPdfFormatter.buildDocument(
            sessions = listOf(session1, session2),
            events = listOf(potholeConfirmed, crackPending, dismissedEvent),
            reviewActions = actions,
            targetSession = null,
            generatedAtMs = 1700020000000L,
            isDemo = true
        )

        assertFalse(liveDoc.isDemo)
        assertEquals("", liveDoc.demoDisclosure)
        assertEquals("RoadLens Fleet Inspection Report", liveDoc.title)

        assertTrue(demoDoc.isDemo)
        assertFalse(demoDoc.isSingleSession)
        assertEquals("RoadLens Demo Fleet Inspection Report", demoDoc.title)
        assertEquals(DemoExportLabeling.DEMO_DISCLOSURE, demoDoc.demoDisclosure)
        assertEquals(liveDoc.summary, demoDoc.summary)
        assertEquals(liveDoc.sessions, demoDoc.sessions)
        assertEquals(liveDoc.defects, demoDoc.defects)
        assertEquals(liveDoc.auditEntries, demoDoc.auditEntries)
        assertEquals(liveDoc.operatorSummary, demoDoc.operatorSummary)
        assertEquals(liveDoc.telemetrySummary, demoDoc.telemetrySummary)
    }

    @Test
    fun buildDocument_forDemoSingleSession_setsDemoSessionTitleRegardlessOfSourceMode() {
        val cameraSession = session1.copy(sourceMode = "CAMERA")
        val videoSession = session1.copy(sourceMode = "VIDEO")

        val liveDoc = ReportPdfFormatter.buildDocument(
            sessions = listOf(cameraSession, session2),
            events = listOf(potholeConfirmed, crackPending, dismissedEvent),
            reviewActions = actions,
            targetSession = cameraSession,
            generatedAtMs = 1700020000000L,
            isDemo = false
        )
        val demoCameraDoc = ReportPdfFormatter.buildDocument(
            sessions = listOf(cameraSession, session2),
            events = listOf(potholeConfirmed, crackPending, dismissedEvent),
            reviewActions = actions,
            targetSession = cameraSession,
            generatedAtMs = 1700020000000L,
            isDemo = true
        )
        val demoVideoDoc = ReportPdfFormatter.buildDocument(
            sessions = listOf(videoSession, session2),
            events = listOf(potholeConfirmed, crackPending, dismissedEvent),
            reviewActions = actions,
            targetSession = videoSession,
            generatedAtMs = 1700020000000L,
            isDemo = true
        )

        assertFalse(liveDoc.isDemo)
        assertEquals("RoadLens Session Inspection Report", liveDoc.title)
        assertEquals("", liveDoc.demoDisclosure)

        assertTrue(demoCameraDoc.isDemo)
        assertTrue(demoCameraDoc.isSingleSession)
        assertEquals("RoadLens Demo Session Inspection Report", demoCameraDoc.title)
        assertEquals(DemoExportLabeling.DEMO_DISCLOSURE, demoCameraDoc.demoDisclosure)
        assertEquals(liveDoc.summary, demoCameraDoc.summary)

        assertTrue(demoVideoDoc.isDemo)
        assertEquals("RoadLens Demo Session Inspection Report", demoVideoDoc.title)
        assertEquals(DemoExportLabeling.DEMO_DISCLOSURE, demoVideoDoc.demoDisclosure)
    }

    @Test
    fun demoOverlayHelper_generatesExpectedLabelsAndOverviewRows() {
        val liveFleet = ReportPdfFormatter.buildDocument(emptyList(), emptyList(), emptyList(), isDemo = false)
        val demoFleet = ReportPdfFormatter.buildDocument(emptyList(), emptyList(), emptyList(), isDemo = true)
        val demoSession = ReportPdfFormatter.buildDocument(
            listOf(session1), emptyList(), emptyList(), targetSession = session1, isDemo = true
        )

        assertEquals("ROADLENS", ReportPdfDemoOverlayHelper.brandTagText(false))
        assertEquals("ROADLENS • DEMO MODE", ReportPdfDemoOverlayHelper.brandTagText(true))
        assertEquals("Fleet Inspection Report", ReportPdfDemoOverlayHelper.bannerTitle(liveFleet))
        assertEquals("RoadLens Demo Fleet Inspection Report", ReportPdfDemoOverlayHelper.bannerTitle(demoFleet))
        assertEquals("RoadLens Demo Session Inspection Report", ReportPdfDemoOverlayHelper.bannerTitle(demoSession))
        assertEquals("ROADLENS  |  Fleet Inspection Report", ReportPdfDemoOverlayHelper.continuationHeader(liveFleet))
        assertEquals(
            "ROADLENS • DEMO MODE  |  RoadLens Demo Fleet Inspection Report",
            ReportPdfDemoOverlayHelper.continuationHeader(demoFleet)
        )
        assertEquals("Scope: Consolidated Fleet Summary", ReportPdfDemoOverlayHelper.scopeLineText(liveFleet))
        assertEquals(
            "Scope: Consolidated Fleet Summary  |  Data Mode: DEMO",
            ReportPdfDemoOverlayHelper.scopeLineText(demoFleet)
        )
        assertEquals(
            "Scope: Single Inspection Session  |  Data Mode: DEMO",
            ReportPdfDemoOverlayHelper.scopeLineText(demoSession)
        )
        assertEquals(
            "ROADLENS  •  Automated Road Distress Inspection Report",
            ReportPdfDemoOverlayHelper.footerText(false)
        )
        assertEquals(
            "ROADLENS [DEMO]  •  Demonstration Data Only (Not Official Inspection Records)",
            ReportPdfDemoOverlayHelper.footerText(true)
        )

        assertTrue(ReportPdfDemoOverlayHelper.buildDemoOverviewRows(liveFleet).isEmpty())
        val demoRows = ReportPdfDemoOverlayHelper.buildDemoOverviewRows(demoFleet)
        assertEquals(2, demoRows.size)
        assertEquals("Data Mode" to "DEMO - Demonstration Data", demoRows[0].first)
        assertEquals("Evidentiary Use" to "Not Official / Training Only", demoRows[0].second)
        assertEquals("Disclosure" to DemoExportLabeling.DEMO_DISCLOSURE, demoRows[1].first)
        assertEquals("" to "", demoRows[1].second)
    }
}
