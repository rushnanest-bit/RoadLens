package com.roadlens.app.ui.screens

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.roadlens.app.ai.RoadDefectDetector
import com.roadlens.app.data.local.RoadLensDatabase
import com.roadlens.app.data.repository.RoadInspectionRepository
import com.roadlens.app.domain.model.DetectionResult
import com.roadlens.app.domain.model.RoadDetection
import com.roadlens.app.ui.theme.RoadLensTheme
import com.roadlens.app.ui.viewmodel.OverviewMetricsUiState
import com.roadlens.app.ui.viewmodel.ReportViewModel
import com.roadlens.app.ui.viewmodel.ScanScreenUiState
import com.roadlens.app.ui.viewmodel.ScanViewModel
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
                        onChooseVideo = {}
                    )
                }
            }
        }
    }
}
