package com.roadlens.app.ui.components

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.roadlens.app.data.local.entity.ScanSessionEntity
import com.roadlens.app.domain.model.SessionDetailReport
import com.roadlens.app.ui.theme.RoadLensTheme
import com.roadlens.app.ui.viewmodel.SessionSummaryData
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Direct Composable mounting tests using ActivityScenarioRule on Android 15/16.
 * Invokes composable trees on the UI thread directly via scenario.onActivity { setContent { ... } }
 * to completely bypass Espresso's deprecated InputManager.getInstance reflection.
 */
@RunWith(AndroidJUnit4::class)
class DialogsDirectComposeTest {

    @get:Rule
    val activityRule = ActivityScenarioRule(ComponentActivity::class.java)

    @Test
    fun testStartScanDialog_directComposition() {
        activityRule.scenario.onActivity { activity ->
            activity.setContent {
                RoadLensTheme {
                    StartScanDialog(
                        initialVehicle = "KA01AB1234",
                        onDismiss = {},
                        onConfirm = { _, _ -> }
                    )
                }
            }
        }
    }

    @Test
    fun testStopScanDialog_directComposition() {
        activityRule.scenario.onActivity { activity ->
            activity.setContent {
                RoadLensTheme {
                    StopScanDialog(
                        totalDetections = 5,
                        onDismiss = {},
                        onConfirm = {}
                    )
                }
            }
        }
    }

    @Test
    fun testScanCompletionDialog_directComposition() {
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
                        onViewReport = {},
                        onDismiss = {}
                    )
                }
            }
        }
    }

    @Test
    fun testSessionDetailDialog_directComposition() {
        val session = ScanSessionEntity(
            sessionId = "session-detail-1",
            vehicleLabel = "Vehicle Test",
            routeLabel = "Highway 101",
            startedAt = 1000L,
            endedAt = 120000L,
            status = "COMPLETED",
            distanceM = 1200f
        )
        val detail = SessionDetailReport(
            session = session,
            events = emptyList()
        )
        activityRule.scenario.onActivity { activity ->
            activity.setContent {
                RoadLensTheme {
                    SessionDetailDialog(
                        detail = detail,
                        onDismiss = {}
                    )
                }
            }
        }
    }

    @Test
    fun testPermissionRequiredDialog_directComposition() {
        activityRule.scenario.onActivity { activity ->
            activity.setContent {
                RoadLensTheme {
                    PermissionRequiredDialog(
                        isSettingsMode = false,
                        onDismiss = {},
                        onRequestPermissions = {},
                        onOpenSettings = {}
                    )
                }
            }
        }
    }
}
