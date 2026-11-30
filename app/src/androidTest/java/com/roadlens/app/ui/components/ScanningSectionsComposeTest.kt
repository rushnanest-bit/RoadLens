package com.roadlens.app.ui.components

import android.graphics.Bitmap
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
import com.roadlens.app.ui.viewmodel.CameraScanUiState
import com.roadlens.app.ui.viewmodel.ImageScanUiState
import com.roadlens.app.ui.viewmodel.ScanScreenUiState
import com.roadlens.app.ui.viewmodel.ScanViewModel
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
        activityRule.scenario.onActivity { activity ->
            val db = RoadLensDatabase.getInstance(activity)
            val repo = RoadInspectionRepository(db)
            val scanViewModel = ScanViewModel(fakeDetector, repo)

            activity.setContent {
                RoadLensTheme {
                    CameraScanSection(
                        cameraState = CameraScanUiState(
                            isScanning = true,
                            totalDetectionsInSession = 10,
                            potholesInSession = 4,
                            cracksInSession = 6
                        ),
                        viewModel = scanViewModel,
                        detector = fakeDetector
                    )
                }
            }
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
    fun testDatasetLabSection_directComposition() {
        activityRule.scenario.onActivity { activity ->
            val db = RoadLensDatabase.getInstance(activity)
            val repo = RoadInspectionRepository(db)
            val scanViewModel = ScanViewModel(fakeDetector, repo)

            activity.setContent {
                RoadLensTheme {
                    DatasetLabSection(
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
