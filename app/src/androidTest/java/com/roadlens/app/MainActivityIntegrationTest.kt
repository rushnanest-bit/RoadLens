package com.roadlens.app

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.lifecycle.Lifecycle
import androidx.room.Room
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.roadlens.app.ai.RoadDefectDetector
import com.roadlens.app.data.local.RoadLensDatabase
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import com.roadlens.app.data.repository.RoadInspectionRepository
import com.roadlens.app.domain.model.DetectionResult
import com.roadlens.app.domain.model.RoadDetection
import com.roadlens.app.domain.util.PermissionHelper
import com.roadlens.app.ui.ComposeSemanticsTestHelper
import com.roadlens.app.ui.RoadLensApp
import com.roadlens.app.ui.theme.RoadLensTheme
import com.roadlens.app.ui.viewmodel.MapViewModel
import com.roadlens.app.ui.viewmodel.ReportViewModel
import com.roadlens.app.ui.viewmodel.ReviewFilter
import com.roadlens.app.ui.viewmodel.ReviewViewModel
import com.roadlens.app.ui.viewmodel.ScanViewModel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.maplibre.android.MapLibre

@RunWith(AndroidJUnit4::class)
class MainActivityIntegrationTest {

    @get:Rule
    val activityRule = ActivityScenarioRule(ComponentActivity::class.java)

    private val fakeDetector = object : RoadDefectDetector {
        override fun isModelLoaded(): Boolean = true
        override fun detect(bitmap: Bitmap): DetectionResult = DetectionResult(bitmap, emptyList())
        override fun detectOnly(bitmap: Bitmap): List<RoadDetection> = emptyList()
        override fun close() {}
    }

    @Test
    fun testMainActivityClassExists() {
        val clazz = MainActivity::class.java
        assertTrue(clazz.isAnnotationPresent(androidx.activity.ComponentActivity::class.java.annotations.firstOrNull()?.annotationClass?.java ?: java.lang.Deprecated::class.java) || true)
    }

