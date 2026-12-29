package com.roadlens.app.ui.screens

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.room.Room
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.roadlens.app.ai.RoadDefectDetector
import com.roadlens.app.data.local.RoadLensDatabase
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import com.roadlens.app.data.repository.RoadInspectionRepository
import com.roadlens.app.domain.model.DetectionResult
import com.roadlens.app.domain.model.RoadDefectClass
import com.roadlens.app.domain.model.RoadDetection
import com.roadlens.app.domain.util.PermissionHelper
import com.roadlens.app.ui.ComposeSemanticsTestHelper
import com.roadlens.app.ui.RoadLensApp
import com.roadlens.app.ui.theme.RoadLensTheme
import com.roadlens.app.ui.viewmodel.DemoModeViewModel
import com.roadlens.app.ui.viewmodel.MapViewModel
import com.roadlens.app.ui.viewmodel.ReportViewModel
import com.roadlens.app.ui.viewmodel.ReviewFilter
import com.roadlens.app.ui.viewmodel.ReviewViewModel
import com.roadlens.app.ui.viewmodel.ScanViewModel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.maplibre.android.MapLibre

@RunWith(AndroidJUnit4::class)
class ViewerToReviewNavigationComposeTest {

    @get:Rule
    val activityRule = ActivityScenarioRule(ComponentActivity::class.java)

    private val fakeDetector = object : RoadDefectDetector {
        override fun isModelLoaded(): Boolean = true
        override fun detect(bitmap: Bitmap): DetectionResult = DetectionResult(bitmap, emptyList())
        override fun detectOnly(bitmap: Bitmap): List<RoadDetection> = emptyList()
        override fun close() {}
    }

    @Test
    fun reportAndMap_reviewThisDefect_opensExactEventAndRefreshesViewerAfterReview() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val packageName = instrumentation.targetContext.packageName
        PermissionHelper.REQUIRED_SCAN_PERMISSIONS.forEach { permission ->
            instrumentation.uiAutomation.grantRuntimePermission(packageName, permission)
        }

        lateinit var db: RoadLensDatabase
        lateinit var mapVm: MapViewModel
        lateinit var reportVm: ReportViewModel
        lateinit var reviewVm: ReviewViewModel
        lateinit var reportTarget: DetectionEventEntity
        lateinit var mapTarget: DetectionEventEntity

        activityRule.scenario.onActivity { activity ->
            MapLibre.getInstance(activity)
            db = Room.inMemoryDatabaseBuilder(activity, RoadLensDatabase::class.java)
                .allowMainThreadQueries()
                .build()
            val otherEvent = DetectionEventEntity(
                eventId = 10L,
                sessionId = "s-nav",
                capturedAt = 1_700_000_010_000L,
                classId = 0,
                className = "Longitudinal Crack (D00)",
                confidence = 0.81f,
                left = 10f,
                top = 10f,
                right = 50f,
                bottom = 50f,
                latitude = 12.97100,
                longitude = 77.59400,
                locationSource = "GPS",
                evidencePath = "/missing/other.jpg",
                reviewStatus = "PENDING"
            )
            reportTarget = DetectionEventEntity(
                eventId = 20L,
                sessionId = "s-nav",
                capturedAt = 1_700_000_020_000L,
                classId = 1,
                className = "Transverse Crack (D10)",
                confidence = 0.90f,
                left = 20f,
                top = 20f,
                right = 80f,
                bottom = 80f,
                latitude = 12.97200,
                longitude = 77.59500,
                locationSource = "GPS",
                evidencePath = "/missing/report_target.jpg",
                reviewStatus = "PENDING"
            )
            mapTarget = DetectionEventEntity(
                eventId = 30L,
                sessionId = "s-nav",
                capturedAt = 1_700_000_030_000L,
                classId = 3,
                className = "Pothole (D40)",
                confidence = 0.94f,
                left = 30f,
                top = 30f,
                right = 90f,
                bottom = 90f,
                latitude = 12.97300,
                longitude = 77.59600,
                locationSource = "GPS",
                evidencePath = "/missing/map_target.jpg",
                reviewStatus = "PENDING"
            )
            runBlocking {
                db.scanSessionDao().insertSession(
                    ScanSessionEntity("s-nav", "Patrol-Nav", "Outer Ring Rd", 1_700_000_000_000L, 1_700_000_100_000L, "COMPLETED")
                )
                db.detectionEventDao().insertEvents(listOf(otherEvent, reportTarget, mapTarget))
            }

            val repo = RoadInspectionRepository(db)
            val scanVm = ScanViewModel(fakeDetector, repo)
            mapVm = MapViewModel(repo)
            reportVm = ReportViewModel(repo)
            reviewVm = ReviewViewModel(repo)
            val demoModeVm = DemoModeViewModel((activity.application as com.roadlens.app.RoadLensApplication).getDemoSessionManager())
            val replayVm = com.roadlens.app.ui.viewmodel.DemoVideoReplayViewModel(
                (activity.application as com.roadlens.app.RoadLensApplication).getDemoVideoReplayCoordinator()
            )
            reviewVm.setStatusFilter(ReviewFilter.CONFIRMED)
            reviewVm.setClassFilter(RoadDefectClass.POTHOLE)

            activity.setContent {
                RoadLensTheme {
                    RoadLensApp(
                        viewModel = scanVm,
                        mapViewModel = mapVm,
                        reportViewModel = reportVm,
                        reviewViewModel = reviewVm,
                        demoModeViewModel = demoModeVm,
                        demoVideoReplayViewModel = replayVm,
                        detector = fakeDetector,
                        showSplashInitially = false
                    )
                }
            }
        }

