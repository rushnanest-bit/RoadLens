package com.roadlens.app.ui.components

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.roadlens.app.domain.model.VideoDefectRecord
import com.roadlens.app.ui.theme.RoadLensTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Direct Composable mounting test for VideoDetectionsListSection.
 */
@RunWith(AndroidJUnit4::class)
class MediaSectionsComposeTest {

    @get:Rule
    val activityRule = ActivityScenarioRule(ComponentActivity::class.java)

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

        activityRule.scenario.onActivity { activity ->
            activity.setContent {
                RoadLensTheme {
                    VideoDetectionsListSection(
                        defectTimeline = records,
                        currentTimeMs = 1500L,
                        onSeekTo = {}
                    )
                }
            }
        }
    }
}
