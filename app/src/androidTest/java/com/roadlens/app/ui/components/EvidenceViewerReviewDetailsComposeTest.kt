package com.roadlens.app.ui.components

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ReviewActionEntity
import com.roadlens.app.ui.ComposeSemanticsTestHelper
import com.roadlens.app.ui.theme.RoadLensTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class EvidenceViewerReviewDetailsComposeTest {

    @get:Rule
    val activityRule = ActivityScenarioRule(ComponentActivity::class.java)

    @Test
    fun pendingDefect_displaysPendingStateAndReviewActionInDarkThemeAndCompactHeight() {
        var clickedEventId: Long? = null
        val pendingEvent = DetectionEventEntity(
            eventId = 42L,
            sessionId = "s-pending",
            capturedAt = 1_700_000_000_000L,
            classId = 3,
            className = "Pothole (D40)",
            confidence = 0.89f,
            left = 10f,
            top = 10f,
            right = 80f,
            bottom = 80f,
            latitude = 12.97160,
            longitude = 77.59460,
            locationSource = "GPS",
            reviewStatus = "PENDING"
        )

        activityRule.scenario.onActivity { activity ->
            activity.setContent {
                RoadLensTheme(darkTheme = true) {
                    Box(modifier = Modifier.height(360.dp)) {
                        EvidenceViewerDialog(
                            event = pendingEvent,
                            onDismiss = {},
                            onReviewDefect = { clickedEventId = it }
                        )
                    }
                }
            }
        }

        assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Review Details"))
        activityRule.scenario.onActivity {
            assertTrue(ComposeSemanticsTestHelper.hasText("Pending"))
            assertTrue(ComposeSemanticsTestHelper.hasText("This defect is awaiting review."))
            assertTrue(ComposeSemanticsTestHelper.hasText("Review This Defect"))
            assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Review This Defect"))
        }
        assertEquals(42L, clickedEventId)
    }

    @Test
    fun confirmedDefect_displaysPersistedReviewDetails() {
        val confirmedEvent = DetectionEventEntity(
            eventId = 51L,
            sessionId = "s-confirmed",
            capturedAt = 1_700_000_000_000L,
            classId = 0,
            className = "Longitudinal Crack (D00)",
            confidence = 0.84f,
            left = 10f,
            top = 10f,
            right = 80f,
            bottom = 80f,
            reviewStatus = "CONFIRMED",
            finalClassId = 3,
            reviewerClass = "Pothole (D40)",
            severity = "HIGH",
            notes = "Confirmed edge failure",
            reviewedAt = 1_700_000_120_000L
        )
        val actions = listOf(
            ReviewActionEntity(
                actionId = 1L,
                eventId = 51L,
                action = "CONFIRMED",
                reviewerLabel = "Inspector-A",
                actionAt = 1_700_000_120_000L
            )
        )

        activityRule.scenario.onActivity { activity ->
            activity.setContent {
                RoadLensTheme {
                    EvidenceViewerDialog(
                        event = confirmedEvent,
                        onDismiss = {},
                        reviewActions = actions,
                        onReviewDefect = {}
                    )
                }
            }
        }

        assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Review Details"))
        activityRule.scenario.onActivity {
            assertTrue(ComposeSemanticsTestHelper.hasText("Confirmed"))
            assertTrue(ComposeSemanticsTestHelper.hasText("Final Reviewed Classification"))
            assertTrue(ComposeSemanticsTestHelper.hasText("Selected Severity"))
            assertTrue(ComposeSemanticsTestHelper.hasText("High"))
            assertTrue(ComposeSemanticsTestHelper.hasText("Reviewer Notes"))
            assertTrue(ComposeSemanticsTestHelper.hasText("Confirmed edge failure"))
            assertTrue(ComposeSemanticsTestHelper.hasText("Reviewed At"))
            assertTrue(ComposeSemanticsTestHelper.hasText("Reviewer"))
            assertTrue(ComposeSemanticsTestHelper.hasText("Inspector-A"))
            assertFalse(ComposeSemanticsTestHelper.hasText("Review This Defect"))
        }
    }

    @Test
    fun dismissedDefect_displaysDismissalDetailsAndHandlesMissingOptionalMetadataSafely() {
        val dismissedWithDetails = DetectionEventEntity(
            eventId = 61L,
            sessionId = "s-dismissed",
            capturedAt = 1_700_000_000_000L,
            classId = 1,
            className = "Transverse Crack (D10)",
            confidence = 0.72f,
            left = 10f,
            top = 10f,
            right = 80f,
            bottom = 80f,
            reviewStatus = "DISMISSED",
            notes = "Tree shadow false positive",
            reviewedAt = 1_700_000_200_000L
        )
        val actions = listOf(
            ReviewActionEntity(
                actionId = 2L,
                eventId = 61L,
                action = "DISMISSED",
                reviewerLabel = "QA-Lead",
                actionAt = 1_700_000_200_000L,
                note = "Tree shadow false positive"
            )
        )

        activityRule.scenario.onActivity { activity ->
            activity.setContent {
                RoadLensTheme {
                    EvidenceViewerDialog(
                        event = dismissedWithDetails,
                        onDismiss = {},
                        reviewActions = actions,
                        onReviewDefect = {}
                    )
                }
            }
        }

        assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Dismissed"))
        activityRule.scenario.onActivity {
            assertTrue(ComposeSemanticsTestHelper.hasText("Dismissed during review"))
            assertTrue(ComposeSemanticsTestHelper.hasText("Tree shadow false positive"))
            assertTrue(ComposeSemanticsTestHelper.hasText("Reviewed At"))
            assertTrue(ComposeSemanticsTestHelper.hasText("QA-Lead"))
            assertFalse(ComposeSemanticsTestHelper.hasText("Review This Defect"))
        }
    }

    @Test
    fun dismissedDefect_withMissingOptionalMetadata_omitsUnavailableFields() {
        val dismissedMinimal = DetectionEventEntity(
            eventId = 62L,
            sessionId = "s-dismissed-min",
            capturedAt = 1_700_000_000_000L,
            classId = 1,
            className = "Transverse Crack (D10)",
            confidence = 0.72f,
            left = 10f,
            top = 10f,
            right = 80f,
            bottom = 80f,
            reviewStatus = "DISMISSED",
            notes = null,
            reviewedAt = null,
            severity = null
        )

        activityRule.scenario.onActivity { activity ->
            activity.setContent {
                RoadLensTheme {
                    EvidenceViewerDialog(
                        event = dismissedMinimal,
                        onDismiss = {},
                        reviewActions = emptyList(),
                        onReviewDefect = {}
                    )
                }
            }
        }

        assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Dismissed during review"))
        activityRule.scenario.onActivity {
            assertTrue(ComposeSemanticsTestHelper.hasText("Dismissed"))
            assertFalse(ComposeSemanticsTestHelper.hasText("Reviewer Notes"))
            assertFalse(ComposeSemanticsTestHelper.hasText("Reviewed At"))
            assertFalse(ComposeSemanticsTestHelper.hasText("Reviewer"))
            assertFalse(ComposeSemanticsTestHelper.hasText("Selected Severity"))
            assertFalse(ComposeSemanticsTestHelper.hasText("Review This Defect"))
        }
    }
}