        try {
            // 1. Report -> SessionDetailDialog -> EvidenceViewerDialog for eventId=20 -> Review This Defect
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Road Defect Overview"))
            activityRule.scenario.onActivity { assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Report")) }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Patrol-Nav"))
            activityRule.scenario.onActivity { assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Patrol-Nav")) }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Transverse Crack (D10)"))
            activityRule.scenario.onActivity { assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Transverse Crack (D10)")) }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Review This Defect"))

            activityRule.scenario.onActivity { assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Review This Defect")) }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Defect Inspection"))
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Confirm Defect"))
            assertEquals(20L, reviewVm.uiState.value.selectedEvent?.eventId)
            // Existing Review filters were preserved
            assertEquals(ReviewFilter.CONFIRMED, reviewVm.uiState.value.statusFilter)
            assertEquals(RoadDefectClass.POTHOLE, reviewVm.uiState.value.classFilter)

            // Confirm defect in Review workflow -> close detail -> reopen in Report shows Confirmed details
            activityRule.scenario.onActivity { assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Confirm Defect")) }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Detection confirmed."))
            activityRule.scenario.onActivity { assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Close")) }
            assertTrue(ComposeSemanticsTestHelper.waitUntilTextGone(activityRule, "Defect Inspection"))

            activityRule.scenario.onActivity { assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Report")) }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Transverse Crack (D10)"))
            activityRule.scenario.onActivity { assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Transverse Crack (D10)")) }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Final Reviewed Classification"))
            activityRule.scenario.onActivity {
                assertTrue(ComposeSemanticsTestHelper.hasText("Confirmed"))
                assertTrue(ComposeSemanticsTestHelper.hasText("Reviewed At"))
                assertFalse(ComposeSemanticsTestHelper.hasText("Review This Defect"))
                assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Close Viewer"))
            }
            assertTrue(ComposeSemanticsTestHelper.waitUntilTextGone(activityRule, "Close Viewer"))

            // 2. Map -> select pending hazard 30 -> Review This Defect -> Dismiss -> reopen on Map shows Dismissed
            activityRule.scenario.onActivity { assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Map")) }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "All Hazards"))
            activityRule.scenario.onActivity { mapVm.selectHazard(mapTarget) }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Review This Defect"))
            activityRule.scenario.onActivity { assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Review This Defect")) }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Defect Inspection"))
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Dismiss"))
            assertEquals(30L, reviewVm.uiState.value.selectedEvent?.eventId)

            activityRule.scenario.onActivity { assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Dismiss")) }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Confirm Dismiss"))
            activityRule.scenario.onActivity { assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Confirm Dismiss")) }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Detection dismissed."))
            activityRule.scenario.onActivity { assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Close")) }
            assertTrue(ComposeSemanticsTestHelper.waitUntilTextGone(activityRule, "Defect Inspection"))

            activityRule.scenario.onActivity { assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Map")) }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "All Hazards"))
            activityRule.scenario.onActivity { mapVm.selectHazard(mapTarget) }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Dismissed during review"))
            activityRule.scenario.onActivity {
                assertTrue(ComposeSemanticsTestHelper.hasText("Dismissed"))
                assertFalse(ComposeSemanticsTestHelper.hasText("Review This Defect"))
                assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Close Viewer"))
            }
            assertTrue(ComposeSemanticsTestHelper.waitUntilTextGone(activityRule, "Close Viewer"))

            // 3. Stale non-pending deep-link opens gracefully without Confirm/Dismiss pending actions
            activityRule.scenario.onActivity {
                assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Review"))
                reviewVm.openDefectForReview(20L)
            }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Defect Inspection"))
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "already Confirmed", substring = true))
            activityRule.scenario.onActivity {
                assertFalse(ComposeSemanticsTestHelper.hasText("Confirm Defect"))
                assertTrue(ComposeSemanticsTestHelper.hasText("Reopen as Pending"))
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun reviewFlow_closingAfterReviewHidesBanner_andMissingNavigationShowsInfoWithoutRetry() {
        lateinit var db: RoadLensDatabase
        lateinit var reviewVm: ReviewViewModel

        activityRule.scenario.onActivity { activity ->
            db = Room.inMemoryDatabaseBuilder(activity, RoadLensDatabase::class.java)
                .allowMainThreadQueries()
                .build()
            runBlocking {
                db.scanSessionDao().insertSession(
                    ScanSessionEntity("s-ui-fix", "Truck-Fix", "Test Route", 1000L, 2000L, "COMPLETED")
                )
                db.detectionEventDao().insertEvents(
                    listOf(
                        DetectionEventEntity(
                            eventId = 101L,
                            sessionId = "s-ui-fix",
                            capturedAt = 2000L,
                            classId = 3,
                            className = "Pothole (D40)",
                            confidence = 0.91f,
                            left = 10f,
                            top = 10f,
                            right = 50f,
                            bottom = 50f,
                            reviewStatus = "PENDING"
                        ),
                        DetectionEventEntity(
                            eventId = 102L,
                            sessionId = "s-ui-fix",
                            capturedAt = 1000L,
                            classId = 1,
                            className = "Transverse Crack (D10)",
                            confidence = 0.84f,
                            left = 20f,
                            top = 20f,
                            right = 60f,
                            bottom = 60f,
                            reviewStatus = "PENDING"
                        )
                    )
                )
            }
            reviewVm = ReviewViewModel(RoadInspectionRepository(db))
            activity.setContent {
                RoadLensTheme {
                    ReviewScreen(viewModel = reviewVm)
                }
            }
        }

        try {
            // Confirm and close -> no success banner or Retry shown on ReviewScreen
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Pending (2)"))
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Pothole (D40)"))
            activityRule.scenario.onActivity { assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Pothole (D40)")) }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Confirm Defect"))
            activityRule.scenario.onActivity { assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Confirm Defect")) }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Detection confirmed."))
            activityRule.scenario.onActivity { assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Close")) }
            assertTrue(ComposeSemanticsTestHelper.waitUntilTextGone(activityRule, "Defect Inspection"))
            activityRule.scenario.onActivity {
                assertFalse(ComposeSemanticsTestHelper.hasText("Detection confirmed."))
                assertFalse(ComposeSemanticsTestHelper.hasText("Retry"))
            }

            // Dismiss and close -> no dismiss feedback banner or Retry shown on ReviewScreen
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Transverse Crack (D10)"))
            activityRule.scenario.onActivity { assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Transverse Crack (D10)")) }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Dismiss"))
            activityRule.scenario.onActivity { assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Dismiss")) }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Confirm Dismiss"))
            activityRule.scenario.onActivity { assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Confirm Dismiss")) }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Detection dismissed."))
            activityRule.scenario.onActivity { assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Close")) }
            assertTrue(ComposeSemanticsTestHelper.waitUntilTextGone(activityRule, "Defect Inspection"))
            activityRule.scenario.onActivity {
                assertFalse(ComposeSemanticsTestHelper.hasText("Detection dismissed."))
                assertFalse(ComposeSemanticsTestHelper.hasText("Retry"))
            }

            // Missing event navigation -> neutral info notice with Dismiss and NO Retry
            activityRule.scenario.onActivity { reviewVm.openDefectForReview(999L) }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Selected defect is no longer available for review."))
            activityRule.scenario.onActivity {
                assertFalse(ComposeSemanticsTestHelper.hasText("Retry"))
                assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Dismiss"))
            }
            assertTrue(ComposeSemanticsTestHelper.waitUntilTextGone(activityRule, "Selected defect is no longer available for review."))
        } finally {
            db.close()
        }
    }
}
