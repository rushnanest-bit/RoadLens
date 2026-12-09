package com.roadlens.app.ui.viewmodel

import com.roadlens.app.data.local.dao.DetectionEventDao
import com.roadlens.app.data.local.dao.ReviewActionDao
import com.roadlens.app.data.local.dao.ScanSessionDao
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ReviewActionEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import com.roadlens.app.data.repository.RoadInspectionRepository
import com.roadlens.app.domain.util.effectiveClassId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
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
import java.util.zip.ZipInputStream

@OptIn(ExperimentalCoroutinesApi::class)
class ReportViewModelOriginalZipTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val testDispatcher = StandardTestDispatcher()

    private class FakeSessionDao(private val sessions: List<ScanSessionEntity>) : ScanSessionDao {
        override suspend fun insertSession(session: ScanSessionEntity) = Unit
        override suspend fun updateSession(session: ScanSessionEntity) = Unit
        override fun getAllSessions(): Flow<List<ScanSessionEntity>> = flowOf(sessions)
        override suspend fun getSessionById(sessionId: String): ScanSessionEntity? = sessions.firstOrNull { it.sessionId == sessionId }
        override fun getTotalSessionsCount(): Flow<Int> = flowOf(sessions.size)
        override suspend fun finishSession(sessionId: String, status: String, endedAt: Long) = 1
        override suspend fun finishSessionWithLocation(sessionId: String, status: String, endedAt: Long, stopLocation: String?) = 1
        override suspend fun updateSessionStatus(sessionId: String, status: String) = 1
        override suspend fun updateSessionTelemetry(sessionId: String, distanceM: Float, validGpsFixCount: Int, totalAnalyzedFrames: Int) = 1
        override suspend fun deleteSessionById(sessionId: String) = Unit
    }

    private class FakeEventDao(private val events: List<DetectionEventEntity>) : DetectionEventDao {
        override suspend fun insertEvent(event: DetectionEventEntity): Long = 1L
        override suspend fun insertEvents(events: List<DetectionEventEntity>) = Unit
        override suspend fun updateEvent(event: DetectionEventEntity) = Unit
        override fun getEventsForSession(sessionId: String): Flow<List<DetectionEventEntity>> = flowOf(events.filter { it.sessionId == sessionId })
        override suspend fun getEventsForSessionOnce(sessionId: String): List<DetectionEventEntity> = events.filter { it.sessionId == sessionId }
        override fun getAllEvents(): Flow<List<DetectionEventEntity>> = flowOf(events)
        override fun getEventsByReviewStatusRaw(status: String): Flow<List<DetectionEventEntity>> = flowOf(emptyList())
        override fun getEventByIdFlow(eventId: Long): Flow<DetectionEventEntity?> = flowOf(null)
        override suspend fun getEventById(eventId: Long): DetectionEventEntity? = events.firstOrNull { it.eventId == eventId }
        override fun getTotalHazardsCount(): Flow<Int> = flowOf(events.size)
        override fun getPotholesCount(): Flow<Int> = flowOf(events.count { it.effectiveClassId == 3 })
        override fun getPendingReviewCount(): Flow<Int> = flowOf(events.count { it.reviewStatus == "PENDING" })
        override suspend fun updateReviewStatus(eventId: Long, status: String, reviewerClass: String?, notes: String?) = Unit
        override suspend fun updateReviewDetails(eventId: Long, status: String, finalClassId: Int?, reviewerClass: String?, notes: String?, reviewedAt: Long) = Unit
        override suspend fun updateSeverity(eventId: Long, severity: String?, reviewedAt: Long) = Unit
        override suspend fun deleteEventById(eventId: Long) = Unit
        override suspend fun getAllEventsOnce(): List<DetectionEventEntity> = events
        override suspend fun getEventsForClusterOnce(clusterId: Long): List<DetectionEventEntity> = emptyList()
        override suspend fun updateClusterAssignment(eventId: Long, clusterId: Long?, observationCount: Int) = Unit
        override suspend fun reassignClusterEvents(oldClusterId: Long, newClusterId: Long?, observationCount: Int) = Unit
    }

    private class FakeActionDao : ReviewActionDao {
        override suspend fun insertAction(action: ReviewActionEntity): Long = 1L
        override fun getActionsForEvent(eventId: Long): Flow<List<ReviewActionEntity>> = flowOf(emptyList())
        override suspend fun getActionsForEventOnce(eventId: Long): List<ReviewActionEntity> = emptyList()
        override fun getAllActions(): Flow<List<ReviewActionEntity>> = flowOf(emptyList())
    }

    private val jpegHeaderValidator: (File) -> Boolean = { file ->
        file.exists() && file.isFile && file.canRead() && file.length() >= 2L &&
            file.inputStream().use { s -> s.read() == 0xFF && s.read() == 0xD8 }
    }

    private fun fakeJpeg(name: String): File = tempFolder.newFile(name).apply {
        writeBytes(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x01, 0x02, 0xFF.toByte(), 0xD9.toByte()))
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun exportSessionOriginalImagesZip_streamsValidZipSetsSuccessAndGuardsConcurrentCalls() = runTest {
        val f1 = fakeJpeg("orig_1.jpg")
        val f2 = fakeJpeg("orig_2.jpg")
        val s1 = ScanSessionEntity("s1", "PATROL-1", "Route A", 1000L)
        val events = listOf(
            DetectionEventEntity(1L, "s1", 1100L, 3, "Pothole", 0.9f, 0f, 0f, 10f, 10f, originalEvidencePath = f1.absolutePath, reviewStatus = "PENDING"),
            DetectionEventEntity(2L, "s1", 1200L, 0, "Crack", 0.8f, 0f, 0f, 10f, 10f, originalEvidencePath = f1.absolutePath, reviewStatus = "CONFIRMED"),
            DetectionEventEntity(3L, "s1", 1300L, 1, "Crack", 0.8f, 0f, 0f, 10f, 10f, originalEvidencePath = f2.absolutePath, reviewStatus = "DISMISSED"),
            DetectionEventEntity(4L, "s1", 1400L, 2, "Crack", 0.8f, 0f, 0f, 10f, 10f, originalEvidencePath = "/does/not/exist.jpg", reviewStatus = "CONFIRMED")
        )
        val vm = ReportViewModel(RoadInspectionRepository(injectedSessionDao = FakeSessionDao(listOf(s1)), injectedEventDao = FakeEventDao(events), injectedReviewActionDao = FakeActionDao()), testDispatcher)

        val gate = CompletableDeferred<Unit>()
        var calls = 0
        var savedName: String? = null
        val zipOut = ByteArrayOutputStream()

        vm.exportSessionOriginalImagesZip("s1", jpegHeaderValidator) { fileName, writeZip ->
            calls++
            savedName = fileName
            gate.await()
            writeZip(zipOut)
        }
        // Concurrent second tap ignored while active
        vm.exportSessionOriginalImagesZip("s1", jpegHeaderValidator) { _, _ -> calls++ }
        testDispatcher.scheduler.runCurrent()

        assertTrue(vm.isExporting.value)
        assertEquals(1, calls)

        gate.complete(Unit)
        testDispatcher.scheduler.advanceUntilIdle()

        assertFalse(vm.isExporting.value)
        assertNull(vm.exportError.value)
        assertEquals("RoadLens_Session_s1_original_images.zip", savedName)
        assertNotNull(vm.exportSuccessMessage.value)
        assertTrue(vm.exportSuccessMessage.value!!.contains("2 original images"))
        assertTrue(vm.exportSuccessMessage.value!!.contains("1 missing or invalid image skipped"))

        val entryNames = mutableListOf<String>()
        ZipInputStream(ByteArrayInputStream(zipOut.toByteArray())).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                entryNames.add(entry.name)
                zis.closeEntry()
            }
        }
        assertEquals(listOf("original/orig_1.jpg", "original/orig_2.jpg"), entryNames)
    }

    @Test
    fun exportSessionOriginalImagesZip_whenNoValidImages_setsErrorAndDoesNotWriteZip() = runTest {
        val s1 = ScanSessionEntity("empty-sess", "PATROL-2", "Route B", 1000L)
        val vm = ReportViewModel(
            RoadInspectionRepository(
                injectedSessionDao = FakeSessionDao(listOf(s1)),
                injectedEventDao = FakeEventDao(listOf(DetectionEventEntity(1L, "empty-sess", 1100L, 3, "Pothole", 0.9f, 0f, 0f, 10f, 10f, originalEvidencePath = null))),
                injectedReviewActionDao = FakeActionDao()
            ),
            testDispatcher
        )

        var writerCalled = false
        vm.exportSessionOriginalImagesZip("empty-sess", jpegHeaderValidator) { _, _ -> writerCalled = true }
        testDispatcher.scheduler.advanceUntilIdle()

        assertFalse(writerCalled)
        assertFalse(vm.isExporting.value)
        assertNull(vm.exportSuccessMessage.value)
        assertNotNull(vm.exportError.value)
    }

    @Test
    fun exportSessionOriginalImagesZip_whenCancelled_resetsLoadingWithoutError() = runTest {
        val f1 = fakeJpeg("orig_cancel.jpg")
        val s1 = ScanSessionEntity("s-cancel", "PATROL-3", "Route C", 1000L)
        val events = listOf(DetectionEventEntity(1L, "s-cancel", 1100L, 3, "Pothole", 0.9f, 0f, 0f, 10f, 10f, originalEvidencePath = f1.absolutePath))
        val vm = ReportViewModel(RoadInspectionRepository(injectedSessionDao = FakeSessionDao(listOf(s1)), injectedEventDao = FakeEventDao(events), injectedReviewActionDao = FakeActionDao()), testDispatcher)

        val gate = CompletableDeferred<Unit>()
        vm.exportSessionOriginalImagesZip("s-cancel", jpegHeaderValidator) { _, _ -> gate.await() }
        testDispatcher.scheduler.runCurrent()
        assertTrue(vm.isExporting.value)

        gate.cancel(CancellationException("cancelled"))
        testDispatcher.scheduler.advanceUntilIdle()

        assertFalse(vm.isExporting.value)
        assertNull(vm.exportError.value)
        assertNull(vm.exportSuccessMessage.value)
    }
}
