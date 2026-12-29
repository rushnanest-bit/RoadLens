package com.roadlens.app.ui.components

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.roadlens.app.ai.RoadDefectDetector
import com.roadlens.app.data.local.RoadLensDatabase
import com.roadlens.app.data.repository.RoadInspectionRepository
import com.roadlens.app.domain.model.DatasetLabSubMode
import com.roadlens.app.domain.model.DetectionResult
import com.roadlens.app.domain.model.RoadDetection
import com.roadlens.app.ui.ComposeSemanticsTestHelper
import com.roadlens.app.ui.theme.RoadLensTheme
import com.roadlens.app.ui.viewmodel.CameraScanUiState
import com.roadlens.app.ui.viewmodel.ImageScanUiState
import com.roadlens.app.ui.viewmodel.ScanViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Direct Composable mounting tests for interactive scanning sections.
 */
@RunWith(AndroidJUnit4::class)
class ScanningSectionsComposeTest {

    @get:Rule
    val activityRule = ActivityScenarioRule(ComponentActivity::class.java)

    private val fakeDetector = object : RoadDefectDetector {
        override fun isModelLoaded(): Boolean = true
        override fun detect(bitmap: Bitmap): DetectionResult = DetectionResult(bitmap, emptyList())
        override fun detectOnly(bitmap: Bitmap): List<RoadDetection> = emptyList()
        override fun close() {}
    }

    @Test
    fun testCameraScanSection_directComposition() {
        var fakeScannerMounted = false
        var observedScanningActive: Boolean? = null
        activityRule.scenario.onActivity { activity ->
            val db = RoadLensDatabase.getInstance(activity)
            val repo = RoadInspectionRepository(db)
            val scanViewModel = ScanViewModel(fakeDetector, repo)

            activity.setContent {
                RoadLensTheme {
                    CameraScanSection(
                        cameraState = CameraScanUiState(
                            isScanning = true,
                            isPaused = true,
                            statusMessage = "Paused",
                            totalDetectionsInSession = 10,
                            potholesInSession = 4,
                            cracksInSession = 6,
                            liveDetections = listOf(
                                RoadDetection(3, "Pothole", 0.9f, 10f, 10f, 80f, 80f, 640, 640)
                            )
                        ),
                        viewModel = scanViewModel,
                        detector = fakeDetector,
                        scannerContent = { _, isScanningActive, _ ->
                            fakeScannerMounted = true
                            observedScanningActive = isScanningActive
                            androidx.compose.material3.Text("Fake Camera Preview")
                        }
                    )
                }
            }
        }
        assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Fake Camera Preview"))
        assertTrue(fakeScannerMounted)
        assertEquals(false, observedScanningActive)
        assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Resume Scan"))
        activityRule.scenario.onActivity {
            assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Stop Scan"))
        }
        assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Complete Scan Session"))
        activityRule.scenario.onActivity {
            assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Cancel"))
        }
    }

    @Test
    fun testImageScanSection_directComposition() {
        activityRule.scenario.onActivity { activity ->
            activity.setContent {
                RoadLensTheme {
                    ImageScanSection(
                        imageState = ImageScanUiState(
                            isScanning = false,
                            statusMessage = "Test image analysis"
                        ),
                        onChooseImage = {}
                    )
                }
            }
        }
    }

    @Test
    fun testDatasetLabSection_switchesBetweenImageAndVideoTabs() {
        lateinit var scanViewModel: ScanViewModel
        activityRule.scenario.onActivity { activity ->
            val db = RoadLensDatabase.getInstance(activity)
            val repo = RoadInspectionRepository(db)
            scanViewModel = ScanViewModel.createForDatasetLabTesting(fakeDetector, repo)

            activity.setContent {
                val state by scanViewModel.uiState.collectAsState()
                RoadLensTheme {
                    DatasetLabSection(
                        uiState = state,
                        viewModel = scanViewModel,
                        detector = fakeDetector,
                        onChooseImage = {},
                        onChooseVideo = {}
                    )
                }
            }
        }
        assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Dataset Lab & Indoor Benchmarks"))
        activityRule.scenario.onActivity {
            assertTrue(ComposeSemanticsTestHelper.clickNodeWithText(DatasetLabSubMode.VIDEO.title))
        }
        assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Select Road Video from Gallery"))
        assertEquals(DatasetLabSubMode.VIDEO, scanViewModel.uiState.value.labSubMode)
    }
}
