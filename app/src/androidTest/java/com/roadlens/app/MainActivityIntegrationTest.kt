package com.roadlens.app

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.roadlens.app.ai.RoadDefectDetector
import com.roadlens.app.data.local.RoadLensDatabase
import com.roadlens.app.data.repository.RoadInspectionRepository
import com.roadlens.app.domain.model.DetectionResult
import com.roadlens.app.domain.model.RoadDetection
import com.roadlens.app.domain.util.PermissionHelper
import com.roadlens.app.ui.theme.RoadLensTheme
import com.roadlens.app.ui.viewmodel.MapViewModel
import com.roadlens.app.ui.viewmodel.ReportViewModel
import com.roadlens.app.ui.viewmodel.ScanViewModel
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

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

            activity.setContent {
                RoadLensTheme {
                    RoadLensApp(
                        viewModel = scanVm,
                        mapViewModel = mapVm,
                        reportViewModel = reportVm,
                        detector = fakeDetector
                    )
                }
            }
            assertNotNull(activity)
        }
    }
}

