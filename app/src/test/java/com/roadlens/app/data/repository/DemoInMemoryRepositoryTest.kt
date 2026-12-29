package com.roadlens.app.data.repository

import com.roadlens.app.data.local.dao.DetectionEventDao
import com.roadlens.app.data.local.dao.ScanSessionDao
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import com.roadlens.app.data.storage.DemoEvidenceStorage
import com.roadlens.app.domain.model.FrameGpsSnapshot
import com.roadlens.app.domain.model.ReviewStatus
import com.roadlens.app.domain.model.RoadDetection
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class DemoInMemoryRepositoryTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun initialState_andSessionLifecycle_matchProductionSemantics() = runBlocking {
        val repo = DemoInMemoryRepository()
        assertEquals(0, repo.totalSessions.first())
        assertEquals(0, repo.totalHazards.first())
        assertEquals(0, repo.totalPotholes.first())
        assertEquals(0, repo.pendingReviews.first())
        assertTrue(repo.getAllSessions().first().isEmpty())
        assertTrue(repo.getFleetExportSnapshot().sessions.isEmpty())
        assertNull(repo.getSessionExportSnapshot("missing"))

        val sid = repo.startSession("KA-01-DEMO", "Demo Loop", "VIDEO", "Depot", "Demo User")
        assertEquals(1, repo.totalSessions.first())
        val created = repo.getSessionById(sid)!!
        assertEquals("ACTIVE", created.status)
        assertEquals("Demo Loop", created.routeLabel)

        assertEquals(1, repo.updateSessionTelemetry(sid, 120f, 5, 30))
        assertEquals(0, repo.updateSessionTelemetry(sid, 100f, 5, 29)) // regression rejected
        assertEquals(1, repo.updateSessionStatus(sid, "PAUSED"))
        assertEquals("PAUSED", repo.getSessionById(sid)?.status)

        repo.finishSessionWithTelemetry(sid, 250f, 10, 60, stopLocation = "End Hub")
        val completed = repo.getSessionById(sid)!!
        assertEquals("COMPLETED", completed.status)
        assertEquals("End Hub", completed.stopLocation)
        assertNotNull(completed.endedAt)
        assertEquals(0, repo.updateSessionStatus(sid, "ACTIVE"))
        assertEquals(0, repo.updateSessionTelemetry(sid, 300f, 12, 70))
    }

    @Test
    fun detectionsCountsReviewsAndAuditHistory_matchProductionRules() = runBlocking {
        val repo = DemoInMemoryRepository()
        val sid = repo.startSession("V1", "Route-A", "CAMERA")
        repo.recordDetections(
            sessionId = sid,
            detections = listOf(
                RoadDetection(3, "Pothole (D40)", 0.91f, 0f, 0f, 20f, 20f, 640, 480),
                RoadDetection(0, "Longitudinal Crack (D00)", 0.80f, 10f, 10f, 30f, 30f, 640, 480)
            ),
            timestampMs = 50_000L,
            lat = 12.9716,
            lon = 77.5946,
            accuracy = 6f,
            gpsTimestampMs = 49_500L
        )

        assertEquals(2, repo.totalHazards.first())
        assertEquals(1, repo.totalPotholes.first())
        assertEquals(2, repo.pendingReviews.first())
        assertEquals(2, repo.getEventsByReviewStatus(ReviewStatus.PENDING).first().size)

        val events = repo.getAllEvents().first().sortedBy { it.eventId }
        val potholeId = events[0].eventId
        val crackId = events[1].eventId

        // Confirm + severity on pothole
        repo.updateReview(potholeId, "CONFIRMED", severity = "HIGH", notes = "Deep hole", reviewerLabel = "Eng-1", reviewedAt = 60_000L)
        assertEquals("CONFIRMED", repo.getEventByIdFlow(potholeId).first()?.reviewStatus)
        assertEquals(1, repo.pendingReviews.first())

        // Dismiss crack -> excluded from hazards & pending
        repo.updateReview(crackId, "DISMISSED", reviewedAt = 61_000L)
        assertEquals(1, repo.totalHazards.first())
        assertEquals(1, repo.totalPotholes.first())
        assertEquals(0, repo.pendingReviews.first())
        assertEquals(1, repo.getEventsByReviewStatus(ReviewStatus.DISMISSED).first().size)

        // Reopen crack and relabel to pothole -> immutable AI fields stay intact, pothole count becomes 2
        repo.updateReview(crackId, "PENDING", finalClassId = 3, reviewerClass = "Pothole (D40)", reviewedAt = 62_000L)
        repo.updateSeverity(crackId, "CRITICAL", reviewerLabel = "Eng-2", note = "Escalated", reviewedAt = 63_000L)
        val updatedCrack = repo.getEventByIdFlow(crackId).first()!!
        assertEquals(0, updatedCrack.classId)
        assertEquals("Longitudinal Crack (D00)", updatedCrack.className)
        assertEquals(3, updatedCrack.finalClassId)
        assertEquals("CRITICAL", updatedCrack.severity)
        assertEquals(2, repo.totalHazards.first())
        assertEquals(2, repo.totalPotholes.first())
        assertEquals(1, repo.pendingReviews.first())

        val crackActions = repo.getReviewActionsForEvent(crackId).first()
        assertEquals(listOf("SEVERITY_UPDATED", "REOPENED", "RELABELLED", "DISMISSED"), crackActions.map { it.action })
        assertTrue(repo.getAllReviewActions().first().size >= 6)
    }

    @Test
    fun deleteSession_removesEventsReviewActionsAndDemoEvidence_withoutOrphans() = runBlocking {
        val filesDir = tempFolder.newFolder("files")
        val demoRoot = File(filesDir, DemoEvidenceStorage.DEMO_EVIDENCE_FOLDER)
        val prodRoot = File(filesDir, "evidence").apply { mkdirs() }
        val prodFile = File(prodRoot, "live.jpg").apply { writeBytes(byteArrayOf(7, 7)) }
        val storage = DemoEvidenceStorage(demoRoot, demoRunId = "run-del", ioDispatcher = Dispatchers.Unconfined)
        val repo = DemoInMemoryRepository(demoEvidenceStorage = storage)

        val sid1 = repo.startSession("V1", "R1", "VIDEO")
        val sid2 = repo.startSession("V2", "R2", "VIDEO")
        val paths1 = storage.saveEvidenceFiles(sid1, 100L, { f -> f.writeBytes(byteArrayOf(1)); true }, { f -> f.writeBytes(byteArrayOf(2)); true })!!
        val paths2 = storage.saveEvidenceFiles(sid2, 200L, { f -> f.writeBytes(byteArrayOf(3)); true }, { f -> f.writeBytes(byteArrayOf(4)); true })!!

        repo.recordDetections(sid1, listOf(RoadDetection(3, "Pothole (D40)", 0.9f, 0f, 0f, 10f, 10f)), 100L, evidencePath = paths1.annotatedPath, originalEvidencePath = paths1.originalPath)
        repo.recordDetections(sid2, listOf(RoadDetection(0, "Longitudinal Crack (D00)", 0.8f, 0f, 0f, 10f, 10f)), 200L, evidencePath = paths2.annotatedPath, originalEvidencePath = paths2.originalPath)
        val e1 = repo.getAllEvents().first().first { it.sessionId == sid1 }.eventId
        repo.updateReview(e1, "CONFIRMED")

        repo.deleteSession(sid1)
        assertNull(repo.getSessionById(sid1))
        assertEquals(1, repo.totalSessions.first())
        assertEquals(1, repo.getAllEvents().first().size)
        assertTrue(repo.getReviewActionsForEvent(e1).first().isEmpty())
        assertTrue(repo.getAllReviewActions().first().isEmpty())
        assertFalse(File(paths1.originalPath).exists())
        assertTrue(File(paths2.originalPath).exists())
        assertTrue(prodFile.exists())
    }

    @Test
    fun demoFixtureProvenance_preservedWithoutConvertingToGps() = runBlocking {
        val repo = DemoInMemoryRepository()
        val sid = repo.startSession("DEMO-1", "Fixture Route", "VIDEO")
        val validFixture = FrameGpsSnapshot(12.9716, 77.5946, null, null, 1000L, DemoInMemoryRepository.DEMO_FIXTURE_SOURCE)
        val invalidFixture = FrameGpsSnapshot(999.0, 77.5946, null, null, 1000L, DemoInMemoryRepository.DEMO_FIXTURE_SOURCE)

        repo.recordDetections(sid, listOf(RoadDetection(3, "Pothole (D40)", 0.9f, 0f, 0f, 10f, 10f)), 1000L, gpsSnapshot = validFixture)
        repo.recordDetections(sid, listOf(RoadDetection(0, "Longitudinal Crack (D00)", 0.8f, 0f, 0f, 10f, 10f)), 2000L, gpsSnapshot = invalidFixture)

        val events = repo.getAllEvents().first().sortedBy { it.capturedAt }
        assertEquals("DEMO_FIXTURE", events[0].locationSource)
        assertEquals(12.9716, events[0].latitude!!, 0.0001)
        assertEquals(77.5946, events[0].longitude!!, 0.0001)
        assertEquals("UNLOCATED", events[1].locationSource)
        assertNull(events[1].latitude)
    }

    @Test
    fun exportSnapshots_areConsistentUnderConcurrency_andIsolatedAcrossInstancesAndProdRepo() = runBlocking {
        val demo1 = DemoInMemoryRepository()
        val demo2 = DemoInMemoryRepository()
        val prodSessionDao = MinimalSessionDao()
        val prodEventDao = MinimalEventDao()
        val prodRepo = RoadInspectionRepository(injectedSessionDao = prodSessionDao, injectedEventDao = prodEventDao)

        val sid = demo1.startSession("DEMO-CONC", "Loop", "VIDEO")
        val writes = (1..20).map { i ->
            async(Dispatchers.Default) {
                demo1.recordDetections(sid, listOf(RoadDetection(3, "Pothole (D40)", 0.85f, 0f, 0f, 5f, 5f)), 1000L + i)
                val snap = demo1.getFleetExportSnapshot()
                val sessionIds = snap.sessions.map { it.sessionId }.toSet()
                assertTrue(snap.events.all { it.sessionId in sessionIds })
                val eventIds = snap.events.map { it.eventId }.toSet()
                assertTrue(snap.reviewActions.all { it.eventId in eventIds })
            }
        }
        writes.awaitAll()

        val sessSnap = demo1.getSessionExportSnapshot(sid)!!
        assertEquals(1, sessSnap.sessions.size)
        assertEquals(20, sessSnap.events.size)

        // Independent DemoInMemoryRepository and production RoadInspectionRepository remain untouched
        assertEquals(0, demo2.totalSessions.first())
        assertEquals(0, demo2.getAllEvents().first().size)
        assertEquals(0, prodSessionDao.sessions.size)
        assertEquals(0, prodEventDao.events.size)
        assertEquals(0, prodRepo.totalSessions.first())
    }

    @Test
    fun retiredRepository_rejectsAllSuspendCallsAndNewFlowCollections_whilePreAdmittedFlowClosesCleanly() = runBlocking {
        val demoRoot = File(tempFolder.newFolder("files_ret"), DemoEvidenceStorage.DEMO_EVIDENCE_FOLDER)
        val storage = DemoEvidenceStorage(demoRoot, demoRunId = "run-retire", ioDispatcher = Dispatchers.Unconfined)
        val repo = DemoInMemoryRepository(demoEvidenceStorage = storage)
        val sid = repo.startSession("V-RET", "R-RET", "VIDEO")
        val paths = storage.saveEvidenceFiles(sid, 100L, { f -> f.writeBytes(byteArrayOf(1)); true }, { f -> f.writeBytes(byteArrayOf(2)); true })!!
        repo.recordDetections(sid, listOf(RoadDetection(3, "Pothole (D40)", 0.9f, 0f, 0f, 10f, 10f)), 100L, evidencePath = paths.annotatedPath, originalEvidencePath = paths.originalPath)
        val eventId = repo.getAllEvents().first().single().eventId

        // Start a pre-admitted Flow collector before retirement
        val preAdmittedEmissions = mutableListOf<Int>()
        val collectorSubscribed = CompletableDeferred<Unit>()
        val preAdmittedJob = launch(Dispatchers.Unconfined) {
            repo.totalSessions.collect {
                preAdmittedEmissions += it
                collectorSubscribed.complete(Unit)
            }
        }
        collectorSubscribed.await()
        assertEquals(listOf(1), preAdmittedEmissions)

        assertFalse(repo.isRetired())
        repo.markRetired()
        assertTrue(repo.isRetired())

        // All 11 suspend methods reject with DemoRepositoryRetiredException
        val suspendCalls: List<Pair<String, suspend () -> Unit>> = listOf(
            "startSession" to { repo.startSession("V2", "R2", "CAMERA"); Unit },
            "updateSessionTelemetry" to { repo.updateSessionTelemetry(sid, 50f, 1, 1); Unit },
            "updateSessionStatus" to { repo.updateSessionStatus(sid, "PAUSED"); Unit },
            "finishSessionWithTelemetry" to { repo.finishSessionWithTelemetry(sid, 50f, 1, 1) },
            "deleteSession" to { repo.deleteSession(sid) },
            "getSessionById" to { repo.getSessionById(sid); Unit },
            "recordDetections" to { repo.recordDetections(sid, listOf(RoadDetection(3, "Pothole (D40)", 0.9f, 0f, 0f, 5f, 5f)), 200L) },
            "recordDetectionsEmpty" to { repo.recordDetections(sid, emptyList(), 200L) },
            "updateReview" to { repo.updateReview(eventId, "CONFIRMED") },
            "updateSeverity" to { repo.updateSeverity(eventId, "HIGH") },
            "getFleetExportSnapshot" to { repo.getFleetExportSnapshot(); Unit },
            "getSessionExportSnapshot" to { repo.getSessionExportSnapshot(sid); Unit }
        )
        for ((name, call) in suspendCalls) {
            val thrown = runCatching { call() }.exceptionOrNull()
            assertTrue("Expected DemoRepositoryRetiredException for $name but got $thrown", thrown is DemoRepositoryRetiredException)
        }
        // Rejected deleteSession did not delete pre-existing evidence files
        assertTrue(File(paths.originalPath).exists())

        // All 11 Flow members reject new collections with DemoRepositoryRetiredException
        val flows: List<Pair<String, Flow<*>>> = listOf(
            "totalSessions" to repo.totalSessions,
            "totalHazards" to repo.totalHazards,
            "totalPotholes" to repo.totalPotholes,
            "pendingReviews" to repo.pendingReviews,
            "getAllSessions" to repo.getAllSessions(),
            "getAllEvents" to repo.getAllEvents(),
            "getAllClusters" to repo.getAllClusters(),
            "getEventsByReviewStatus" to repo.getEventsByReviewStatus(ReviewStatus.PENDING),
            "getEventByIdFlow" to repo.getEventByIdFlow(eventId),
            "getReviewActionsForEvent" to repo.getReviewActionsForEvent(eventId),
            "getAllReviewActions" to repo.getAllReviewActions()
        )
        for ((name, flow) in flows) {
            val thrown = runCatching { flow.first() }.exceptionOrNull()
            assertTrue("Expected DemoRepositoryRetiredException collecting $name but got $thrown", thrown is DemoRepositoryRetiredException)
        }

        // Pre-admitted collector remained clean and did not crash on retirement
        preAdmittedJob.cancel()
        assertEquals(listOf(1), preAdmittedEmissions)

        // Cleanup removes demo evidence cleanly
        storage.cleanupDemoRun()
        assertFalse(storage.runDir.exists())
    }

    @Test
    fun concurrentRetirement_preventsPostRetirementWritesAndKeepsEvidenceConsistent() = runBlocking {
        repeat(10) { round ->
            val demoRoot = File(tempFolder.newFolder("files_race_$round"), DemoEvidenceStorage.DEMO_EVIDENCE_FOLDER)
            val storage = DemoEvidenceStorage(demoRoot, demoRunId = "run-race-$round", ioDispatcher = Dispatchers.IO)
            val repo = DemoInMemoryRepository(demoEvidenceStorage = storage)
            val sidRead = repo.startSession("V-READ-$round", "Loop", "VIDEO")
            val sidTelemetry = repo.startSession("V-TEL-$round", "Loop", "VIDEO")
            val sidStatus = repo.startSession("V-STAT-$round", "Loop", "VIDEO")
            val sidFinish = repo.startSession("V-FIN-$round", "Loop", "VIDEO")
            val sidDelete = repo.startSession("V-DEL-$round", "Loop", "VIDEO")
            val paths = storage.saveEvidenceFiles(sidDelete, 100L, { f -> f.writeBytes(byteArrayOf(1)); true }, { f -> f.writeBytes(byteArrayOf(2)); true })!!
            repo.recordDetections(sidRead, listOf(RoadDetection(3, "Pothole (D40)", 0.9f, 0f, 0f, 10f, 10f)), 100L)
            repo.recordDetections(sidDelete, listOf(RoadDetection(3, "Pothole (D40)", 0.9f, 0f, 0f, 10f, 10f)), 100L, evidencePath = paths.annotatedPath, originalEvidencePath = paths.originalPath)
            val eventId = repo.getAllEvents().first().first { it.sessionId == sidRead }.eventId

            val workerCount = 11
            val remainingReady = AtomicInteger(workerCount + 1)
            val ready = CompletableDeferred<Unit>()
            val go = CompletableDeferred<Unit>()

            val writers = (0 until workerCount).map { idx ->
                async(Dispatchers.Default) {
                    if (remainingReady.decrementAndGet() == 0) ready.complete(Unit)
                    assertTrue("Timed out waiting for go barrier", withTimeoutOrNull(5_000L) { go.await(); true } == true)
                    runCatching {
                        when (idx) {
                            0 -> repo.recordDetections(sidRead, listOf(RoadDetection(3, "Pothole (D40)", 0.8f, 0f, 0f, 8f, 8f)), 200L + idx)
                            1 -> repo.updateReview(eventId, "CONFIRMED", reviewedAt = 300L + idx)
                            2 -> repo.updateSeverity(eventId, "HIGH", reviewedAt = 400L + idx)
                            3 -> repo.startSession("V-NEW-$idx", "R-$idx", "CAMERA")
                            4 -> repo.deleteSession(sidDelete)
                            5 -> repo.updateSessionTelemetry(sidTelemetry, 120f, 3, 15)
                            6 -> repo.updateSessionStatus(sidStatus, "PAUSED")
                            7 -> repo.finishSessionWithTelemetry(sidFinish, 200f, 5, 20, "End")
                            8 -> assertEquals(sidRead, repo.getSessionById(sidRead)?.sessionId)
                            9 -> {
                                val snap = repo.getFleetExportSnapshot()
                                val sessionIds = snap.sessions.map { it.sessionId }.toSet()
                                val eventIds = snap.events.map { it.eventId }.toSet()
                                assertTrue(snap.events.all { it.sessionId in sessionIds })
                                assertTrue(snap.reviewActions.all { it.eventId in eventIds })
                            }
                            else -> {
                                val snap = repo.getSessionExportSnapshot(sidRead)!!
                                assertEquals(1, snap.sessions.size)
                                assertTrue(snap.events.all { it.sessionId == sidRead })
                            }
                        }
                    }.exceptionOrNull()
                }
            }
            val retirer = async(Dispatchers.Default) {
                if (remainingReady.decrementAndGet() == 0) ready.complete(Unit)
                assertTrue("Timed out waiting for go barrier", withTimeoutOrNull(5_000L) { go.await(); true } == true)
                repo.markRetired()
                null
            }

            val errors = try {
                assertTrue("Timed out waiting for ready barrier", withTimeoutOrNull(5_000L) { ready.await(); true } == true)
                go.complete(Unit)

                retirer.await()
                writers.awaitAll().filterNotNull()
            } finally {
                if (!ready.isCompleted) ready.cancel()
                if (!go.isCompleted) go.cancel()
                retirer.cancel()
                writers.forEach { it.cancel() }
            }
            assertTrue("Unexpected non-retirement error: $errors", errors.all { it is DemoRepositoryRetiredException })
            assertTrue(repo.isRetired())

            // Strictly after markRetired() completes, all 11 suspend methods and Flow reads reject
            assertTrue(runCatching { repo.startSession("AFTER", "R", "CAMERA") }.exceptionOrNull() is DemoRepositoryRetiredException)
            assertTrue(runCatching { repo.updateSessionTelemetry(sidTelemetry, 300f, 8, 30) }.exceptionOrNull() is DemoRepositoryRetiredException)
            assertTrue(runCatching { repo.updateSessionStatus(sidStatus, "COMPLETED") }.exceptionOrNull() is DemoRepositoryRetiredException)
            assertTrue(runCatching { repo.finishSessionWithTelemetry(sidFinish, 300f, 8, 30) }.exceptionOrNull() is DemoRepositoryRetiredException)
            assertTrue(runCatching { repo.getSessionById(sidRead) }.exceptionOrNull() is DemoRepositoryRetiredException)
            assertTrue(runCatching { repo.getFleetExportSnapshot() }.exceptionOrNull() is DemoRepositoryRetiredException)
            assertTrue(runCatching { repo.getSessionExportSnapshot(sidRead) }.exceptionOrNull() is DemoRepositoryRetiredException)
            assertTrue(runCatching { repo.getAllSessions().first() }.exceptionOrNull() is DemoRepositoryRetiredException)

            storage.cleanupDemoRun()
            assertFalse(storage.runDir.exists())
        }
    }

    @Test
    fun concurrentRetirement_noStateMutationOrPublicationOccursAfterMarkRetiredReturns() = runBlocking {
        repeat(15) { round ->
            val repo = DemoInMemoryRepository()
            val sidTel = repo.startSession("V-T-$round", "Loop", "VIDEO")
            val sidStat = repo.startSession("V-S-$round", "Loop", "VIDEO")
            val sidFin = repo.startSession("V-F-$round", "Loop", "VIDEO")
            val sidDel = repo.startSession("V-D-$round", "Loop", "VIDEO")
            repo.recordDetections(sidTel, listOf(RoadDetection(3, "Pothole (D40)", 0.9f, 0f, 0f, 10f, 10f)), 100L)
            val eventId = repo.getAllEvents().first().single().eventId

            val markRetiredReturned = AtomicBoolean(false)
            val publishedAfterRetire = AtomicBoolean(false)
            val sessionsCol = launch(Dispatchers.Unconfined) {
                repo.getAllSessions().collect { if (markRetiredReturned.get()) publishedAfterRetire.set(true) }
            }
            val eventsCol = launch(Dispatchers.Unconfined) {
                repo.getAllEvents().collect { if (markRetiredReturned.get()) publishedAfterRetire.set(true) }
            }
            val actionsCol = launch(Dispatchers.Unconfined) {
                repo.getAllReviewActions().collect { if (markRetiredReturned.get()) publishedAfterRetire.set(true) }
            }

            val workerCount = 8
            val remainingReady = AtomicInteger(workerCount + 1)
            val ready = CompletableDeferred<Unit>()
            val go = CompletableDeferred<Unit>()
            val workers = (0 until workerCount).map { idx ->
                async(Dispatchers.Default) {
                    if (remainingReady.decrementAndGet() == 0) ready.complete(Unit)
                    assertTrue("Timed out waiting for go barrier", withTimeoutOrNull(5_000L) { go.await(); true } == true)
                    runCatching {
                        when (idx) {
                            0 -> repo.startSession("V-NEW-$idx", "Loop", "CAMERA")
                            1 -> repo.updateSessionTelemetry(sidTel, 50f, 2, 10)
                            2 -> repo.updateSessionStatus(sidStat, "PAUSED")
                            3 -> repo.finishSessionWithTelemetry(sidFin, 80f, 4, 20, "Hub")
                            4 -> repo.recordDetections(sidTel, listOf(RoadDetection(3, "Pothole (D40)", 0.85f, 0f, 0f, 8f, 8f)), 200L)
                            5 -> repo.updateReview(eventId, "CONFIRMED", reviewedAt = 300L)
                            6 -> repo.updateSeverity(eventId, "CRITICAL", reviewedAt = 400L)
                            else -> repo.deleteSession(sidDel)
                        }
                    }.exceptionOrNull()
                }
            }
            val retirer = async(Dispatchers.Default) {
                if (remainingReady.decrementAndGet() == 0) ready.complete(Unit)
                assertTrue("Timed out waiting for go barrier", withTimeoutOrNull(5_000L) { go.await(); true } == true)
                repo.markRetired()
                markRetiredReturned.set(true)
            }

            val errors = try {
                assertTrue("Timed out waiting for ready barrier", withTimeoutOrNull(5_000L) { ready.await(); true } == true)
                go.complete(Unit)

                retirer.await()
                workers.awaitAll().filterNotNull()
            } finally {
                if (!ready.isCompleted) ready.cancel()
                if (!go.isCompleted) go.cancel()
                retirer.cancel()
                workers.forEach { it.cancel() }
                sessionsCol.cancel()
                eventsCol.cancel()
                actionsCol.cancel()
            }

            assertTrue("Unexpected error: $errors", errors.all { it is DemoRepositoryRetiredException })
            assertFalse("StateFlow publication occurred after markRetired() returned in round $round", publishedAfterRetire.get())
        }
    }

    private class MinimalSessionDao : ScanSessionDao {
        val sessions = mutableListOf<ScanSessionEntity>()
        override suspend fun insertSession(session: ScanSessionEntity) { sessions.add(session) }
        override suspend fun updateSession(session: ScanSessionEntity) = Unit
        override fun getAllSessions(): Flow<List<ScanSessionEntity>> = MutableStateFlow(sessions.toList())
        override suspend fun getSessionById(sessionId: String): ScanSessionEntity? = sessions.firstOrNull { it.sessionId == sessionId }
        override fun getTotalSessionsCount(): Flow<Int> = MutableStateFlow(sessions.size)
        override suspend fun finishSession(sessionId: String, status: String, endedAt: Long) = 1
        override suspend fun finishSessionWithLocation(sessionId: String, status: String, endedAt: Long, stopLocation: String?) = 1
        override suspend fun updateSessionStatus(sessionId: String, status: String) = 1
        override suspend fun updateSessionTelemetry(sessionId: String, distanceM: Float, validGpsFixCount: Int, totalAnalyzedFrames: Int) = 1
        override suspend fun deleteSessionById(sessionId: String) { sessions.removeAll { it.sessionId == sessionId } }
    }

    private class MinimalEventDao : DetectionEventDao {
        val events = mutableListOf<DetectionEventEntity>()
        override suspend fun insertEvent(event: DetectionEventEntity): Long = 1L
        override suspend fun insertEvents(events: List<DetectionEventEntity>) { this.events.addAll(events) }
        override suspend fun updateEvent(event: DetectionEventEntity) = Unit
        override fun getEventsForSession(sessionId: String): Flow<List<DetectionEventEntity>> = MutableStateFlow(events)
        override suspend fun getEventsForSessionOnce(sessionId: String): List<DetectionEventEntity> = events
        override fun getAllEvents(): Flow<List<DetectionEventEntity>> = MutableStateFlow(events)
        override fun getEventsByReviewStatusRaw(status: String): Flow<List<DetectionEventEntity>> = MutableStateFlow(events)
        override fun getEventByIdFlow(eventId: Long): Flow<DetectionEventEntity?> = MutableStateFlow(null)
        override suspend fun getEventById(eventId: Long): DetectionEventEntity? = null
        override fun getTotalHazardsCount(): Flow<Int> = MutableStateFlow(events.size)
        override fun getPotholesCount(): Flow<Int> = MutableStateFlow(0)
        override fun getPendingReviewCount(): Flow<Int> = MutableStateFlow(0)
        override suspend fun updateReviewStatus(eventId: Long, status: String, reviewerClass: String?, notes: String?) = Unit
        override suspend fun updateReviewDetails(eventId: Long, status: String, finalClassId: Int?, reviewerClass: String?, notes: String?, reviewedAt: Long) = Unit
        override suspend fun updateSeverity(eventId: Long, severity: String?, reviewedAt: Long) = Unit
        override suspend fun deleteEventById(eventId: Long) = Unit
        override suspend fun getAllEventsOnce(): List<DetectionEventEntity> = events
        override suspend fun getEventsForClusterOnce(clusterId: Long): List<DetectionEventEntity> = emptyList()
        override suspend fun updateClusterAssignment(eventId: Long, clusterId: Long?, observationCount: Int) = Unit
        override suspend fun reassignClusterEvents(oldClusterId: Long, newClusterId: Long?, observationCount: Int) = Unit
    }
}
