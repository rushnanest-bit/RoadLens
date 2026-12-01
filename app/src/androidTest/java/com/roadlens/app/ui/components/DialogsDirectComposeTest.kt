package com.roadlens.app.ui.components

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import com.roadlens.app.domain.model.SessionDetailReport
import com.roadlens.app.ui.ComposeSemanticsTestHelper
import com.roadlens.app.ui.theme.RoadLensTheme
import com.roadlens.app.ui.viewmodel.SessionSummaryData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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
                longitude = 77.59460
            ),
            DetectionEventEntity(
                eventId = 2L,
                sessionId = "session-detail-full",
                capturedAt = 1700000020000L,
                classId = 1,
                className = "Longitudinal Crack",
                confidence = 0.78f,
                left = 20f,
                top = 20f,
                right = 80f,
                bottom = 40f,
                latitude = null,
                longitude = null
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
            assertTrue(ComposeSemanticsTestHelper.hasText("Longitudinal Crack"))
            assertTrue(ComposeSemanticsTestHelper.hasText("GPS: N/A, N/A"))
            assertTrue(ComposeSemanticsTestHelper.hasText("78%"))
            assertTrue(ComposeSemanticsTestHelper.hasText("Export Session CSV"))
            assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Close"))
        }
        ComposeSemanticsTestHelper.waitForIdle()
        assertTrue(dismissed)
    }

    @Test
    fun testSessionDetailDialog_exportSessionCsvInvokesCallback() {
        var exported = false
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
                        onExportCsv = { exported = true }
                    )
                }
            }
        }
        ComposeSemanticsTestHelper.waitForIdle()
        activityRule.scenario.onActivity {
            assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Export Session CSV"))
        }
        ComposeSemanticsTestHelper.waitForIdle()
        assertTrue(exported)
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
}
