package com.roadlens.app.ui.viewmodel

import android.graphics.Bitmap
import androidx.lifecycle.viewModelScope
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ReviewActionEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import com.roadlens.app.data.mode.ActiveModeLease
import com.roadlens.app.data.mode.AppDataMode
import com.roadlens.app.data.mode.DemoSessionManager
import com.roadlens.app.data.mode.ModeAwareRoadInspectionRepository
import com.roadlens.app.data.mode.ModeTransitionResult
import com.roadlens.app.data.repository.DemoInMemoryRepository
import com.roadlens.app.data.repository.RoadInspectionDataSource
import com.roadlens.app.data.storage.DemoEvidenceStorage
import com.roadlens.app.data.storage.EvidencePaths
import com.roadlens.app.data.storage.EvidenceStorage
import com.roadlens.app.domain.model.ExportDataSnapshot
import com.roadlens.app.domain.model.FrameGpsSnapshot
import com.roadlens.app.domain.model.ReviewStatus
import com.roadlens.app.domain.model.RoadDetection
import com.roadlens.app.domain.util.ExportFileHelper
import com.roadlens.app.domain.util.TestJsonParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FilterOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipInputStream

@OptIn(ExperimentalCoroutinesApi::class)
class ReportViewModelExportGenerationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val testDispatcher = StandardTestDispatcher()

    private class FakeStorage : EvidenceStorage {
        override suspend fun saveDetectionEvidence(sessionId: String, frameBitmap: Bitmap, detections: List<RoadDetection>, timestampMs: Long): EvidencePaths? = null
        override suspend fun deleteEvidence(paths: EvidencePaths?) = Unit
        override suspend fun deleteSessionEvidence(sessionId: String, extraFilePaths: List<String>) = Unit
    }

    private class ScriptedExportDataSource(
        private val sessions: List<ScanSessionEntity> = emptyList(),
        private val events: List<DetectionEventEntity> = emptyList(),
        private val actions: List<ReviewActionEntity> = emptyList(),
        private val onFleetSnapshot: suspend () -> ExportDataSnapshot = { ExportDataSnapshot(sessions, events, actions) },
        private val onSessionSnapshot: suspend (String) -> ExportDataSnapshot? = { sid ->
            sessions.firstOrNull { it.sessionId == sid }?.let { s ->
                ExportDataSnapshot(listOf(s), events.filter { it.sessionId == sid }, actions)
            }
        }
    ) : RoadInspectionDataSource {
        override val totalSessions: Flow<Int> = flowOf(sessions.size)
        override val totalHazards: Flow<Int> = flowOf(events.size)
        override val totalPotholes: Flow<Int> = flowOf(events.count { it.classId == 3 })
        override val pendingReviews: Flow<Int> = flowOf(0)
        override suspend fun startSession(vehicleLabel: String, routeLabel: String, sourceMode: String, startLocation: String?, operatorLabel: String?) = "s"
        override suspend fun updateSessionTelemetry(sessionId: String, distanceM: Float, validGpsFixCount: Int, totalAnalyzedFrames: Int) = 1
        override suspend fun updateSessionStatus(sessionId: String, status: String) = 1
        override suspend fun finishSessionWithTelemetry(sessionId: String, distanceM: Float, validGpsFixCount: Int, totalAnalyzedFrames: Int, stopLocation: String?) = Unit
        override suspend fun deleteSession(sessionId: String) = Unit
        override fun getAllSessions(): Flow<List<ScanSessionEntity>> = flowOf(sessions)
        override suspend fun getSessionById(sessionId: String): ScanSessionEntity? = sessions.firstOrNull { it.sessionId == sessionId }
        override suspend fun recordDetections(sessionId: String, detections: List<RoadDetection>, timestampMs: Long, lat: Double?, lon: Double?, accuracy: Float?, evidencePath: String?, originalEvidencePath: String?, gpsTimestampMs: Long?, gpsSnapshot: FrameGpsSnapshot?) = Unit
        override fun getAllEvents(): Flow<List<DetectionEventEntity>> = flowOf(events)
        override fun getEventsByReviewStatus(status: ReviewStatus): Flow<List<DetectionEventEntity>> = flowOf(emptyList())
        override fun getEventByIdFlow(eventId: Long): Flow<DetectionEventEntity?> = flowOf(null)
        override suspend fun updateReview(eventId: Long, status: String, reviewerClass: String?, notes: String?, finalClassId: Int?, reviewerLabel: String?, reviewedAt: Long, severity: String?, clearSeverity: Boolean) = Unit
        override suspend fun updateSeverity(eventId: Long, severity: String?, reviewerLabel: String?, note: String?, reviewedAt: Long) = Unit
        override fun getReviewActionsForEvent(eventId: Long): Flow<List<ReviewActionEntity>> = flowOf(emptyList())
        override fun getAllReviewActions(): Flow<List<ReviewActionEntity>> = flowOf(actions)
        override suspend fun getFleetExportSnapshot(): ExportDataSnapshot = onFleetSnapshot()
        override suspend fun getSessionExportSnapshot(sessionId: String): ExportDataSnapshot? = onSessionSnapshot(sessionId)
    }

    private val jpegHeaderValidator: (File) -> Boolean = { file ->
        file.exists() && file.isFile && file.canRead() && file.length() >= 2L &&
            file.inputStream().use { s -> s.read() == 0xFF && s.read() == 0xD8 }
    }

    private fun fakeJpegBytes(size: Int = 64): ByteArray = ByteArray(size).also { bytes ->
        java.util.Random(42L).nextBytes(bytes)
        bytes[0] = 0xFF.toByte()
        bytes[1] = 0xD8.toByte()
        bytes[size - 2] = 0xFF.toByte()
        bytes[size - 1] = 0xD9.toByte()
    }

    private fun session(id: String, vehicle: String = "TRUCK-$id") = ScanSessionEntity(
        sessionId = id, vehicleLabel = vehicle, routeLabel = "Route-$id",
        startedAt = 1_000L, endedAt = 5_000L, status = "COMPLETED", distanceM = 1_500f
    )

    private fun event(id: Long, sessionId: String, originalPath: String? = null) = DetectionEventEntity(
        eventId = id, sessionId = sessionId, capturedAt = 1_500L + id, classId = 3, className = "Pothole",
        confidence = 0.9f, left = 0f, top = 0f, right = 10f, bottom = 10f,
        latitude = 12.97, longitude = 77.59, locationSource = "GPS",
        reviewStatus = "CONFIRMED", originalEvidencePath = originalPath
    )

    private fun action(id: Long, eventId: Long) = ReviewActionEntity(
        actionId = id, eventId = eventId, action = "CONFIRMED", reviewerLabel = "Inspector", actionAt = 2_000L + id
    )

    private fun TestScope.buildManager(
        liveDataSource: RoadInspectionDataSource,
        demoDataSource: RoadInspectionDataSource? = null,
        drainTimeoutMs: Long = 5_000L,
        onDemoStorageCreated: (DemoEvidenceStorage) -> Unit = {}
    ): DemoSessionManager {
        val root = tempFolder.newFolder("demo_root_${System.nanoTime()}")
        return DemoSessionManager(
            productionDataSource = liveDataSource,
            productionEvidenceStorage = FakeStorage(),
            demoEvidenceRootDir = root,
            ioDispatcher = testDispatcher,
            cleanupScope = backgroundScope,
            drainTimeoutMs = drainTimeoutMs,
            demoStorageFactory = { r, runId -> DemoEvidenceStorage(r, demoRunId = runId, ioDispatcher = testDispatcher).also(onDemoStorageCreated) },
            demoRepositoryFactory = { storage, appVer, modelVer -> demoDataSource ?: DemoInMemoryRepository(storage, appVer, modelVer) }
        )
    }

    @Before
    fun setUp() { Dispatchers.setMain(testDispatcher) }

    @After
    fun tearDown() { Dispatchers.resetMain() }

    @Test
    fun asyncExports_retainRootLeaseAcrossSnapshotAndDelivery_includingPreDispatchTransition() = runTest {
        val s1 = session("live-1")
        val e1 = event(1L, "live-1")
        val snapshotStarted = CompletableDeferred<Unit>()
        val snapshotGate = CompletableDeferred<Unit>()
        val live = ScriptedExportDataSource(
            sessions = listOf(s1),
            events = listOf(e1),
            actions = listOf(action(1L, 1L)),
            onFleetSnapshot = {
                snapshotStarted.complete(Unit)
                snapshotGate.await()
                ExportDataSnapshot(listOf(s1), listOf(e1), listOf(action(1L, 1L)))
            }
        )
        val manager = buildManager(live, drainTimeoutMs = 5_000L)
        val vm = ReportViewModel(ModeAwareRoadInspectionRepository(manager), testDispatcher, manager)
        try {
            advanceUntilIdle()

            // Pre-dispatch transition: export acquires root lease synchronously before enterDemoMode runs
            val readyGate = CompletableDeferred<Unit>()
            var deliveredPrefix: String? = null
            vm.exportFleetCsv { _, prefix, _ ->
                deliveredPrefix = prefix
                readyGate.await()
            }
            val transitionJob = async(UnconfinedTestDispatcher(testScheduler)) { manager.enterDemoMode() }
            assertFalse(transitionJob.isCompleted)
            assertEquals(AppDataMode.LIVE, manager.currentContext.mode)

            runCurrent()
            snapshotStarted.await()
            assertFalse(transitionJob.isCompleted)

            snapshotGate.complete(Unit)
            runCurrent()
            assertEquals("roadlens_inspection_report", deliveredPrefix)
            assertFalse(transitionJob.isCompleted)

            readyGate.complete(Unit)
            advanceUntilIdle()
            assertTrue(transitionJob.await() is ModeTransitionResult.Switched)
            assertFalse(vm.isExporting.value)
        } finally {
            vm.viewModelScope.cancel()
        }
    }

    @Test
    fun demoEvidence_isPreservedWhileZipStreams_andDeletedByDeferredCleanupAfterCompletion() = runTest {
        val live = ScriptedExportDataSource()
        lateinit var demoStorage: DemoEvidenceStorage
        val manager = buildManager(live, drainTimeoutMs = 5_000L) { demoStorage = it }
        val repo = ModeAwareRoadInspectionRepository(manager)
        val vm = ReportViewModel(repo, testDispatcher, manager)
        try {
            advanceUntilIdle()
            assertTrue(manager.enterDemoMode() is ModeTransitionResult.Switched)
            advanceUntilIdle()

            val expectedBytes = fakeJpegBytes(128)
            var demoSessionId = ""
            manager.withStorageAndRepository { storage, ds ->
                demoSessionId = ds.startSession("DEMO-PATROL", "Demo Loop", "DEMO")
                val paths = (storage as DemoEvidenceStorage).saveEvidenceFiles(
                    sessionId = demoSessionId,
                    timestampMs = 2_000L,
                    writeOriginal = { f -> f.writeBytes(expectedBytes); true },
                    writeAnnotated = { f -> f.writeBytes(expectedBytes); true }
                )!!
                ds.recordDetections(
                    sessionId = demoSessionId,
                    detections = listOf(RoadDetection(3, "Pothole", 0.92f, 0f, 0f, 10f, 10f)),
                    timestampMs = 2_100L,
                    lat = 12.97, lon = 77.59, accuracy = 4f,
                    evidencePath = paths.annotatedPath, originalEvidencePath = paths.originalPath
                )
            }
            advanceUntilIdle()
            assertTrue(demoStorage.runDir.exists())

            val zipStarted = CompletableDeferred<Unit>()
            val zipGate = CompletableDeferred<Unit>()
            val zipBytes = ByteArrayOutputStream()
            var savedFileName: String? = null
            vm.exportSessionOriginalImagesZip(demoSessionId, jpegHeaderValidator) { fileName, writeZip ->
                savedFileName = fileName
                zipStarted.complete(Unit)
                zipGate.await()
                writeZip(zipBytes)
            }
            zipStarted.await()
            assertTrue(vm.isExporting.value)

            // Exit Demo Mode while ZIP streaming is active: drain waits and evidence stays intact
            val exitJob = async { manager.exitDemoMode() }
            runCurrent()
            assertFalse(exitJob.isCompleted)
            assertTrue(demoStorage.runDir.exists())

            zipGate.complete(Unit)
            advanceUntilIdle()
            assertTrue(exitJob.await() is ModeTransitionResult.Switched)
            assertEquals(AppDataMode.LIVE, manager.currentContext.mode)
            assertFalse(demoStorage.runDir.exists())
            assertEquals("RoadLens_DEMO_Session_${demoSessionId}_original_images.zip", savedFileName)

            val entries = mutableMapOf<String, ByteArray>()
            ZipInputStream(ByteArrayInputStream(zipBytes.toByteArray())).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    entries[entry.name] = zis.readBytes()
                    zis.closeEntry()
                }
            }
            assertEquals(2, entries.size)
            assertTrue(entries.containsKey("DEMO_README.txt"))
            val imgEntry = entries.entries.single { it.key.startsWith("original/") }
            assertArrayEquals(expectedBytes, imgEntry.value)
        } finally {
            vm.viewModelScope.cancel()
        }
    }

    @Test
    fun staleExports_neverInvokeDeliveryOrOverwriteNewGenerationState_acrossAllFormats() = runTest {
        suspend fun verifyStaleExportIsolated(trigger: (ReportViewModel, AtomicInteger) -> Unit) {
            val sLive = session("live-1")
            val sDemo = session("demo-1")
            val eDemo = event(1L, "demo-1")
            val snapshotStarted = CompletableDeferred<Unit>()
            val snapshotGate = CompletableDeferred<Unit>()
            val live = ScriptedExportDataSource(sessions = listOf(sLive), events = listOf(event(2L, "live-1")))
            val demo = ScriptedExportDataSource(
                sessions = listOf(sDemo),
                events = listOf(eDemo),
                onFleetSnapshot = {
                    snapshotStarted.complete(Unit)
                    snapshotGate.await()
                    ExportDataSnapshot(listOf(sDemo), listOf(eDemo), emptyList())
                },
                onSessionSnapshot = { sid ->
                    snapshotStarted.complete(Unit)
                    snapshotGate.await()
                    ExportDataSnapshot(listOf(sDemo.copy(sessionId = sid)), listOf(eDemo.copy(sessionId = sid)), emptyList())
                }
            )
            val manager = buildManager(live, demo, drainTimeoutMs = 20L)
            val vm = ReportViewModel(ModeAwareRoadInspectionRepository(manager), testDispatcher, manager)
            try {
                advanceUntilIdle()
                assertTrue(manager.enterDemoMode() is ModeTransitionResult.Switched)
                advanceUntilIdle()

                val staleCallbackCount = AtomicInteger(0)
                trigger(vm, staleCallbackCount)
                snapshotStarted.await()
                assertTrue(vm.isExporting.value)

                // Force DEMO -> LIVE transition after short drain timeout; G3 starts cleanly with reset export state
                assertTrue(manager.exitDemoMode() is ModeTransitionResult.Switched)
                advanceUntilIdle()
                assertFalse(vm.isExporting.value)
                assertNull(vm.exportError.value)
                assertNull(vm.exportSuccessMessage.value)

                // Start a new G3 export and pause it while G2 completes late
                val g3Gate = CompletableDeferred<Unit>()
                vm.exportFleetCsv { _, _, _ -> g3Gate.await() }
                runCurrent()
                assertTrue(vm.isExporting.value)

                snapshotGate.complete(Unit)
                advanceUntilIdle()

                assertEquals(0, staleCallbackCount.get())
                assertTrue(vm.isExporting.value)
                assertNull(vm.exportError.value)
                assertNull(vm.exportSuccessMessage.value)

                g3Gate.complete(Unit)
                advanceUntilIdle()
                assertFalse(vm.isExporting.value)
                assertNull(vm.exportError.value)
            } finally {
                vm.viewModelScope.cancel()
            }
        }

        verifyStaleExportIsolated { vm, hits -> vm.exportFleetCsv { _, _, _ -> hits.incrementAndGet() } }
        verifyStaleExportIsolated { vm, hits -> vm.exportSessionPdf("demo-1") { _, _, _ -> hits.incrementAndGet() } }
        verifyStaleExportIsolated { vm, hits -> vm.exportFleetGeoJson { _, _, _ -> hits.incrementAndGet() } }
        verifyStaleExportIsolated { vm, hits -> vm.exportSessionOriginalImagesZip("demo-1", jpegHeaderValidator) { _, _ -> hits.incrementAndGet() } }
    }

    @Test
    fun staleExportFailureOrEmpty_neverPollutesOrClearsNewGenerationState() = runTest {
        suspend fun verifyStaleOutcomeLeavesNewGenUntouched(
            staleMode: String,
            newGenHasError: Boolean = false,
            newGenHasSuccess: Boolean = false
        ) {
            val validLiveImg = tempFolder.newFile("live_valid_${System.nanoTime()}.jpg").apply { writeBytes(fakeJpegBytes(128)) }
            val liveSession = session("live-1")
            val liveEvents = listOf(event(10L, "live-1", originalPath = validLiveImg.absolutePath))
            val demoSession = session("demo-1")
            val demoMissingImgEvents = listOf(event(1L, "demo-1", originalPath = "/does/not/exist.jpg"))
            val gate = CompletableDeferred<Unit>()
            val started = CompletableDeferred<Unit>()

            val live = ScriptedExportDataSource(
                sessions = listOf(liveSession),
                events = liveEvents,
                onSessionSnapshot = { sid ->
                    if (sid == "live-1") ExportDataSnapshot(listOf(liveSession), liveEvents, emptyList()) else null
                }
            )
            val demo = ScriptedExportDataSource(
                sessions = listOf(demoSession),
                events = demoMissingImgEvents,
                onFleetSnapshot = {
                    started.complete(Unit)
                    gate.await()
                    ExportDataSnapshot(listOf(demoSession), demoMissingImgEvents, emptyList())
                },
                onSessionSnapshot = {
                    started.complete(Unit)
                    gate.await()
                    when (staleMode) {
                        "EMPTY" -> null
                        "ZIP_FAILURE" -> ExportDataSnapshot(listOf(demoSession), demoMissingImgEvents, emptyList())
                        else -> throw IOException("Late DEMO failure")
                    }
                }
            )
            val manager = buildManager(live, demo, drainTimeoutMs = 20L)
            val vm = ReportViewModel(ModeAwareRoadInspectionRepository(manager), testDispatcher, manager)
            try {
                advanceUntilIdle()
                assertTrue(manager.enterDemoMode() is ModeTransitionResult.Switched)
                advanceUntilIdle()

                when (staleMode) {
                    "ZIP_FAILURE" -> vm.exportSessionOriginalImagesZip("demo-1", jpegHeaderValidator) { _, _ -> }
                    "LATE_COMPLETION" -> vm.exportFleetCsv { _, _, _ -> }
                    else -> vm.exportSessionCsv("demo-1") { _, _, _ -> }
                }
                started.await()
                assertTrue(vm.isExporting.value)

                assertTrue(manager.exitDemoMode() is ModeTransitionResult.Switched)
                advanceUntilIdle()
                assertNull(vm.exportError.value)
                assertNull(vm.exportSuccessMessage.value)

                var expectedNewError: String? = null
                var expectedNewSuccess: String? = null
                if (newGenHasError) {
                    vm.exportSessionCsv("missing-live") { _, _, _ -> }
                    advanceUntilIdle()
                    expectedNewError = "Session is no longer available to export."
                    assertEquals(expectedNewError, vm.exportError.value)
                }
                if (newGenHasSuccess) {
                    vm.exportSessionOriginalImagesZip("live-1", jpegHeaderValidator) { _, writeZip ->
                        writeZip(ByteArrayOutputStream())
                    }
                    advanceUntilIdle()
                    expectedNewSuccess = vm.exportSuccessMessage.value
                    assertNotNull(expectedNewSuccess)
                }

                gate.complete(Unit)
                advanceUntilIdle()
                assertEquals(expectedNewError, vm.exportError.value)
                assertEquals(expectedNewSuccess, vm.exportSuccessMessage.value)
                assertFalse(vm.isExporting.value)
            } finally {
                vm.viewModelScope.cancel()
            }
        }

        verifyStaleOutcomeLeavesNewGenUntouched("EMPTY")
        verifyStaleOutcomeLeavesNewGenUntouched("ZIP_FAILURE")
        verifyStaleOutcomeLeavesNewGenUntouched("IO_FAILURE", newGenHasError = true)
        verifyStaleOutcomeLeavesNewGenUntouched("LATE_COMPLETION", newGenHasSuccess = true)
    }

    @Test
    fun midStreamZipOwnershipInvalidation_abortsWriteAndDeletesPendingEntryWithoutNewGenError() = runBlocking {
        Dispatchers.setMain(Dispatchers.Unconfined)
        val imgFile1 = tempFolder.newFile("large_orig_1.jpg").apply { writeBytes(fakeJpegBytes(24 * 1024)) }
        val imgFile2 = tempFolder.newFile("large_orig_2.jpg").apply { writeBytes(fakeJpegBytes(24 * 1024)) }
        val demoSession = session("demo-zip")
        val demo = ScriptedExportDataSource(
            sessions = listOf(demoSession),
            events = listOf(
                event(1L, "demo-zip", originalPath = imgFile1.absolutePath),
                event(2L, "demo-zip", originalPath = imgFile2.absolutePath)
            )
        )
        val manager = DemoSessionManager(
            productionDataSource = ScriptedExportDataSource(),
            productionEvidenceStorage = FakeStorage(),
            demoEvidenceRootDir = tempFolder.newFolder("demo_zip_root"),
            ioDispatcher = Dispatchers.IO,
            drainTimeoutMs = 20L,
            demoRepositoryFactory = { _, _, _ -> demo }
        )
        assertTrue(manager.enterDemoMode() is ModeTransitionResult.Switched)

        val vm = ReportViewModel(ModeAwareRoadInspectionRepository(manager), Dispatchers.IO, manager)
        try {
            val firstChunkLatch = CountDownLatch(1)
            val allowSecondChunkLatch = CountDownLatch(1)
            val writerFinished = CompletableDeferred<Boolean>()
            var pendingEntryDeleted = false

            vm.exportSessionOriginalImagesZip("demo-zip", jpegHeaderValidator) { _, writeZip ->
                val rawOut = ByteArrayOutputStream()
                val chunkPausedOut = object : FilterOutputStream(rawOut) {
                    private var chunks = 0
                    override fun write(b: ByteArray, off: Int, len: Int) {
                        out.write(b, off, len)
                        chunks += 1
                        if (chunks == 1) {
                            firstChunkLatch.countDown()
                            allowSecondChunkLatch.await(3, TimeUnit.SECONDS)
                        }
                    }
                }
                try {
                    writeZip(chunkPausedOut)
                    writerFinished.complete(true)
                } catch (ce: CancellationException) {
                    pendingEntryDeleted = true
                    writerFinished.complete(false)
                    throw ce
                }
            }

            assertTrue(firstChunkLatch.await(3, TimeUnit.SECONDS))
            assertTrue(manager.exitDemoMode() is ModeTransitionResult.Switched)
            allowSecondChunkLatch.countDown()

            assertFalse(writerFinished.await())
            assertTrue(pendingEntryDeleted)
            withTimeout(2_000L) { vm.isExporting.first { !it } }
            assertFalse(vm.isExporting.value)
            assertNull(vm.exportError.value)
            assertNull(vm.exportSuccessMessage.value)
        } finally {
            vm.viewModelScope.cancel()
            Dispatchers.setMain(testDispatcher)
        }
    }

    @Test
    fun downloadsWriterContract_deletesPendingOnFailureOrCancel_andPreservesPublishedAcrossDemoCleanup() = runTest {
        val downloadsDir = tempFolder.newFolder("downloads_roadlens_${System.nanoTime()}")
        val pendingRows = linkedMapOf<String, File>()
        val publishedRows = linkedMapOf<String, File>()
        suspend fun fakeWriteZip(fileName: String, writer: (OutputStream) -> Unit) {
            val pendingFile = File(downloadsDir, "$fileName.pending")
            pendingRows[fileName] = pendingFile
            try {
                pendingFile.outputStream().use { out ->
                    writer(out)
                    out.flush()
                }
                val publishedFile = File(downloadsDir, fileName)
                check(pendingFile.renameTo(publishedFile)) { "Failed to publish $fileName" }
                pendingRows.remove(fileName)
                publishedRows[fileName] = publishedFile
            } catch (t: Throwable) {
                pendingRows.remove(fileName)
                pendingFile.delete()
                throw t
            }
        }

        lateinit var demoStorage: DemoEvidenceStorage
        val manager = buildManager(ScriptedExportDataSource(), drainTimeoutMs = 5_000L) { demoStorage = it }
        val vm = ReportViewModel(ModeAwareRoadInspectionRepository(manager), testDispatcher, manager)
        try {
            advanceUntilIdle()
            assertTrue(manager.enterDemoMode() is ModeTransitionResult.Switched)
            advanceUntilIdle()

            val expectedBytes = fakeJpegBytes(256)
            var demoSessionId = ""
            manager.withStorageAndRepository { storage, ds ->
                demoSessionId = ds.startSession("DEMO-DL", "Route DL", "DEMO")
                val paths = (storage as DemoEvidenceStorage).saveEvidenceFiles(
                    sessionId = demoSessionId,
                    timestampMs = 3_000L,
                    writeOriginal = { f -> f.writeBytes(expectedBytes); true },
                    writeAnnotated = { f -> f.writeBytes(expectedBytes); true }
                )!!
                ds.recordDetections(
                    sessionId = demoSessionId,
                    detections = listOf(RoadDetection(3, "Pothole", 0.9f, 0f, 0f, 10f, 10f)),
                    timestampMs = 3_100L,
                    lat = 12.97, lon = 77.59, accuracy = 4f,
                    evidencePath = paths.annotatedPath, originalEvidencePath = paths.originalPath
                )
            }
            advanceUntilIdle()

            // 1. Cancelled & failed ZIP writes delete incomplete pending entries
            vm.exportSessionOriginalImagesZip(demoSessionId, jpegHeaderValidator) { fileName, writeZip ->
                fakeWriteZip(fileName) { out ->
                    writeZip(out)
                    throw CancellationException("Aborted before publish")
                }
            }
            advanceUntilIdle()
            assertTrue(pendingRows.isEmpty())
            assertTrue(publishedRows.isEmpty())
            assertTrue(downloadsDir.listFiles().orEmpty().isEmpty())
            assertNull(vm.exportError.value)

            vm.exportSessionOriginalImagesZip(demoSessionId, jpegHeaderValidator) { fileName, writeZip ->
                fakeWriteZip(fileName) { out ->
                    writeZip(out)
                    throw IOException("Disk write failure")
                }
            }
            advanceUntilIdle()
            assertTrue(pendingRows.isEmpty())
            assertTrue(publishedRows.isEmpty())
            assertTrue(downloadsDir.listFiles().orEmpty().isEmpty())
            assertEquals("Disk write failure", vm.exportError.value)
            vm.clearExportError()

            // 2. Published entry survives exitDemoMode() and DemoEvidenceStorage cleanup
            vm.exportSessionOriginalImagesZip(demoSessionId, jpegHeaderValidator) { fileName, writeZip ->
                fakeWriteZip(fileName, writeZip)
            }
            advanceUntilIdle()
            assertTrue(pendingRows.isEmpty())
            assertEquals(1, publishedRows.size)
            assertNotNull(vm.exportSuccessMessage.value)

            assertTrue(manager.exitDemoMode() is ModeTransitionResult.Switched)
            advanceUntilIdle()
            assertFalse(demoStorage.runDir.exists())
            assertNull(vm.exportSuccessMessage.value)

            val publishedZip = publishedRows.values.single()
            assertEquals("RoadLens_DEMO_Session_${demoSessionId}_original_images.zip", publishedZip.name)
            assertTrue(publishedZip.exists())
            val entries = linkedMapOf<String, ByteArray>()
            ZipInputStream(publishedZip.inputStream()).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    entries[entry.name] = zis.readBytes()
                    zis.closeEntry()
                }
            }
            assertTrue(entries.containsKey("DEMO_README.txt"))
            assertArrayEquals(expectedBytes, entries.entries.single { it.key.startsWith("original/") }.value)
        } finally {
            vm.viewModelScope.cancel()
        }
    }

    @Test
    fun onReadyCancellationAndOwnershipInvalidation_drainLeasesAndIsolateNewGeneration() = runTest {
        // 1. CancellationException during onReady drains root lease immediately so pending transition finishes
        val live = ScriptedExportDataSource(sessions = listOf(session("live-1")), events = listOf(event(1L, "live-1")))
        val manager1 = buildManager(live, drainTimeoutMs = 5_000L)
        val vm1 = ReportViewModel(ModeAwareRoadInspectionRepository(manager1), testDispatcher, manager1)
        try {
            advanceUntilIdle()
            val readyStarted = CompletableDeferred<Unit>()
            val readyGate = CompletableDeferred<Unit>()
            vm1.exportFleetCsv { _, _, _ ->
                readyStarted.complete(Unit)
                readyGate.await()
            }
            readyStarted.await()
            assertTrue(vm1.isExporting.value)

            val enterJob = async { manager1.enterDemoMode() }
            runCurrent()
            assertFalse(enterJob.isCompleted)

            readyGate.cancel(CancellationException("User cancelled share"))
            advanceUntilIdle()
            assertTrue(enterJob.await() is ModeTransitionResult.Switched)
            assertFalse(vm1.isExporting.value)
            assertNull(vm1.exportError.value)
            assertNull(vm1.exportSuccessMessage.value)
        } finally {
            vm1.viewModelScope.cancel()
        }

        // 2. Ownership invalidation while suspended in onReady (normal return and exception) never pollutes LIVE
        suspend fun verifyOnReadyInvalidation(throwAfterInvalidation: Boolean) {
            val demo = ScriptedExportDataSource(sessions = listOf(session("demo-1")), events = listOf(event(1L, "demo-1")))
            val manager2 = buildManager(live, demo, drainTimeoutMs = 20L)
            val vm2 = ReportViewModel(ModeAwareRoadInspectionRepository(manager2), testDispatcher, manager2)
            try {
                advanceUntilIdle()
                assertTrue(manager2.enterDemoMode() is ModeTransitionResult.Switched)
                advanceUntilIdle()

                val readyStarted = CompletableDeferred<Unit>()
                val readyGate = CompletableDeferred<Unit>()
                vm2.exportSessionPdf("demo-1") { _, _, _ ->
                    readyStarted.complete(Unit)
                    readyGate.await()
                    if (throwAfterInvalidation) throw IOException("Late onReady failure")
                }
                readyStarted.await()
                assertTrue(vm2.isExporting.value)

                assertTrue(manager2.exitDemoMode() is ModeTransitionResult.Switched)
                advanceUntilIdle()
                assertFalse(vm2.isExporting.value)
                assertNull(vm2.exportError.value)

                readyGate.complete(Unit)
                advanceUntilIdle()
                assertFalse(vm2.isExporting.value)
                assertNull(vm2.exportError.value)
                assertNull(vm2.exportSuccessMessage.value)

                val t0 = currentTime
                assertTrue(manager2.enterDemoMode() is ModeTransitionResult.Switched)
                assertEquals(0L, currentTime - t0)
            } finally {
                vm2.viewModelScope.cancel()
            }
        }

        verifyOnReadyInvalidation(throwAfterInvalidation = false)
        verifyOnReadyInvalidation(throwAfterInvalidation = true)
    }

    @Test
    fun exportSuccessMessage_resetsOnTransition_clearsInCurrentGen_andResistsStaleClear() = runTest {
        val imgFile = tempFolder.newFile("succ_orig.jpg").apply { writeBytes(fakeJpegBytes(64)) }
        val live = ScriptedExportDataSource(
            sessions = listOf(session("live-1")),
            events = listOf(event(1L, "live-1", originalPath = imgFile.absolutePath))
        )
        val demo = ScriptedExportDataSource(
            sessions = listOf(session("demo-1")),
            events = listOf(event(2L, "demo-1", originalPath = imgFile.absolutePath))
        )
        val manager = buildManager(live, demo, drainTimeoutMs = 20L)
        val vm = ReportViewModel(ModeAwareRoadInspectionRepository(manager), testDispatcher, manager)
        try {
            advanceUntilIdle()
            assertTrue(manager.enterDemoMode() is ModeTransitionResult.Switched)
            advanceUntilIdle()

            // 1. clearExportSuccess() clears success message in the current generation
            vm.exportSessionOriginalImagesZip("demo-1", jpegHeaderValidator) { _, writeZip -> writeZip(ByteArrayOutputStream()) }
            advanceUntilIdle()
            assertNotNull(vm.exportSuccessMessage.value)
            vm.clearExportSuccess()
            assertNull(vm.exportSuccessMessage.value)

            // 2. Non-null exportSuccessMessage resets cleanly on generation transition
            vm.exportSessionOriginalImagesZip("demo-1", jpegHeaderValidator) { _, writeZip -> writeZip(ByteArrayOutputStream()) }
            advanceUntilIdle()
            assertNotNull(vm.exportSuccessMessage.value)

            assertTrue(manager.exitDemoMode() is ModeTransitionResult.Switched)
            advanceUntilIdle()
            assertNull(vm.exportSuccessMessage.value)

            // 3. Stale DEMO completion cannot overwrite/clear LIVE's success message, and clearExportSuccess() clears LIVE's
            assertTrue(manager.enterDemoMode() is ModeTransitionResult.Switched)
            advanceUntilIdle()
            val demoGate = CompletableDeferred<Unit>()
            val demoStarted = CompletableDeferred<Unit>()
            vm.exportSessionOriginalImagesZip("demo-1", jpegHeaderValidator) { _, writeZip ->
                demoStarted.complete(Unit)
                demoGate.await()
                writeZip(ByteArrayOutputStream())
            }
            demoStarted.await()

            assertTrue(manager.exitDemoMode() is ModeTransitionResult.Switched)
            advanceUntilIdle()

            vm.exportSessionOriginalImagesZip("live-1", jpegHeaderValidator) { _, writeZip -> writeZip(ByteArrayOutputStream()) }
            advanceUntilIdle()
            val liveSuccess = vm.exportSuccessMessage.value
            assertNotNull(liveSuccess)

            demoGate.complete(Unit)
            advanceUntilIdle()
            assertEquals(liveSuccess, vm.exportSuccessMessage.value)

            vm.clearExportSuccess()
            assertNull(vm.exportSuccessMessage.value)
        } finally {
            vm.viewModelScope.cancel()
        }
    }

    @Test
    fun preDispatchCancellation_releasesLeaseAndResetsLoading_includingPublicZipOverload() = runTest {
        val live = ScriptedExportDataSource(sessions = listOf(session("live-1")), events = listOf(event(1L, "live-1")))
        val manager1 = buildManager(live, drainTimeoutMs = 5_000L)
        val vm1 = ReportViewModel(ModeAwareRoadInspectionRepository(manager1), testDispatcher, manager1)
        advanceUntilIdle()
        var readyCalled = false
        vm1.exportFleetCsv { _, _, _ -> readyCalled = true }
        assertTrue(vm1.isExporting.value)
        vm1.viewModelScope.cancel()
        runCurrent()
        assertFalse(readyCalled)
        assertFalse(vm1.isExporting.value)
        assertNull(vm1.exportError.value)
        val t0 = currentTime
        assertTrue(manager1.enterDemoMode() is ModeTransitionResult.Switched)
        assertEquals(0L, currentTime - t0)

        val manager2 = buildManager(live, drainTimeoutMs = 5_000L)
        val vm2 = ReportViewModel(ModeAwareRoadInspectionRepository(manager2), testDispatcher, manager2)
        advanceUntilIdle()
        var zipCalled = false
        vm2.exportSessionOriginalImagesZip("live-1") { _, _ -> zipCalled = true }
        assertTrue(vm2.isExporting.value)
        vm2.viewModelScope.cancel()
        runCurrent()
        assertFalse(zipCalled)
        assertFalse(vm2.isExporting.value)
        assertNull(vm2.exportError.value)
        val t1 = currentTime
        assertTrue(manager2.enterDemoMode() is ModeTransitionResult.Switched)
        assertEquals(0L, currentTime - t1)
    }

    @Test
    fun transitionInProgress_silentlyRejectsExports_withoutErrorOrLeakedLease() = runTest {
        val live = ScriptedExportDataSource(sessions = listOf(session("live-1")), events = listOf(event(1L, "live-1")))
        val manager = buildManager(live, drainTimeoutMs = 5_000L)
        val vm = ReportViewModel(ModeAwareRoadInspectionRepository(manager), testDispatcher, manager)
        try {
            advanceUntilIdle()
            val blocker = manager.tryAcquireLease()!!
            val transitionJob = async { manager.enterDemoMode() }
            runCurrent()

            var callbacks = 0
            vm.exportFleetCsv { _, _, _ -> callbacks++ }
            vm.exportSessionGeoJson("live-1") { _, _, _ -> callbacks++ }
            vm.exportSessionOriginalImagesZip("live-1") { _, _ -> callbacks++ }
            runCurrent()

            assertFalse(vm.isExporting.value)
            assertNull(vm.exportError.value)
            assertNull(vm.exportSuccessMessage.value)
            assertEquals(0, callbacks)

            blocker.close()
            advanceUntilIdle()
            assertTrue(transitionJob.await() is ModeTransitionResult.Switched)
        } finally {
            vm.viewModelScope.cancel()
        }
    }

    @Test
    fun duplicateConcurrentExportAndTerminalFailures_releaseLeasesImmediately() = runTest {
        val live = ScriptedExportDataSource(sessions = listOf(session("live-1")), events = listOf(event(1L, "live-1")))
        val manager = buildManager(live, drainTimeoutMs = 5_000L)
        val vm = ReportViewModel(ModeAwareRoadInspectionRepository(manager), testDispatcher, manager)
        try {
            advanceUntilIdle()
            val gate = CompletableDeferred<Unit>()
            var invokeCount = 0
            vm.exportFleetCsv { _, _, _ ->
                invokeCount++
                gate.await()
            }
            // Duplicate requests in the same generation must not start or leak leases
            vm.exportSessionPdf("live-1") { _, _, _ -> invokeCount++ }
            vm.exportSessionOriginalImagesZip("live-1", jpegHeaderValidator) { _, _ -> invokeCount++ }
            runCurrent()
            assertEquals(1, invokeCount)
            assertTrue(vm.isExporting.value)

            gate.complete(Unit)
            advanceUntilIdle()
            assertFalse(vm.isExporting.value)

            val t0 = currentTime
            assertTrue(manager.enterDemoMode() is ModeTransitionResult.Switched)
            assertEquals(0L, currentTime - t0)

            // Empty session & cancelled delivery in DEMO also release their leases immediately
            vm.exportSessionCsv("missing") { _, _, _ -> }
            advanceUntilIdle()
            assertFalse(vm.isExporting.value)
            assertEquals("Session is no longer available to export.", vm.exportError.value)

            val t1 = currentTime
            assertTrue(manager.exitDemoMode() is ModeTransitionResult.Switched)
            assertEquals(0L, currentTime - t1)
            advanceUntilIdle()
            assertNull(vm.exportError.value)
        } finally {
            vm.viewModelScope.cancel()
        }
    }

    @Test
    fun exportAndShareSafely_withActiveModeLease_preventsStaleChooser_deletesOrphanFile_andIsolatesNewGenExport() = runTest {
        val exportDir = tempFolder.newFolder("exports_lease_test")
        val unrelated = File(exportDir, "unrelated_keep.csv").apply { writeText("keep") }
        val live = ScriptedExportDataSource(sessions = listOf(session("live-1")), events = listOf(event(1L, "live-1")))
        val demo = ScriptedExportDataSource(sessions = listOf(session("demo-1")), events = listOf(event(2L, "demo-1")))
        val manager = buildManager(live, demo, drainTimeoutMs = 20L)
        val vm = ReportViewModel(ModeAwareRoadInspectionRepository(manager), testDispatcher, manager)
        val isExportOwned: suspend () -> Boolean = {
            val activeLease = currentCoroutineContext()[ActiveModeLease]
            (activeLease?.lease?.isActive() ?: true) && vm.isExporting.value
        }

        try {
            advanceUntilIdle()

            // 1. Valid current-generation export launches chooser once and retains file
            val liveFile = File(exportDir, "live_valid.csv")
            var liveChooserHits = 0
            vm.exportFleetCsv { csv, _, _ ->
                ExportFileHelper.exportAndShareSafely(
                    ioDispatcher = testDispatcher,
                    isExportOwned = isExportOwned,
                    writeExportFile = { ExportFileHelper.writeUtf8BomText(liveFile, csv) },
                    launchChooser = { f ->
                        assertEquals(liveFile, f)
                        liveChooserHits++
                    }
                )
            }
            advanceUntilIdle()
            assertEquals(1, liveChooserHits)
            assertTrue(liveFile.exists())
            assertFalse(vm.isExporting.value)
            assertNull(vm.exportError.value)

            // 2. Ownership invalidation after cache-file creation prevents stale chooser even while LIVE has an active export
            assertTrue(manager.enterDemoMode() is ModeTransitionResult.Switched)
            advanceUntilIdle()
            val demoFile = File(exportDir, "demo_stale.csv")
            val demoCreatedGate = CompletableDeferred<Unit>()
            val demoResumeGate = CompletableDeferred<Unit>()
            var demoChooserHits = 0
            val demoChecks = AtomicInteger(0)

            vm.exportFleetCsv { csv, _, _ ->
                ExportFileHelper.exportAndShareSafely(
                    ioDispatcher = testDispatcher,
                    isExportOwned = {
                        if (demoChecks.incrementAndGet() == 3) {
                            demoCreatedGate.complete(Unit)
                            demoResumeGate.await()
                        }
                        isExportOwned()
                    },
                    writeExportFile = { ExportFileHelper.writeUtf8BomText(demoFile, csv) },
                    launchChooser = { demoChooserHits++ }
                )
            }
            demoCreatedGate.await()
            assertTrue(demoFile.exists())

            assertTrue(manager.exitDemoMode() is ModeTransitionResult.Switched)
            advanceUntilIdle()

            // Start a brand-new LIVE export so vm.isExporting.value is true again (catches UI-flag-only TOCTOU bugs)
            val newLiveGate = CompletableDeferred<Unit>()
            var newLiveChooserHits = 0
            val newLiveFile = File(exportDir, "new_live.csv")
            vm.exportFleetCsv { csv, _, _ ->
                newLiveGate.await()
                ExportFileHelper.exportAndShareSafely(
                    ioDispatcher = testDispatcher,
                    isExportOwned = isExportOwned,
                    writeExportFile = { ExportFileHelper.writeUtf8BomText(newLiveFile, csv) },
                    launchChooser = { newLiveChooserHits++ }
                )
            }
            runCurrent()
            assertTrue(vm.isExporting.value)

            demoResumeGate.complete(Unit)
            advanceUntilIdle()

            assertEquals(0, demoChooserHits)
            assertFalse("Stale DEMO cache file must be deleted", demoFile.exists())
            assertTrue("Unrelated cache file must remain", unrelated.exists())
            assertTrue("New LIVE export must still be active", vm.isExporting.value)
            assertNull(vm.exportError.value)

            newLiveGate.complete(Unit)
            advanceUntilIdle()
            assertEquals(1, newLiveChooserHits)
            assertTrue(newLiveFile.exists())
            assertFalse(vm.isExporting.value)
            assertNull(vm.exportError.value)

            // 3. Unreadable file prevents chooser launch and surfaces failure error in current generation
            val missingFile = File(exportDir, "missing_not_written.csv")
            var missingChooserHits = 0
            vm.exportFleetGeoJson { _, _, _ ->
                ExportFileHelper.exportAndShareSafely(
                    ioDispatcher = testDispatcher,
                    isExportOwned = isExportOwned,
                    writeExportFile = { missingFile },
                    launchChooser = { missingChooserHits++ }
                )
            }
            advanceUntilIdle()
            assertEquals(0, missingChooserHits)
            assertFalse(vm.isExporting.value)
            assertTrue(vm.exportError.value?.contains("missing or unreadable") == true)
            assertTrue(unrelated.exists())
        } finally {
            vm.viewModelScope.cancel()
        }
    }

    @Suppress("UNCHECKED_CAST")
    @Test
    fun syncAndAsyncExports_propagateCapturedGenerationDemoLabeling_acrossLiveDemoAndTransitions() = runTest {
        val liveImg = tempFolder.newFile("gen_live.jpg").apply { writeBytes(fakeJpegBytes(64)) }
        val demoImg = tempFolder.newFile("gen_demo.jpg").apply { writeBytes(fakeJpegBytes(96)) }
        val liveSession = session("live-g1", "LIVE-TRUCK")
        val demoSession = session("demo-g2", "DEMO-TRUCK").copy(sourceMode = "VIDEO")
        val liveEvent = event(1L, "live-g1", originalPath = liveImg.absolutePath)
        val demoEvent = event(2L, "demo-g2", originalPath = demoImg.absolutePath).copy(locationSource = "DEMO_FIXTURE")
        val live = ScriptedExportDataSource(sessions = listOf(liveSession), events = listOf(liveEvent), actions = listOf(action(1L, 1L)))
        val demo = ScriptedExportDataSource(sessions = listOf(demoSession), events = listOf(demoEvent), actions = listOf(action(2L, 2L)))

        val manager = buildManager(live, demo, drainTimeoutMs = 5_000L)
        val vm = ReportViewModel(ModeAwareRoadInspectionRepository(manager), testDispatcher, manager)
        try {
            advanceUntilIdle()

            // 1. LIVE synchronous + async exports carry zero Demo markers
            val liveSyncCsv = vm.generateAllSessionsCsv()!!
            assertTrue(liveSyncCsv.startsWith("SECTION 1: SESSION SUMMARY"))
            assertFalse(liveSyncCsv.contains("ROADLENS DEMONSTRATION EXPORT"))
            val liveSyncGeo = TestJsonParser.parseObject(vm.generateAllSessionsGeoJson()!!)
            assertFalse(liveSyncGeo.containsKey("metadata"))

            var livePrefix = ""; var liveSubject = ""; var liveCsv = ""
            vm.exportFleetCsv { c, p, s -> liveCsv = c; livePrefix = p; liveSubject = s }
            advanceUntilIdle()
            assertEquals("roadlens_inspection_report", livePrefix)
            assertEquals("RoadLens Road Inspection Report", liveSubject)
            assertEquals(liveSyncCsv, liveCsv)

            var liveZipName = ""
            val liveZipBytes = ByteArrayOutputStream()
            vm.exportSessionOriginalImagesZip("live-g1", jpegHeaderValidator) { name, writeZip ->
                liveZipName = name
                writeZip(liveZipBytes)
            }
            advanceUntilIdle()
            assertEquals("RoadLens_Session_live-g1_original_images.zip", liveZipName)
            ZipInputStream(ByteArrayInputStream(liveZipBytes.toByteArray())).use { zis ->
                val names = mutableListOf<String>()
                while (true) {
                    val e = zis.nextEntry ?: break
                    names.add(e.name)
                    zis.closeEntry()
                }
                assertEquals(listOf("original/${liveImg.name}"), names)
            }

            // 2. LIVE export started before enterDemoMode() retains LIVE labeling while holding root lease
            val liveGate = CompletableDeferred<Unit>()
            var heldLivePrefix = ""; var heldLiveSubject = ""; var heldLiveGeo = ""
            vm.exportSessionGeoJson("live-g1") { g, p, s ->
                heldLiveGeo = g; heldLivePrefix = p; heldLiveSubject = s
                liveGate.await()
            }
            val enterJob = async(UnconfinedTestDispatcher(testScheduler)) { manager.enterDemoMode() }
            runCurrent()
            assertFalse(enterJob.isCompleted)
            assertEquals("roadlens_session_live-g1", heldLivePrefix)
            assertEquals("RoadLens Session Report - LIVE-TRUCK (GeoJSON)", heldLiveSubject)
            assertFalse(TestJsonParser.parseObject(heldLiveGeo).containsKey("metadata"))
            liveGate.complete(Unit)
            advanceUntilIdle()
            assertTrue(enterJob.await() is ModeTransitionResult.Switched)

            // 3. DEMO synchronous + async exports use DEMO prefixes, [DEMO] subjects, disclosures, and DEMO ZIP README
            val demoSyncCsv = vm.generateSessionCsv(demoSession)
            assertTrue(demoSyncCsv.startsWith("ROADLENS DEMONSTRATION EXPORT\nData Mode,DEMO"))
            val demoSyncGeo = TestJsonParser.parseObject(vm.generateSessionGeoJson(demoSession))
            assertEquals("DEMO", (demoSyncGeo["metadata"] as Map<String, Any?>)["data_mode"])
            val demoSyncFeatProps = (demoSyncGeo["features"] as List<Map<String, Any?>>).single()["properties"] as Map<String, Any?>
            assertEquals(true, demoSyncFeatProps["is_demonstration"])
            assertEquals("DEMO_FIXTURE", demoSyncFeatProps["data_provenance"])

            var demoPrefix = ""; var demoSubject = ""; var demoCsv = ""
            vm.exportFleetCsv { c, p, s -> demoCsv = c; demoPrefix = p; demoSubject = s }
            advanceUntilIdle()
            assertEquals("roadlens_demo_inspection_report", demoPrefix)
            assertEquals("[DEMO] RoadLens Road Inspection Report", demoSubject)
            assertTrue(demoCsv.startsWith("ROADLENS DEMONSTRATION EXPORT\nData Mode,DEMO"))

            var demoSessionPrefix = ""; var demoSessionSubject = ""
            vm.exportSessionPdf("demo-g2") { _, p, s -> demoSessionPrefix = p; demoSessionSubject = s }
            advanceUntilIdle()
            assertEquals("roadlens_demo_session_demo-g2", demoSessionPrefix)
            assertEquals("[DEMO] RoadLens Session Report - DEMO-TRUCK (PDF)", demoSessionSubject)

            // 4. DEMO export started before exitDemoMode() retains DEMO labeling across transition request
            val demoGate = CompletableDeferred<Unit>()
            var heldDemoPrefix = ""; var heldDemoSubject = ""; var heldDemoGeo = ""
            vm.exportFleetGeoJson { g, p, s ->
                heldDemoGeo = g; heldDemoPrefix = p; heldDemoSubject = s
                demoGate.await()
            }
            val exitJob = async(UnconfinedTestDispatcher(testScheduler)) { manager.exitDemoMode() }
            runCurrent()
            assertFalse(exitJob.isCompleted)
            assertEquals("roadlens_demo_inspection_report", heldDemoPrefix)
            assertEquals("[DEMO] RoadLens Road Inspection Report (GeoJSON)", heldDemoSubject)
            val heldDemoRoot = TestJsonParser.parseObject(heldDemoGeo)
            assertEquals("DEMO", (heldDemoRoot["metadata"] as Map<String, Any?>)["data_mode"])
            demoGate.complete(Unit)
            advanceUntilIdle()
            assertTrue(exitJob.await() is ModeTransitionResult.Switched)
        } finally {
            vm.viewModelScope.cancel()
        }
    }

    @Test
    fun exportSessionCsv_respectsCapturedGenerationLabelingAndIsolatesStaleExportAcrossTransition() = runTest {
        val liveSession = session("live-s1", "LIVE-TRUCK")
        val demoSession = session("demo-s2", "DEMO-TRUCK")
        val liveEvent = event(1L, "live-s1")
        val demoEvent = event(2L, "demo-s2")
        val demoSnapshotStarted = CompletableDeferred<Unit>()
        val demoSnapshotGate = CompletableDeferred<Unit>()

        val live = ScriptedExportDataSource(sessions = listOf(liveSession), events = listOf(liveEvent))
        val demo = ScriptedExportDataSource(
            sessions = listOf(demoSession),
            events = listOf(demoEvent),
            onSessionSnapshot = { sid ->
                demoSnapshotStarted.complete(Unit)
                demoSnapshotGate.await()
                ExportDataSnapshot(listOf(demoSession.copy(sessionId = sid)), listOf(demoEvent.copy(sessionId = sid)), emptyList())
            }
        )

        // 1. LIVE exportSessionCsv preserves LIVE labeling and pins root lease across enterDemoMode()
        val leaseManager = buildManager(live, ScriptedExportDataSource(sessions = listOf(demoSession), events = listOf(demoEvent)), drainTimeoutMs = 5_000L)
        val leaseVm = ReportViewModel(ModeAwareRoadInspectionRepository(leaseManager), testDispatcher, leaseManager)
        try {
            advanceUntilIdle()
            val holdGate = CompletableDeferred<Unit>()
            var livePrefix = ""; var liveSubject = ""; var liveCsv = ""
            leaseVm.exportSessionCsv("live-s1") { c, p, s ->
                liveCsv = c; livePrefix = p; liveSubject = s
                holdGate.await()
            }
            val enterJob = async(UnconfinedTestDispatcher(testScheduler)) { leaseManager.enterDemoMode() }
            runCurrent()
            assertFalse(enterJob.isCompleted)
            assertEquals("roadlens_session_live-s1", livePrefix)
            assertEquals("RoadLens Session Report - LIVE-TRUCK", liveSubject)
            assertTrue(liveCsv.startsWith("SECTION 1: SESSION SUMMARY"))
            assertFalse(liveCsv.contains("ROADLENS DEMONSTRATION EXPORT"))

            holdGate.complete(Unit)
            advanceUntilIdle()
            assertTrue(enterJob.await() is ModeTransitionResult.Switched)

            // New DEMO generation exports with DEMO prefix, [DEMO] subject, and DEMO disclosure
            var demoPrefix = ""; var demoSubject = ""; var demoCsv = ""
            leaseVm.exportSessionCsv("demo-s2") { c, p, s -> demoCsv = c; demoPrefix = p; demoSubject = s }
            advanceUntilIdle()
            assertEquals("roadlens_demo_session_demo-s2", demoPrefix)
            assertEquals("[DEMO] RoadLens Session Report - DEMO-TRUCK", demoSubject)
            assertTrue(demoCsv.startsWith("ROADLENS DEMONSTRATION EXPORT\nData Mode,DEMO"))
        } finally {
            leaseVm.viewModelScope.cancel()
        }

        // 2. Stale DEMO exportSessionCsv across forced transition never publishes or mutates LIVE generation state
        val staleManager = buildManager(live, demo, drainTimeoutMs = 20L)
        val staleVm = ReportViewModel(ModeAwareRoadInspectionRepository(staleManager), testDispatcher, staleManager)
        try {
            advanceUntilIdle()
            assertTrue(staleManager.enterDemoMode() is ModeTransitionResult.Switched)
            advanceUntilIdle()

            var staleCallbacks = 0
            staleVm.exportSessionCsv("demo-s2") { _, _, _ -> staleCallbacks++ }
            demoSnapshotStarted.await()
            assertTrue(staleVm.isExporting.value)

            assertTrue(staleManager.exitDemoMode() is ModeTransitionResult.Switched)
            advanceUntilIdle()
            assertFalse(staleVm.isExporting.value)
            assertNull(staleVm.exportError.value)
            assertNull(staleVm.exportSuccessMessage.value)

            // Active LIVE exportSessionCsv stays isolated while stale DEMO snapshot resolves late
            val liveGate = CompletableDeferred<Unit>()
            var newPrefix = ""; var newSubject = ""; var newCsv = ""
            staleVm.exportSessionCsv("live-s1") { c, p, s ->
                newCsv = c; newPrefix = p; newSubject = s
                liveGate.await()
            }
            runCurrent()
            assertTrue(staleVm.isExporting.value)

            demoSnapshotGate.complete(Unit)
            advanceUntilIdle()
            assertEquals(0, staleCallbacks)
            assertTrue(staleVm.isExporting.value)
            assertNull(staleVm.exportError.value)
            assertNull(staleVm.exportSuccessMessage.value)

            liveGate.complete(Unit)
            advanceUntilIdle()
            assertFalse(staleVm.isExporting.value)
            assertNull(staleVm.exportError.value)
            assertEquals("roadlens_session_live-s1", newPrefix)
            assertEquals("RoadLens Session Report - LIVE-TRUCK", newSubject)
            assertTrue(newCsv.startsWith("SECTION 1: SESSION SUMMARY"))
            assertFalse(newCsv.contains("ROADLENS DEMONSTRATION EXPORT"))
        } finally {
            staleVm.viewModelScope.cancel()
        }
    }

    @Test
    fun pdfExports_propagateCapturedGenerationDemoMarkers_acrossSyncAsyncAndTransitions() = runTest {
        val liveSession = session("live-p1", "LIVE-PDF-TRUCK")
        val demoSession = session("demo-p2", "DEMO-PDF-TRUCK").copy(sourceMode = "VIDEO")
        val liveEvent = event(1L, "live-p1")
        val demoEvent = event(2L, "demo-p2").copy(locationSource = "DEMO_FIXTURE")
        val fixedTs = 1_700_020_000_000L

        val demoFleetStarted = CompletableDeferred<Unit>()
        val demoFleetGate = CompletableDeferred<Unit>()
        val live = ScriptedExportDataSource(
            sessions = listOf(liveSession),
            events = listOf(liveEvent),
            actions = listOf(action(1L, 1L))
        )
        val demo = ScriptedExportDataSource(
            sessions = listOf(demoSession),
            events = listOf(demoEvent),
            actions = listOf(action(2L, 2L)),
            onFleetSnapshot = {
                if (!demoFleetStarted.isCompleted) demoFleetStarted.complete(Unit)
                demoFleetGate.await()
                ExportDataSnapshot(listOf(demoSession), listOf(demoEvent), listOf(action(2L, 2L)))
            }
        )

        // 1. LIVE & DEMO sync/async PDF exports capture generation isDemo, titles, disclosures, and prefixes across transitions
        val leaseDemo = ScriptedExportDataSource(
            sessions = listOf(demoSession),
            events = listOf(demoEvent),
            actions = listOf(action(2L, 2L))
        )
        val leaseManager = buildManager(live, leaseDemo, drainTimeoutMs = 5_000L)
        val leaseVm = ReportViewModel(ModeAwareRoadInspectionRepository(leaseManager), testDispatcher, leaseManager)
        try {
            advanceUntilIdle()

            val liveSyncFleet = leaseVm.buildAllSessionsPdfReport(fixedTs)!!
            assertFalse(liveSyncFleet.isDemo)
            assertEquals("", liveSyncFleet.demoDisclosure)
            assertEquals("RoadLens Fleet Inspection Report", liveSyncFleet.title)
            val liveSyncSession = leaseVm.buildSessionPdfReport(liveSession, fixedTs)
            assertFalse(liveSyncSession.isDemo)
            assertEquals("RoadLens Session Inspection Report", liveSyncSession.title)

            // LIVE exportFleetPdf started before enterDemoMode() keeps LIVE PDF markers while holding root lease
            val liveHoldGate = CompletableDeferred<Unit>()
            var heldLiveDoc: com.roadlens.app.domain.util.PdfReportDocumentData? = null
            var heldLivePrefix = ""; var heldLiveSubject = ""
            leaseVm.exportFleetPdf(fixedTs) { doc, prefix, subject ->
                heldLiveDoc = doc; heldLivePrefix = prefix; heldLiveSubject = subject
                liveHoldGate.await()
            }
            val enterJob = async(UnconfinedTestDispatcher(testScheduler)) { leaseManager.enterDemoMode() }
            runCurrent()
            assertFalse(enterJob.isCompleted)
            assertEquals(false, heldLiveDoc?.isDemo)
            assertEquals("", heldLiveDoc?.demoDisclosure)
            assertEquals("RoadLens Fleet Inspection Report", heldLiveDoc?.title)
            assertEquals("roadlens_inspection_report", heldLivePrefix)
            assertEquals("RoadLens Road Inspection Report (PDF)", heldLiveSubject)
            liveHoldGate.complete(Unit)
            advanceUntilIdle()
            assertTrue(enterJob.await() is ModeTransitionResult.Switched)

            // In DEMO mode: sync and async PDF builders emit DEMO title, disclosure, [DEMO] subject, and demo prefix
            val demoSyncFleet = leaseVm.buildAllSessionsPdfReport(fixedTs)!!
            assertTrue(demoSyncFleet.isDemo)
            assertEquals(com.roadlens.app.domain.util.DemoExportLabeling.DEMO_DISCLOSURE, demoSyncFleet.demoDisclosure)
            assertEquals("RoadLens Demo Fleet Inspection Report", demoSyncFleet.title)
            val demoSyncSession = leaseVm.buildSessionPdfReport(demoSession, fixedTs)
            assertTrue(demoSyncSession.isDemo)
            assertEquals("RoadLens Demo Session Inspection Report", demoSyncSession.title)
            assertEquals(com.roadlens.app.domain.util.DemoExportLabeling.DEMO_DISCLOSURE, demoSyncSession.demoDisclosure)

            // DEMO exportSessionPdf started before exitDemoMode() retains DEMO PDF markers while holding root lease
            val demoHoldGate = CompletableDeferred<Unit>()
            var heldDemoDoc: com.roadlens.app.domain.util.PdfReportDocumentData? = null
            var heldDemoPrefix = ""; var heldDemoSubject = ""
            leaseVm.exportSessionPdf("demo-p2", fixedTs) { doc, prefix, subject ->
                heldDemoDoc = doc; heldDemoPrefix = prefix; heldDemoSubject = subject
                demoHoldGate.await()
            }
            val exitJob = async(UnconfinedTestDispatcher(testScheduler)) { leaseManager.exitDemoMode() }
            runCurrent()
            assertFalse(exitJob.isCompleted)
            assertEquals(true, heldDemoDoc?.isDemo)
            assertEquals(com.roadlens.app.domain.util.DemoExportLabeling.DEMO_DISCLOSURE, heldDemoDoc?.demoDisclosure)
            assertEquals("RoadLens Demo Session Inspection Report", heldDemoDoc?.title)
            assertEquals("roadlens_demo_session_demo-p2", heldDemoPrefix)
            assertEquals("[DEMO] RoadLens Session Report - DEMO-PDF-TRUCK (PDF)", heldDemoSubject)
            demoHoldGate.complete(Unit)
            advanceUntilIdle()
            assertTrue(exitJob.await() is ModeTransitionResult.Switched)
        } finally {
            leaseVm.viewModelScope.cancel()
        }

        // 2. Stale DEMO exportFleetPdf across forced transition never publishes or mutates LIVE PDF generation state
        val staleManager = buildManager(live, demo, drainTimeoutMs = 20L)
        val staleVm = ReportViewModel(ModeAwareRoadInspectionRepository(staleManager), testDispatcher, staleManager)
        try {
            advanceUntilIdle()
            assertTrue(staleManager.enterDemoMode() is ModeTransitionResult.Switched)
            advanceUntilIdle()

            var stalePdfHits = 0
            staleVm.exportFleetPdf(fixedTs) { _, _, _ -> stalePdfHits++ }
            demoFleetStarted.await()
            assertTrue(staleVm.isExporting.value)

            assertTrue(staleManager.exitDemoMode() is ModeTransitionResult.Switched)
            advanceUntilIdle()
            assertFalse(staleVm.isExporting.value)
            assertNull(staleVm.exportError.value)

            val liveGate = CompletableDeferred<Unit>()
            var newLiveDoc: com.roadlens.app.domain.util.PdfReportDocumentData? = null
            var newLivePrefix = ""; var newLiveSubject = ""
            staleVm.exportSessionPdf("live-p1", fixedTs) { doc, prefix, subject ->
                newLiveDoc = doc; newLivePrefix = prefix; newLiveSubject = subject
                liveGate.await()
            }
            runCurrent()
            assertTrue(staleVm.isExporting.value)

            demoFleetGate.complete(Unit)
            advanceUntilIdle()
            assertEquals(0, stalePdfHits)
            assertTrue(staleVm.isExporting.value)
            assertNull(staleVm.exportError.value)
            assertNull(staleVm.exportSuccessMessage.value)

            liveGate.complete(Unit)
            advanceUntilIdle()
            assertFalse(staleVm.isExporting.value)
            assertNull(staleVm.exportError.value)
            assertEquals(false, newLiveDoc?.isDemo)
            assertEquals("", newLiveDoc?.demoDisclosure)
            assertEquals("RoadLens Session Inspection Report", newLiveDoc?.title)
            assertEquals("roadlens_session_live-p1", newLivePrefix)
            assertEquals("RoadLens Session Report - LIVE-PDF-TRUCK (PDF)", newLiveSubject)
        } finally {
            staleVm.viewModelScope.cancel()
        }
    }
}
