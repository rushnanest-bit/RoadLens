package com.roadlens.app.ui.screens

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.core.graphics.createBitmap
import androidx.room.Room
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.roadlens.app.data.local.RoadLensDatabase
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import com.roadlens.app.data.repository.RoadInspectionRepository
import com.roadlens.app.domain.model.DefectSeverity
import com.roadlens.app.domain.model.RoadDefectClass
import com.roadlens.app.ui.ComposeSemanticsTestHelper
import com.roadlens.app.ui.components.ReviewQueueCard
import com.roadlens.app.ui.theme.RoadLensTheme
import com.roadlens.app.ui.viewmodel.ReviewFilter
import com.roadlens.app.ui.viewmodel.ReviewUiState
import com.roadlens.app.ui.viewmodel.ReviewViewModel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream

/**
 * Instrumented Compose UI tests for Stage 1 ReviewScreen queue, filters, counts,
 * effective/original classification rendering, missing metadata resilience, and states.
 */
@RunWith(AndroidJUnit4::class)
class ReviewScreenComposeTest {

    @get:Rule
    val activityRule = ActivityScenarioRule(ComponentActivity::class.java)

    @Test
    fun testReviewScreen_filtersCountsEffectiveLabelsAndMissingMetadata() {
        lateinit var db: RoadLensDatabase
        lateinit var reviewVm: ReviewViewModel
        lateinit var evidenceFile: File
        val clickedIds = mutableListOf<Long>()

        activityRule.scenario.onActivity { activity ->
            evidenceFile = File(activity.cacheDir, "rev_thumb_${System.nanoTime()}.png")
            val bmp = createBitmap(32, 32)
            FileOutputStream(evidenceFile).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bmp.recycle()

            db = Room.inMemoryDatabaseBuilder(activity, RoadLensDatabase::class.java)
                .allowMainThreadQueries()
                .build()
            runBlocking {
                db.scanSessionDao().insertSession(
                    ScanSessionEntity("rev-s1", "Truck-1", "Route 1", 1000L, 2000L, "COMPLETED")
                )
                db.detectionEventDao().insertEvents(
                    listOf(
                        // Pending relabelled: AI was Longitudinal Crack (D00), reviewed as Pothole (D40), HIGH severity, valid image & GPS
                        DetectionEventEntity(
                            eventId = 1L,
                            sessionId = "rev-s1",
                            capturedAt = 3000L,
                            classId = 0,
                            className = "Longitudinal Crack (D00)",
                            confidence = 0.91f,
                            left = 10f,
                            top = 10f,
                            right = 50f,
                            bottom = 50f,
                            latitude = 12.9716,
                            longitude = 77.5946,
                            locationSource = "GPS",
                            evidencePath = evidenceFile.absolutePath,
                            reviewStatus = "PENDING",
                            finalClassId = 3,
                            reviewerClass = "Pothole (D40)",
                            severity = "HIGH"
                        ),
                        // Pending unlabelled, missing evidence and missing GPS
                        DetectionEventEntity(
                            eventId = 2L,
                            sessionId = "rev-s1",
                            capturedAt = 2000L,
                            classId = 1,
                            className = "Transverse Crack (D10)",
                            confidence = 0.78f,
                            left = 15f,
                            top = 15f,
                            right = 45f,
                            bottom = 45f,
                            latitude = null,
                            longitude = null,
                            evidencePath = null,
                            originalEvidencePath = null,
                            reviewStatus = "PENDING",
                            severity = "LOW"
                        ),
                        // Confirmed Alligator Crack
                        DetectionEventEntity(
                            eventId = 3L,
                            sessionId = "rev-s1",
                            capturedAt = 1500L,
                            classId = 2,
                            className = "Alligator Crack (D20)",
                            confidence = 0.85f,
                            left = 20f,
                            top = 20f,
                            right = 60f,
                            bottom = 60f,
                            reviewStatus = "CONFIRMED",
                            severity = "CRITICAL"
                        ),
                        // Dismissed Pothole
                        DetectionEventEntity(
                            eventId = 4L,
                            sessionId = "rev-s1",
                            capturedAt = 1000L,
                            classId = 3,
                            className = "Pothole (D40)",
                            confidence = 0.64f,
                            left = 5f,
                            top = 5f,
                            right = 35f,
                            bottom = 35f,
                            reviewStatus = "DISMISSED"
                        )
                    )
                )
            }

            val repo = RoadInspectionRepository(db)
            reviewVm = ReviewViewModel(repo)

            activity.setContent {
                RoadLensTheme {
                    ReviewScreen(
                        viewModel = reviewVm,
                        onDetectionClick = { clickedIds.add(it.eventId) }
                    )
                }
            }
        }

        try {
            // 1-2. Default filter is Pending and all 4 status filter counts appear accurately
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Pending (2)"))
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Pothole (D40)"))
            assertEquals(ReviewFilter.PENDING, reviewVm.uiState.value.statusFilter)
            activityRule.scenario.onActivity {
                assertTrue(ComposeSemanticsTestHelper.hasText("Confirmed (1)"))
                assertTrue(ComposeSemanticsTestHelper.hasText("Dismissed (1)"))
                assertTrue(ComposeSemanticsTestHelper.hasText("All (4)"))
                // 7-9. Effective & original labels + missing GPS/image rendered safely
                assertTrue(ComposeSemanticsTestHelper.hasText("Pothole (D40)"))
                assertTrue(ComposeSemanticsTestHelper.hasText("Original AI: Longitudinal Crack (D00)"))
                assertTrue(ComposeSemanticsTestHelper.hasText("Relabelled"))
                assertTrue(ComposeSemanticsTestHelper.hasText("Severity: HIGH"))
                assertTrue(ComposeSemanticsTestHelper.hasText("GPS 12.9716, 77.5946"))
                assertTrue(ComposeSemanticsTestHelper.hasText("Transverse Crack (D10)"))
                assertTrue(ComposeSemanticsTestHelper.hasText("Location unavailable (UNLOCATED)"))
                assertTrue(ComposeSemanticsTestHelper.hasText("No image"))
                assertTrue(!ComposeSemanticsTestHelper.hasText("Alligator Crack (D20)"))
                assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Pothole (D40)"))
            }
            assertEquals(listOf(1L), clickedIds)
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Defect Inspection"))
            activityRule.scenario.onActivity {
                assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Close"))
            }
            assertTrue(ComposeSemanticsTestHelper.waitUntilTextGone(activityRule, "Defect Inspection"))
            assertEquals(ReviewFilter.PENDING, reviewVm.uiState.value.statusFilter)

            // 3. Selecting each status filter updates ViewModel and queue
            activityRule.scenario.onActivity { assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Confirmed (1)")) }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Alligator Crack (D20)"))
            assertEquals(ReviewFilter.CONFIRMED, reviewVm.uiState.value.statusFilter)

            activityRule.scenario.onActivity { assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Dismissed (1)")) }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Pothole (D40)"))
            assertEquals(ReviewFilter.DISMISSED, reviewVm.uiState.value.statusFilter)

