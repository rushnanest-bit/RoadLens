package com.roadlens.app.ui

import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import com.roadlens.app.data.demo.DemoVideoFrameSampler
import com.roadlens.app.data.demo.DemoVideoMetadata
import com.roadlens.app.data.demo.DemoVideoReplayConfig
import com.roadlens.app.data.demo.DemoVideoReplayCoordinator
import com.roadlens.app.data.demo.DemoVideoReplayState
import com.roadlens.app.data.demo.DemoVideoSelection
import com.roadlens.app.data.demo.DemoVideoSelectionAccess
import com.roadlens.app.data.demo.DemoVideoSelectionResolver
import com.roadlens.app.data.demo.DemoVideoSelectionResult
import com.roadlens.app.data.demo.DemoVideoSource
import com.roadlens.app.data.demo.VideoFrameSession
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ReviewActionEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import com.roadlens.app.data.mode.AppDataMode
import com.roadlens.app.data.mode.DemoSessionManager
import com.roadlens.app.data.repository.RoadInspectionDataSource
import com.roadlens.app.data.storage.DemoEvidenceStorage
import com.roadlens.app.data.storage.EvidencePaths
import com.roadlens.app.data.storage.EvidenceStorage
import com.roadlens.app.domain.model.ExportDataSnapshot
import com.roadlens.app.domain.model.FrameGpsSnapshot
import com.roadlens.app.domain.model.ReviewStatus
import com.roadlens.app.domain.model.RoadDetection
import com.roadlens.app.ui.viewmodel.DemoModeViewModel
import com.roadlens.app.ui.viewmodel.DemoVideoReplayViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.material3.Scaffold
import androidx.compose.ui.unit.dp
import com.roadlens.app.ui.components.DemoReturnToLiveFab
import com.roadlens.app.ui.components.DemoTransitionSnackbarHost
import com.roadlens.app.ui.components.MoreMenuSheet
import com.roadlens.app.ui.components.RoadLensBottomBar
import com.roadlens.app.ui.components.rememberDemoTransitionSnackbarHostState
import com.roadlens.app.ui.navigation.RoadLensTab
import com.roadlens.app.ui.screens.DemoVideoReplayScreen
import com.roadlens.app.ui.screens.HomeScreen
import com.roadlens.app.ui.theme.RoadLensTheme
import com.roadlens.app.ui.viewmodel.OverviewMetricsUiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File

@RunWith(AndroidJUnit4::class)
class DemoModeComposeTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun homeHidesDemoEntryAndDemoVideoReplayCardInBothLiveAndDemoModes() {
        val isDemo = mutableStateOf(false)
        composeRule.setContent {
            RoadLensTheme {
                HomeScreen(
                    metrics = OverviewMetricsUiState(),
                    onStartScan = {},
                    isDemoMode = isDemo.value
                )
            }
        }
        composeRule.onNodeWithText("Road Defect Overview").assertIsDisplayed()
        composeRule.onNodeWithText("Start scanning").assertIsDisplayed()
        composeRule.onNodeWithText("Try Demo Mode").assertDoesNotExist()
        composeRule.onNodeWithText("Enter Demo Mode").assertDoesNotExist()
        composeRule.onNodeWithText("Start Demo Mode").assertDoesNotExist()
        composeRule.onNodeWithText("Demo Video Replay").assertDoesNotExist()
        composeRule.onNodeWithText("Open Demo Video Replay").assertDoesNotExist()

