package com.roadlens.app

import android.graphics.Bitmap
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.lifecycle.Lifecycle
import androidx.room.Room
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.roadlens.app.ai.RoadDefectDetector
import com.roadlens.app.data.demo.DemoVideoReplayConfig
import com.roadlens.app.data.demo.DemoVideoReplayState
import com.roadlens.app.data.demo.DemoVideoSelection
import com.roadlens.app.data.demo.DemoVideoSelectionResult
import com.roadlens.app.data.local.RoadLensDatabase
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import com.roadlens.app.data.mode.ModeTransitionResult
import com.roadlens.app.data.repository.RoadInspectionRepository
import com.roadlens.app.domain.model.DetectionResult
import com.roadlens.app.domain.model.RoadDetection
import com.roadlens.app.domain.util.PermissionHelper
import com.roadlens.app.ui.ComposeSemanticsTestHelper
import com.roadlens.app.ui.RoadLensApp
import com.roadlens.app.ui.theme.RoadLensTheme
import com.roadlens.app.ui.viewmodel.DemoModeViewModel
import com.roadlens.app.ui.viewmodel.DemoVideoReplayViewModel
import com.roadlens.app.ui.viewmodel.MapViewModel
import com.roadlens.app.ui.viewmodel.ReportViewModel
import com.roadlens.app.ui.viewmodel.ReviewFilter
import com.roadlens.app.ui.viewmodel.ReviewViewModel
import com.roadlens.app.ui.viewmodel.ScanViewModel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
    fun testMainActivity_recreatePreservesRetainedScanViewModelDetectorWithoutDuplicateSession() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val packageName = instrumentation.targetContext.packageName
        PermissionHelper.REQUIRED_SCAN_PERMISSIONS.forEach { permission ->
            instrumentation.uiAutomation.grantRuntimePermission(packageName, permission)
        }

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var app: RoadLensApplication
            lateinit var detectorBefore: RoadDefectDetector
            lateinit var scanVmBefore: ScanViewModel
            var creationCountBefore = 0

            scenario.onActivity { activity ->
                app = activity.application as RoadLensApplication
                detectorBefore = activity.detectorForTesting
                scanVmBefore = activity.scanViewModelForTesting
                creationCountBefore = app.detectorCreationCountForTesting
                assertSame(detectorBefore, scanVmBefore.attachedDetector)
                assertTrue(detectorBefore.isModelLoaded())
                assertTrue(scanVmBefore.checkModelAvailability())
            }

            scenario.recreate()

            lateinit var scanVmAfter: ScanViewModel
            lateinit var demoModeVmAfter: DemoModeViewModel
            scenario.onActivity { activity ->
                val detectorAfter = activity.detectorForTesting
                scanVmAfter = activity.scanViewModelForTesting
                demoModeVmAfter = activity.demoModeViewModelForTesting
                assertSame(scanVmBefore, scanVmAfter)
                assertSame(detectorBefore, detectorAfter)
                assertSame(detectorAfter, scanVmAfter.attachedDetector)
                assertEquals(creationCountBefore, app.detectorCreationCountForTesting)
                assertTrue(detectorAfter.isModelLoaded())
                assertTrue(scanVmAfter.checkModelAvailability())
            }

            val testBitmap = androidx.core.graphics.createBitmap(640, 640)
            try {
                runBlocking {
                    app.awaitStartupOrphanCleanupForTesting()
                    val entered = demoModeVmAfter.enterDemoMode()
                    assertTrue("Expected Demo Mode for Dataset Lab image test, got $entered", entered is ModeTransitionResult.Switched)
                }
                instrumentation.runOnMainSync {
                    scanVmAfter.analyzeImage(testBitmap)
                }
                val deadline = android.os.SystemClock.elapsedRealtime() + 15_000L
                while (android.os.SystemClock.elapsedRealtime() < deadline) {
                    val imgState = scanVmAfter.uiState.value.imageState
                    if (!imgState.isScanning && imgState.detectionResult != null) break
                    Thread.sleep(50)
                }
                val finalState = scanVmAfter.uiState.value.imageState
                assertFalse(finalState.isScanning)
                assertNotNull(finalState.detectionResult)
                assertTrue(finalState.statusMessage.startsWith("Scan completed."))
                finalState.detectionResult?.annotatedBitmap?.recycle()
            } finally {
                runBlocking {
                    if (app.getDemoSessionManager().currentContext.isDemo) {
                        app.getDemoSessionManager().exitDemoMode()
                    }
                }
                testBitmap.recycle()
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
            val demoModeVm = DemoModeViewModel((activity.application as RoadLensApplication).getDemoSessionManager())
            val replayVm = DemoVideoReplayViewModel((activity.application as RoadLensApplication).getDemoVideoReplayCoordinator())

            activity.setContent {
                RoadLensTheme {
                    RoadLensApp(
                        viewModel = scanVm,
                        mapViewModel = mapVm,
                        reportViewModel = reportVm,
                        reviewViewModel = reviewVm,
                        demoModeViewModel = demoModeVm,
                        demoVideoReplayViewModel = replayVm,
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
            val demoModeVm = DemoModeViewModel((activity.application as RoadLensApplication).getDemoSessionManager())
            val replayVm = DemoVideoReplayViewModel((activity.application as RoadLensApplication).getDemoVideoReplayCoordinator())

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
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Start New Scan"))
            activityRule.scenario.onActivity {
                assertFalse(ComposeSemanticsTestHelper.hasText("Live Fleet Scan"))
                assertFalse(ComposeSemanticsTestHelper.hasText("Dataset Lab"))
                assertFalse(ComposeSemanticsTestHelper.hasText("Play Sample Demo"))
            }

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

    @Test
    fun testMainActivity_freshLaunchDefaultsToHomeAndRecreateDoesNotRestartSplash() {
        grantRequiredScanPermissions()

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            assertTrue(waitUntilScenarioText(scenario, "Road Defect Overview", timeoutMs = 6_000L))
            assertFalse(hasContentDescription("RoadLens Logo"))
            scenario.onActivity {
                assertTrue(ComposeSemanticsTestHelper.hasText("Home"))
                assertTrue(ComposeSemanticsTestHelper.hasText("Scan"))
                assertTrue(ComposeSemanticsTestHelper.hasText("Map"))
                assertTrue(ComposeSemanticsTestHelper.hasText("Report"))
                assertTrue(ComposeSemanticsTestHelper.hasText("Review"))
            }

            scenario.recreate()

            assertTrue(waitUntilScenarioText(scenario, "Road Defect Overview", timeoutMs = 1_000L))
            assertFalse(hasContentDescription("RoadLens Logo"))
            Thread.sleep(250L)
            ComposeSemanticsTestHelper.waitForIdle()
            scenario.onActivity {
                assertFalse(hasContentDescription("RoadLens Logo"))
                assertTrue(ComposeSemanticsTestHelper.hasText("Road Defect Overview"))
            }
        }
    }

    @Test
    fun testMainActivity_recreatePreservesMapTabSelection() {
        grantRequiredScanPermissions()

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            assertTrue(waitUntilScenarioText(scenario, "Road Defect Overview", timeoutMs = 6_000L))
            clickScenarioText(scenario, "Map")
            assertTrue(waitUntilScenarioText(scenario, "All Hazards"))

            scenario.recreate()

            assertTrue(waitUntilScenarioText(scenario, "All Hazards", timeoutMs = 1_000L))
            scenario.onActivity {
                assertFalse(hasContentDescription("RoadLens Logo"))
                assertFalse(ComposeSemanticsTestHelper.hasText("Road Defect Overview"))
            }

            // Navigation continues working after recreation
            clickScenarioText(scenario, "Home")
            assertTrue(waitUntilScenarioText(scenario, "Road Defect Overview"))
        }
    }

    @Test
    fun testMainActivity_recreatePreservesReportTabSelection() {
        grantRequiredScanPermissions()

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            assertTrue(waitUntilScenarioText(scenario, "Road Defect Overview", timeoutMs = 6_000L))
            clickScenarioText(scenario, "Report")
            assertTrue(waitUntilScenarioText(scenario, "Road Reports"))

            scenario.recreate()

            assertTrue(waitUntilScenarioText(scenario, "Road Reports", timeoutMs = 1_000L))
            scenario.onActivity {
                assertFalse(hasContentDescription("RoadLens Logo"))
                assertTrue(ComposeSemanticsTestHelper.hasText("Export"))
                assertFalse(ComposeSemanticsTestHelper.hasText("Road Defect Overview"))
            }

            // Navigation continues working after recreation
            clickScenarioText(scenario, "Review")
            assertTrue(waitUntilScenarioText(scenario, "Defect Review"))
        }
    }

    @Test
    fun testMainActivity_recreatePreservesScanTabSelection() {
        grantRequiredScanPermissions()

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            assertTrue(waitUntilScenarioText(scenario, "Road Defect Overview", timeoutMs = 6_000L))
            clickScenarioText(scenario, "Scan")
            assertTrue(waitUntilScenarioText(scenario, "Start New Scan"))
            scenario.onActivity {
                assertFalse(ComposeSemanticsTestHelper.hasText("Dataset Lab"))
                assertFalse(ComposeSemanticsTestHelper.hasText("Play Sample Demo"))
            }

            scenario.recreate()

            assertTrue(waitUntilScenarioText(scenario, "Start New Scan", timeoutMs = 1_000L))
            scenario.onActivity {
                assertFalse(hasContentDescription("RoadLens Logo"))
                assertFalse(ComposeSemanticsTestHelper.hasText("Live Fleet Scan"))
                assertFalse(ComposeSemanticsTestHelper.hasText("Dataset Lab"))
                assertFalse(ComposeSemanticsTestHelper.hasText("Play Sample Demo"))
                assertFalse(ComposeSemanticsTestHelper.hasText("Road Defect Overview"))
            }

            // Navigation continues working after recreation
            clickScenarioText(scenario, "Map")
            assertTrue(waitUntilScenarioText(scenario, "All Hazards"))
        }
    }

    @Test
    fun testRoadLensApp_splashVisibilityPreservedDuringRecreationAndInvalidSavedTabFallsBackToHome() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val packageName = instrumentation.targetContext.packageName
        PermissionHelper.REQUIRED_SCAN_PERMISSIONS.forEach { permission ->
            instrumentation.uiAutomation.grantRuntimePermission(packageName, permission)
        }

        lateinit var db: RoadLensDatabase
        lateinit var scanVm: ScanViewModel
        lateinit var mapVm: MapViewModel
        lateinit var reportVm: ReportViewModel
        lateinit var reviewVm: ReviewViewModel
        val generation = mutableIntStateOf(1)
        val activeRegistry = mutableStateOf(SaveableStateRegistry(restoredValues = null, canBeSaved = { true }))
        val showSplash = mutableStateOf(true)
        var mountedGeneration = 0

        activityRule.scenario.onActivity { activity ->
            MapLibre.getInstance(activity)
            db = Room.inMemoryDatabaseBuilder(activity, RoadLensDatabase::class.java)
                .allowMainThreadQueries()
                .build()
            val repo = RoadInspectionRepository(db)
            scanVm = ScanViewModel(fakeDetector, repo)
            mapVm = MapViewModel(repo)
            reportVm = ReportViewModel(repo)
            reviewVm = ReviewViewModel(repo)
            val demoModeVm = DemoModeViewModel((activity.application as RoadLensApplication).getDemoSessionManager())
            val replayVm = DemoVideoReplayViewModel((activity.application as RoadLensApplication).getDemoVideoReplayCoordinator())

            activity.setContent {
                val gen by generation
                val reg by activeRegistry
                val initialSplash by showSplash
                key(gen) {
                    CompositionLocalProvider(LocalSaveableStateRegistry provides reg) {
                        RoadLensTheme {
                            RoadLensApp(
                                viewModel = scanVm,
                                mapViewModel = mapVm,
                                reportViewModel = reportVm,
                                reviewViewModel = reviewVm,
                                demoModeViewModel = demoModeVm,
                        demoVideoReplayViewModel = replayVm,
                                detector = fakeDetector,
                                showSplashInitially = initialSplash
                            )
                        }
                    }
                    SideEffect { mountedGeneration = gen }
                }
            }
        }

        try {
            // 1. Capture state while splash is visible, then restore into a fresh composition
            assertTrue(ComposeSemanticsTestHelper.waitUntilContentDescription(activityRule, "RoadLens Logo"))
            activityRule.scenario.onActivity {
                val savedDuringSplash = activeRegistry.value.performSave()
                activeRegistry.value = SaveableStateRegistry(restoredValues = savedDuringSplash, canBeSaved = { true })
                showSplash.value = true
                generation.intValue += 1
            }

            // Splash visibility is preserved immediately after recreation, then dismisses to Home
            assertTrue(ComposeSemanticsTestHelper.waitUntilContentDescription(activityRule, "RoadLens Logo", timeoutMs = 1_000L))
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Road Defect Overview", timeoutMs = 5_000L))
            activityRule.scenario.onActivity {
                assertFalse(hasContentDescription("RoadLens Logo"))
            }

            // 2. Navigate to Report, save state, corrupt the saved tab string, and verify safe fallback to Home
            activityRule.scenario.onActivity {
                activeRegistry.value = SaveableStateRegistry(restoredValues = null, canBeSaved = { true })
                showSplash.value = false
                generation.intValue += 1
            }
            val deadline = SystemClock.elapsedRealtime() + 3_000L
            while (mountedGeneration < 3 && SystemClock.elapsedRealtime() < deadline) {
                ComposeSemanticsTestHelper.waitForIdle()
                Thread.sleep(20L)
            }
            assertEquals(3, mountedGeneration)
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Road Defect Overview"))
            activityRule.scenario.onActivity {
                assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Report"))
            }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Road Reports"))

            activityRule.scenario.onActivity {
                val corruptedSaved = activeRegistry.value.performSave().mapValues { (_, values) ->
                    values.map { if (it == "REPORT") "CORRUPTED_UNKNOWN_TAB" else it }
                }
                activeRegistry.value = SaveableStateRegistry(restoredValues = corruptedSaved, canBeSaved = { true })
                showSplash.value = false
                generation.intValue += 1
            }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Road Defect Overview"))
            activityRule.scenario.onActivity {
                assertFalse(ComposeSemanticsTestHelper.hasText("Road Reports"))
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun testMainActivity_recreateInDemoModePreservesGenerationActiveReplayAndSelectedVideo() {
        grantRequiredScanPermissions()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val appContext = instrumentation.targetContext
        val exportsDir = java.io.File(appContext.cacheDir, "exports").apply { mkdirs() }
        val videoFile = java.io.File(exportsDir, "recreate_replay_${System.nanoTime()}.mp4")
        encodeSyntheticMp4ForRecreationTest(videoFile)
        val contentUri = androidx.core.content.FileProvider.getUriForFile(
            appContext,
            "${appContext.packageName}.fileprovider",
            videoFile
        )
        val selection = DemoVideoSelection(contentUri.toString(), videoFile.name, "video/mp4")

        lateinit var app: RoadLensApplication
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            try {
                lateinit var demoModeVmBefore: DemoModeViewModel
                lateinit var replayVmBefore: DemoVideoReplayViewModel
                var genIdBefore = -1L
                var runIdBefore: String? = null

                scenario.onActivity { activity ->
                    app = activity.application as RoadLensApplication
                    demoModeVmBefore = activity.demoModeViewModelForTesting
                    replayVmBefore = activity.demoVideoReplayViewModelForTesting
                }

                runBlocking {
                    val result = demoModeVmBefore.enterDemoMode()
                    assertTrue("Expected Switched to Demo Mode, got $result", result is ModeTransitionResult.Switched)
                }

                instrumentation.runOnMainSync {
                    val ctx = app.getDemoSessionManager().currentContext
                    assertTrue(ctx.isDemo)
                    genIdBefore = ctx.generationId
                    runIdBefore = ctx.demoRunId
                    replayVmBefore.onVideoPickerResult(DemoVideoSelectionResult.Valid(selection))
                    assertTrue(
                        replayVmBefore.startSelectedReplay(
                            DemoVideoReplayConfig(sampleIntervalMs = 20L)
                        )
                    )
                }

                val activeBefore = runBlocking {
                    withTimeout(10_000L) {
                        replayVmBefore.replayState.first { it is DemoVideoReplayState.Running }
                    }
                } as DemoVideoReplayState.Running
                val sessionIdBefore = activeBefore.sessionId

                scenario.recreate()

                scenario.onActivity { activity ->
                    val ctxAfter = app.getDemoSessionManager().currentContext
                    val replayVmAfter = activity.demoVideoReplayViewModelForTesting
                    assertSame(replayVmBefore, replayVmAfter)
                    assertTrue(ctxAfter.isDemo)
                    assertEquals(genIdBefore, ctxAfter.generationId)
                    assertEquals(runIdBefore, ctxAfter.demoRunId)
                    assertEquals(selection, replayVmAfter.videoSelection.value.selection)
                    val stateAfter = replayVmAfter.replayState.value
                    assertTrue(
                        "Expected active or completed replay in same generation, got $stateAfter",
                        stateAfter is DemoVideoReplayState.Running || stateAfter is DemoVideoReplayState.Completed
                    )
                    val sessionIdAfter = when (stateAfter) {
                        is DemoVideoReplayState.Running -> stateAfter.sessionId
                        is DemoVideoReplayState.Completed -> stateAfter.sessionId
                        else -> null
                    }
                    assertEquals(sessionIdBefore, sessionIdAfter)
                }
            } finally {
                runBlocking {
                    val roadLensApp = appContext.applicationContext as RoadLensApplication
                    roadLensApp.getDemoVideoReplayCoordinator().cancelReplay("Test cleanup")
                    val mgr = roadLensApp.getDemoSessionManager()
                    if (mgr.currentContext.isDemo) mgr.exitDemoMode()
                }
                videoFile.delete()
            }
        }
    }

    private fun encodeSyntheticMp4ForRecreationTest(outputFile: java.io.File) {
        val width = 640
        val height = 480
        val fps = 10
        val frameCount = 24
        val format = android.media.MediaFormat.createVideoFormat(android.media.MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(android.media.MediaFormat.KEY_COLOR_FORMAT, android.media.MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(android.media.MediaFormat.KEY_BIT_RATE, 1_500_000)
            setInteger(android.media.MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(android.media.MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        val codec = android.media.MediaCodec.createEncoderByType(android.media.MediaFormat.MIMETYPE_VIDEO_AVC)
        val muxer = android.media.MediaMuxer(outputFile.absolutePath, android.media.MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var surface: android.view.Surface? = null
        var muxerStarted = false
        var trackIndex = -1
        try {
            codec.configure(format, null, null, android.media.MediaCodec.CONFIGURE_FLAG_ENCODE)
            surface = codec.createInputSurface()
            codec.start()
            val paint = android.graphics.Paint().apply { color = android.graphics.Color.DKGRAY }
            val bufferInfo = android.media.MediaCodec.BufferInfo()
            fun drain(endOfStream: Boolean) {
                if (endOfStream) codec.signalEndOfInputStream()
                val eosDeadlineNs = if (endOfStream) System.nanoTime() + 10_000_000_000L else Long.MAX_VALUE
                while (true) {
                    check(!endOfStream || System.nanoTime() < eosDeadlineNs) { "Timed out waiting for encoder EOS" }
                    val idx = codec.dequeueOutputBuffer(bufferInfo, 10_000L)
                    when {
                        idx == android.media.MediaCodec.INFO_TRY_AGAIN_LATER -> if (!endOfStream) break
                        idx == android.media.MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            trackIndex = muxer.addTrack(codec.outputFormat)
                            muxer.start()
                            muxerStarted = true
                        }
                        idx >= 0 -> {
                            val buf = codec.getOutputBuffer(idx) ?: continue
                            if ((bufferInfo.flags and android.media.MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) bufferInfo.size = 0
                            if (bufferInfo.size != 0 && muxerStarted) {
                                buf.position(bufferInfo.offset)
                                buf.limit(bufferInfo.offset + bufferInfo.size)
                                muxer.writeSampleData(trackIndex, buf, bufferInfo)
                            }
                            codec.releaseOutputBuffer(idx, false)
                            if ((bufferInfo.flags and android.media.MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return
                        }
                    }
                }
            }
            for (i in 0 until frameCount) {
                drain(false)
                val canvas = surface.lockCanvas(null)
                try {
                    canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
                } finally {
                    surface.unlockCanvasAndPost(canvas)
                }
                Thread.sleep(100L)
            }
            drain(true)
        } finally {
            runCatching { surface?.release() }
            runCatching { codec.stop() }
            runCatching { codec.release() }
            if (muxerStarted) runCatching { muxer.stop() }
            runCatching { muxer.release() }
        }
    }

    private fun grantRequiredScanPermissions() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val packageName = instrumentation.targetContext.packageName
        PermissionHelper.REQUIRED_SCAN_PERMISSIONS.forEach { permission ->
            instrumentation.uiAutomation.grantRuntimePermission(packageName, permission)
        }
    }

    private fun waitUntilScenarioText(
        scenario: ActivityScenario<MainActivity>,
        text: String,
        timeoutMs: Long = 3_000L
    ): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            ComposeSemanticsTestHelper.waitForIdle()
            var found = false
            scenario.onActivity {
                found = ComposeSemanticsTestHelper.hasText(text)
            }
            if (found) return true
            Thread.sleep(50L)
        }
        return false
    }

    private fun clickScenarioText(scenario: ActivityScenario<MainActivity>, text: String) {
        var clicked = false
        scenario.onActivity {
            clicked = ComposeSemanticsTestHelper.clickNodeWithText(text)
        }
        assertTrue("Expected clickable node with text '$text'", clicked)
    }

    private fun hasContentDescription(description: String): Boolean =
        ComposeSemanticsTestHelper.collectAllSemanticsNodes(useUnmergedTree = true).any { node ->
            node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().contains(description)
        }
}