            activityRule.scenario.onActivity { assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("All (4)")) }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Showing 4 detections"))
            assertEquals(ReviewFilter.ALL, reviewVm.uiState.value.statusFilter)

            // Switch back to Pending and apply Classification + Severity filters
            activityRule.scenario.onActivity { assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Pending (2)")) }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Showing 2 detections"))

            // 4. Classification filter: D40 - Pothole matches relabelled event 1, hides event 2
            activityRule.scenario.onActivity { assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("All Classes")) }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "D40 – Pothole"))
            activityRule.scenario.onActivity { assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("D40 – Pothole")) }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Showing 1 detection"))
            assertEquals(RoadDefectClass.POTHOLE, reviewVm.uiState.value.classFilter)

            // 11. Counts remain independent of optional filters
            activityRule.scenario.onActivity {
                assertTrue(ComposeSemanticsTestHelper.hasText("Pending (2)"))
                assertTrue(ComposeSemanticsTestHelper.hasText("Confirmed (1)"))
                assertTrue(ComposeSemanticsTestHelper.hasText("Dismissed (1)"))
                assertTrue(ComposeSemanticsTestHelper.hasText("All (4)"))
                assertTrue(!ComposeSemanticsTestHelper.hasText("Transverse Crack (D10)"))
            }

            // 5-6. Combine with Severity filter: LOW + D40 -> empty combination state, counts unchanged
            activityRule.scenario.onActivity { assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("All Severities")) }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "LOW"))
            activityRule.scenario.onActivity { assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("LOW")) }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "No matching detections"))
            assertEquals(DefectSeverity.LOW, reviewVm.uiState.value.severityFilter)
            activityRule.scenario.onActivity {
                assertTrue(ComposeSemanticsTestHelper.hasText("Pending (2)"))
                assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Clear filters"))
            }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Showing 2 detections"))
            assertNull(reviewVm.uiState.value.classFilter)
            assertNull(reviewVm.uiState.value.severityFilter)
            assertEquals(ReviewFilter.PENDING, reviewVm.uiState.value.statusFilter)
        } finally {
            db.close()
            evidenceFile.delete()
        }
    }

    @Test
    fun testReviewScreen_emptyStatesAcrossAllStatuses_plusLoadingAndErrorRetry() {
        lateinit var db: RoadLensDatabase
        lateinit var reviewVm: ReviewViewModel

        activityRule.scenario.onActivity { activity ->
            db = Room.inMemoryDatabaseBuilder(activity, RoadLensDatabase::class.java)
                .allowMainThreadQueries()
                .build()
            val repo = RoadInspectionRepository(db)
            reviewVm = ReviewViewModel(repo)

            activity.setContent {
                RoadLensTheme {
                    ReviewScreen(viewModel = reviewVm)
                }
            }
        }

        try {
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "No pending detections"))

            activityRule.scenario.onActivity { assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Confirmed (0)")) }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "No confirmed detections"))

            activityRule.scenario.onActivity { assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Dismissed (0)")) }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "No dismissed detections"))

            activityRule.scenario.onActivity { assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("All (0)")) }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "No detections recorded"))
        } finally {
            db.close()
        }

        // Loading and Error+Retry UI states
        var retryClicks = 0
        activityRule.scenario.onActivity { activity ->
            activity.setContent {
                RoadLensTheme {
                    ReviewScreenContent(
                        uiState = ReviewUiState(isQueueLoading = true),
                        onStatusFilterSelected = {},
                        onClassFilterSelected = {},
                        onSeverityFilterSelected = {},
                        onClearOptionalFilters = {},
                        onRetry = {},
                        onDismissError = {},
                        onDetectionClick = {}
                    )
                }
            }
        }
        assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Loading review queue..."))

        activityRule.scenario.onActivity { activity ->
            activity.setContent {
                RoadLensTheme {
                    ReviewScreenContent(
                        uiState = ReviewUiState(
                            isQueueLoading = false,
                            errorMessage = "Database unavailable"
                        ),
                        onStatusFilterSelected = {},
                        onClassFilterSelected = {},
                        onSeverityFilterSelected = {},
                        onClearOptionalFilters = {},
                        onRetry = { retryClicks++ },
                        onDismissError = {},
                        onDetectionClick = {}
                    )
                }
            }
        }
        assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Unable to load review queue"))
        activityRule.scenario.onActivity {
            assertTrue(ComposeSemanticsTestHelper.hasText("Database unavailable"))
            assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Retry"))
        }
        assertEquals(1, retryClicks)
    }

    @Test
    fun testReviewScreen_separatesInfoNoticeFromQueueErrorRetryBanner() {
        val sampleQueue = listOf(
            DetectionEventEntity(
                eventId = 1L,
                sessionId = "s-banner",
                capturedAt = 1000L,
                classId = 3,
                className = "Pothole (D40)",
                confidence = 0.9f,
                left = 10f,
                top = 10f,
                right = 50f,
                bottom = 50f,
                reviewStatus = "PENDING"
            )
        )
        var retryClicks = 0
        var dismissClicks = 0

        // 1. Informational notice displays Dismiss without Retry and never calls onRetry
        activityRule.scenario.onActivity { activity ->
            activity.setContent {
                RoadLensTheme {
                    ReviewScreenContent(
                        uiState = ReviewUiState(
                            queue = sampleQueue,
                            isQueueLoading = false,
                            feedbackMessage = "Selected defect is no longer available for review."
                        ),
                        onStatusFilterSelected = {},
                        onClassFilterSelected = {},
                        onSeverityFilterSelected = {},
                        onClearOptionalFilters = {},
                        onRetry = { retryClicks++ },
                        onDismissError = { dismissClicks++ },
                        onDetectionClick = {}
                    )
                }
            }
        }
        assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Selected defect is no longer available for review."))
        activityRule.scenario.onActivity {
            assertTrue(!ComposeSemanticsTestHelper.hasText("Retry"))
            assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Dismiss"))
        }
        assertEquals(0, retryClicks)
        assertEquals(1, dismissClicks)

        // 2. Genuine queue-loading error with non-empty queue still displays ErrorBanner with working Retry
        activityRule.scenario.onActivity { activity ->
            activity.setContent {
                RoadLensTheme {
                    ReviewScreenContent(
                        uiState = ReviewUiState(
                            queue = sampleQueue,
                            isQueueLoading = false,
                            errorMessage = "Transient queue error"
                        ),
                        onStatusFilterSelected = {},
                        onClassFilterSelected = {},
                        onSeverityFilterSelected = {},
                        onClearOptionalFilters = {},
                        onRetry = { retryClicks++ },
                        onDismissError = {},
                        onDetectionClick = {}
                    )
                }
            }
        }
        assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Transient queue error"))
        activityRule.scenario.onActivity {
            assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Retry"))
        }
        assertEquals(1, retryClicks)
    }

    @Test
    fun testReviewQueueCard_rendersLocationSourceAndValidatesCoordinates() {
        val base = DetectionEventEntity(
            eventId = 10L,
            sessionId = "rev-card-s1",
            capturedAt = 5000L,
            classId = 3,
            className = "Pothole (D40)",
            confidence = 0.90f,
            left = 10f,
            top = 10f,
            right = 50f,
            bottom = 50f,
            reviewStatus = "PENDING"
        )
        val cards = listOf(
            base.copy(eventId = 11L, locationSource = "GPS", latitude = 12.9716, longitude = 77.5946),
            base.copy(eventId = 12L, locationSource = "DEMO_FIXTURE", latitude = 13.0827, longitude = 80.2707),
            base.copy(eventId = 13L, locationSource = "UNLOCATED", latitude = 13.0827, longitude = 80.2707),
            base.copy(eventId = 14L, locationSource = "DEMO_FIXTURE", latitude = Double.NaN, longitude = 80.2707)
        )

        activityRule.scenario.onActivity { activity ->
            activity.setContent {
                RoadLensTheme {
                    androidx.compose.foundation.layout.Column {
                        cards.forEach { card ->
                            ReviewQueueCard(event = card, onClick = {})
                        }
                    }
                }
            }
        }
        assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "GPS 12.9716, 77.5946"))
        activityRule.scenario.onActivity {
            assertTrue(ComposeSemanticsTestHelper.hasText("DEMO_FIXTURE 13.0827, 80.2707"))
            assertTrue(ComposeSemanticsTestHelper.hasText("Location unavailable (UNLOCATED)"))
            assertTrue(ComposeSemanticsTestHelper.hasText("Location unavailable (DEMO_FIXTURE)"))
        }
    }
}