        composeRule.runOnIdle { isDemo.value = true }
        composeRule.onNodeWithText("Road Defect Overview").assertIsDisplayed()
        composeRule.onNodeWithText("Demo Video Replay").assertDoesNotExist()
        composeRule.onNodeWithText("Open Demo Video Replay").assertDoesNotExist()
        composeRule.onNodeWithText("Enter Demo Mode").assertDoesNotExist()
        composeRule.onNodeWithText("Start Demo Mode").assertDoesNotExist()
    }

    @Test
    fun bottomBarDisplaysSixDestinationsAndMoreDoesNotTriggerExistingTabs() {
        var selected = RoadLensTab.HOME
        val selectedTabs = mutableListOf<RoadLensTab>()
        var moreClicks = 0
        val isMoreOpen = mutableStateOf(false)

        composeRule.setContent {
            RoadLensTheme {
                RoadLensBottomBar(
                    selectedTab = selected,
                    onTabSelected = {
                        selected = it
                        selectedTabs.add(it)
                    },
                    isMoreSelected = isMoreOpen.value,
                    onMoreClick = {
                        moreClicks++
                        isMoreOpen.value = true
                    }
                )
            }
        }
        listOf("Home", "Scan", "Map", "Report", "Review", "More").forEach { label ->
            composeRule.onNodeWithText(label).assertIsDisplayed()
        }

        composeRule.onNodeWithText("More").performClick()
        assertEquals(1, moreClicks)
        assertTrue(selectedTabs.isEmpty())
        assertEquals(RoadLensTab.HOME, selected)
        assertTrue(isMoreOpen.value)

        composeRule.runOnIdle { isMoreOpen.value = false }
        composeRule.onNodeWithText("Scan").performClick()
        assertEquals(listOf(RoadLensTab.SCAN), selectedTabs)
        assertEquals(RoadLensTab.SCAN, selected)
    }

    @Test
    fun moreMenuSheetSupportsDemoTransitionsFeedbackAndTransitionDisable() {
        val tempRoot = File(composeRule.activity.cacheDir, "more_menu_test_${System.nanoTime()}").apply { mkdirs() }
        val sessionManager = DemoSessionManager(
            productionDataSource = NoOpLiveDataSource(),
            productionEvidenceStorage = NoOpEvidenceStorage(),
            demoEvidenceRootDir = File(tempRoot, DemoEvidenceStorage.DEMO_EVIDENCE_FOLDER)
        )
        val demoModeVm = DemoModeViewModel(sessionManager)
        val showSheet = mutableStateOf(true)
        var replayOpens = 0

        try {
            composeRule.runOnUiThread {
                org.maplibre.android.MapLibre.getInstance(composeRule.activity)
            }
            composeRule.setContent {
                RoadLensTheme {
                    val state by demoModeVm.uiState.collectAsState()
                    val scope = rememberCoroutineScope()
                    if (showSheet.value) {
                        MoreMenuSheet(
                            isDemoMode = state.isDemo,
                            isTransitioning = state.isTransitioning,
                            transitionMessage = state.transitionMessage,
                            onStartDemoMode = { scope.launch { demoModeVm.enterDemoMode() } },
                            onExitDemoMode = { scope.launch { demoModeVm.exitDemoMode() } },
                            onOpenDemoReplay = {
                                showSheet.value = false
                                replayOpens++
                            },
                            onDismiss = { showSheet.value = false }
                        )
                    }
                }
            }

            // LIVE mode offers Start Demo Mode and reports active-scan block cleanly
            val scanToken = sessionManager.tryAcquireScanAdmission()!!
            composeRule.onNodeWithText("Start Demo Mode").assertIsDisplayed().assertIsEnabled().performClick()
            composeRule.waitUntil(3_000L) {
                demoModeVm.uiState.value.transitionMessage != null && !demoModeVm.uiState.value.isTransitioning
            }
            composeRule.onNodeWithText("Cannot enter Demo Mode while a camera scan is active or draining.").assertIsDisplayed()
            assertEquals(AppDataMode.LIVE, sessionManager.currentContext.mode)
            scanToken.close()

            // Lease holds transition in flight so action disables until lease closes
            val activeLease = sessionManager.tryAcquireLease()!!
            composeRule.onNodeWithText("Start Demo Mode").performClick()
            composeRule.waitUntil(3_000L) { demoModeVm.uiState.value.isTransitioning }
            composeRule.onNodeWithText("Start Demo Mode").assertIsNotEnabled()
            activeLease.close()

            composeRule.waitUntil(3_000L) { demoModeVm.uiState.value.isDemo && !demoModeVm.uiState.value.isTransitioning }
            assertEquals(AppDataMode.DEMO, sessionManager.currentContext.mode)
            composeRule.onNodeWithText("Start Demo Mode").assertDoesNotExist()
            composeRule.onNodeWithText("Open Demo Video Replay").assertIsDisplayed()
            composeRule.onNodeWithText("Exit Demo Mode").assertIsDisplayed().assertIsEnabled().performClick()

            composeRule.waitUntil(3_000L) { !demoModeVm.uiState.value.isDemo && !demoModeVm.uiState.value.isTransitioning }
            assertEquals(AppDataMode.LIVE, sessionManager.currentContext.mode)
            composeRule.onNodeWithText("Start Demo Mode").assertIsDisplayed()
            assertFalse(replayOpens > 0)
        } finally {
            runBlocking { if (sessionManager.currentContext.isDemo) sessionManager.exitDemoMode() }
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun demoReturnToLiveFabIdentifiesAction_enforcesTouchTarget_andGatesTransitionTaps() {
        var returnClicks = 0
        val isTransitioning = mutableStateOf(false)
        val isStoppingScan = mutableStateOf(false)
        composeRule.setContent {
            RoadLensTheme {
                DemoReturnToLiveFab(
                    isTransitioning = isTransitioning.value,
                    onReturnToLive = { returnClicks++ },
                    isStoppingScan = isStoppingScan.value
                )
            }
        }
        composeRule.onNodeWithText("DEMO MODE").assertDoesNotExist()
        composeRule.onNodeWithText("Demo data is isolated from LIVE scanning.").assertDoesNotExist()
        composeRule.onNodeWithTag("demo_return_to_live_fab").assertIsDisplayed().assertIsEnabled()
        composeRule.onNodeWithText("RETURN TO LIVE").assertIsDisplayed().assertIsEnabled()

        val bounds = composeRule.onNodeWithTag("demo_return_to_live_fab").getBoundsInRoot()
        assertTrue("Expected touch target >= 48.dp, got ${bounds.bottom - bounds.top}", bounds.bottom - bounds.top >= 48.dp)

        composeRule.onNodeWithText("RETURN TO LIVE").performClick()
        assertEquals(1, returnClicks)

        composeRule.runOnIdle {
            isTransitioning.value = true
            isStoppingScan.value = true
        }
        composeRule.onNodeWithText("Stopping scan…").assertIsDisplayed()
        composeRule.onNodeWithTag("demo_return_to_live_fab").assertIsNotEnabled().performClick()
        assertEquals(1, returnClicks)

        composeRule.runOnIdle { isStoppingScan.value = false }
        composeRule.onNodeWithText("Switching…").assertIsDisplayed()
        composeRule.onNodeWithTag("demo_return_to_live_fab").assertIsNotEnabled()
    }

    @Test
    fun videoSelectionResolverRejectsInvalidUnsupportedAndInaccessibleDocuments() {
        val uri = Uri.parse("content://provider/document/road.mp4")
        val valid = DemoVideoSelectionResolver(DemoVideoSelectionAccess {
            DemoVideoSelection(it.toString(), "road.mp4", "video/mp4")
        }).resolve(uri)
        assertEquals(DemoVideoSelectionResult.Valid(DemoVideoSelection(uri.toString(), "road.mp4", "video/mp4")), valid)

        val unsupported = DemoVideoSelectionResolver(DemoVideoSelectionAccess {
            DemoVideoSelection(it.toString(), "photo.jpg", "image/jpeg")
        }).resolve(uri)
        assertEquals("Choose a supported video file.", (unsupported as DemoVideoSelectionResult.Invalid).message)

        val inaccessible = DemoVideoSelectionResolver(DemoVideoSelectionAccess {
            throw SecurityException("permission revoked")
        }).resolve(uri)
        assertEquals("RoadLens cannot access this video. Select it again.", (inaccessible as DemoVideoSelectionResult.Invalid).message)

        val invalidUri = DemoVideoSelectionResolver(DemoVideoSelectionAccess {
            error("Invalid URI must be rejected before document access")
        }).resolve(Uri.parse("file:///private/road.mp4"))
        assertTrue(invalidUri is DemoVideoSelectionResult.Invalid)
    }

    @Test
    fun replayFoundationExplainsSampleDemoAndReturnsToDemoWorkflow() {
        var backClicks = 0
        val replayState = MutableStateFlow<DemoVideoReplayState>(DemoVideoReplayState.Idle)
        val viewModel = DemoVideoReplayViewModel(replayState, { _, _ -> Job() }, {})
        composeRule.setContent {
            RoadLensTheme {
                DemoVideoReplayScreen(
                    viewModel = viewModel,
                    onBackToDemoWorkflow = { backClicks++ }
                )
            }
        }
        composeRule.onNodeWithText("Sample Demo").assertIsDisplayed()
        composeRule.onNodeWithText("Source: sample_video.mp4").assertIsDisplayed()
        composeRule.onNodeWithText("Bundled sample video with synchronized YOLO11n defect overlays.").assertIsDisplayed()
        composeRule.onNodeWithText("Choose Your Own Video").assertDoesNotExist()
        composeRule.onNodeWithText("Start replay").assertDoesNotExist()
        composeRule.onNodeWithText("Back to Demo workflow").performClick()
        assertEquals(1, backClicks)
    }

    @Test
    fun roadLensAppMoreMenuEntersAndExitsDemoModePreservingNavigation() {
        val instrumentation = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
        val packageName = instrumentation.targetContext.packageName
        com.roadlens.app.domain.util.PermissionHelper.REQUIRED_SCAN_PERMISSIONS.forEach { permission ->
            instrumentation.uiAutomation.grantRuntimePermission(packageName, permission)
        }

        val tempRoot = File(composeRule.activity.cacheDir, "roadlens_app_more_${System.nanoTime()}").apply { mkdirs() }
        val liveRepo = NoOpLiveDataSource()
        val liveStorage = NoOpEvidenceStorage()
        val sessionManager = DemoSessionManager(
            productionDataSource = liveRepo,
            productionEvidenceStorage = liveStorage,
            demoEvidenceRootDir = File(tempRoot, DemoEvidenceStorage.DEMO_EVIDENCE_FOLDER)
        )
        val modeRepo = com.roadlens.app.data.mode.ModeAwareRoadInspectionRepository(sessionManager)
        val detector = object : com.roadlens.app.ai.RoadDefectDetector {
            override fun detectOnly(bitmap: Bitmap) = emptyList<RoadDetection>()
            override fun detect(bitmap: Bitmap) = com.roadlens.app.domain.model.DetectionResult(bitmap, emptyList())
            override fun close() = Unit
        }
        val demoModeVm = DemoModeViewModel(sessionManager)
        val replayVm = DemoVideoReplayViewModel(MutableStateFlow(DemoVideoReplayState.Idle), { _, _ -> Job() }, {})
        val scanVm = com.roadlens.app.ui.viewmodel.ScanViewModel(detector, modeRepo, liveStorage, sessionManager = sessionManager)
        val mapVm = com.roadlens.app.ui.viewmodel.MapViewModel(modeRepo, sessionManager)
        val reportVm = com.roadlens.app.ui.viewmodel.ReportViewModel(modeRepo, sessionManager = sessionManager)
        val reviewVm = com.roadlens.app.ui.viewmodel.ReviewViewModel(modeRepo, sessionManager)

        try {
            composeRule.runOnUiThread {
                org.maplibre.android.MapLibre.getInstance(composeRule.activity)
            }
            composeRule.setContent {
                RoadLensTheme {
                    com.roadlens.app.ui.RoadLensApp(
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

            composeRule.onNodeWithText("Road Defect Overview").assertIsDisplayed()
            composeRule.onNodeWithText("Enter Demo Mode").assertDoesNotExist()
            composeRule.onNodeWithTag("demo_return_to_live_fab").assertDoesNotExist()
            composeRule.onNodeWithText("RETURN TO LIVE").assertDoesNotExist()
            composeRule.onNodeWithText("More").assertIsDisplayed().performClick()
            composeRule.onNodeWithText("Start Demo Mode").assertIsDisplayed().performClick()

            composeRule.waitUntil(3_000L) {
                demoModeVm.uiState.value.isDemo && !demoModeVm.uiState.value.isTransitioning
            }
            composeRule.onNodeWithText("DEMO MODE").assertDoesNotExist()
            composeRule.onNodeWithText("Demo data is isolated from LIVE scanning.").assertDoesNotExist()
            composeRule.onNodeWithTag("demo_return_to_live_fab").assertIsDisplayed()
            composeRule.onNodeWithText("RETURN TO LIVE").assertIsDisplayed()
            composeRule.onNodeWithText("Open Demo Video Replay").assertDoesNotExist()

            val rootBounds = composeRule.onRoot().getBoundsInRoot()
            val fabBounds = composeRule.onNodeWithTag("demo_return_to_live_fab").getBoundsInRoot()
            val moreBounds = composeRule.onNodeWithText("More").getBoundsInRoot()
            assertTrue(
                "Expected FAB on bottom-right half (left=${fabBounds.left}, root=${rootBounds.left}..${rootBounds.right})",
                fabBounds.left >= rootBounds.left + (rootBounds.right - rootBounds.left) / 2
            )
            assertTrue("Expected FAB above bottom navigation bar", fabBounds.bottom <= moreBounds.top)

            composeRule.onNodeWithText("Map").performClick()
            val mapFabBounds = composeRule.onNodeWithText("⌖").getBoundsInRoot()
            val mapReturnFabBounds = composeRule.onNodeWithTag("demo_return_to_live_fab").getBoundsInRoot()
            assertTrue("Expected Map recenter FAB above Return to LIVE FAB", mapFabBounds.bottom <= mapReturnFabBounds.top)
            composeRule.onNodeWithText("Home").performClick()

            composeRule.onNodeWithText("More").performClick()
            composeRule.onNodeWithText("Open Demo Video Replay").assertIsDisplayed()
            composeRule.onNodeWithText("Exit Demo Mode").assertIsDisplayed().performClick()

            composeRule.waitUntil(3_000L) {
                !demoModeVm.uiState.value.isDemo && !demoModeVm.uiState.value.isTransitioning
            }
            composeRule.onNodeWithTag("demo_return_to_live_fab").assertDoesNotExist()
            composeRule.onNodeWithText("RETURN TO LIVE").assertDoesNotExist()
            composeRule.onNodeWithText("DEMO MODE").assertDoesNotExist()
            composeRule.onNodeWithText("Road Defect Overview").assertIsDisplayed()
            composeRule.onNodeWithText("Enter Demo Mode").assertDoesNotExist()
        } finally {
            runBlocking { if (sessionManager.currentContext.isDemo) sessionManager.exitDemoMode() }
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun videoSelectionResolverAcceptsUnknownNullMimeType() {
        val uri = Uri.parse("content://provider/document/road_unknown")
        val resolved = DemoVideoSelectionResolver(DemoVideoSelectionAccess {
            DemoVideoSelection(it.toString(), "road_unknown", null)
        }).resolve(uri)
        assertEquals(DemoVideoSelectionResult.Valid(DemoVideoSelection(uri.toString(), "road_unknown", null)), resolved)
    }

    @Test
    fun replayScreen_preAnalysisStatesGatePlayback_hidePersonalPicker_andCancelOrRetryCleanly() {
        val replayState = MutableStateFlow<DemoVideoReplayState>(DemoVideoReplayState.Idle)
        val timeline = MutableStateFlow<com.roadlens.app.data.demo.DemoVideoAnalysisTimeline?>(null)
        var capturedSource: DemoVideoSource? = null
        val cancelledReasons = mutableListOf<String>()
        val activeJob = Job()
        val viewModel = DemoVideoReplayViewModel(
            replayStateSource = replayState,
            startReplayRequest = { source, _ ->
                capturedSource = source
                activeJob
            },
            cancelReplayRequest = { cancelledReasons += it },
            analysisTimelineSource = timeline
        )

        composeRule.setContent {
            RoadLensTheme {
                DemoVideoReplayScreen(viewModel = viewModel, onBackToDemoWorkflow = {})
            }
        }

        // Personal picker absent; playback viewport and controls gated before Completed + timeline
        composeRule.onNodeWithText("Choose Your Own Video").assertDoesNotExist()
        composeRule.onNodeWithText("Start replay").assertDoesNotExist()
        composeRule.onNodeWithTag("sample_demo_video_viewport").assertDoesNotExist()
        composeRule.onNodeWithTag("sample_demo_seek_slider").assertDoesNotExist()
        composeRule.onNodeWithText("Play Sample Demo").assertIsDisplayed().assertIsEnabled().performClick()
        assertEquals(DemoVideoSource.BundledAsset("Demo/sample_video.mp4"), capturedSource)
        composeRule.onNodeWithText("Play Sample Demo").assertIsNotEnabled()

        replayState.value = DemoVideoReplayState.Running("sample_video.mp4", "s1", 2, 5, 2_000L, 5_000L, 1)
        composeRule.onNodeWithText("Analyzing sample_video.mp4").assertIsDisplayed()
        composeRule.onNodeWithText("Frames: 2 / 5").assertIsDisplayed()
        composeRule.onNodeWithText("Detections: 1").assertIsDisplayed()
        composeRule.onNodeWithTag("sample_demo_video_viewport").assertDoesNotExist()
        composeRule.onNodeWithText("Cancel analysis").assertIsDisplayed().assertIsEnabled().performClick()
        assertEquals(listOf("Video replay cancelled."), cancelledReasons)

        activeJob.complete()
        replayState.value = DemoVideoReplayState.Cancelled("sample_video.mp4", "s1", 2, 5, 1, "Video replay cancelled.")
        composeRule.onNodeWithText("Analysis cancelled: sample_video.mp4").assertIsDisplayed()
        composeRule.onNodeWithText("Retry Sample Demo").assertIsEnabled()
        composeRule.onNodeWithTag("sample_demo_video_viewport").assertDoesNotExist()

        replayState.value = DemoVideoReplayState.Failed("sample_video.mp4", "s1", 1, 5, 0, "Could not decode frame.")
        composeRule.onNodeWithText("Analysis failed: sample_video.mp4").assertIsDisplayed()
        composeRule.onNodeWithText("Could not decode frame.").assertIsDisplayed()
        composeRule.onNodeWithText("Retry Sample Demo").assertIsEnabled()
        composeRule.onNodeWithTag("sample_demo_video_viewport").assertDoesNotExist()
    }

    @Test
    fun replayScreen_completedTimelineEnablesPlayer_syncsOverlaysOnSeek_andSupportsErrorRetry() {
        val sampleSource = DemoVideoSource.BundledAsset("Demo/sample_video.mp4")
        val replayState = MutableStateFlow<DemoVideoReplayState>(
            DemoVideoReplayState.Completed("sample_video.mp4", "s1", 4, 4, 4_000L, 3)
        )
        val pothole = RoadDetection(3, "Pothole (D40)", 0.91f, 100f, 120f, 220f, 240f, 960, 540)
        val crack1 = RoadDetection(0, "Longitudinal Crack (D00)", 0.80f, 300f, 150f, 400f, 260f, 960, 540)
        val crack2 = RoadDetection(1, "Transverse Crack (D10)", 0.78f, 450f, 160f, 560f, 270f, 960, 540)
        val timeline = MutableStateFlow<com.roadlens.app.data.demo.DemoVideoAnalysisTimeline?>(
            com.roadlens.app.data.demo.DemoVideoAnalysisTimeline(
                source = sampleSource,
                generationId = 2L,
                sampleIntervalMs = 1_000L,
                durationMs = 4_000L,
                videoWidth = 1280,
                videoHeight = 720,
                frames = listOf(
                    com.roadlens.app.data.demo.SampledVideoFrameDetections(0L, 960, 540, listOf(pothole)),
                    com.roadlens.app.data.demo.SampledVideoFrameDetections(1_000L, 960, 540, emptyList()),
                    com.roadlens.app.data.demo.SampledVideoFrameDetections(2_000L, 960, 540, emptyList()),
                    com.roadlens.app.data.demo.SampledVideoFrameDetections(3_000L, 960, 540, listOf(crack1, crack2))
                )
            )
        )
        val viewModel = DemoVideoReplayViewModel(replayState, { _, _ -> Job() }, {}, analysisTimelineSource = timeline)

        composeRule.setContent {
            RoadLensTheme {
                DemoVideoReplayScreen(viewModel = viewModel, onBackToDemoWorkflow = {})
            }
        }

        composeRule.onNodeWithTag("sample_demo_video_viewport").assertIsDisplayed()
        composeRule.onNodeWithTag("sample_demo_overlay_canvas").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Sample video overlay: 1 detections").assertExists()
        composeRule.onNodeWithText("Frame detections (1): Pothole (D40)").performScrollTo().assertIsDisplayed()

        // Seek forward +3s -> resolves frame 3_000ms with 2 cracks
        composeRule.onNodeWithText("+3s").performScrollTo().performClick()
        composeRule.onNodeWithContentDescription("Sample video overlay: 2 detections").assertExists()
        composeRule.onNodeWithText("Frame detections (2): Longitudinal Crack (D00), Transverse Crack (D10)").assertIsDisplayed()

        // Seek backward to 1_000ms empty frame -> clears overlay detections deterministically
        composeRule.runOnIdle { viewModel.playbackController.commitSeek(1_000L, 4_000L) }
        composeRule.onNodeWithContentDescription("Sample video overlay: 0 detections").assertExists()
        composeRule.onNodeWithText("No defects in current frame").assertIsDisplayed()

        // Completion transitions Play -> Replay, and tapping Replay restarts at 0ms
        composeRule.runOnIdle { viewModel.playbackController.onPlaybackCompleted(4_000L) }
        composeRule.onNodeWithText("Replay").performScrollTo().assertIsDisplayed().performClick()
        assertEquals(0L, viewModel.playbackState.value.positionMs)
        assertTrue(viewModel.playbackState.value.isPlaying)

        // Recoverable playback error surfaces Retry playback
        composeRule.runOnIdle { viewModel.playbackController.onPlaybackError("Decoder error") }
        composeRule.onNodeWithText("Playback error").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("Retry playback").performScrollTo().performClick()
        composeRule.onNodeWithText("Playback error").assertDoesNotExist()
    }

    @Test
    fun homeScreen_showsReplayRunningIndicatorOnlyInDemoModeAndReopensWithoutRestart() {
        val isDemo = mutableStateOf(false)
        val replayState = mutableStateOf<DemoVideoReplayState>(
            DemoVideoReplayState.Running("highway.mp4", "s1", 2, 4, 2_000L, 4_000L, 1)
        )
        var openClicks = 0

        composeRule.setContent {
            RoadLensTheme {
                HomeScreen(
                    metrics = OverviewMetricsUiState(),
                    onStartScan = {},
                    isDemoMode = isDemo.value,
                    replayState = replayState.value,
                    onOpenDemoReplay = { openClicks++ }
                )
            }
        }

        composeRule.onNodeWithText("Demo Video Replay Running").assertDoesNotExist()

        composeRule.runOnIdle { isDemo.value = true }
        composeRule.onNodeWithText("Demo Video Replay Running").assertIsDisplayed()
        composeRule.onNodeWithText("Continuing in background · highway.mp4").assertIsDisplayed()
        composeRule.onNodeWithText("Frames: 2 / 4 · Detections: 1").assertIsDisplayed()
        composeRule.onNodeWithText("View replay").performClick()
        assertEquals(1, openClicks)

        composeRule.runOnIdle {
            replayState.value = DemoVideoReplayState.Completed("highway.mp4", "s1", 4, 4, 4_000L, 1)
        }
        composeRule.onNodeWithText("Demo Video Replay Running").assertDoesNotExist()
    }

    @Test
    fun roadLensApp_replaySurvivesBackAndTabNavigation_andReopeningShowsLiveProgress() {
        val instrumentation = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
        val packageName = instrumentation.targetContext.packageName
        com.roadlens.app.domain.util.PermissionHelper.REQUIRED_SCAN_PERMISSIONS.forEach { permission ->
            instrumentation.uiAutomation.grantRuntimePermission(packageName, permission)
        }

        val tempRoot = File(composeRule.activity.cacheDir, "roadlens_replay_nav_${System.nanoTime()}").apply { mkdirs() }
        val sessionManager = DemoSessionManager(
            productionDataSource = NoOpLiveDataSource(),
            productionEvidenceStorage = NoOpEvidenceStorage(),
            demoEvidenceRootDir = File(tempRoot, DemoEvidenceStorage.DEMO_EVIDENCE_FOLDER)
        )
        val modeRepo = com.roadlens.app.data.mode.ModeAwareRoadInspectionRepository(sessionManager)
        val detector = object : com.roadlens.app.ai.RoadDefectDetector {
            override fun detectOnly(bitmap: Bitmap) = emptyList<RoadDetection>()
            override fun detect(bitmap: Bitmap) = com.roadlens.app.domain.model.DetectionResult(bitmap, emptyList())
            override fun close() = Unit
        }
        val demoModeVm = DemoModeViewModel(sessionManager)
        val replayState = MutableStateFlow<DemoVideoReplayState>(DemoVideoReplayState.Idle)
        var startCount = 0
        var cancelCount = 0
        val runningJob = Job()
        val replayVm = DemoVideoReplayViewModel(
            replayStateSource = replayState,
            startReplayRequest = { source, _ ->
                startCount++
                replayState.value = DemoVideoReplayState.Running(source.label, "s1", 1, 5, 1_000L, 5_000L, 0)
                runningJob
            },
            cancelReplayRequest = { cancelCount++ }
        )
        val liveStorage = NoOpEvidenceStorage()
        val scanVm = com.roadlens.app.ui.viewmodel.ScanViewModel(detector, modeRepo, liveStorage, sessionManager = sessionManager)
        val mapVm = com.roadlens.app.ui.viewmodel.MapViewModel(modeRepo, sessionManager)
        val reportVm = com.roadlens.app.ui.viewmodel.ReportViewModel(modeRepo, sessionManager = sessionManager)
        val reviewVm = com.roadlens.app.ui.viewmodel.ReviewViewModel(modeRepo, sessionManager)

        try {
            composeRule.runOnUiThread {
                org.maplibre.android.MapLibre.getInstance(composeRule.activity)
            }
            composeRule.setContent {
                RoadLensTheme {
                    com.roadlens.app.ui.RoadLensApp(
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

            // More menu entry automatically starts Sample Demo pre-analysis without a second tap
            composeRule.onNodeWithText("More").performClick()
            composeRule.onNodeWithText("Open Demo Video Replay").performClick()
            composeRule.onNodeWithText("Analyzing sample_video.mp4").assertIsDisplayed()

            // Back closes replay screen without cancelling background replay
            composeRule.runOnUiThread { composeRule.activity.onBackPressedDispatcher.onBackPressed() }
            composeRule.onNodeWithText("Demo Video Replay Running").assertIsDisplayed()
            assertEquals(0, cancelCount)

            // Navigate other Demo tabs while replay updates in background
            composeRule.onNodeWithText("Map").performClick()
            replayState.value = DemoVideoReplayState.Running("sample_video.mp4", "s1", 3, 5, 3_000L, 5_000L, 2)
            composeRule.onNodeWithText("Review").performClick()
            composeRule.onNodeWithText("Home").performClick()

            composeRule.onNodeWithText("Demo Video Replay Running").assertIsDisplayed()
            composeRule.onNodeWithText("Frames: 3 / 5 · Detections: 2").assertIsDisplayed()
            composeRule.onNodeWithText("View replay").performClick()

            composeRule.onNodeWithText("Analyzing sample_video.mp4").assertIsDisplayed()
            composeRule.onNodeWithText("Frames: 3 / 5").assertIsDisplayed()
            composeRule.onNodeWithText("Detections: 2").assertIsDisplayed()
            assertEquals(1, startCount)
            assertEquals(0, cancelCount)
        } finally {
            runningJob.complete()
            runBlocking { if (sessionManager.currentContext.isDemo) sessionManager.exitDemoMode() }
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun roadLensApp_exitAndReenterDemoMode_clearsTimelineAndResetsPlaybackToIdle() {
        val instrumentation = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
        val packageName = instrumentation.targetContext.packageName
        com.roadlens.app.domain.util.PermissionHelper.REQUIRED_SCAN_PERMISSIONS.forEach { permission ->
            instrumentation.uiAutomation.grantRuntimePermission(packageName, permission)
        }

        val tempRoot = File(composeRule.activity.cacheDir, "roadlens_gen_reset_${System.nanoTime()}").apply { mkdirs() }
        val coordinatorHolder = arrayOfNulls<DemoVideoReplayCoordinator>(1)
        val sessionManager = DemoSessionManager(
            productionDataSource = NoOpLiveDataSource(),
            productionEvidenceStorage = NoOpEvidenceStorage(),
            demoEvidenceRootDir = File(tempRoot, DemoEvidenceStorage.DEMO_EVIDENCE_FOLDER),
            onContextRetired = { retired -> coordinatorHolder[0]?.onModeContextRetired(retired) },
            onModeTransitioned = { next -> coordinatorHolder[0]?.onModeTransitioned(next) }
        )
        val modeRepo = com.roadlens.app.data.mode.ModeAwareRoadInspectionRepository(sessionManager)
        val detector = object : com.roadlens.app.ai.RoadDefectDetector {
            override fun isModelLoaded() = true
            override fun detectOnly(bitmap: Bitmap) = emptyList<RoadDetection>()
            override fun detect(bitmap: Bitmap) = com.roadlens.app.domain.model.DetectionResult(bitmap, emptyList())
            override fun close() = Unit
        }
        val frameSampler = object : DemoVideoFrameSampler {
            override fun openSession(source: DemoVideoSource) = object : VideoFrameSession {
                override val metadata = DemoVideoMetadata(3_000L, 640, 480, 0)
                override fun extractFrameAt(timeMs: Long, maxDimensionPx: Int): Bitmap =
                    Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
                override fun close() = Unit
            }
        }
        val coordinator = DemoVideoReplayCoordinator(
            detector = detector,
            sessionManager = sessionManager,
            frameSampler = frameSampler
        ).also { coordinatorHolder[0] = it }
        val demoModeVm = DemoModeViewModel(sessionManager)
        val replayVm = DemoVideoReplayViewModel(coordinator)
        val liveStorage = NoOpEvidenceStorage()
        val scanVm = com.roadlens.app.ui.viewmodel.ScanViewModel(detector, modeRepo, liveStorage, sessionManager = sessionManager)
        val mapVm = com.roadlens.app.ui.viewmodel.MapViewModel(modeRepo, sessionManager)
        val reportVm = com.roadlens.app.ui.viewmodel.ReportViewModel(modeRepo, sessionManager = sessionManager)
        val reviewVm = com.roadlens.app.ui.viewmodel.ReviewViewModel(modeRepo, sessionManager)

        try {
            composeRule.runOnUiThread {
                org.maplibre.android.MapLibre.getInstance(composeRule.activity)
            }
            composeRule.setContent {
                RoadLensTheme {
                    com.roadlens.app.ui.RoadLensApp(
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

            // 1. Enter Demo Mode via More -> Start Demo Mode, open Scan -> Play Sample Demo
            composeRule.onNodeWithText("More").performClick()
            composeRule.onNodeWithText("Start Demo Mode").performClick()
            composeRule.waitUntil(3_000L) { demoModeVm.uiState.value.isDemo && !demoModeVm.uiState.value.isTransitioning }
            composeRule.onNodeWithText("Scan").performClick()
            composeRule.onNodeWithText("Play Sample Demo").performClick()

            composeRule.waitUntil(5_000L) { replayVm.replayState.value is DemoVideoReplayState.Completed }
            composeRule.onNodeWithTag("sample_demo_video_viewport").assertIsDisplayed()
            val firstSessionId = (replayVm.replayState.value as DemoVideoReplayState.Completed).sessionId

            // Reopening in same generation restores completed timeline without rerunning YOLO
            composeRule.onNodeWithText("Back to Demo workflow").performScrollTo().performClick()
            composeRule.onNodeWithText("Play Sample Demo").performClick()
            composeRule.onNodeWithTag("sample_demo_video_viewport").assertIsDisplayed()
            assertEquals(firstSessionId, (replayVm.replayState.value as DemoVideoReplayState.Completed).sessionId)

            // 2. Exit Demo Mode via floating RETURN TO LIVE button, then re-enter Demo Mode
            composeRule.onNodeWithText("RETURN TO LIVE").performClick()
            composeRule.waitUntil(3_000L) { !demoModeVm.uiState.value.isDemo && !demoModeVm.uiState.value.isTransitioning }
            org.junit.Assert.assertNull(coordinator.analysisTimeline.value)

            composeRule.onNodeWithText("More").performClick()
            composeRule.onNodeWithText("Start Demo Mode").performClick()
            composeRule.waitUntil(3_000L) { demoModeVm.uiState.value.isDemo && !demoModeVm.uiState.value.isTransitioning }

            // 3. New Demo generation starts Idle with null timeline (no auto-start on Demo entry)
            assertEquals(DemoVideoReplayState.Idle, replayVm.replayState.value)
            org.junit.Assert.assertNull(coordinator.analysisTimeline.value)
        } finally {
            runBlocking { if (sessionManager.currentContext.isDemo) sessionManager.exitDemoMode() }
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun roadLensApp_sampleDemoReplaySurvivesTabNavigation_showsHomeIndicator_andResetsOnDemoExit() {
        val instrumentation = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
        val packageName = instrumentation.targetContext.packageName
        com.roadlens.app.domain.util.PermissionHelper.REQUIRED_SCAN_PERMISSIONS.forEach { permission ->
            instrumentation.uiAutomation.grantRuntimePermission(packageName, permission)
        }

        val tempRoot = File(composeRule.activity.cacheDir, "roadlens_sample_nav_${System.nanoTime()}").apply { mkdirs() }
        val coordinatorHolder = arrayOfNulls<DemoVideoReplayCoordinator>(1)
        val sessionManager = DemoSessionManager(
            productionDataSource = NoOpLiveDataSource(),
            productionEvidenceStorage = NoOpEvidenceStorage(),
            demoEvidenceRootDir = File(tempRoot, DemoEvidenceStorage.DEMO_EVIDENCE_FOLDER),
            onContextRetired = { retired -> coordinatorHolder[0]?.onModeContextRetired(retired) },
            onModeTransitioned = { next -> coordinatorHolder[0]?.onModeTransitioned(next) }
        )
        val modeRepo = com.roadlens.app.data.mode.ModeAwareRoadInspectionRepository(sessionManager)
        val detector = object : com.roadlens.app.ai.RoadDefectDetector {
            override fun isModelLoaded() = true
            override fun detectOnly(bitmap: Bitmap) = emptyList<RoadDetection>()
            override fun detect(bitmap: Bitmap) = com.roadlens.app.domain.model.DetectionResult(bitmap, emptyList())
            override fun close() = Unit
        }
        val frameGate = CompletableDeferred<Unit>()
        val frameSampler = object : DemoVideoFrameSampler {
            override fun openSession(source: DemoVideoSource) = object : VideoFrameSession {
                override val metadata = DemoVideoMetadata(2_000L, 640, 480, 0)
                override fun extractFrameAt(timeMs: Long, maxDimensionPx: Int): Bitmap {
                    runBlocking { frameGate.await() }
                    return Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
                }
                override fun close() = Unit
            }
        }
        val coordinator = DemoVideoReplayCoordinator(
            detector = detector,
            sessionManager = sessionManager,
            frameSampler = frameSampler
        ).also { coordinatorHolder[0] = it }
        val demoModeVm = DemoModeViewModel(sessionManager)
        val replayVm = DemoVideoReplayViewModel(coordinator)
        val liveStorage = NoOpEvidenceStorage()
        val scanVm = com.roadlens.app.ui.viewmodel.ScanViewModel(detector, modeRepo, liveStorage, sessionManager = sessionManager)
        val mapVm = com.roadlens.app.ui.viewmodel.MapViewModel(modeRepo, sessionManager)
        val reportVm = com.roadlens.app.ui.viewmodel.ReportViewModel(modeRepo, sessionManager = sessionManager)
        val reviewVm = com.roadlens.app.ui.viewmodel.ReviewViewModel(modeRepo, sessionManager)

        try {
            composeRule.runOnUiThread {
                org.maplibre.android.MapLibre.getInstance(composeRule.activity)
            }
            composeRule.setContent {
                RoadLensTheme {
                    com.roadlens.app.ui.RoadLensApp(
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

            // Entering Demo Mode must not auto-start sample replay
            composeRule.onNodeWithText("More").performClick()
            composeRule.onNodeWithText("Start Demo Mode").performClick()
            composeRule.waitUntil(3_000L) { demoModeVm.uiState.value.isDemo && !demoModeVm.uiState.value.isTransitioning }
            assertEquals(DemoVideoReplayState.Idle, replayVm.replayState.value)

            composeRule.onNodeWithText("Scan").performClick()
            composeRule.onNodeWithText("Play Sample Demo").performClick()
            composeRule.waitUntil(3_000L) { replayVm.replayState.value is DemoVideoReplayState.Running }
            composeRule.onNodeWithText("Analyzing sample_video.mp4").performScrollTo().assertIsDisplayed()

            // Navigating away keeps sample replay running and surfaces Home indicator
            composeRule.runOnUiThread { composeRule.activity.onBackPressedDispatcher.onBackPressed() }
            composeRule.onNodeWithText("Home").performClick()
            composeRule.onNodeWithText("Demo Video Replay Running").assertIsDisplayed()
            composeRule.onNodeWithText("Continuing in background · sample_video.mp4").assertIsDisplayed()
            composeRule.onNodeWithText("Map").performClick()
            composeRule.onNodeWithText("Home").performClick()
            composeRule.onNodeWithText("View replay").performClick()
            composeRule.onNodeWithText("Analyzing sample_video.mp4").performScrollTo().assertIsDisplayed()

            // Demo exit cancels active sample replay and new Demo generation starts Idle
            composeRule.onNodeWithText("RETURN TO LIVE").performClick()
            composeRule.waitUntil(3_000L) { !demoModeVm.uiState.value.isDemo && !demoModeVm.uiState.value.isTransitioning }
            frameGate.complete(Unit)

            composeRule.onNodeWithText("More").performClick()
            composeRule.onNodeWithText("Start Demo Mode").performClick()
            composeRule.waitUntil(3_000L) { demoModeVm.uiState.value.isDemo && !demoModeVm.uiState.value.isTransitioning }
            assertEquals(DemoVideoReplayState.Idle, replayVm.replayState.value)
        } finally {
            frameGate.complete(Unit)
            runBlocking { if (sessionManager.currentContext.isDemo) sessionManager.exitDemoMode() }
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun replayScreen_sliderTapAndFastDragCommitTargetPositionAndSyncOverlay() {
        val sampleSource = DemoVideoSource.BundledAsset("Demo/sample_video.mp4")
        val replayState = MutableStateFlow<DemoVideoReplayState>(
            DemoVideoReplayState.Completed("sample_video.mp4", "s1", 4, 4, 20_000L, 3)
        )
        val pothole = RoadDetection(3, "Pothole (D40)", 0.91f, 100f, 120f, 220f, 240f, 960, 540)
        val crack1 = RoadDetection(0, "Longitudinal Crack (D00)", 0.80f, 300f, 150f, 400f, 260f, 960, 540)
        val crack2 = RoadDetection(1, "Transverse Crack (D10)", 0.78f, 450f, 160f, 560f, 270f, 960, 540)
        val timeline = MutableStateFlow<com.roadlens.app.data.demo.DemoVideoAnalysisTimeline?>(
            com.roadlens.app.data.demo.DemoVideoAnalysisTimeline(
                source = sampleSource,
                generationId = 2L,
                sampleIntervalMs = 5_000L,
                durationMs = 20_000L,
                videoWidth = 1280,
                videoHeight = 720,
                frames = listOf(
                    com.roadlens.app.data.demo.SampledVideoFrameDetections(0L, 960, 540, listOf(pothole)),
                    com.roadlens.app.data.demo.SampledVideoFrameDetections(5_000L, 960, 540, emptyList()),
                    com.roadlens.app.data.demo.SampledVideoFrameDetections(10_000L, 960, 540, emptyList()),
                    com.roadlens.app.data.demo.SampledVideoFrameDetections(15_000L, 960, 540, listOf(crack1, crack2))
                )
            )
        )
        val viewModel = DemoVideoReplayViewModel(replayState, { _, _ -> Job() }, {}, analysisTimelineSource = timeline)

        composeRule.setContent {
            RoadLensTheme {
                DemoVideoReplayScreen(viewModel = viewModel, onBackToDemoWorkflow = {})
            }
        }

        composeRule.onNodeWithContentDescription("Sample video overlay: 1 detections").assertExists()

        // 1. Direct tap on the slider at ~85% width commits >= 15_000ms (does not snap back to 0ms)
        composeRule.onNodeWithTag("sample_demo_seek_slider").performScrollTo().performTouchInput {
            click(Offset(width * 0.85f, centerY))
        }
        val tappedState = viewModel.playbackState.value
        assertTrue("Expected tapped position >= 15000ms, got ${tappedState.positionMs}", tappedState.positionMs >= 15_000L)
        assertEquals(tappedState.positionMs, tappedState.pendingSeekMs)
        assertFalse(tappedState.isSeeking)
        assertTrue(tappedState.seekImmediate)
        composeRule.onNodeWithContentDescription("Sample video overlay: 2 detections").assertExists()
        composeRule.onNodeWithText("Frame detections (2): Longitudinal Crack (D00), Transverse Crack (D10)").assertIsDisplayed()

        // 2. Fast drag back to empty middle frame (~45% width) + immediate release commits without stale capture
        composeRule.onNodeWithTag("sample_demo_seek_slider").performTouchInput {
            swipe(
                start = Offset(width * 0.85f, centerY),
                end = Offset(width * 0.45f, centerY),
                durationMillis = 30L
            )
        }
        val draggedBackState = viewModel.playbackState.value
        assertTrue(
            "Expected fast drag back into 5000..14999ms, got ${draggedBackState.positionMs}",
            draggedBackState.positionMs in 5_000L..14_999L
        )
        assertEquals(draggedBackState.positionMs, draggedBackState.pendingSeekMs)
        assertFalse(draggedBackState.isSeeking)
        assertTrue(draggedBackState.seekImmediate)
        composeRule.onNodeWithContentDescription("Sample video overlay: 0 detections").assertExists()
        composeRule.onNodeWithText("No defects in current frame").assertIsDisplayed()

        // 3. Fast drag forward again (~85% width) commits >= 15_000ms and restores 2 detections
        composeRule.onNodeWithTag("sample_demo_seek_slider").performTouchInput {
            swipe(
                start = Offset(width * 0.25f, centerY),
                end = Offset(width * 0.85f, centerY),
                durationMillis = 30L
            )
        }
        val draggedForwardState = viewModel.playbackState.value
        assertTrue("Expected fast drag forward >= 15000ms, got ${draggedForwardState.positionMs}", draggedForwardState.positionMs >= 15_000L)
        assertEquals(draggedForwardState.positionMs, draggedForwardState.pendingSeekMs)
        assertFalse(draggedForwardState.isSeeking)
        assertTrue(draggedForwardState.seekImmediate)
        composeRule.onNodeWithContentDescription("Sample video overlay: 2 detections").assertExists()
    }

    @Test
    fun replayScreen_disposingUnpreparedOrSeekingPlayer_preservesPosition() {
        val sampleSource = DemoVideoSource.BundledAsset("Demo/sample_video.mp4")
        val replayState = MutableStateFlow<DemoVideoReplayState>(
            DemoVideoReplayState.Completed("sample_video.mp4", "s1", 4, 4, 4_000L, 1)
        )
        val timeline = MutableStateFlow<com.roadlens.app.data.demo.DemoVideoAnalysisTimeline?>(
            com.roadlens.app.data.demo.DemoVideoAnalysisTimeline(
                source = sampleSource,
                generationId = 2L,
                sampleIntervalMs = 1_000L,
                durationMs = 4_000L,
                videoWidth = 1280,
                videoHeight = 720,
                frames = listOf(
                    com.roadlens.app.data.demo.SampledVideoFrameDetections(0L, 960, 540, emptyList()),
                    com.roadlens.app.data.demo.SampledVideoFrameDetections(3_000L, 960, 540, emptyList())
                )
            )
        )
        val viewModel = DemoVideoReplayViewModel(replayState, { _, _ -> Job() }, {}, analysisTimelineSource = timeline)
        val showReplayScreen = mutableStateOf(true)

        composeRule.setContent {
            RoadLensTheme {
                if (showReplayScreen.value) {
                    DemoVideoReplayScreen(viewModel = viewModel, onBackToDemoWorkflow = {})
                }
            }
        }

        // Seek to 3_000ms while player has pendingSeekMs (or is unprepared) and immediately dispose
        composeRule.runOnIdle {
            viewModel.playbackController.previewSeek(3_000L, 4_000L)
            assertEquals(3_000L, viewModel.playbackState.value.positionMs)
            assertEquals(3_000L, viewModel.playbackState.value.pendingSeekMs)
            showReplayScreen.value = false
        }
        composeRule.waitForIdle()

        assertEquals(3_000L, viewModel.playbackState.value.positionMs)
        assertFalse(viewModel.playbackState.value.isPlaying)
        assertFalse(viewModel.playbackState.value.isSeeking)
    }

    @Test
    fun roadLensApp_floatingReturnToLive_visibleAcrossDemoTabs_preventsDuplicateTransition_andHidesInLive() {
        val instrumentation = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
        val packageName = instrumentation.targetContext.packageName
        com.roadlens.app.domain.util.PermissionHelper.REQUIRED_SCAN_PERMISSIONS.forEach { permission ->
            instrumentation.uiAutomation.grantRuntimePermission(packageName, permission)
        }

        val tempRoot = File(composeRule.activity.cacheDir, "roadlens_fab_dup_${System.nanoTime()}").apply { mkdirs() }
        val sessionManager = DemoSessionManager(
            productionDataSource = NoOpLiveDataSource(),
            productionEvidenceStorage = NoOpEvidenceStorage(),
            demoEvidenceRootDir = File(tempRoot, DemoEvidenceStorage.DEMO_EVIDENCE_FOLDER)
        )
        val modeRepo = com.roadlens.app.data.mode.ModeAwareRoadInspectionRepository(sessionManager)
        val detector = object : com.roadlens.app.ai.RoadDefectDetector {
            override fun detectOnly(bitmap: Bitmap) = emptyList<RoadDetection>()
            override fun detect(bitmap: Bitmap) = com.roadlens.app.domain.model.DetectionResult(bitmap, emptyList())
            override fun close() = Unit
        }
        val demoModeVm = DemoModeViewModel(sessionManager)
        val replayVm = DemoVideoReplayViewModel(MutableStateFlow(DemoVideoReplayState.Idle), { _, _ -> Job() }, {})
        val liveStorage = NoOpEvidenceStorage()
        val scanVm = com.roadlens.app.ui.viewmodel.ScanViewModel(detector, modeRepo, liveStorage, sessionManager = sessionManager)
        val mapVm = com.roadlens.app.ui.viewmodel.MapViewModel(modeRepo, sessionManager)
        val reportVm = com.roadlens.app.ui.viewmodel.ReportViewModel(modeRepo, sessionManager = sessionManager)
        val reviewVm = com.roadlens.app.ui.viewmodel.ReviewViewModel(modeRepo, sessionManager)

        try {
            composeRule.runOnUiThread { org.maplibre.android.MapLibre.getInstance(composeRule.activity) }
            composeRule.setContent {
                RoadLensTheme {
                    com.roadlens.app.ui.RoadLensApp(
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

            composeRule.onNodeWithTag("demo_return_to_live_fab").assertDoesNotExist()
            composeRule.onNodeWithText("More").performClick()
            composeRule.onNodeWithText("Start Demo Mode").performClick()
            composeRule.waitUntil(3_000L) { demoModeVm.uiState.value.isDemo && !demoModeVm.uiState.value.isTransitioning }
            val demoGenId = sessionManager.currentContext.generationId

            listOf("Scan", "Map", "Report", "Review", "Home").forEach { tab ->
                composeRule.onNodeWithText(tab).performClick()
                composeRule.onNodeWithTag("demo_return_to_live_fab").assertIsDisplayed()
                composeRule.onNodeWithText("RETURN TO LIVE").assertIsDisplayed()
            }

            val lease = sessionManager.tryAcquireLease()!!
            try {
                composeRule.onNodeWithText("RETURN TO LIVE").performClick()
                composeRule.waitUntil(3_000L) { demoModeVm.uiState.value.isTransitioning }
                composeRule.onNodeWithTag("demo_return_to_live_fab").assertIsNotEnabled()
                composeRule.onNodeWithText("Switching…").assertIsDisplayed()
            } finally {
                lease.close()
            }

            composeRule.waitUntil(3_000L) { !demoModeVm.uiState.value.isDemo && !demoModeVm.uiState.value.isTransitioning }
            assertEquals(AppDataMode.LIVE, sessionManager.currentContext.mode)
            assertEquals(demoGenId + 1, sessionManager.currentContext.generationId)
            composeRule.onNodeWithTag("demo_return_to_live_fab").assertDoesNotExist()
            composeRule.onNodeWithText("RETURN TO LIVE").assertDoesNotExist()
            composeRule.onNodeWithText("Dismiss").assertDoesNotExist()
        } finally {
            runBlocking { if (sessionManager.currentContext.isDemo) sessionManager.exitDemoMode() }
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun demoTransitionSnackbarHost_deduplicatesMessages_clearsOnDismiss_andClearsWhenNull() {
        val message = mutableStateOf<String?>(null)
        var dismissCount = 0
        composeRule.setContent {
            RoadLensTheme {
                val hostState = rememberDemoTransitionSnackbarHostState(
                    message = message.value,
                    onDismissMessage = {
                        dismissCount += 1
                        message.value = null
                    }
                )
                Scaffold(snackbarHost = { DemoTransitionSnackbarHost(hostState) }) { _ -> }
            }
        }

        composeRule.onNodeWithText("Dismiss").assertDoesNotExist()

        composeRule.runOnIdle { message.value = "Could not stop the active scan cleanly." }
        composeRule.onNodeWithText("Could not stop the active scan cleanly.").assertIsDisplayed()
        composeRule.onNodeWithText("Dismiss").assertIsDisplayed().performClick()
        assertEquals(1, dismissCount)
        composeRule.onNodeWithText("Could not stop the active scan cleanly.").assertDoesNotExist()

        composeRule.runOnIdle { message.value = "Timed out waiting for drain." }
        composeRule.onNodeWithText("Timed out waiting for drain.").assertIsDisplayed()
        composeRule.runOnIdle { message.value = null }
        composeRule.onNodeWithText("Timed out waiting for drain.").assertDoesNotExist()
        assertEquals(1, dismissCount)
    }

    private class NoOpEvidenceStorage : EvidenceStorage {
        override suspend fun saveDetectionEvidence(
            sessionId: String,
            frameBitmap: Bitmap,
            detections: List<RoadDetection>,
            timestampMs: Long
        ): EvidencePaths? = null
        override suspend fun deleteEvidence(paths: EvidencePaths?) = Unit
        override suspend fun deleteSessionEvidence(sessionId: String, extraFilePaths: List<String>) = Unit
    }

    private class NoOpLiveDataSource : RoadInspectionDataSource {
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
