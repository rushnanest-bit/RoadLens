package com.roadlens.app.ui

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.roadlens.app.ai.RoadDefectDetector
import com.roadlens.app.data.demo.DemoVideoReplayState
import com.roadlens.app.data.local.RoadLensDatabase
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ReviewActionEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import com.roadlens.app.data.mode.AppDataMode
import com.roadlens.app.data.mode.DemoSessionManager
import com.roadlens.app.data.mode.ModeAwareRoadInspectionRepository
import com.roadlens.app.data.repository.DemoInMemoryRepository
import com.roadlens.app.data.repository.RoadInspectionDataSource
import com.roadlens.app.data.storage.DemoEvidenceStorage
import com.roadlens.app.data.storage.EvidencePaths
import com.roadlens.app.data.storage.EvidenceStorage
import com.roadlens.app.domain.model.DetectionResult
import com.roadlens.app.domain.model.ExportDataSnapshot
import com.roadlens.app.domain.model.FrameGpsSnapshot
import com.roadlens.app.domain.model.ReviewStatus
import com.roadlens.app.domain.model.RoadDetection
import com.roadlens.app.domain.util.PermissionHelper
import com.roadlens.app.ui.theme.RoadLensTheme
import com.roadlens.app.ui.viewmodel.CameraScanLifecycleState
import com.roadlens.app.ui.viewmodel.DemoModeViewModel
import com.roadlens.app.ui.viewmodel.DemoVideoReplayViewModel
import com.roadlens.app.ui.viewmodel.MapViewModel
import com.roadlens.app.ui.viewmodel.ReportViewModel
import com.roadlens.app.ui.viewmodel.ReviewViewModel
import com.roadlens.app.ui.viewmodel.ScanViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.maplibre.android.MapLibre
import java.io.File

