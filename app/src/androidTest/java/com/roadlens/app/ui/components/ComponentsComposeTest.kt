package com.roadlens.app.ui.components

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.core.graphics.createBitmap
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import com.roadlens.app.domain.model.MapDefectFilter
import com.roadlens.app.domain.model.MapStatusFilter
import com.roadlens.app.domain.model.RoadDetection
import com.roadlens.app.ui.ComposeSemanticsTestHelper
import com.roadlens.app.ui.navigation.RoadLensTab
import com.roadlens.app.ui.theme.RoadLensTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream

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
    fun testRoadLensBottomBar_displaysAllTabsAndSelectsReview() {
        val selections = mutableListOf<RoadLensTab>()
        var currentTab by mutableStateOf(RoadLensTab.HOME)

        activityRule.scenario.onActivity { activity ->
            activity.setContent {
                RoadLensTheme {
                    RoadLensBottomBar(
                        selectedTab = currentTab,
                        onTabSelected = {
                            currentTab = it
                            selections.add(it)
                        }
                    )
                }
            }
        }
        assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Review"))

        activityRule.scenario.onActivity {
            assertTrue(ComposeSemanticsTestHelper.hasText("Home"))
            assertTrue(ComposeSemanticsTestHelper.hasText("Scan"))
            assertTrue(ComposeSemanticsTestHelper.hasText("Map"))
            assertTrue(ComposeSemanticsTestHelper.hasText("Report"))
            assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Review"))
        }
        ComposeSemanticsTestHelper.waitForIdle()
        assertEquals(listOf(RoadLensTab.REVIEW), selections)
        assertEquals(RoadLensTab.REVIEW, currentTab)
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
    fun testOverviewCard_clickableOnlyWhenCallbackProvided() {
        var reviewClicks = 0
        activityRule.scenario.onActivity { activity ->
            activity.setContent {
                RoadLensTheme {
                    androidx.compose.foundation.layout.Column {
                        OverviewCard(
                            title = "Total scans",
                            value = "12",
                            icon = "◉",
                            accentColor = Color(0xFF0B1F3A)
                        )
                        OverviewCard(
                            title = "Pending review",
                            value = "4",
                            icon = "◷",
                            accentColor = Color(0xFF0EA5A4),
                            onClick = { reviewClicks++ }
                        )
                    }
                }
            }
        }
        assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Pending review"))

        activityRule.scenario.onActivity {
            assertTrue(!ComposeSemanticsTestHelper.clickNodeWithText("Total scans"))
            assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Pending review"))
        }
        ComposeSemanticsTestHelper.waitForIdle()
        assertEquals(1, reviewClicks)
    }

    @Test
    fun testHazardDetailCard_pendingAndConfirmedActions() {
        val statuses = mutableListOf<String>()
        var dismissed = 0
        var closedConfirmed = 0
        val pendingHazard = DetectionEventEntity(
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
            longitude = -122.4194,
            reviewStatus = "PENDING"
        )
        var currentHazard by mutableStateOf(pendingHazard)
        var useConfirmedDismiss by mutableStateOf(false)
        var evidenceFile: File? = null

        activityRule.scenario.onActivity { activity ->
            val file = File(activity.cacheDir, "test_hazard_evidence.png")
            val bmp = createBitmap(16, 16)
            FileOutputStream(file).use { out ->
                bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
            bmp.recycle()
            evidenceFile = file

            activity.setContent {
                RoadLensTheme {
                    HazardDetailCard(
                        hazard = currentHazard,
                        onDismiss = {
                            if (useConfirmedDismiss) closedConfirmed++ else dismissed++
                        },
                        onUpdateReview = { statuses.add(it) }
                    )
                }
            }
        }
        assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Pothole"))

        activityRule.scenario.onActivity {
            assertTrue(ComposeSemanticsTestHelper.hasText("95.0%"))
            assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Confirm Defect"))
            assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Dismiss"))
            assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("✕"))
        }
        assertEquals(listOf("CONFIRMED", "DISMISSED"), statuses)
        assertEquals(1, dismissed)

        try {
            useConfirmedDismiss = true
            currentHazard = pendingHazard.copy(
                classId = 3,
                className = "Pothole",
                finalClassId = 2,
                reviewerClass = "Alligator Crack (Relabelled)",
                reviewStatus = "CONFIRMED",
                latitude = null,
                longitude = null,
                evidencePath = evidenceFile?.absolutePath
            )
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "CONFIRMED"))
            activityRule.scenario.onActivity {
                assertTrue(ComposeSemanticsTestHelper.hasText("Alligator Crack (Relabelled)"))
                assertTrue(ComposeSemanticsTestHelper.hasText("0.00000, 0.00000"))
                assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Close Details"))
            }
            assertEquals(1, closedConfirmed)
        } finally {
            evidenceFile?.delete()
        }
    }

    @Test
    fun testMapTopFilterBar_filtersAndSearchInteractions() {
        val defectSelections = mutableListOf<MapDefectFilter>()
        val statusSelections = mutableListOf<MapStatusFilter>()
        val searchQueries = mutableListOf<String>()
        var hazardCount by mutableStateOf(1)
        var isSearching by mutableStateOf(false)
        var defectFilter by mutableStateOf(MapDefectFilter.ALL)
        var statusFilter by mutableStateOf(MapStatusFilter.ALL)

        activityRule.scenario.onActivity { activity ->
            activity.setContent {
                RoadLensTheme {
                    MapTopFilterBar(
                        hazardCount = hazardCount,
                        defectFilter = defectFilter,
                        onDefectFilterSelected = {
                            defectFilter = it
                            defectSelections.add(it)
                        },
                        statusFilter = statusFilter,
                        onStatusFilterSelected = {
                            statusFilter = it
                            statusSelections.add(it)
                        },
                        onSearchLocation = { searchQueries.add(it) },
                        isSearching = isSearching
                    )
                }
            }
        }
        assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "1 hazard"))

        activityRule.scenario.onActivity {
            assertTrue(ComposeSemanticsTestHelper.setTextAtIndex(0, "Market Street"))
        }
        assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Market Street"))
        assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "✕"))

        activityRule.scenario.onActivity {
            assertTrue(ComposeSemanticsTestHelper.performImeActionAtIndex(0))
        }
        ComposeSemanticsTestHelper.waitForIdle()
        assertEquals(listOf("Market Street"), searchQueries)

        activityRule.scenario.onActivity {
            assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("✕"))
        }
        assertTrue(ComposeSemanticsTestHelper.waitUntilTextGone(activityRule, "Market Street"))
        assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "All Hazards"))

        activityRule.scenario.onActivity {
            assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("All Hazards"))
        }
        assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Potholes"))

        activityRule.scenario.onActivity {
            assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Potholes"))
        }
        ComposeSemanticsTestHelper.waitForIdle()

        activityRule.scenario.onActivity {
            assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("All"))
        }
        assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Confirmed"))

        activityRule.scenario.onActivity {
            assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Confirmed"))
        }
        ComposeSemanticsTestHelper.waitForIdle()

        assertEquals(listOf(MapDefectFilter.POTHOLES), defectSelections)
        assertEquals(listOf(MapStatusFilter.CONFIRMED), statusSelections)

        hazardCount = 12
        statusFilter = MapStatusFilter.PENDING
        isSearching = true
        assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "12 hazards"))
        activityRule.scenario.onActivity {
            assertTrue(ComposeSemanticsTestHelper.hasText("Pending"))
        }
    }

    @Test
    fun testPreScanDashboard_statesAndCallbacks() {
        val session = ScanSessionEntity(
            sessionId = "session-last",
            vehicleLabel = "Fleet Car 1",
            routeLabel = "Route 66",
            startedAt = 1000L,
            endedAt = 3000L,
            status = "COMPLETED",
            distanceM = 1500f
        )
        var startClicks = 0
        var reportClicks = 0
        var isModelLoaded by mutableStateOf(true)
        var lastSession by mutableStateOf<ScanSessionEntity?>(session)

        activityRule.scenario.onActivity { activity ->
            activity.setContent {
                RoadLensTheme {
                    PreScanDashboard(
                        isModelLoaded = isModelLoaded,
                        lastSession = lastSession,
                        lastSessionHazards = 5,
                        lastSessionPotholes = 2,
                        lastSessionCracks = 3,
                        onStartScan = { startClicks++ },
                        onViewReport = { reportClicks++ }
                    )
                }
            }
        }
        assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "YOLO11n Ready"))
        activityRule.scenario.onActivity {
            assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Start New Scan"))
            assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("View in Reports ›"))
        }
        assertEquals(1, startClicks)
        assertEquals(1, reportClicks)

        isModelLoaded = false
        lastSession = null
        assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Model Offline"))
        activityRule.scenario.onActivity {
            assertTrue(ComposeSemanticsTestHelper.hasText("No previous scan recorded yet."))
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
