package com.roadlens.app.ui.viewmodel

import android.graphics.Bitmap
import android.net.Uri
import com.roadlens.app.ai.RoadDefectDetector
import com.roadlens.app.data.mode.DemoSessionManager
import com.roadlens.app.data.mode.ModeAwareRoadInspectionRepository
import com.roadlens.app.data.mode.ModeTransitionResult
import com.roadlens.app.data.repository.RoadInspectionRepository
import com.roadlens.app.data.storage.DemoEvidenceStorage
import com.roadlens.app.data.storage.EvidencePaths
import com.roadlens.app.data.storage.EvidenceStorage
import com.roadlens.app.domain.model.DatasetLabSubMode
import com.roadlens.app.domain.model.DetectionResult
import com.roadlens.app.domain.model.RoadDetection
import com.roadlens.app.domain.model.ScanOperationalMode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class ScanViewModelGenerationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() = kotlinx.coroutines.Dispatchers.setMain(testDispatcher)

    @After
    fun tearDown() = kotlinx.coroutines.Dispatchers.resetMain()

    private fun allocateDummyBitmap(): Bitmap {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val field = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = field.get(null)
        return unsafeClass.getMethod("allocateInstance", Class::class.java).invoke(unsafe, Bitmap::class.java) as Bitmap
    }

    private fun TestScope.newManager(
        liveDao: ControllableSessionDao = ControllableSessionDao()
    ): DemoSessionManager {
        val disp = coroutineContext[CoroutineDispatcher]!!
        val filesDir = tempFolder.newFolder("svm_gen_${System.nanoTime()}")
        val demoRoot = File(filesDir, DemoEvidenceStorage.DEMO_EVIDENCE_FOLDER)
        val liveRepo = RoadInspectionRepository(injectedSessionDao = liveDao, injectedEventDao = EmptyEventDao())
        return DemoSessionManager(
            productionDataSource = liveRepo,
            productionEvidenceStorage = NoOpStorage(),
            demoEvidenceRootDir = demoRoot,
            ioDispatcher = disp,
            cleanupScope = backgroundScope,
            drainTimeoutMs = 500L
        )
    }

    @Test
    fun failClosed_nullSessionManagerAndLiveModeRejectDatasetLabEntryPoints() = runTest {
        val detector = PersistenceOrderingDetector()

        // 1. sessionManager == null via production constructor
        val noMgrVm = ScanViewModel(detector, persistenceScope = this, evidenceScope = this)
        assertFalse(noMgrVm.canUseDatasetLab())
        noMgrVm.setOperationalMode(ScanOperationalMode.DATASET_LAB)
        noMgrVm.setLabSubMode(DatasetLabSubMode.VIDEO)
        noMgrVm.selectVideo(Uri.EMPTY)
        noMgrVm.toggleVideoPlay()
        noMgrVm.seekVideo(1_000L)
        noMgrVm.stepVideo(500L)
        noMgrVm.updatePlaybackPosition(true, 500L, 1_000L)
        noMgrVm.processAnalyzedFrame(
            listOf(RoadDetection(3, "Pothole", 0.9f, 10f, 10f, 50f, 50f, 640, 480)),
            500L
        )
        noMgrVm.analyzeImage(allocateDummyBitmap())
        assertEquals(ScanOperationalMode.LIVE_SCAN, noMgrVm.uiState.value.operationalMode)
        assertEquals(DatasetLabSubMode.IMAGE, noMgrVm.uiState.value.labSubMode)
        assertNull(noMgrVm.uiState.value.videoState.selectedVideoUri)
        assertTrue(noMgrVm.uiState.value.videoState.defectTimeline.isEmpty())
        assertNull(noMgrVm.uiState.value.imageState.selectedBitmap)

        // 2. Real DemoSessionManager starts in LIVE -> still fail-closed until enterDemoMode()
        val manager = newManager()
        val repo = ModeAwareRoadInspectionRepository(manager)
        val liveVm = ScanViewModel(detector, repo, sessionManager = manager, persistenceScope = this, evidenceScope = this)
        assertFalse(liveVm.canUseDatasetLab())
        liveVm.setOperationalMode(ScanOperationalMode.DATASET_LAB)
        liveVm.setLabSubMode(DatasetLabSubMode.VIDEO)
        liveVm.analyzeImage(allocateDummyBitmap())
        assertEquals(ScanOperationalMode.LIVE_SCAN, liveVm.uiState.value.operationalMode)
        assertNull(liveVm.uiState.value.imageState.selectedBitmap)

        // 3. Entering Demo Mode unlocks Dataset Lab
        assertTrue(manager.enterDemoMode() is ModeTransitionResult.Switched)
        assertTrue(liveVm.canUseDatasetLab())
        liveVm.setOperationalMode(ScanOperationalMode.DATASET_LAB)
        liveVm.setLabSubMode(DatasetLabSubMode.VIDEO)
        assertEquals(ScanOperationalMode.DATASET_LAB, liveVm.uiState.value.operationalMode)
        assertEquals(DatasetLabSubMode.VIDEO, liveVm.uiState.value.labSubMode)
    }

    @Test
    fun setOperationalMode_blockedWhileCameraScanActiveOrDraining() = runTest(testDispatcher) {
        val dao = ControllableSessionDao()
        val manager = newManager(dao)
        val repo = ModeAwareRoadInspectionRepository(manager)
        val vm = ScanViewModel(PersistenceOrderingDetector(), repo, sessionManager = manager)

        assertTrue(manager.enterDemoMode() is ModeTransitionResult.Switched)
        vm.startCameraScan("MH-12-AB-1000", "Depot")
        testScheduler.runCurrent()
        assertTrue("Start should have completed", vm.uiState.value.cameraState.isScanning)
        val startedSid = vm.uiState.value.cameraState.activeSessionId

        // Active scanning blocks tab switch to Dataset Lab
        assertEquals(CameraScanLifecycleState.ACTIVE_SCANNING, vm.cameraScanLifecycleState())
        vm.setOperationalMode(ScanOperationalMode.DATASET_LAB)
        assertEquals(ScanOperationalMode.LIVE_SCAN, vm.uiState.value.operationalMode)

        // Stopping/draining keeps tab switching blocked until drain completes
        vm.stopCameraScan("End")
        assertEquals(CameraScanLifecycleState.STOPPING_DRAINING, vm.cameraScanLifecycleState())
        vm.setOperationalMode(ScanOperationalMode.DATASET_LAB)
        assertEquals(ScanOperationalMode.LIVE_SCAN, vm.uiState.value.operationalMode)

        advanceUntilIdle()
        assertEquals(CameraScanLifecycleState.IDLE, vm.cameraScanLifecycleState())
        vm.setOperationalMode(ScanOperationalMode.DATASET_LAB)
        assertEquals(ScanOperationalMode.DATASET_LAB, vm.uiState.value.operationalMode)
    }

    @Test
    fun generationTransition_resetsTransientStateWhilePreservingVehicles_andDropsLateImageResult() = runTest {
        val detectionStarted = CompletableDeferred<Unit>()
        val releaseDetection = CompletableDeferred<Unit>()
        val blockingDetector = object : RoadDefectDetector {
            override fun isModelLoaded(): Boolean = true
            override fun detectOnly(bitmap: Bitmap): List<RoadDetection> = emptyList()
            override fun detect(bitmap: Bitmap): DetectionResult {
                detectionStarted.complete(Unit)
                kotlinx.coroutines.runBlocking { releaseDetection.await() }
                return DetectionResult(
                    bitmap,
                    listOf(RoadDetection(3, "Pothole", 0.95f, 10f, 10f, 50f, 50f, 640, 480))
                )
            }
            override fun close() = Unit
        }
        val manager = newManager()
        val repo = ModeAwareRoadInspectionRepository(manager)
        val vm = ScanViewModel(blockingDetector, repo, sessionManager = manager, persistenceScope = this, evidenceScope = this)

        vm.registerVehicle("KA-09-ZZ-9999")
        assertTrue(manager.enterDemoMode() is ModeTransitionResult.Switched)
        testScheduler.runCurrent()

        vm.setOperationalMode(ScanOperationalMode.DATASET_LAB)
        vm.setLabSubMode(DatasetLabSubMode.VIDEO)
        vm.processAnalyzedFrame(
            listOf(RoadDetection(3, "Pothole", 0.88f, 10f, 10f, 80f, 80f, 640, 480)),
            1_000L
        )
        vm.analyzeImage(allocateDummyBitmap())
        detectionStarted.await()

        // Exit to LIVE synchronously resets Demo transient state and preserves vehicle registration
        assertTrue(manager.exitDemoMode() is ModeTransitionResult.Switched)
        testScheduler.runCurrent()
        assertEquals(ScanOperationalMode.LIVE_SCAN, vm.uiState.value.operationalMode)
        assertEquals(DatasetLabSubMode.IMAGE, vm.uiState.value.labSubMode)
        assertTrue(vm.uiState.value.videoState.defectTimeline.isEmpty())
        assertNull(vm.uiState.value.imageState.selectedBitmap)
        assertFalse(vm.uiState.value.imageState.isScanning)
        assertEquals("KA-09-ZZ-9999", vm.uiState.value.vehicleRegistration)
        assertTrue(vm.uiState.value.registeredVehicles.contains("KA-09-ZZ-9999"))

        // Release stale detection from the old Demo generation (and even re-enter Demo): must never overwrite new state
        assertTrue(manager.enterDemoMode() is ModeTransitionResult.Switched)
        releaseDetection.complete(Unit)
        advanceUntilIdle()
        assertNull(vm.uiState.value.imageState.detectionResult)
        assertEquals(ImageScanUiState().statusMessage, vm.uiState.value.imageState.statusMessage)
    }

    @Test
    fun repositoryFlow_demoMetricsDoNotLeakIntoLiveAfterExit() = runTest(testDispatcher) {
        val dao = ControllableSessionDao()
        val manager = newManager(dao)
        val repo = ModeAwareRoadInspectionRepository(manager)
        val vm = ScanViewModel(PersistenceOrderingDetector(), repo, sessionManager = manager)

        assertTrue(manager.enterDemoMode() is ModeTransitionResult.Switched)
        vm.startCameraScan("DL-01-XX-0001", "Demo Gate")
        advanceUntilIdle()
        assertEquals(1, vm.uiState.value.metricsState.totalScans)
        assertEquals(1, vm.uiState.value.cameraState.recentSessions.size)

        vm.stopCameraScan("Demo End")
        advanceUntilIdle()
        assertTrue(manager.exitDemoMode() is ModeTransitionResult.Switched)
        testScheduler.runCurrent()

        assertEquals(0, vm.uiState.value.metricsState.totalScans)
        assertTrue(vm.uiState.value.cameraState.recentSessions.isEmpty())
    }

    private class NoOpStorage : EvidenceStorage {
        override suspend fun saveDetectionEvidence(sessionId: String, frameBitmap: Bitmap, detections: List<RoadDetection>, timestampMs: Long): EvidencePaths? = null
        override suspend fun deleteEvidence(paths: EvidencePaths?) = Unit
        override suspend fun deleteSessionEvidence(sessionId: String, extraFilePaths: List<String>) = Unit
    }
}
