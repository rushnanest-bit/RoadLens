package com.roadlens.app.ui.components

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.graphics.Color
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import com.roadlens.app.domain.model.MapDefectFilter
import com.roadlens.app.domain.model.MapStatusFilter
import com.roadlens.app.domain.model.RoadDetection
import com.roadlens.app.ui.navigation.RoadLensTab
import com.roadlens.app.ui.theme.RoadLensTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Direct Composable mounting tests using ActivityScenarioRule on Android 15/16.
 * Completely bypasses Espresso's deprecated InputManager.getInstance reflection.
 */
@RunWith(AndroidJUnit4::class)
class ComponentsComposeTest {

    @get:Rule
    val activityRule = ActivityScenarioRule(ComponentActivity::class.java)

    @Test
    fun testRoadLensBottomBar_directComposition() {
        activityRule.scenario.onActivity { activity ->
            activity.setContent {
                RoadLensTheme {
                    RoadLensBottomBar(
                        selectedTab = RoadLensTab.HOME,
                        onTabSelected = {}
                    )
                }
            }
        }
    }

    @Test
    fun testStatusCard_directComposition() {
        activityRule.scenario.onActivity { activity ->
            activity.setContent {
                RoadLensTheme {
                    StatusCard(
                        status = "Scanning active - 35 km/h",
                        isLoading = true
                    )
                }
            }
        }
    }

    @Test
    fun testOverviewCard_directComposition() {
        activityRule.scenario.onActivity { activity ->
            activity.setContent {
                RoadLensTheme {
                    OverviewCard(
                        title = "Total Sessions",
                        value = "24",
                        icon = "📊",
                        accentColor = Color(0xFF0EA5A4)
                    )
                }
            }
        }
    }

    @Test
    fun testHazardDetailCard_directComposition() {
        val hazard = DetectionEventEntity(
            eventId = 1L,
            sessionId = "session-1",
            capturedAt = 1000L,
            classId = 3,
            className = "Pothole",
            confidence = 0.95f,
            left = 50f,
            top = 50f,
            right = 200f,
            bottom = 200f,
            latitude = 37.7749,
            longitude = -122.4194
        )
        activityRule.scenario.onActivity { activity ->
            activity.setContent {
                RoadLensTheme {
                    HazardDetailCard(
                        hazard = hazard,
                        onDismiss = {}
                    )
                }
            }
        }
    }

    @Test
    fun testMapTopFilterBar_directComposition() {
        activityRule.scenario.onActivity { activity ->
            activity.setContent {
                RoadLensTheme {
                    MapTopFilterBar(
                        hazardCount = 12,
                        defectFilter = MapDefectFilter.ALL,
                        onDefectFilterSelected = {},
                        statusFilter = MapStatusFilter.ALL,
                        onStatusFilterSelected = {},
                        onSearchLocation = {}
                    )
                }
            }
        }
    }

    @Test
    fun testPreScanDashboard_directComposition() {
        val session = ScanSessionEntity(
            sessionId = "session-last",
            vehicleLabel = "Fleet Car 1",
            routeLabel = "Route 66",
            startedAt = 1000L,
            endedAt = 3000L,
            status = "COMPLETED",
            distanceM = 1500f
        )
        activityRule.scenario.onActivity { activity ->
            activity.setContent {
                RoadLensTheme {
                    PreScanDashboard(
                        isModelLoaded = true,
                        lastSession = session,
                        lastSessionHazards = 5,
                        lastSessionPotholes = 2,
                        lastSessionCracks = 3,
                        onStartScan = {}
                    )
                }
            }
        }
    }

    @Test
    fun testDetectionsListSection_directComposition() {
        val detections = listOf(
            RoadDetection(0, "Longitudinal Crack", 0.88f, 10f, 10f, 100f, 100f),
            RoadDetection(3, "Pothole", 0.93f, 20f, 20f, 120f, 120f)
        )
        activityRule.scenario.onActivity { activity ->
            activity.setContent {
                RoadLensTheme {
                    DetectionsListSection(detections = detections)
                }
            }
        }
    }
}
