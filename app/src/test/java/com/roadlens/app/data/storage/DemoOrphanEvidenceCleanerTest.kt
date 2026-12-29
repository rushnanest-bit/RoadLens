package com.roadlens.app.data.storage

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class DemoOrphanEvidenceCleanerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun cleanupAbandonedRuns_removesAbandonedAndPartialDemoDirectories_whileLeavingLiveAndUnrelatedUntouched() = runTest {
        val filesDir = tempFolder.newFolder("files")
        val demoRoot = File(filesDir, DemoEvidenceStorage.DEMO_EVIDENCE_FOLDER).apply { mkdirs() }
        val liveRoot = File(filesDir, "evidence").apply { mkdirs() }
        val unrelatedDir = File(filesDir, "exports").apply { mkdirs() }

        val abandoned1 = File(demoRoot, "abandoned-run-1/sess-1").apply { mkdirs() }
        File(abandoned1, "orig_1.jpg").writeBytes(byteArrayOf(1, 2, 3))
        File(abandoned1, "ann_1.tmp").writeBytes(byteArrayOf(4, 5))

        val abandoned2 = File(demoRoot, "abandoned-run-2").apply { mkdirs() }
        File(abandoned2, "partial.tmp").writeBytes(byteArrayOf(6))

        val liveFile = File(liveRoot, "live_frame.jpg").apply { writeBytes(byteArrayOf(10, 20, 30)) }
        val unrelatedFile = File(unrelatedDir, "export.csv").apply { writeText("id,type\n") }
        val rootConfig = File(filesDir, "config.txt").apply { writeText("keep") }

        val disp = StandardTestDispatcher(testScheduler)
        val result = DemoOrphanEvidenceCleaner.cleanupAbandonedRuns(demoRoot, ioDispatcher = disp)

        assertEquals(2, result.deletedCount)
        assertEquals(0, result.failedCount)
        assertEquals(0, result.skippedProtectedCount)
        assertFalse(File(demoRoot, "abandoned-run-1").exists())
        assertFalse(abandoned2.exists())
        assertTrue(liveFile.exists())
        assertArrayEquals(byteArrayOf(10, 20, 30), liveFile.readBytes())
        assertTrue(unrelatedFile.exists())
        assertTrue(rootConfig.exists())
    }

    @Test
    fun cleanupAbandonedRuns_handlesMissingRootAndFilesystemFailuresSafely() = runTest {
        val filesDir = tempFolder.newFolder("files_missing")
        val missingRoot = File(filesDir, DemoEvidenceStorage.DEMO_EVIDENCE_FOLDER)
        val disp = StandardTestDispatcher(testScheduler)

        val missingResult = DemoOrphanEvidenceCleaner.cleanupAbandonedRuns(missingRoot, ioDispatcher = disp)
        assertEquals(OrphanCleanupResult(), missingResult)

        // Regular file in place of demo_evidence root returns safely
        val fileAsRoot = File(filesDir, "not_a_dir").apply { writeText("data") }
        assertEquals(OrphanCleanupResult(), DemoOrphanEvidenceCleaner.cleanupAbandonedRuns(fileAsRoot, ioDispatcher = disp))

        val demoRoot = File(filesDir, "demo_root").apply { mkdirs() }
        val failingFalse = File(demoRoot, "run-false").apply { mkdirs() }
        val failingThrow = File(demoRoot, "run-throw").apply { mkdirs() }
        val healthy = File(demoRoot, "run-ok").apply { mkdirs() }
        File(healthy, "frame.jpg").writeBytes(byteArrayOf(1))

        val result = DemoOrphanEvidenceCleaner.cleanupAbandonedRuns(
            demoEvidenceRootDir = demoRoot,
            ioDispatcher = disp,
            deleteDirectory = { dir ->
                when (dir.name) {
                    "run-false" -> false
                    "run-throw" -> throw SecurityException("Permission denied")
                    else -> dir.deleteRecursively()
                }
            }
        )

        assertEquals(1, result.deletedCount)
        assertEquals(2, result.failedCount)
        assertTrue(failingFalse.exists())
        assertTrue(failingThrow.exists())
        assertFalse(healthy.exists())
    }

    @Test
    fun cleanupAbandonedRuns_skipsProtectedActiveRunDirectory() = runTest {
        val filesDir = tempFolder.newFolder("files_protected")
        val demoRoot = File(filesDir, DemoEvidenceStorage.DEMO_EVIDENCE_FOLDER).apply { mkdirs() }
        val activeDir = File(demoRoot, "active-run").apply { mkdirs() }
        val activeFile = File(activeDir, "orig.jpg").apply { writeBytes(byteArrayOf(7, 8)) }
        val orphanDir = File(demoRoot, "stale-run").apply { mkdirs() }
        File(orphanDir, "stale.jpg").writeBytes(byteArrayOf(9))

        val disp = StandardTestDispatcher(testScheduler)
        val result = DemoOrphanEvidenceCleaner.cleanupAbandonedRuns(
            demoEvidenceRootDir = demoRoot,
            ioDispatcher = disp,
            isProtectedRun = { it.name == "active-run" }
        )

        assertEquals(1, result.deletedCount)
        assertEquals(0, result.failedCount)
        assertEquals(1, result.skippedProtectedCount)
        assertFalse(orphanDir.exists())
        assertTrue(activeFile.exists())
        assertArrayEquals(byteArrayOf(7, 8), activeFile.readBytes())
    }

    @Test
    fun startupOrphanCleanupCoordinator_isSingleFlight_andAwaitReadyBlocksUntilCleanupFinishes() = runTest {
        val filesDir = tempFolder.newFolder("files_coord")
        val demoRoot = File(filesDir, DemoEvidenceStorage.DEMO_EVIDENCE_FOLDER).apply { mkdirs() }
        val orphan = File(demoRoot, "old-run").apply { mkdirs() }
        File(orphan, "img.jpg").writeBytes(byteArrayOf(1, 2))

        val entered = java.util.concurrent.CountDownLatch(1)
        val allowFinish = java.util.concurrent.CountDownLatch(1)
        var deleteCalls = 0

        val coordinator = StartupOrphanCleanupCoordinator(
            demoEvidenceRootDirProvider = { demoRoot },
            cleanupScope = backgroundScope,
            ioDispatcher = Dispatchers.IO,
            deleteDirectory = { dir ->
                deleteCalls += 1
                entered.countDown()
                assertTrue(allowFinish.await(5, java.util.concurrent.TimeUnit.SECONDS))
                dir.deleteRecursively()
            }
        )

        val job1 = coordinator.startIfNeeded()
        val job2 = coordinator.startIfNeeded()
        assertTrue(job1 === job2)
        assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
        assertFalse(coordinator.isCompleted())

        var waiterCompleted = false
        val waiterJob = launch {
            coordinator.awaitReady()
            waiterCompleted = true
        }
        testScheduler.runCurrent()
        assertFalse(waiterCompleted)

        allowFinish.countDown()
        waiterJob.join()

        assertTrue(waiterCompleted)
        assertTrue(coordinator.isCompleted())
        assertEquals(1, deleteCalls)
        assertFalse(orphan.exists())
        assertEquals(1, coordinator.lastResult?.deletedCount)
    }

    @Test
    fun cleanupAbandonedRuns_runsOffMainThreadWhenUsingIoDispatcher() = runTest {
        val filesDir = tempFolder.newFolder("files_thread")
        val demoRoot = File(filesDir, DemoEvidenceStorage.DEMO_EVIDENCE_FOLDER).apply { mkdirs() }
        File(demoRoot, "orphan-io").apply { mkdirs() }
        val callerThread = Thread.currentThread().name
        var observedThread: String? = null

        DemoOrphanEvidenceCleaner.cleanupAbandonedRuns(
            demoEvidenceRootDir = demoRoot,
            ioDispatcher = Dispatchers.IO,
            deleteDirectory = { dir ->
                observedThread = Thread.currentThread().name
                dir.deleteRecursively()
            }
        )

        assertTrue(observedThread != null && observedThread != callerThread)
    }

    @Test
    fun startupOrphanCleanupCoordinator_concurrentCallersShareSingleCleanupAttempt() = runTest {
        val filesDir = tempFolder.newFolder("files_concurrent")
        val demoRoot = File(filesDir, DemoEvidenceStorage.DEMO_EVIDENCE_FOLDER).apply { mkdirs() }
        val orphan = File(demoRoot, "orphan-concurrent").apply { mkdirs() }
        File(orphan, "img.jpg").writeBytes(byteArrayOf(1))

        val entered = CountDownLatch(1)
        val allowFinish = CountDownLatch(1)
        val deleteCalls = AtomicInteger(0)

        val coordinator = StartupOrphanCleanupCoordinator(
            demoEvidenceRootDirProvider = { demoRoot },
            cleanupScope = backgroundScope,
            ioDispatcher = Dispatchers.IO,
            deleteDirectory = { dir ->
                deleteCalls.incrementAndGet()
                entered.countDown()
                assertTrue(allowFinish.await(5, TimeUnit.SECONDS))
                dir.deleteRecursively()
            }
        )

        val jobs = (1..6).map { async(Dispatchers.Default) { coordinator.startIfNeeded() } }.awaitAll()
        jobs.forEach { assertSame(jobs.first(), it) }
        assertTrue(entered.await(5, TimeUnit.SECONDS))

        val waiters = (1..4).map { async { coordinator.awaitReady() } }
        testScheduler.runCurrent()
        assertFalse(coordinator.isCompleted())

        allowFinish.countDown()
        waiters.awaitAll()

        assertEquals(1, deleteCalls.get())
        assertTrue(coordinator.isCompleted())
        assertFalse(orphan.exists())
    }

    @Test
    fun startupOrphanCleanupCoordinator_cancelledCleanupJob_isNotTreatedAsReady_andAllowsRetry() = runTest {
        val filesDir = tempFolder.newFolder("files_cancel_job")
        val demoRoot = File(filesDir, DemoEvidenceStorage.DEMO_EVIDENCE_FOLDER).apply { mkdirs() }
        val orphan = File(demoRoot, "orphan-after-cancel").apply { mkdirs() }
        File(orphan, "frame.jpg").writeBytes(byteArrayOf(3))

        val attemptCount = AtomicInteger(0)
        val enteredFirst = CountDownLatch(1)
        val allowFirstExit = CountDownLatch(1)

        val coordinator = StartupOrphanCleanupCoordinator(
            demoEvidenceRootDirProvider = { demoRoot },
            cleanupScope = backgroundScope,
            ioDispatcher = Dispatchers.IO,
            deleteDirectory = { dir ->
                if (attemptCount.incrementAndGet() == 1) {
                    enteredFirst.countDown()
                    assertTrue(allowFirstExit.await(5, TimeUnit.SECONDS))
                    false
                } else {
                    dir.deleteRecursively()
                }
            }
        )

        val firstJob = coordinator.startIfNeeded()
        assertTrue(enteredFirst.await(5, TimeUnit.SECONDS))

        var waiterFailure: Throwable? = null
        val waiterJob = launch {
            try {
                coordinator.awaitReady()
            } catch (t: Throwable) {
                waiterFailure = t
            }
        }
        testScheduler.runCurrent()

        firstJob.cancel()
        allowFirstExit.countDown()
        firstJob.join()
        waiterJob.join()

        assertTrue(firstJob.isCancelled)
        assertTrue(waiterFailure is CancellationException)
        assertFalse(coordinator.isCompleted())
        assertNull(coordinator.lastResult)
        assertTrue(orphan.exists())

        // Retry after cancellation starts a new attempt and completes cleanup
        val retryJob = coordinator.startIfNeeded()
        assertFalse(firstJob === retryJob)
        coordinator.awaitReady()

        assertTrue(coordinator.isCompleted())
        assertEquals(2, attemptCount.get())
        assertNotNull(coordinator.lastResult)
        assertEquals(1, coordinator.lastResult?.deletedCount)
        assertFalse(orphan.exists())
    }

    @Test
    fun startupOrphanCleanupCoordinator_unexpectedFailure_isNotTreatedAsReady_andAllowsRetry() = runTest {
        val filesDir = tempFolder.newFolder("files_fail_job")
        val demoRoot = File(filesDir, DemoEvidenceStorage.DEMO_EVIDENCE_FOLDER).apply { mkdirs() }
        val orphan = File(demoRoot, "orphan-after-failure").apply { mkdirs() }
        File(orphan, "frame.jpg").writeBytes(byteArrayOf(5))

        val shouldFail = AtomicBoolean(true)
        val entered = CountDownLatch(1)
        val allowThrow = CountDownLatch(1)

        val coordinator = StartupOrphanCleanupCoordinator(
            demoEvidenceRootDirProvider = {
                if (shouldFail.get()) {
                    entered.countDown()
                    assertTrue(allowThrow.await(5, TimeUnit.SECONDS))
                    throw IllegalStateException("Disk probe exploded")
                }
                demoRoot
            },
            cleanupScope = backgroundScope,
            ioDispatcher = Dispatchers.IO
        )

        val firstJob = coordinator.startIfNeeded()
        assertTrue(entered.await(5, TimeUnit.SECONDS))

        var waiterFailure: Throwable? = null
        val waiterJob = launch {
            try {
                coordinator.awaitReady()
            } catch (t: Throwable) {
                waiterFailure = t
            }
        }
        testScheduler.runCurrent()
        allowThrow.countDown()
        firstJob.join()
        waiterJob.join()

        assertTrue(waiterFailure is IllegalStateException)
        assertFalse(coordinator.isCompleted())
        assertNull(coordinator.lastResult)
        assertTrue(orphan.exists())

        // Retry after unexpected failure starts a new attempt and succeeds
        shouldFail.set(false)
        val retryJob = coordinator.startIfNeeded()
        assertFalse(firstJob === retryJob)
        coordinator.awaitReady()

        assertTrue(coordinator.isCompleted())
        assertEquals(1, coordinator.lastResult?.deletedCount)
        assertFalse(orphan.exists())
    }

    @Test
    fun startupOrphanCleanupCoordinator_cancellingIndividualWaiter_doesNotCorruptSharedCleanup() = runTest {
        val filesDir = tempFolder.newFolder("files_waiter_cancel")
        val demoRoot = File(filesDir, DemoEvidenceStorage.DEMO_EVIDENCE_FOLDER).apply { mkdirs() }
        val orphan = File(demoRoot, "orphan-shared").apply { mkdirs() }
        File(orphan, "img.jpg").writeBytes(byteArrayOf(2))

        val entered = CountDownLatch(1)
        val allowFinish = CountDownLatch(1)

        val coordinator = StartupOrphanCleanupCoordinator(
            demoEvidenceRootDirProvider = { demoRoot },
            cleanupScope = backgroundScope,
            ioDispatcher = Dispatchers.IO,
            deleteDirectory = { dir ->
                entered.countDown()
                assertTrue(allowFinish.await(5, TimeUnit.SECONDS))
                dir.deleteRecursively()
            }
        )

        val sharedJob = coordinator.startIfNeeded()
        assertTrue(entered.await(5, TimeUnit.SECONDS))

        val waiter1 = launch { coordinator.awaitReady() }
        val waiter2 = async { coordinator.awaitReady() }
        testScheduler.runCurrent()

        waiter1.cancel()
        waiter1.join()
        assertTrue(sharedJob.isActive)

        allowFinish.countDown()
        waiter2.await()

        assertTrue(coordinator.isCompleted())
        assertEquals(1, coordinator.lastResult?.deletedCount)
        assertFalse(orphan.exists())
    }

    @Test
    fun startupOrphanCleanupCoordinator_preservesPartialDeletionFailurePolicy() = runTest {
        val filesDir = tempFolder.newFolder("files_partial")
        val demoRoot = File(filesDir, DemoEvidenceStorage.DEMO_EVIDENCE_FOLDER).apply { mkdirs() }
        val failFalse = File(demoRoot, "run-false").apply { mkdirs() }
        val failThrow = File(demoRoot, "run-throw").apply { mkdirs() }
        val okDir = File(demoRoot, "run-ok").apply { mkdirs() }
        File(okDir, "img.jpg").writeBytes(byteArrayOf(7))

        val coordinator = StartupOrphanCleanupCoordinator(
            demoEvidenceRootDirProvider = { demoRoot },
            cleanupScope = backgroundScope,
            ioDispatcher = Dispatchers.IO,
            deleteDirectory = { dir ->
                when (dir.name) {
                    "run-false" -> false
                    "run-throw" -> throw SecurityException("Locked")
                    else -> dir.deleteRecursively()
                }
            }
        )

        coordinator.awaitReady()

        assertTrue(coordinator.isCompleted())
        assertEquals(OrphanCleanupResult(deletedCount = 1, failedCount = 2, skippedProtectedCount = 0), coordinator.lastResult)
        assertTrue(failFalse.exists())
        assertTrue(failThrow.exists())
        assertFalse(okDir.exists())
    }
}
