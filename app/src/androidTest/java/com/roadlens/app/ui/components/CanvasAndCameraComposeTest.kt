package com.roadlens.app.ui.components

import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.roadlens.app.ai.RoadDefectDetector
import com.roadlens.app.domain.model.DetectionResult
import com.roadlens.app.domain.model.RoadDetection
import com.roadlens.app.ui.theme.RoadLensTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Direct Composable mounting test for LiveVideoDetectorCanvas with safe URI.
 */
@RunWith(AndroidJUnit4::class)
class CanvasAndCameraComposeTest {

    @get:Rule
    val activityRule = ActivityScenarioRule(ComponentActivity::class.java)

    private val fakeDetector = object : RoadDefectDetector {
        override fun isModelLoaded(): Boolean = true
        override fun detect(bitmap: android.graphics.Bitmap): DetectionResult =
            DetectionResult(bitmap, emptyList())
        override fun detectOnly(bitmap: android.graphics.Bitmap): List<RoadDetection> = emptyList()
        override fun close() {}
    }

    @Test
    fun testLiveVideoDetectorCanvas_emptyUriHandledGracefully() {
        activityRule.scenario.onActivity { activity ->
            activity.setContent {
                RoadLensTheme {
                    LiveVideoDetectorCanvas(
                        videoUri = Uri.EMPTY,
                        detector = fakeDetector,
                        isPlaying = false,
                        seekToMs = null,
                        onPlaybackStateChanged = { _, _, _ -> },
                        onFrameAnalyzed = { _, _ -> }
                    )
                }
            }
        }
    }
}
