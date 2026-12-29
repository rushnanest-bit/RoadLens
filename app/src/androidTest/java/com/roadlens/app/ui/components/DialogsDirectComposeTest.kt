package com.roadlens.app.ui.components

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.graphics.createBitmap
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import com.roadlens.app.data.storage.LocalEvidenceStorage
import com.roadlens.app.domain.model.RoadDetection
import com.roadlens.app.domain.model.SessionDetailReport
import com.roadlens.app.ui.ComposeSemanticsTestHelper
import com.roadlens.app.ui.theme.RoadLensTheme
import com.roadlens.app.ui.util.EvidenceImageLoader
import com.roadlens.app.ui.viewmodel.SessionSummaryData
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import java.io.File
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Direct Composable mounting and semantics interaction tests for RoadLens dialogs.
 */
@RunWith(AndroidJUnit4::class)
class DialogsDirectComposeTest {

    @get:Rule
    val activityRule = ActivityScenarioRule(ComponentActivity::class.java)

    @Test
    fun testStartScanDialog_validationConfirmAndDismiss() {
        var confirmedVehicle: String? = null
        var confirmedLocation: String? = null
        var dismissed = false

        activityRule.scenario.onActivity { activity ->
            activity.setContent {
                RoadLensTheme {
                    StartScanDialog(
                        initialVehicle = "KA01AB1234",
                        onDismiss = { dismissed = true },
                        onConfirm = { v, l ->
                            confirmedVehicle = v
                            confirmedLocation = l
                        }
                    )
                }
            }
        }
        assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Start Live Fleet Scan"))
        activityRule.scenario.onActivity {
            assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Start Scan"))
        }
        assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Please enter both vehicle registration and start location."))
        activityRule.scenario.onActivity {
            assertTrue(ComposeSemanticsTestHelper.setTextAtIndex(1, "Depot North"))
        }
        assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Depot North"))
        activityRule.scenario.onActivity {
            assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Start Scan"))
        }
        ComposeSemanticsTestHelper.waitForIdle()
        assertEquals("KA01AB1234", confirmedVehicle)
        assertEquals("Depot North", confirmedLocation)

        activityRule.scenario.onActivity {
            assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Cancel"))
        }
        ComposeSemanticsTestHelper.waitForIdle()
        assertTrue(dismissed)
    }

    @Test
    fun testStopScanDialog_validationConfirmAndDismiss() {
        var confirmedLocation: String? = null
        var dismissed = false

        activityRule.scenario.onActivity { activity ->
            activity.setContent {
                RoadLensTheme {
                    StopScanDialog(
                        totalDetections = 5,
                        onDismiss = { dismissed = true },
                        onConfirm = { loc -> confirmedLocation = loc }
                    )
                }
            }
        }
        assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Complete Scan Session"))
        activityRule.scenario.onActivity {
            assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Finish & Save"))
        }
        assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Please enter a destination or stop location name."))
        activityRule.scenario.onActivity {
            assertTrue(ComposeSemanticsTestHelper.setTextAtIndex(0, "Central Terminal"))
        }
        assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Central Terminal"))
        activityRule.scenario.onActivity {
            assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Finish & Save"))
        }
        ComposeSemanticsTestHelper.waitForIdle()
        assertEquals("Central Terminal", confirmedLocation)

        activityRule.scenario.onActivity {
            assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Cancel"))
        }
        ComposeSemanticsTestHelper.waitForIdle()
        assertTrue(dismissed)
    }

    @Test
    fun testScanCompletionDialog_viewReportAndDismiss() {
        var viewedReport = false
        var dismissed = false
        val summary = SessionSummaryData(
            sessionId = "session-test-complete",
            vehicleLabel = "Fleet Car 1",
            startLocation = "North Station",
            stopLocation = "South Station",
            totalDetections = 8,
            potholes = 3,
            cracks = 5
        )
        activityRule.scenario.onActivity { activity ->
            activity.setContent {
                RoadLensTheme {
                    ScanCompletionDialog(
                        summary = summary,
                        onViewReport = { viewedReport = true },
                        onDismiss = { dismissed = true }
                    )
                }
            }
        }
        ComposeSemanticsTestHelper.waitForIdle()
        activityRule.scenario.onActivity {
            assertTrue(ComposeSemanticsTestHelper.hasText("Fleet Car 1"))
            assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("View Report"))
        }
        ComposeSemanticsTestHelper.waitForIdle()
        assertTrue(viewedReport)