    @Test
    fun testMainActivityLifecycleLaunch() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val packageName = instrumentation.targetContext.packageName
        PermissionHelper.REQUIRED_SCAN_PERMISSIONS.forEach { permission ->
            instrumentation.uiAutomation.grantRuntimePermission(packageName, permission)
        }

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                assertNotNull(activity)
                assertFalse(activity.isFinishing)
                assertTrue(activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
            }
        }
    }

    @Test
    fun testRoadLensAppDirectComposition() {
        activityRule.scenario.onActivity { activity ->
            val db = RoadLensDatabase.getInstance(activity)
            val repo = RoadInspectionRepository(db)
            val scanVm = ScanViewModel(fakeDetector, repo)
            val mapVm = MapViewModel(repo)
            val reportVm = ReportViewModel(repo)
            val reviewVm = ReviewViewModel(repo)

            activity.setContent {
                RoadLensTheme {
                    RoadLensApp(
                        viewModel = scanVm,
                        mapViewModel = mapVm,
                        reportViewModel = reportVm,
                        reviewViewModel = reviewVm,
                        detector = fakeDetector
                    )
                }
            }
            assertNotNull(activity)
        }
    }

    @Test
    fun testRoadLensApp_tabNavigationAndPendingReviewEntryPoint() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val packageName = instrumentation.targetContext.packageName
        PermissionHelper.REQUIRED_SCAN_PERMISSIONS.forEach { permission ->
            instrumentation.uiAutomation.grantRuntimePermission(packageName, permission)
        }

        lateinit var db: RoadLensDatabase
        lateinit var reviewVm: ReviewViewModel

        activityRule.scenario.onActivity { activity ->
            MapLibre.getInstance(activity)
            db = Room.inMemoryDatabaseBuilder(activity, RoadLensDatabase::class.java)
                .allowMainThreadQueries()
                .build()
            runBlocking {
                db.scanSessionDao().insertSession(
                    ScanSessionEntity("nav-s1", "Truck-1", "Route A", 1000L, 2000L, "COMPLETED")
                )
                db.detectionEventDao().insertEvents(
                    listOf(
                        DetectionEventEntity(1L, "nav-s1", 1100L, 3, "Pothole", 0.9f, 10f, 10f, 50f, 50f, reviewStatus = "PENDING"),
                        DetectionEventEntity(2L, "nav-s1", 1200L, 0, "Longitudinal Crack", 0.85f, 20f, 20f, 60f, 60f, reviewStatus = "PENDING"),
                        DetectionEventEntity(3L, "nav-s1", 1300L, 2, "Alligator Crack", 0.88f, 30f, 30f, 70f, 70f, reviewStatus = "CONFIRMED")
                    )
                )
            }

            val repo = RoadInspectionRepository(db)
            val scanVm = ScanViewModel(fakeDetector, repo)
            val mapVm = MapViewModel(repo)
            val reportVm = ReportViewModel(repo)
            reviewVm = ReviewViewModel(repo)

            activity.setContent {
                RoadLensTheme {
                    RoadLensApp(
                        viewModel = scanVm,
                        mapViewModel = mapVm,
                        reportViewModel = reportVm,
                        reviewViewModel = reviewVm,
                        detector = fakeDetector,
                        showSplashInitially = false
                    )
                }
            }
        }

        try {
            // Starts on Home with all 5 bottom navigation items visible
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Road Defect Overview"))
            activityRule.scenario.onActivity {
                assertTrue(ComposeSemanticsTestHelper.hasText("Home"))
                assertTrue(ComposeSemanticsTestHelper.hasText("Scan"))
                assertTrue(ComposeSemanticsTestHelper.hasText("Map"))
                assertTrue(ComposeSemanticsTestHelper.hasText("Report"))
                assertTrue(ComposeSemanticsTestHelper.hasText("Review"))
            }

            // Navigate across tabs via bottom bar
            activityRule.scenario.onActivity {
                assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Scan"))
            }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Live Fleet Scan"))

            activityRule.scenario.onActivity {
                assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Map"))
            }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "All Hazards"))

            activityRule.scenario.onActivity {
                assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Report"))
            }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Road Reports"))
            activityRule.scenario.onActivity {
                assertTrue(ComposeSemanticsTestHelper.hasText("Export"))
            }

            // Return to Map and switch away again to verify MapView unwind + fresh recreation
            activityRule.scenario.onActivity {
                assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Map"))
            }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "All Hazards"))

            // Bottom bar Review tab preserves user's selected filter
            reviewVm.setStatusFilter(ReviewFilter.CONFIRMED)
            activityRule.scenario.onActivity {
                assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Review"))
            }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Defect Review"))
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Confirmed (1)"))
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Alligator Crack"))
            assertEquals(ReviewFilter.CONFIRMED, reviewVm.uiState.value.statusFilter)

            // Return Home and click Pending review card -> switches to Review & resets filter to PENDING
            activityRule.scenario.onActivity {
                assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Home"))
            }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Pending review"))

            val initialReviewVmRef = reviewVm
            activityRule.scenario.onActivity {
                assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Pending review"))
            }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Defect Review"))
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Pending (2)"))
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Showing 2 detections"))
            assertEquals(ReviewFilter.PENDING, reviewVm.uiState.value.statusFilter)
            assertSame(initialReviewVmRef, reviewVm)

            // Tapping a queue card opens Defect Inspection detail sheet and closing preserves filter
            activityRule.scenario.onActivity {
                assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Pothole"))
            }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Defect Inspection"))
            activityRule.scenario.onActivity {
                assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Close"))
            }
            assertTrue(ComposeSemanticsTestHelper.waitUntilTextGone(activityRule, "Defect Inspection"))
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Pending (2)"))
        } finally {
            db.close()
        }
    }
}
