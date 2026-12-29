package com.roadlens.app.ui.components

import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.roadlens.app.ai.RoadDefectDetector
import com.roadlens.app.data.local.RoadLensDatabase
import com.roadlens.app.data.repository.RoadInspectionRepository
import com.roadlens.app.domain.model.DetectionResult
import com.roadlens.app.domain.model.RoadDetection
import com.roadlens.app.domain.model.VideoDefectRecord
import com.roadlens.app.ui.ComposeSemanticsTestHelper
import com.roadlens.app.ui.theme.RoadLensTheme
import com.roadlens.app.ui.viewmodel.ScanViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Direct Composable mounting and interaction tests for VideoScanSection and VideoDetectionsListSection.
 */
@RunWith(AndroidJUnit4::class)
class MediaSectionsComposeTest {

    @get:Rule
    val activityRule = ActivityScenarioRule(ComponentActivity::class.java)

    private val fakeDetector = object : RoadDefectDetector {
        override fun isModelLoaded(): Boolean = true
        override fun detect(bitmap: Bitmap): DetectionResult = DetectionResult(bitmap, emptyList())
        override fun detectOnly(bitmap: Bitmap): List<RoadDetection> = emptyList()
        override fun close() {}
    }

    @Test
    fun testVideoDetectionsListSection_directComposition() {
        val records = listOf(
            VideoDefectRecord(
                id = 1,
                className = "Pothole",
                classIndex = 3,
                confidence = 0.95f,
                timestampMs = 1500L,
                timeFormatted = "01:23",
                left = 10f,
                top = 10f,
                right = 100f,
                bottom = 100f,
                normLeft = 0.1f,
                normTop = 0.1f,
                normRight = 0.3f,
                normBottom = 0.3f
            )
        )
        var seekedTo: Long? = null

        activityRule.scenario.onActivity { activity ->
            activity.setContent {
                RoadLensTheme {
                    VideoDetectionsListSection(
                        defectTimeline = records,
                        currentTimeMs = 1500L,
                        onSeekTo = { seekedTo = it }
                    )
                }
            }
        }
        ComposeSemanticsTestHelper.waitForIdle()
        activityRule.scenario.onActivity {
            assertTrue(ComposeSemanticsTestHelper.hasText("Pothole", substring = true))
            assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("01:23", substring = true))
        }
        ComposeSemanticsTestHelper.waitForIdle()
        assertEquals(1500L, seekedTo)
    }

    @Test
    fun testVideoScanSection_emptyStateAndChooseVideoCallback() {
        var chooseVideoClicked = false

        activityRule.scenario.onActivity { activity ->
            val db = RoadLensDatabase.getInstance(activity)
            val repo = RoadInspectionRepository(db)
            val viewModel = ScanViewModel(fakeDetector, repo)

            activity.setContent {
                RoadLensTheme {
                    val uiState by viewModel.uiState.collectAsState()
                    Column {
                        VideoScanSection(
                            videoState = uiState.videoState,
                            viewModel = viewModel,
                            detector = fakeDetector,
                            onChooseVideo = { chooseVideoClicked = true }
                        )
                    }
                }
            }
        }
        ComposeSemanticsTestHelper.waitForIdle()
        activityRule.scenario.onActivity {
            assertTrue(ComposeSemanticsTestHelper.hasText("Select Road Video from Gallery"))
            assertFalse(ComposeSemanticsTestHelper.hasText("Play"))
            assertFalse(ComposeSemanticsTestHelper.hasText("Reset"))
            assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Select Road Video from Gallery"))
        }
        ComposeSemanticsTestHelper.waitForIdle()
        assertTrue(chooseVideoClicked)
    }

    @Test
    fun testVideoScanSection_selectedVideoControlsAndTimeline() {
        lateinit var viewModel: ScanViewModel

        activityRule.scenario.onActivity { activity ->
            val db = RoadLensDatabase.getInstance(activity)
            val repo = RoadInspectionRepository(db)
            viewModel = ScanViewModel.createForDatasetLabTesting(fakeDetector, repo)
            viewModel.selectVideo(Uri.EMPTY)

            activity.setContent {
                RoadLensTheme {
                    val uiState by viewModel.uiState.collectAsState()
                    Column {
                        VideoScanSection(
                            videoState = uiState.videoState,
                            viewModel = viewModel,
                            detector = fakeDetector,
                            onChooseVideo = {}
                        )
                    }
                }
            }
        }
        assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Select Road Video from Gallery"))
        Thread.sleep(450L)

        activityRule.scenario.onActivity {
            viewModel.updatePlaybackPosition(isPlaying = false, currentMs = 4000L, durationMs = 10000L)
            viewModel.processAnalyzedFrame(
                detections = listOf(RoadDetection(3, "Pothole", 0.91f, 10f, 10f, 80f, 80f, 640, 640)),
                frameTimeMs = 4000L
            )
        }
        assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "00:04"))

        activityRule.scenario.onActivity {
            assertTrue(ComposeSemanticsTestHelper.hasText("00:10"))
            assertTrue(ComposeSemanticsTestHelper.hasText("Play"))
            assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Play"))
        }
        assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Pause"))
        assertTrue(viewModel.uiState.value.videoState.isPlaying)

        activityRule.scenario.onActivity {
            assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("+3s"))
        }
        ComposeSemanticsTestHelper.waitForIdle()
        assertEquals(7000L, viewModel.uiState.value.videoState.seekToTargetMs)

        activityRule.scenario.onActivity {
            assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("-3s"))
        }
        ComposeSemanticsTestHelper.waitForIdle()
        assertEquals(4000L, viewModel.uiState.value.videoState.seekToTargetMs)

        activityRule.scenario.onActivity {
            assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Reset"))
        }
        ComposeSemanticsTestHelper.waitForIdle()
        assertEquals(0L, viewModel.uiState.value.videoState.currentPositionMs)
        assertTrue(viewModel.uiState.value.videoState.defectTimeline.isEmpty())
    }
}