        activityRule.scenario.onActivity {
            assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Done"))
        }
        ComposeSemanticsTestHelper.waitForIdle()
        assertTrue(dismissed)
    }

    @Test
    fun testSessionDetailDialog_emptyStateAndOriginFallback() {
        var dismissed = false
        val session = ScanSessionEntity(
            sessionId = "session-detail-empty",
            vehicleLabel = "Vehicle Empty",
            routeLabel = "Highway 101",
            startedAt = 1000L,
            endedAt = 120000L,
            status = "ACTIVE",
            distanceM = 1200f
        )
        val detail = SessionDetailReport(session = session, events = emptyList())

        activityRule.scenario.onActivity { activity ->
            activity.setContent {
                RoadLensTheme {
                    SessionDetailDialog(detail = detail, onDismiss = { dismissed = true })
                }
            }
        }
        ComposeSemanticsTestHelper.waitForIdle()
        activityRule.scenario.onActivity {
            assertTrue(ComposeSemanticsTestHelper.hasText("Vehicle Empty"))
            assertTrue(ComposeSemanticsTestHelper.hasText("Origin → In progress"))
            assertTrue(ComposeSemanticsTestHelper.hasText("0 hazards"))
            assertTrue(ComposeSemanticsTestHelper.hasText("No road defects recorded in this session."))
            assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Close"))
        }
        ComposeSemanticsTestHelper.waitForIdle()
        assertTrue(dismissed)
    }

    @Test
    fun testSessionDetailDialog_withEvents_rendersDefectRowsAndDismisses() {
        var dismissed = false
        val session = ScanSessionEntity(
            sessionId = "session-detail-full",
            vehicleLabel = "Patrol-09",
            routeLabel = "MG Road",
            startLocation = "Gate 1",
            stopLocation = "Sector 5",
            startedAt = 1700000000000L,
            endedAt = 1700000300000L,
            status = "COMPLETED",
            distanceM = 2500f
        )
        val events = listOf(
            DetectionEventEntity(
                eventId = 1L,
                sessionId = "session-detail-full",
                capturedAt = 1700000010000L,
                classId = 3,
                className = "Pothole",
                confidence = 0.92f,
                left = 10f,
                top = 10f,
                right = 50f,
                bottom = 50f,
                latitude = 12.97160,
                longitude = 77.59460,
                locationSource = "GPS"
            ),
            DetectionEventEntity(
                eventId = 2L,
                sessionId = "session-detail-full",
                capturedAt = 1700000020000L,
                classId = 1,
                className = "Longitudinal Crack",
                finalClassId = 2,
                reviewerClass = "Alligator Crack",
                confidence = 0.78f,
                left = 20f,
                top = 20f,
                right = 80f,
                bottom = 40f,
                latitude = null,
                longitude = null,
                locationSource = "UNLOCATED"
            )
        )
        val detail = SessionDetailReport(session = session, events = events)

        activityRule.scenario.onActivity { activity ->
            activity.setContent {
                RoadLensTheme {
                    SessionDetailDialog(detail = detail, onDismiss = { dismissed = true })
                }
            }
        }
        ComposeSemanticsTestHelper.waitForIdle()
        activityRule.scenario.onActivity {
            assertTrue(ComposeSemanticsTestHelper.hasText("Patrol-09"))
            assertTrue(ComposeSemanticsTestHelper.hasText("Gate 1 → Sector 5"))
            assertTrue(ComposeSemanticsTestHelper.hasText("2 hazards"))
            assertTrue(ComposeSemanticsTestHelper.hasText("Pothole"))
            assertTrue(ComposeSemanticsTestHelper.hasText("GPS: 12.97160, 77.59460"))
            assertTrue(ComposeSemanticsTestHelper.hasText("92%"))
            assertTrue(ComposeSemanticsTestHelper.hasText("Alligator Crack"))
            assertTrue(ComposeSemanticsTestHelper.hasText("Location (UNLOCATED): N/A, N/A"))
            assertTrue(ComposeSemanticsTestHelper.hasText("78%"))
            assertTrue(ComposeSemanticsTestHelper.hasText("Export Report"))
            assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Close"))
        }
        ComposeSemanticsTestHelper.waitForIdle()
        assertTrue(dismissed)
    }

    @Test
    fun testSessionDetectionRow_rendersDemoFixtureAndRejectsInvalidCoordinates() {
        val base = DetectionEventEntity(
            eventId = 1L,
            sessionId = "row-loc-1",
            capturedAt = 1700000010000L,
            classId = 3,
            className = "Pothole",
            confidence = 0.90f,
            left = 10f,
            top = 10f,
            right = 50f,
            bottom = 50f
        )
        val rows = listOf(
            base.copy(eventId = 1L, locationSource = "GPS", latitude = 12.97160, longitude = 77.59460),
            base.copy(eventId = 2L, locationSource = "DEMO_FIXTURE", latitude = 13.08270, longitude = 80.27070),
            base.copy(eventId = 3L, locationSource = "UNLOCATED", latitude = 13.08270, longitude = 80.27070),
            base.copy(eventId = 4L, locationSource = "GPS", latitude = Double.NaN, longitude = 77.5),
            base.copy(eventId = 5L, locationSource = "DEMO_FIXTURE", latitude = 95.0, longitude = 80.27070)
        )

        activityRule.scenario.onActivity { activity ->
            activity.setContent {
                RoadLensTheme {
                    androidx.compose.foundation.layout.Column {
                        rows.forEach { row ->
                            SessionDetectionRow(ev = row, brandNavy = androidx.compose.ui.graphics.Color(0xFF0B1F3A), onInspect = {})
                        }
                    }
                }
            }
        }
        ComposeSemanticsTestHelper.waitForIdle()
        activityRule.scenario.onActivity {
            assertTrue(ComposeSemanticsTestHelper.hasText("GPS: 12.97160, 77.59460"))
            assertTrue(ComposeSemanticsTestHelper.hasText("DEMO_FIXTURE: 13.08270, 80.27070"))
            assertTrue(ComposeSemanticsTestHelper.hasText("Location (UNLOCATED): N/A, N/A"))
            assertTrue(ComposeSemanticsTestHelper.hasText("Location (GPS): N/A, N/A"))
            assertTrue(ComposeSemanticsTestHelper.hasText("Location (DEMO_FIXTURE): N/A, N/A"))
        }
    }

    @Test
    fun testSessionDetailDialog_exportSessionCsvPdfAndGeoJsonInvokeCallbacks() {
        var exportedCsv = false
        var exportedPdf = false
        var exportedGeoJson = false
        val session = ScanSessionEntity(
            sessionId = "session-export",
            vehicleLabel = "Patrol-11",
            routeLabel = "Outer Ring",
            startedAt = 1700000000000L
        )
        val detail = SessionDetailReport(session = session, events = emptyList())

        activityRule.scenario.onActivity { activity ->
            activity.setContent {
                RoadLensTheme {
                    SessionDetailDialog(
                        detail = detail,
                        onDismiss = {},
                        onExportCsv = { exportedCsv = true },
                        onExportPdf = { exportedPdf = true },
                        onExportGeoJson = { exportedGeoJson = true }
                    )
                }
            }
        }
        assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Export Report"))
        activityRule.scenario.onActivity {
            assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Export Report"))
        }
        assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Export as CSV"))
        assertTrue(ComposeSemanticsTestHelper.hasText("Export as PDF"))
        assertTrue(ComposeSemanticsTestHelper.hasText("Export as GeoJSON"))
        activityRule.scenario.onActivity {
            assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Export as CSV"))
        }
        assertTrue(ComposeSemanticsTestHelper.waitUntilTextGone(activityRule, "Export as CSV"))

        activityRule.scenario.onActivity {
            assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Export Report"))
        }
        assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Export as PDF"))
        activityRule.scenario.onActivity {
            assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Export as PDF"))
        }
        assertTrue(ComposeSemanticsTestHelper.waitUntilTextGone(activityRule, "Export as PDF"))

        activityRule.scenario.onActivity {
            assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Export Report"))
        }
        assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Export as GeoJSON"))
        activityRule.scenario.onActivity {
            assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Export as GeoJSON"))
        }
        assertTrue(ComposeSemanticsTestHelper.waitUntilTextGone(activityRule, "Export as GeoJSON"))
        assertTrue(exportedCsv)
        assertTrue(exportedPdf)
        assertTrue(exportedGeoJson)
    }

    @Test
    fun testPermissionRequiredDialog_requestAndSettingsModes() {
        var requested = false
        var openedSettings = false
        var dismissed = false
        var isSettingsMode by mutableStateOf(false)

        activityRule.scenario.onActivity { activity ->
            activity.setContent {
                RoadLensTheme {
                    PermissionRequiredDialog(
                        isSettingsMode = isSettingsMode,
                        onDismiss = { dismissed = true },
                        onRequestPermissions = { requested = true },
                        onOpenSettings = { openedSettings = true }
                    )
                }
            }
        }
        assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Grant Access"))
        activityRule.scenario.onActivity {
            assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Grant Access"))
        }
        ComposeSemanticsTestHelper.waitForIdle()
        assertTrue(requested)

        isSettingsMode = true
        assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Open Settings"))
        activityRule.scenario.onActivity {
            assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Open Settings"))
            assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Cancel"))
        }
        ComposeSemanticsTestHelper.waitForIdle()
        assertTrue(openedSettings)
        assertTrue(dismissed)
    }

    @Test
    fun testSessionDetailDialog_withEvidence_opensViewerAndTogglesAnnotatedOriginal() {
        var rootDir: File? = null
        var annFilePath: String? = null
        var origFilePath: String? = null

        activityRule.scenario.onActivity { activity ->
            EvidenceImageLoader.clearCache()
            val dir = File(activity.cacheDir, "dialog_ev_${System.nanoTime()}").apply { mkdirs() }
            rootDir = dir
            val storage = LocalEvidenceStorage(rootDir = dir, ioDispatcher = Dispatchers.Unconfined)
            val bmp = createBitmap(120, 90)
            val det = RoadDetection(3, "Pothole", 0.93f, 20f, 20f, 80f, 70f, 120, 90)
            val paths = runBlocking { storage.saveDetectionEvidence("sess-ev", bmp, listOf(det), 1700000010000L) }
            bmp.recycle()
            annFilePath = paths?.annotatedPath
            origFilePath = paths?.originalPath

            val session = ScanSessionEntity(
                sessionId = "sess-ev",
                vehicleLabel = "Patrol-22",
                routeLabel = "Ring Road",
                startedAt = 1700000000000L
            )
            val event = DetectionEventEntity(
                eventId = 10L,
                sessionId = "sess-ev",
                capturedAt = 1700000010000L,
                classId = 3,
                className = "Pothole",
                confidence = 0.93f,
                left = 20f,
                top = 20f,
                right = 80f,
                bottom = 70f,
                latitude = 12.97160,
                longitude = 77.59460,
                evidencePath = annFilePath,
                originalEvidencePath = origFilePath
            )
            activity.setContent {
                RoadLensTheme {
                    SessionDetailDialog(
                        detail = SessionDetailReport(session, listOf(event)),
                        onDismiss = {}
                    )
                }
            }
        }

        try {
            assertNotNull(annFilePath)
            assertNotNull(origFilePath)
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "View"))

            // Open EvidenceViewerDialog by clicking the detection row
            activityRule.scenario.onActivity {
                assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Pothole"))
            }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Close Viewer"))

            activityRule.scenario.onActivity {
                assertTrue(ComposeSemanticsTestHelper.hasText("Annotated"))
                assertTrue(ComposeSemanticsTestHelper.hasText("Original"))
                assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Original"))
            }
            assertTrue(ComposeSemanticsTestHelper.waitUntilContentDescription(activityRule, "Original frame"))

            // Delete original file & clear memory cache to verify safe fallback message on missing file
            File(origFilePath!!).delete()
            EvidenceImageLoader.clearCache()
            activityRule.scenario.onActivity {
                assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Annotated"))
            }
            assertTrue(ComposeSemanticsTestHelper.waitUntilContentDescription(activityRule, "Annotated frame"))
            activityRule.scenario.onActivity {
                assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Original"))
            }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Evidence image unavailable on device."))

            activityRule.scenario.onActivity {
                assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Close Viewer"))
            }
            assertTrue(ComposeSemanticsTestHelper.waitUntilTextGone(activityRule, "Close Viewer"))
        } finally {
            EvidenceImageLoader.clearCache()
            rootDir?.deleteRecursively()
        }
    }
}
