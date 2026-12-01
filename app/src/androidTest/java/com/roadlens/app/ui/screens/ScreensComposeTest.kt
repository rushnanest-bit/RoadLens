package com.roadlens.app.ui.screens

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.room.Room
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.roadlens.app.ai.RoadDefectDetector
import com.roadlens.app.data.local.RoadLensDatabase
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import com.roadlens.app.data.repository.RoadInspectionRepository
import com.roadlens.app.domain.model.DetectionResult
import com.roadlens.app.domain.model.RoadDetection
import com.roadlens.app.ui.ComposeSemanticsTestHelper
import com.roadlens.app.ui.theme.RoadLensTheme
import com.roadlens.app.ui.viewmodel.CameraScanUiState
import com.roadlens.app.ui.viewmodel.OverviewMetricsUiState
import com.roadlens.app.ui.viewmodel.ReportViewModel
import com.roadlens.app.ui.viewmodel.ScanScreenUiState
import com.roadlens.app.ui.viewmodel.ScanViewModel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Direct Composable mounting tests for top-level RoadLens screens.
 */
@RunWith(AndroidJUnit4::class)
class ScreensComposeTest {

    @get:Rule
    val activityRule = ActivityScenarioRule(ComponentActivity::class.java)

    private val fakeDetector = object : RoadDefectDetector {
        override fun isModelLoaded(): Boolean = true
        override fun detect(bitmap: android.graphics.Bitmap): DetectionResult = DetectionResult(bitmap, emptyList())
        override fun detectOnly(bitmap: android.graphics.Bitmap): List<RoadDetection> = emptyList()
        override fun close() {}
    }

    @Test
    fun testSplashScreen_directComposition() {
        activityRule.scenario.onActivity { activity ->
            activity.setContent {
                RoadLensTheme {
                    SplashScreen()
                }
            }
        }
    }

    @Test
    fun testPlaceholderScreen_directComposition() {
        activityRule.scenario.onActivity { activity ->
            activity.setContent {
                RoadLensTheme {
                    PlaceholderScreen(
                        title = "Analytics",
                        description = "Detailed fleet reporting"
                    )
                }
            }
        }
    }

    @Test
    fun testHomeScreen_directComposition() {
        val metrics = OverviewMetricsUiState(
            totalScans = 15,
            roadHazards = 60,
            potholes = 10,
            pendingReview = 5
        )
        activityRule.scenario.onActivity { activity ->
            activity.setContent {
                RoadLensTheme {
                    HomeScreen(
                        metrics = metrics,
                        onStartScan = {}
                    )
                }
            }
        }
    }

    @Test
    fun testReportScreen_directComposition() {
        activityRule.scenario.onActivity { activity ->
            val db = RoadLensDatabase.getInstance(activity)
            val repo = RoadInspectionRepository(db)
            val reportViewModel = ReportViewModel(repo)

            activity.setContent {
                RoadLensTheme {
                    ReportScreen(
                        viewModel = reportViewModel
                    )
                }
            }
        }
    }

    @Test
    fun testReportScreen_populatedSessionsOpenAndDismissDetailDialog() {
        lateinit var db: RoadLensDatabase
        activityRule.scenario.onActivity { activity ->
            db = Room.inMemoryDatabaseBuilder(activity, RoadLensDatabase::class.java)
                .allowMainThreadQueries()
                .build()
            runBlocking {
                db.scanSessionDao().insertSession(
                    ScanSessionEntity(
                        sessionId = "rep-1",
                        vehicleLabel = "Truck-A",
                        routeLabel = "Route 1",
                        startLocation = "Gate 1",
                        stopLocation = "Depot",
                        startedAt = 1000L,
                        endedAt = 5000L,
                        status = "COMPLETED"
                    )
                )
                db.scanSessionDao().insertSession(
                    ScanSessionEntity(
                        sessionId = "rep-2",
                        vehicleLabel = "Van-B",
                        routeLabel = "Route 2",
                        startedAt = 6000L,
                        status = "ACTIVE"
                    )
                )
                db.detectionEventDao().insertEvents(
                    listOf(
                        DetectionEventEntity(
                            sessionId = "rep-1",
                            capturedAt = 2000L,
                            classId = 3,
                            className = "Pothole",
                            confidence = 0.91f,
                            left = 10f,
                            top = 10f,
                            right = 50f,
                            bottom = 50f
                        ),
                        DetectionEventEntity(
                            sessionId = "rep-1",
                            capturedAt = 3000L,
                            classId = 0,
                            className = "Longitudinal Crack",
                            confidence = 0.84f,
                            left = 20f,
                            top = 20f,
                            right = 60f,
                            bottom = 60f
                        )
                    )
                )
            }
            val repo = RoadInspectionRepository(db)
            val reportViewModel = ReportViewModel(repo)

            activity.setContent {
                RoadLensTheme {
                    ReportScreen(viewModel = reportViewModel)
                }
            }
        }

        try {
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Truck-A"))

            activityRule.scenario.onActivity {
                assertTrue(ComposeSemanticsTestHelper.hasText("Van-B"))
                assertTrue(ComposeSemanticsTestHelper.hasText("Export CSV"))
                assertTrue(ComposeSemanticsTestHelper.hasText("Gate 1 → Depot"))
                assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Truck-A"))
            }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Close"))

            activityRule.scenario.onActivity {
                assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Close"))
            }
            assertTrue(ComposeSemanticsTestHelper.waitUntilTextGone(activityRule, "Close"))
        } finally {
            db.close()
        }
    }

    @Test
    fun testScanScreen_directComposition() {
        activityRule.scenario.onActivity { activity ->
            val db = RoadLensDatabase.getInstance(activity)
            val repo = RoadInspectionRepository(db)
            val scanViewModel = ScanViewModel(fakeDetector, repo)

            activity.setContent {
                RoadLensTheme {
                    ScanScreen(
                        uiState = ScanScreenUiState(),
                        viewModel = scanViewModel,
                        detector = fakeDetector,
                        onChooseImage = {},
                        onChooseVideo = {},
                        scannerContent = { _, _, _ ->
                            androidx.compose.material3.Text("Fake Camera Scanner")
                        }
                    )
                }
            }
        }
        assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Live Fleet Scan"))
        activityRule.scenario.onActivity {
            assertTrue(ComposeSemanticsTestHelper.hasText("Dataset Lab"))
            assertTrue(ComposeSemanticsTestHelper.hasText("Start New Scan"))
        }
    }

    @Test
    fun testScanScreen_activeScanningUsesInjectedScannerContentWithoutCameraX() {
        activityRule.scenario.onActivity { activity ->
            val db = RoadLensDatabase.getInstance(activity)
            val repo = RoadInspectionRepository(db)
            val scanViewModel = ScanViewModel(fakeDetector, repo)

            activity.setContent {
                RoadLensTheme {
                    ScanScreen(
                        uiState = ScanScreenUiState(
                            cameraState = CameraScanUiState(isScanning = true, isPaused = false, statusMessage = "Scanning live")
                        ),
                        viewModel = scanViewModel,
                        detector = fakeDetector,
                        onChooseImage = {},
                        onChooseVideo = {},
                        scannerContent = { _, _, _ ->
                            androidx.compose.material3.Text("Fake Camera Scanner")
                        }
                    )
                }
            }
        }
        assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Fake Camera Scanner"))
        activityRule.scenario.onActivity {
            assertTrue(ComposeSemanticsTestHelper.hasText("Pause Scan"))
            assertTrue(ComposeSemanticsTestHelper.hasText("Stop Scan"))
        }
    }
}
