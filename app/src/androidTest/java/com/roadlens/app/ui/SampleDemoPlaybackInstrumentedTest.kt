package com.roadlens.app.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.roadlens.app.MainActivity
import com.roadlens.app.RoadLensApplication
import com.roadlens.app.data.demo.DemoVideoReplayState
import com.roadlens.app.domain.util.PermissionHelper
import com.roadlens.app.ui.components.sampleDemoPlayerCreateCountForTesting
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class SampleDemoPlaybackInstrumentedTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    private lateinit var app: RoadLensApplication

    @Before
    fun setUp() {
        sampleDemoPlayerCreateCountForTesting.set(0)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val packageName = instrumentation.targetContext.packageName
        PermissionHelper.REQUIRED_SCAN_PERMISSIONS.forEach { permission ->
            instrumentation.uiAutomation.grantRuntimePermission(packageName, permission)
        }
        app = instrumentation.targetContext.applicationContext as RoadLensApplication
        runBlocking {
            app.awaitStartupOrphanCleanupForTesting()
            val mgr = app.getDemoSessionManager()
            if (mgr.currentContext.isDemo) mgr.exitDemoMode()
        }
    }

    @After
    fun tearDown() {
        runBlocking {
            val mgr = app.getDemoSessionManager()
            if (mgr.currentContext.isDemo) mgr.exitDemoMode()
        }
    }

    @Test
    fun realSampleDemo_autoAnalyzesFromScan_playsVisibleVideo_survivesRecreation_andIsolatesLive() {
        val liveRepo = app.getLiveRepository()
        val liveSessionsBefore = runBlocking { liveRepo.getAllSessions().first() }
        val liveEventsBefore = runBlocking { liveRepo.getAllEvents().first() }
        val liveEvidenceDir = File(app.filesDir, "evidence")
        val liveFilesBefore = liveEvidenceDir.walkTopDown().filter { it.isFile }.map { it.absolutePath }.toSet()

        // Wait past splash screen if visible
        composeRule.waitUntil(5_000L) {
            composeRule.onAllNodesWithText("More").fetchSemanticsNodes().isNotEmpty()
        }

        // Enter Demo Mode: must not auto-start Sample Demo; Demo Home must not show Demo Video Replay card
        composeRule.onNodeWithText("More").performClick()
        composeRule.onNodeWithText("Start Demo Mode").performClick()
        composeRule.waitUntil(5_000L) { app.getDemoSessionManager().currentContext.isDemo }
        composeRule.onNodeWithText("Open Demo Video Replay").assertDoesNotExist()

        // Navigate to Scan -> Play Sample Demo: automatically begins pre-analysis without a second tap
        composeRule.onNodeWithText("Scan").performClick()
        composeRule.onNodeWithText("Play Sample Demo").performClick()

        val coordinator = app.getDemoVideoReplayCoordinator()
        composeRule.waitUntil(30_000L) {
            coordinator.replayState.value is DemoVideoReplayState.Completed &&
                coordinator.analysisTimeline.value != null
        }

        val completed = coordinator.replayState.value as DemoVideoReplayState.Completed
        val timeline = coordinator.analysisTimeline.value
        assertNotNull(timeline)
        assertTrue(completed.detectionsPersisted > 0)

        composeRule.onNodeWithTag("sample_demo_video_viewport").assertIsDisplayed()
        composeRule.onNodeWithTag("sample_demo_overlay_canvas").assertIsDisplayed()
        composeRule.onNodeWithTag("sample_demo_seek_slider").assertIsDisplayed()

        lateinit var replayVm: com.roadlens.app.ui.viewmodel.DemoVideoReplayViewModel
        composeRule.activityRule.scenario.onActivity { replayVm = it.demoVideoReplayViewModelForTesting }

        composeRule.waitUntil(5_000L) { replayVm.playbackState.value.durationMs > 0L }
        assertEquals(1, sampleDemoPlayerCreateCountForTesting.get())

        // Play, pause, and seek forward/backward on real MediaPlayer + TextureView
        composeRule.onNodeWithText("Play").performScrollTo().performClick()
        composeRule.waitUntil(3_000L) { replayVm.playbackState.value.isPlaying }
        composeRule.onNodeWithText("Pause").performClick()
        assertFalse(replayVm.playbackState.value.isPlaying)

        composeRule.onNodeWithText("+3s").performClick()
        composeRule.waitUntil(3_000L) { replayVm.playbackState.value.positionMs >= 2_500L }

        // Activity recreation preserves completed timeline, position, and synchronized overlay without re-running YOLO
        composeRule.activityRule.scenario.recreate()
        composeRule.waitUntil(5_000L) {
            composeRule.onAllNodesWithText("Sample Demo").fetchSemanticsNodes().isNotEmpty()
        }
        lateinit var recreatedVm: com.roadlens.app.ui.viewmodel.DemoVideoReplayViewModel
        composeRule.activityRule.scenario.onActivity { recreatedVm = it.demoVideoReplayViewModelForTesting }
        composeRule.waitUntil(5_000L) { sampleDemoPlayerCreateCountForTesting.get() >= 2 }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("sample_demo_video_viewport").assertIsDisplayed()
        composeRule.onNodeWithTag("sample_demo_overlay_canvas").assertIsDisplayed()
        assertEquals(2, sampleDemoPlayerCreateCountForTesting.get())
        assertTrue(
            "Expected recreated position >= 2500ms, got ${recreatedVm.playbackState.value.positionMs}",
            recreatedVm.playbackState.value.positionMs >= 2_500L
        )
        assertEquals(completed.sessionId, (coordinator.replayState.value as DemoVideoReplayState.Completed).sessionId)
        val expectedOverlayCount = timeline!!.detectionsAt(recreatedVm.playbackState.value.positionMs).size
        composeRule.onNodeWithContentDescription("Sample video overlay: $expectedOverlayCount detections").assertExists()

        // Navigating back disposes player; Demo exit clears timeline & keeps LIVE untouched
        composeRule.onNodeWithTag("demo_return_to_live_fab").assertIsDisplayed()
        composeRule.onNodeWithText("Back to Demo workflow").performScrollTo().performClick()
        composeRule.onNodeWithText("Play Sample Demo").assertIsDisplayed()
        composeRule.onNodeWithText("RETURN TO LIVE").performClick()
        composeRule.waitUntil(5_000L) { !app.getDemoSessionManager().currentContext.isDemo }
        composeRule.onNodeWithTag("demo_return_to_live_fab").assertDoesNotExist()

        assertNull(coordinator.analysisTimeline.value)
        assertEquals(liveSessionsBefore, runBlocking { liveRepo.getAllSessions().first() })
        assertEquals(liveEventsBefore, runBlocking { liveRepo.getAllEvents().first() })
        val liveFilesAfter = liveEvidenceDir.walkTopDown().filter { it.isFile }.map { it.absolutePath }.toSet()
        assertEquals(liveFilesBefore, liveFilesAfter)
    }
}