@RunWith(AndroidJUnit4::class)
class DemoReturnToLiveComposeTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private fun grantPermissions() {
        val inst = InstrumentationRegistry.getInstrumentation()
        PermissionHelper.REQUIRED_SCAN_PERMISSIONS.forEach {
            inst.uiAutomation.grantRuntimePermission(inst.targetContext.packageName, it)
        }
    }

    private fun fakeDetector() = object : RoadDefectDetector {
        override fun isModelLoaded() = true
        override fun detectOnly(bitmap: Bitmap) = emptyList<RoadDetection>()
        override fun detect(bitmap: Bitmap) = DetectionResult(bitmap, emptyList())
        override fun close() = Unit
    }

    @Test
    fun liveScanIsCameraOnly_demoScanShowsSampleAndTabs_andBackRestoresOriginatingTabAndRecreation() {
        grantPermissions()
        val tempRoot = File(composeRule.activity.cacheDir, "rtl_nav_${System.nanoTime()}").apply { mkdirs() }
        val db = Room.inMemoryDatabaseBuilder(composeRule.activity, RoadLensDatabase::class.java)
            .allowMainThreadQueries().build()
        val sessionManager = DemoSessionManager(
            productionDataSource = NoOpDataSource(),
            productionEvidenceStorage = NoOpStorage(),
            demoEvidenceRootDir = File(tempRoot, DemoEvidenceStorage.DEMO_EVIDENCE_FOLDER)
        )
        val modeRepo = ModeAwareRoadInspectionRepository(sessionManager)
        val detector = fakeDetector()
        val demoModeVm = DemoModeViewModel(sessionManager)
        val replayState = MutableStateFlow<DemoVideoReplayState>(DemoVideoReplayState.Idle)
        val fakeReplayJob = Job()
        val replayVm = DemoVideoReplayViewModel(replayState, { _, _ -> fakeReplayJob }, {})
        val scanVm = ScanViewModel(detector, modeRepo, NoOpStorage(), sessionManager = sessionManager)
        val mapVm = MapViewModel(modeRepo, sessionManager)
        val reportVm = ReportViewModel(modeRepo, sessionManager = sessionManager)
        val reviewVm = ReviewViewModel(modeRepo, sessionManager)

        val mounted = mutableStateOf(true)
        val registry = mutableStateOf(SaveableStateRegistry(null) { true })

        fun simulateRecreation() {
            lateinit var saved: Map<String, List<Any?>>
            composeRule.runOnUiThread {
                saved = registry.value.performSave()
                mounted.value = false
            }
            composeRule.waitForIdle()
            composeRule.runOnUiThread {
                registry.value = SaveableStateRegistry(saved) { true }
                mounted.value = true
            }
            composeRule.waitForIdle()
        }

        try {
            composeRule.runOnUiThread { MapLibre.getInstance(composeRule.activity) }
            composeRule.setContent {
                val isMounted by mounted
                val reg by registry
                if (isMounted) {
                    CompositionLocalProvider(LocalSaveableStateRegistry provides reg) {
                        RoadLensTheme {
                            RoadLensApp(
                                viewModel = scanVm,
                                mapViewModel = mapVm,
                                reportViewModel = reportVm,
                                reviewViewModel = reviewVm,
                                demoModeViewModel = demoModeVm,
                                demoVideoReplayViewModel = replayVm,
                                detector = detector,
                                showSplashInitially = false
                            )
                        }
                    }
                }
            }

            // 1. LIVE mode Scan tab is camera-only and survives recreation as LIVE
            composeRule.onNodeWithText("Scan").performClick()
            composeRule.onNodeWithText("Start New Scan").assertIsDisplayed()
            composeRule.onNodeWithText("Live Fleet Scan").assertDoesNotExist()
            composeRule.onNodeWithText("Dataset Lab").assertDoesNotExist()
            composeRule.onNodeWithText("Play Sample Demo").assertDoesNotExist()

            simulateRecreation()
            composeRule.onNodeWithText("Start New Scan").assertIsDisplayed()
            composeRule.onNodeWithText("Dataset Lab").assertDoesNotExist()

            // 2. Enter Demo Mode -> Sample Demo stays Idle, Scan shows Sample Demo CTA + two tabs
            composeRule.onNodeWithText("More").performClick()
            composeRule.onNodeWithText("Start Demo Mode").performClick()
            composeRule.waitUntil(3_000L) { demoModeVm.uiState.value.isDemo && !demoModeVm.uiState.value.isTransitioning }
            assertEquals(DemoVideoReplayState.Idle, replayVm.replayState.value)

            composeRule.onNodeWithText("Scan").performClick()
            composeRule.onNodeWithText("Play Sample Demo").assertIsDisplayed().assertIsEnabled()
            composeRule.onNodeWithText("Live Fleet Scan").assertIsDisplayed()
            composeRule.onNodeWithText("Dataset Lab").assertIsDisplayed()

            // 3. Switch to Dataset Lab, open Sample Demo -> recreate in same gen -> Back restores Scan/Dataset Lab
            composeRule.onNodeWithText("Dataset Lab").performClick()
            composeRule.onNodeWithText("Dataset Lab & Indoor Benchmarks").assertIsDisplayed()
            composeRule.onNodeWithText("Play Sample Demo").performClick()
            composeRule.onNodeWithText("Sample Demo").assertIsDisplayed()
            assertTrue(replayVm.isLaunchInFlight.value)

            simulateRecreation()
            composeRule.onNodeWithText("Sample Demo").assertIsDisplayed()

            composeRule.runOnUiThread { composeRule.activity.onBackPressedDispatcher.onBackPressed() }
            composeRule.onNodeWithText("Dataset Lab & Indoor Benchmarks").assertIsDisplayed()

            // 4. Open Demo replay from More menu on Home -> Back restores Home
            composeRule.onNodeWithText("Home").performClick()
            composeRule.onNodeWithText("Open Demo Video Replay").assertDoesNotExist()
            composeRule.onNodeWithText("More").performClick()
            composeRule.onNodeWithText("Open Demo Video Replay").performClick()
            composeRule.onNodeWithText("Sample Demo").assertIsDisplayed()
            composeRule.runOnUiThread { composeRule.activity.onBackPressedDispatcher.onBackPressed() }
            composeRule.onNodeWithText("Road Defect Overview").assertIsDisplayed()
        } finally {
            fakeReplayJob.complete()
            runBlocking { if (sessionManager.currentContext.isDemo) sessionManager.exitDemoMode() }
            db.close()
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun activeDemoCameraScan_disablesTabs_moreMenuClosesBeforeDialog_cancelPreserves_andConfirmExitsToLiveHome() {
        grantPermissions()
        val tempRoot = File(composeRule.activity.cacheDir, "rtl_confirm_${System.nanoTime()}").apply { mkdirs() }
        val sessionManager = DemoSessionManager(
            productionDataSource = NoOpDataSource(),
            productionEvidenceStorage = NoOpStorage(),
            demoEvidenceRootDir = File(tempRoot, DemoEvidenceStorage.DEMO_EVIDENCE_FOLDER)
        )
        val modeRepo = ModeAwareRoadInspectionRepository(sessionManager)
        val detector = fakeDetector()
        val demoModeVm = DemoModeViewModel(sessionManager)
        val replayVm = DemoVideoReplayViewModel(MutableStateFlow(DemoVideoReplayState.Idle), { _, _ -> Job() }, {})
        val scanVm = ScanViewModel(detector, modeRepo, NoOpStorage(), sessionManager = sessionManager)
        val mapVm = MapViewModel(modeRepo, sessionManager)
        val reportVm = ReportViewModel(modeRepo, sessionManager = sessionManager)
        val reviewVm = ReviewViewModel(modeRepo, sessionManager)

        try {
            composeRule.runOnUiThread { MapLibre.getInstance(composeRule.activity) }
            composeRule.setContent {
                RoadLensTheme {
                    RoadLensApp(
                        viewModel = scanVm,
                        mapViewModel = mapVm,
                        reportViewModel = reportVm,
                        reviewViewModel = reviewVm,
                        demoModeViewModel = demoModeVm,
                        demoVideoReplayViewModel = replayVm,
                        detector = detector,
                        showSplashInitially = false
                    )
                }
            }

            composeRule.onNodeWithText("More").performClick()
            composeRule.onNodeWithText("Start Demo Mode").performClick()
            composeRule.waitUntil(3_000L) { demoModeVm.uiState.value.isDemo && !demoModeVm.uiState.value.isTransitioning }

            composeRule.onNodeWithText("Scan").performClick()
            composeRule.runOnUiThread { scanVm.startCameraScan("DL-01-DEMO", "Depot") }
            composeRule.waitUntil(3_000L) { scanVm.uiState.value.cameraState.isScanning }
            composeRule.onNodeWithText("Dataset Lab").assertIsNotEnabled()

            // More menu closes before confirmation dialog renders
            composeRule.onNodeWithText("More").performClick()
            composeRule.onNodeWithText("DEMO MODE ACTIVE").assertIsDisplayed()
            composeRule.onNodeWithText("Exit Demo Mode").assertIsDisplayed().performClick()
            composeRule.onNodeWithText("Stop Active Scan & Return to LIVE?").assertIsDisplayed()
            composeRule.onNodeWithText("DEMO MODE ACTIVE").assertDoesNotExist()
            composeRule.onNodeWithText("Exit Demo Mode").assertDoesNotExist()

            // Cancel preserves active scan and Demo mode
            composeRule.onNodeWithText("Cancel").performClick()
            composeRule.onNodeWithText("Stop Active Scan & Return to LIVE?").assertDoesNotExist()
            assertTrue(demoModeVm.uiState.value.isDemo)
            assertTrue(scanVm.uiState.value.cameraState.isScanning)
            assertEquals(CameraScanLifecycleState.ACTIVE_SCANNING, scanVm.cameraScanLifecycleState())

            // Floating RETURN TO LIVE -> Stop Scan & Return to LIVE stops, drains, returns to LIVE Home
            composeRule.onNodeWithTag("demo_return_to_live_fab").assertIsDisplayed()
            composeRule.onNodeWithText("RETURN TO LIVE").performClick()
            composeRule.onNodeWithText("Stop Active Scan & Return to LIVE?").assertIsDisplayed()
            composeRule.onNodeWithText("Stop Scan & Return to LIVE").performClick()

            composeRule.waitUntil(5_000L) { !demoModeVm.uiState.value.isDemo && !demoModeVm.uiState.value.isTransitioning }
            assertEquals(AppDataMode.LIVE, sessionManager.currentContext.mode)
            assertFalse(scanVm.uiState.value.cameraState.isScanning)
            assertNull(demoModeVm.uiState.value.exitNotice)
            composeRule.onNodeWithTag("demo_return_to_live_fab").assertDoesNotExist()
            composeRule.onNodeWithText("RETURN TO LIVE").assertDoesNotExist()
            composeRule.onNodeWithText("DEMO MODE").assertDoesNotExist()
            composeRule.onNodeWithText("Road Defect Overview").assertIsDisplayed()
        } finally {
            runBlocking { if (sessionManager.currentContext.isDemo) sessionManager.exitDemoMode() }
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun stoppingDrainingAndPersistenceFailure_exitsWithoutRedundantDialogAndShowsLiveExitNotice() {
        grantPermissions()
        val tempRoot = File(composeRule.activity.cacheDir, "rtl_drain_${System.nanoTime()}").apply { mkdirs() }
        val finishGate = CompletableDeferred<Unit>()
        val gatedFailRepo = arrayOfNulls<DemoInMemoryRepository>(1)
        val sessionManager = DemoSessionManager(
            productionDataSource = NoOpDataSource(),
            productionEvidenceStorage = NoOpStorage(),
            demoEvidenceRootDir = File(tempRoot, DemoEvidenceStorage.DEMO_EVIDENCE_FOLDER),
            demoRepositoryFactory = { storage, appV, modelV ->
                object : RoadInspectionDataSource by DemoInMemoryRepository(storage, appV, modelV).also({ gatedFailRepo[0] = it }) {
                    override suspend fun finishSessionWithTelemetry(
                        sessionId: String, distanceM: Float, validGpsFixCount: Int, totalAnalyzedFrames: Int, stopLocation: String?
                    ) {
                        finishGate.await()
                        throw RuntimeException("Simulated Demo stop finish failure")
                    }
                }
            }
        )
        val modeRepo = ModeAwareRoadInspectionRepository(sessionManager)
        val detector = fakeDetector()
        val demoModeVm = DemoModeViewModel(sessionManager)
        val replayVm = DemoVideoReplayViewModel(MutableStateFlow(DemoVideoReplayState.Idle), { _, _ -> Job() }, {})
        val scanVm = ScanViewModel(detector, modeRepo, NoOpStorage(), sessionManager = sessionManager)
        val mapVm = MapViewModel(modeRepo, sessionManager)
        val reportVm = ReportViewModel(modeRepo, sessionManager = sessionManager)
        val reviewVm = ReviewViewModel(modeRepo, sessionManager)

        try {
            composeRule.runOnUiThread { MapLibre.getInstance(composeRule.activity) }
            composeRule.setContent {
                RoadLensTheme {
                    RoadLensApp(
                        viewModel = scanVm,
                        mapViewModel = mapVm,
                        reportViewModel = reportVm,
                        reviewViewModel = reviewVm,
                        demoModeViewModel = demoModeVm,
                        demoVideoReplayViewModel = replayVm,
                        detector = detector,
                        showSplashInitially = false
                    )
                }
            }

            composeRule.onNodeWithText("More").performClick()
            composeRule.onNodeWithText("Start Demo Mode").performClick()
            composeRule.waitUntil(3_000L) { demoModeVm.uiState.value.isDemo && !demoModeVm.uiState.value.isTransitioning }

            composeRule.onNodeWithText("Scan").performClick()
            composeRule.runOnUiThread { scanVm.startCameraScan("DL-02-FAIL", "Depot") }
            composeRule.waitUntil(3_000L) { scanVm.uiState.value.cameraState.isScanning }

            // Stop scan externally so lifecycle enters STOPPING_DRAINING while finishGate holds drain
            composeRule.runOnUiThread { scanVm.stopCameraScan("Yard") }
            assertEquals(CameraScanLifecycleState.STOPPING_DRAINING, scanVm.cameraScanLifecycleState())
            composeRule.onNodeWithText("Dataset Lab").assertIsNotEnabled()

            // RETURN TO LIVE during STOPPING_DRAINING awaits drain without redundant confirmation dialog
            composeRule.onNodeWithText("RETURN TO LIVE").performClick()
            composeRule.onNodeWithText("Stop Active Scan & Return to LIVE?").assertDoesNotExist()
            composeRule.waitUntil(3_000L) { demoModeVm.uiState.value.isStoppingScan }
            composeRule.onNodeWithText("Stopping scan…").assertIsDisplayed()

            // Complete finishGate with simulated persistence failure -> exits to LIVE Home + shows exit notice dialog
            finishGate.complete(Unit)
            composeRule.waitUntil(5_000L) { !demoModeVm.uiState.value.isDemo && !demoModeVm.uiState.value.isTransitioning }
            assertEquals(AppDataMode.LIVE, sessionManager.currentContext.mode)
            composeRule.onNodeWithText("Demo Exit Notice").assertIsDisplayed()
            composeRule.onNodeWithText("Returned to LIVE Mode, but some Demo scan data could not be saved before closing.").assertIsDisplayed()
            composeRule.onNodeWithText("OK").performClick()
            composeRule.onNodeWithText("Demo Exit Notice").assertDoesNotExist()
            composeRule.onNodeWithText("Returned to LIVE Mode, but some Demo scan data could not be saved before closing.").assertDoesNotExist()
            assertNull(demoModeVm.uiState.value.exitNotice)
            composeRule.onNodeWithText("Road Defect Overview").assertIsDisplayed()
        } finally {
            finishGate.complete(Unit)
            runBlocking { if (sessionManager.currentContext.isDemo) sessionManager.exitDemoMode() }
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun floatingReturnToLive_stopFailure_showsError_keepsDemoAndFab_clearsOnDismiss_andRetriesToLive() {
        grantPermissions()
        val tempRoot = File(composeRule.activity.cacheDir, "rtl_stop_fail_${System.nanoTime()}").apply { mkdirs() }
        val sessionManager = DemoSessionManager(
            productionDataSource = NoOpDataSource(),
            productionEvidenceStorage = NoOpStorage(),
            demoEvidenceRootDir = File(tempRoot, DemoEvidenceStorage.DEMO_EVIDENCE_FOLDER)
        )
        val modeRepo = ModeAwareRoadInspectionRepository(sessionManager)
        val detector = fakeDetector()
        val demoModeVm = DemoModeViewModel(sessionManager)
        val replayVm = DemoVideoReplayViewModel(MutableStateFlow(DemoVideoReplayState.Idle), { _, _ -> Job() }, {})
        val scanVm = ScanViewModel(detector, modeRepo, NoOpStorage(), sessionManager = sessionManager)
        val mapVm = MapViewModel(modeRepo, sessionManager)
        val reportVm = ReportViewModel(modeRepo, sessionManager = sessionManager)
        val reviewVm = ReviewViewModel(modeRepo, sessionManager)

        try {
            composeRule.runOnUiThread { MapLibre.getInstance(composeRule.activity) }
            composeRule.setContent {
                RoadLensTheme {
                    RoadLensApp(
                        viewModel = scanVm,
                        mapViewModel = mapVm,
                        reportViewModel = reportVm,
                        reviewViewModel = reviewVm,
                        demoModeViewModel = demoModeVm,
                        demoVideoReplayViewModel = replayVm,
                        detector = detector,
                        showSplashInitially = false
                    )
                }
            }

            composeRule.onNodeWithText("More").performClick()
            composeRule.onNodeWithText("Start Demo Mode").performClick()
            composeRule.waitUntil(3_000L) { demoModeVm.uiState.value.isDemo && !demoModeVm.uiState.value.isTransitioning }

            composeRule.onNodeWithText("Scan").performClick()
            composeRule.runOnUiThread { scanVm.startCameraScan("DL-03-STOP", "Depot") }
            composeRule.waitUntil(3_000L) { scanVm.uiState.value.cameraState.isScanning }

            scanVm.stopRequestOverrideForTesting = { throw RuntimeException("Simulated stop failure") }

            // 1. Confirm exit -> stop request fails -> visible error, stays in Demo, FAB ready for retry
            composeRule.onNodeWithTag("demo_return_to_live_fab").assertIsDisplayed().performClick()
            composeRule.onNodeWithText("Stop Active Scan & Return to LIVE?").assertIsDisplayed()
            composeRule.onNodeWithText("Stop Scan & Return to LIVE").performClick()
            composeRule.waitUntil(3_000L) {
                demoModeVm.uiState.value.transitionMessage != null && !demoModeVm.uiState.value.isTransitioning
            }

            composeRule.onNodeWithTag("demo_transition_snackbar_host").assertIsDisplayed()
            composeRule.onNodeWithText("Simulated stop failure").assertIsDisplayed()
            assertTrue(demoModeVm.uiState.value.isDemo)
            assertEquals(AppDataMode.DEMO, sessionManager.currentContext.mode)
            composeRule.onNodeWithTag("demo_return_to_live_fab").assertIsDisplayed().assertIsEnabled()
            composeRule.onNodeWithText("RETURN TO LIVE").assertIsDisplayed()

            // 2. Dismiss clears the error message
            composeRule.onNodeWithText("Dismiss").assertIsDisplayed().performClick()
            composeRule.onNodeWithText("Simulated stop failure").assertDoesNotExist()
            assertNull(demoModeVm.uiState.value.transitionMessage)

            // 3. Subsequent retry succeeds and exits cleanly with no error
            scanVm.stopRequestOverrideForTesting = null
            composeRule.onNodeWithText("RETURN TO LIVE").performClick()
            composeRule.onNodeWithText("Stop Scan & Return to LIVE").performClick()
            composeRule.waitUntil(5_000L) { !demoModeVm.uiState.value.isDemo && !demoModeVm.uiState.value.isTransitioning }

            assertEquals(AppDataMode.LIVE, sessionManager.currentContext.mode)
            assertNull(demoModeVm.uiState.value.transitionMessage)
            assertNull(demoModeVm.uiState.value.exitNotice)
            composeRule.onNodeWithText("Simulated stop failure").assertDoesNotExist()
            composeRule.onNodeWithText("Dismiss").assertDoesNotExist()
            composeRule.onNodeWithText("Road Defect Overview").assertIsDisplayed()
        } finally {
            scanVm.stopRequestOverrideForTesting = null
            runBlocking { if (sessionManager.currentContext.isDemo) sessionManager.exitDemoMode() }
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun floatingReturnToLive_drainTimeout_showsError_keepsDemoAndFab_clearsOnRetry_andReturnsToLive() {
        grantPermissions()
        val tempRoot = File(composeRule.activity.cacheDir, "rtl_timeout_${System.nanoTime()}").apply { mkdirs() }
        val finishGate = CompletableDeferred<Unit>()
        val sessionManager = DemoSessionManager(
            productionDataSource = NoOpDataSource(),
            productionEvidenceStorage = NoOpStorage(),
            demoEvidenceRootDir = File(tempRoot, DemoEvidenceStorage.DEMO_EVIDENCE_FOLDER),
            demoRepositoryFactory = { storage, appV, modelV ->
                val delegate = DemoInMemoryRepository(storage, appV, modelV)
                object : RoadInspectionDataSource by delegate {
                    override suspend fun finishSessionWithTelemetry(
                        sessionId: String, distanceM: Float, validGpsFixCount: Int, totalAnalyzedFrames: Int, stopLocation: String?
                    ) {
                        finishGate.await()
                        delegate.finishSessionWithTelemetry(sessionId, distanceM, validGpsFixCount, totalAnalyzedFrames, stopLocation)
                    }
                }
            }
        )
        val modeRepo = ModeAwareRoadInspectionRepository(sessionManager)
        val detector = fakeDetector()
        val demoModeVm = DemoModeViewModel(sessionManager)
        val replayVm = DemoVideoReplayViewModel(MutableStateFlow(DemoVideoReplayState.Idle), { _, _ -> Job() }, {})
        val scanVm = ScanViewModel(detector, modeRepo, NoOpStorage(), sessionManager = sessionManager)
        val mapVm = MapViewModel(modeRepo, sessionManager)
        val reportVm = ReportViewModel(modeRepo, sessionManager = sessionManager)
        val reviewVm = ReviewViewModel(modeRepo, sessionManager)

        try {
            composeRule.runOnUiThread { MapLibre.getInstance(composeRule.activity) }
            composeRule.setContent {
                RoadLensTheme {
                    RoadLensApp(
                        viewModel = scanVm,
                        mapViewModel = mapVm,
                        reportViewModel = reportVm,
                        reviewViewModel = reviewVm,
                        demoModeViewModel = demoModeVm,
                        demoVideoReplayViewModel = replayVm,
                        detector = detector,
                        showSplashInitially = false
                    )
                }
            }

            composeRule.onNodeWithText("More").performClick()
            composeRule.onNodeWithText("Start Demo Mode").performClick()
            composeRule.waitUntil(3_000L) { demoModeVm.uiState.value.isDemo && !demoModeVm.uiState.value.isTransitioning }

            composeRule.onNodeWithText("Scan").performClick()
            composeRule.runOnUiThread { scanVm.startCameraScan("DL-04-TIMEOUT", "Depot") }
            composeRule.waitUntil(3_000L) { scanVm.uiState.value.cameraState.isScanning }

            // 1. Trigger active-scan exit while finishGate holds drain -> hits 5s drain timeout
            composeRule.onNodeWithText("RETURN TO LIVE").performClick()
            composeRule.onNodeWithText("Stop Scan & Return to LIVE").performClick()
            composeRule.waitUntil(8_000L) {
                demoModeVm.uiState.value.transitionMessage != null && !demoModeVm.uiState.value.isTransitioning
            }

            val timeoutMsg = "Timed out waiting for the active Demo scan to finish saving."
            composeRule.onNodeWithTag("demo_transition_snackbar_host").assertIsDisplayed()
            composeRule.onNodeWithText(timeoutMsg).assertIsDisplayed()
            assertTrue(demoModeVm.uiState.value.isDemo)
            assertEquals(AppDataMode.DEMO, sessionManager.currentContext.mode)
            assertEquals(CameraScanLifecycleState.STOPPING_DRAINING, scanVm.cameraScanLifecycleState())
            composeRule.onNodeWithTag("demo_return_to_live_fab").assertIsDisplayed().assertIsEnabled()

            // 2. Retrying clears the stale error immediately and completes transition once drain finishes
            composeRule.onNodeWithText("RETURN TO LIVE").performClick()
            composeRule.waitUntil(3_000L) { demoModeVm.uiState.value.isStoppingScan }
            assertNull(demoModeVm.uiState.value.transitionMessage)
            composeRule.onNodeWithText(timeoutMsg).assertDoesNotExist()

            finishGate.complete(Unit)
            composeRule.waitUntil(5_000L) { !demoModeVm.uiState.value.isDemo && !demoModeVm.uiState.value.isTransitioning }

            assertEquals(AppDataMode.LIVE, sessionManager.currentContext.mode)
            assertNull(demoModeVm.uiState.value.transitionMessage)
            assertNull(demoModeVm.uiState.value.exitNotice)
            composeRule.onNodeWithText(timeoutMsg).assertDoesNotExist()
            composeRule.onNodeWithText("Road Defect Overview").assertIsDisplayed()
        } finally {
            finishGate.complete(Unit)
            runBlocking { if (sessionManager.currentContext.isDemo) sessionManager.exitDemoMode() }
            tempRoot.deleteRecursively()
        }
    }

    private class NoOpStorage : EvidenceStorage {
        override suspend fun saveDetectionEvidence(sessionId: String, frameBitmap: Bitmap, detections: List<RoadDetection>, timestampMs: Long): EvidencePaths? = null
        override suspend fun deleteEvidence(paths: EvidencePaths?) = Unit
        override suspend fun deleteSessionEvidence(sessionId: String, extraFilePaths: List<String>) = Unit
    }

    private class NoOpDataSource : RoadInspectionDataSource {
        override val totalSessions = MutableStateFlow(0)
        override val totalHazards = MutableStateFlow(0)
        override val totalPotholes = MutableStateFlow(0)
        override val pendingReviews = MutableStateFlow(0)
        override suspend fun startSession(vehicleLabel: String, routeLabel: String, sourceMode: String, startLocation: String?, operatorLabel: String?) = ""
        override suspend fun updateSessionTelemetry(sessionId: String, distanceM: Float, validGpsFixCount: Int, totalAnalyzedFrames: Int) = 0
        override suspend fun updateSessionStatus(sessionId: String, status: String) = 0
        override suspend fun finishSessionWithTelemetry(sessionId: String, distanceM: Float, validGpsFixCount: Int, totalAnalyzedFrames: Int, stopLocation: String?) = Unit
        override suspend fun deleteSession(sessionId: String) = Unit
        override fun getAllSessions() = MutableStateFlow(emptyList<ScanSessionEntity>())
        override suspend fun getSessionById(sessionId: String) = null
        override suspend fun recordDetections(sessionId: String, detections: List<RoadDetection>, timestampMs: Long, lat: Double?, lon: Double?, accuracy: Float?, evidencePath: String?, originalEvidencePath: String?, gpsTimestampMs: Long?, gpsSnapshot: FrameGpsSnapshot?) = Unit
        override fun getAllEvents() = MutableStateFlow(emptyList<DetectionEventEntity>())
        override fun getEventsByReviewStatus(status: ReviewStatus) = MutableStateFlow(emptyList<DetectionEventEntity>())
        override fun getEventByIdFlow(eventId: Long) = MutableStateFlow<DetectionEventEntity?>(null)
        override suspend fun updateReview(eventId: Long, status: String, reviewerClass: String?, notes: String?, finalClassId: Int?, reviewerLabel: String?, reviewedAt: Long, severity: String?, clearSeverity: Boolean) = Unit
        override suspend fun updateSeverity(eventId: Long, severity: String?, reviewerLabel: String?, note: String?, reviewedAt: Long) = Unit
        override fun getReviewActionsForEvent(eventId: Long) = MutableStateFlow(emptyList<ReviewActionEntity>())
        override fun getAllReviewActions() = MutableStateFlow(emptyList<ReviewActionEntity>())
        override suspend fun getFleetExportSnapshot() = ExportDataSnapshot(emptyList(), emptyList(), emptyList())
        override suspend fun getSessionExportSnapshot(sessionId: String): ExportDataSnapshot? = null
    }
}
