package com.roadlens.app.data.storage

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class DemoEvidenceStorageTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun writeAndRead_storesFilesUnderDemoRunDir_withUniqueNames() = runBlocking {
        val filesDir = tempFolder.newFolder("files")
        val demoRoot = File(filesDir, DemoEvidenceStorage.DEMO_EVIDENCE_FOLDER)
        val prodRoot = File(filesDir, "evidence").apply { mkdirs() }
        val storage = DemoEvidenceStorage(demoRoot, demoRunId = "run-1", ioDispatcher = Dispatchers.Unconfined)

        val first = storage.saveEvidenceFiles(
            sessionId = "sess-1",
            timestampMs = 1000L,
            writeOriginal = { f -> f.writeBytes(byteArrayOf(1, 2, 3)); true },
            writeAnnotated = { f -> f.writeBytes(byteArrayOf(4, 5, 6)); true }
        )
        val second = storage.saveEvidenceFiles(
            sessionId = "sess-1",
            timestampMs = 1000L,
            writeOriginal = { f -> f.writeBytes(byteArrayOf(7, 8)); true },
            writeAnnotated = { f -> f.writeBytes(byteArrayOf(9, 10)); true }
        )

        assertNotNull(first)
        assertNotNull(second)
        assertNotEquals(first!!.originalPath, second!!.originalPath)
        assertNotEquals(first.annotatedPath, second.annotatedPath)
        assertTrue(File(first.originalPath).canonicalPath.startsWith(storage.runDir.canonicalPath))
        assertTrue(File(first.annotatedPath).canonicalPath.startsWith(storage.runDir.canonicalPath))
        assertArrayEquals(byteArrayOf(1, 2, 3), storage.readEvidenceBytes(first.originalPath))
        assertArrayEquals(byteArrayOf(4, 5, 6), storage.readEvidenceBytes(first.annotatedPath))
        assertEquals(0, prodRoot.listFiles().orEmpty().size)
    }

    @Test
    fun missingAndFailedWrites_leaveNoCorruptOrTempFiles() = runBlocking {
        val filesDir = tempFolder.newFolder("files")
        val demoRoot = File(filesDir, DemoEvidenceStorage.DEMO_EVIDENCE_FOLDER)
        val storage = DemoEvidenceStorage(demoRoot, demoRunId = "run-fail", ioDispatcher = Dispatchers.Unconfined)

        assertNull(storage.resolveEvidenceFile(null))
        assertNull(storage.resolveEvidenceFile(""))
        assertNull(storage.resolveEvidenceFile(File(storage.runDir, "missing.jpg").absolutePath))
        assertNull(storage.readEvidenceBytes(File(storage.runDir, "missing.jpg").absolutePath))

        val failedAnnotated = storage.saveEvidenceFiles(
            sessionId = "sess-fail",
            timestampMs = 2000L,
            writeOriginal = { f -> f.writeBytes(byteArrayOf(1, 2)); true },
            writeAnnotated = { false }
        )
        assertNull(failedAnnotated)
        assertTrue(File(storage.runDir, "sess-fail").listFiles().orEmpty().isEmpty())

        val throwingWrite = storage.saveEvidenceFiles(
            sessionId = "sess-err",
            timestampMs = 3000L,
            writeOriginal = { f -> f.writeBytes(byteArrayOf(1, 2)); true },
            writeAnnotated = { throw IllegalStateException("Disk write failure") }
        )
        assertNull(throwingWrite)
        assertTrue(File(storage.runDir, "sess-err").listFiles().orEmpty().isEmpty())
    }

    @Test(expected = CancellationException::class)
    fun cancelledWrite_cleansUpPartialFilesAndRethrows() {
        runBlocking {
            val filesDir = tempFolder.newFolder("files")
            val demoRoot = File(filesDir, DemoEvidenceStorage.DEMO_EVIDENCE_FOLDER)
            val storage = DemoEvidenceStorage(demoRoot, demoRunId = "run-cancel", ioDispatcher = Dispatchers.Unconfined)
            try {
                storage.saveEvidenceFiles(
                    sessionId = "sess-cancel",
                    timestampMs = 4000L,
                    writeOriginal = { f -> f.writeBytes(byteArrayOf(1, 2)); true },
                    writeAnnotated = { throw CancellationException("Cancelled") }
                )
            } finally {
                assertTrue(File(storage.runDir, "sess-cancel").listFiles().orEmpty().isEmpty())
            }
        }
    }

    @Test
    fun deleteAndCleanup_isolateBetweenDemoRuns_andNeverTouchProductionEvidence() = runBlocking {
        val filesDir = tempFolder.newFolder("files")
        val demoRoot = File(filesDir, DemoEvidenceStorage.DEMO_EVIDENCE_FOLDER)
        val prodRoot = File(filesDir, "evidence").apply { mkdirs() }
        val prodFile = File(prodRoot, "prod_real.jpg").apply { writeBytes(byteArrayOf(9, 9, 9)) }

        val run1 = DemoEvidenceStorage(demoRoot, demoRunId = "run-1", ioDispatcher = Dispatchers.Unconfined)
        val run2 = DemoEvidenceStorage(demoRoot, demoRunId = "run-2", ioDispatcher = Dispatchers.Unconfined)

        val p1 = run1.saveEvidenceFiles("s1", 10L, { f -> f.writeBytes(byteArrayOf(1)); true }, { f -> f.writeBytes(byteArrayOf(2)); true })!!
        val p2 = run1.saveEvidenceFiles("s1", 20L, { f -> f.writeBytes(byteArrayOf(3)); true }, { f -> f.writeBytes(byteArrayOf(4)); true })!!
        val r2 = run2.saveEvidenceFiles("s2", 30L, { f -> f.writeBytes(byteArrayOf(5)); true }, { f -> f.writeBytes(byteArrayOf(6)); true })!!

        run1.deleteEvidence(p1)
        assertFalse(File(p1.originalPath).exists())
        assertFalse(File(p1.annotatedPath).exists())
        assertTrue(File(p2.originalPath).exists())

        assertTrue(run1.cleanupDemoRun())
        assertFalse(run1.runDir.exists())
        assertTrue(run1.cleanupDemoRun()) // safe when already missing

        assertTrue(File(r2.originalPath).exists())
        assertTrue(File(r2.annotatedPath).exists())
        assertTrue(prodFile.exists())
        assertArrayEquals(byteArrayOf(9, 9, 9), prodFile.readBytes())
    }

    @Test
    fun pathTraversalAttempts_cannotReadOrDeleteOutsidePermittedDemoRunDir() = runBlocking {
        val filesDir = tempFolder.newFolder("files")
        val demoRoot = File(filesDir, DemoEvidenceStorage.DEMO_EVIDENCE_FOLDER)
        val prodRoot = File(filesDir, "evidence").apply { mkdirs() }
        val prodFile = File(prodRoot, "protected.jpg").apply { writeBytes(byteArrayOf(42, 43)) }

        val traversalStorage = DemoEvidenceStorage(demoRoot, demoRunId = "../../evidence", ioDispatcher = Dispatchers.Unconfined)
        assertTrue(traversalStorage.runDir.canonicalPath.startsWith(demoRoot.canonicalPath))
        assertNotEquals(prodRoot.canonicalPath, traversalStorage.runDir.canonicalPath)

        val escapedPath = File(traversalStorage.runDir, "../../evidence/protected.jpg").path
        assertNull(traversalStorage.resolveEvidenceFile(escapedPath))
        assertNull(traversalStorage.readEvidenceBytes(escapedPath))
        assertNull(traversalStorage.resolveEvidenceFile(prodFile.absolutePath))
        assertNull(traversalStorage.readEvidenceBytes(prodFile.absolutePath))

        traversalStorage.deleteEvidence(EvidencePaths(escapedPath, prodFile.absolutePath))
        traversalStorage.deleteSessionEvidence("../../evidence", listOf(escapedPath, prodFile.absolutePath))

        assertTrue(prodFile.exists())
        assertArrayEquals(byteArrayOf(42, 43), prodFile.readBytes())
    }

    @Test
    fun retirement_isIdempotent_andRejectsSubsequentWritesAndSaveDetectionEvidence() = runBlocking {
        val filesDir = tempFolder.newFolder("files")
        val demoRoot = File(filesDir, DemoEvidenceStorage.DEMO_EVIDENCE_FOLDER)
        val dummyBitmap = allocateDummyBitmap()
        val storage = DemoEvidenceStorage(
            demoEvidenceRootDir = demoRoot,
            demoRunId = "run-retire",
            ioDispatcher = Dispatchers.Unconfined,
            annotateBitmap = { bmp, _ -> bmp },
            bitmapWriter = { _, file -> file.writeBytes(byteArrayOf(1, 2, 3)); true }
        )
        val detection = listOf(com.roadlens.app.domain.model.RoadDetection(3, "Pothole", 0.9f, 0f, 0f, 10f, 10f))

        assertFalse(storage.isRetired())
        val preRetireSaved = storage.saveDetectionEvidence("s1", dummyBitmap, detection, 100L)
        assertNotNull(preRetireSaved)

        storage.markRetired()
        storage.markRetired() // idempotent
        assertTrue(storage.isRetired())

        var threwOnSaveFiles = false
        try {
            storage.saveEvidenceFiles(
                sessionId = "s1",
                timestampMs = 200L,
                writeOriginal = { f -> f.writeBytes(byteArrayOf(1)); true },
                writeAnnotated = { f -> f.writeBytes(byteArrayOf(2)); true }
            )
        } catch (_: DemoStorageRetiredException) {
            threwOnSaveFiles = true
        }
        assertTrue(threwOnSaveFiles)

        var threwOnSaveDetection = false
        try {
            storage.saveDetectionEvidence("s1", dummyBitmap, detection, 300L)
        } catch (_: DemoStorageRetiredException) {
            threwOnSaveDetection = true
        }
        assertTrue(threwOnSaveDetection)

        val sessionFiles = File(storage.runDir, "s1").listFiles().orEmpty()
        assertEquals(2, sessionFiles.size) // only the pre-retirement pair exists
    }

    @Test
    fun retirement_allowsReadsRollbackDelete_andIdempotentCleanup() = runBlocking {
        val filesDir = tempFolder.newFolder("files")
        val demoRoot = File(filesDir, DemoEvidenceStorage.DEMO_EVIDENCE_FOLDER)
        val storage = DemoEvidenceStorage(demoRoot, demoRunId = "run-rollback", ioDispatcher = Dispatchers.Unconfined)

        val p1 = storage.saveEvidenceFiles("s1", 10L, { f -> f.writeBytes(byteArrayOf(1, 2)); true }, { f -> f.writeBytes(byteArrayOf(3, 4)); true })!!
        val p2 = storage.saveEvidenceFiles("s1", 20L, { f -> f.writeBytes(byteArrayOf(5, 6)); true }, { f -> f.writeBytes(byteArrayOf(7, 8)); true })!!

        storage.markRetired()

        assertNotNull(storage.resolveEvidenceFile(p1.originalPath))
        assertArrayEquals(byteArrayOf(1, 2), storage.readEvidenceBytes(p1.originalPath))

        // Rollback deletion still succeeds after retirement
        storage.deleteEvidence(p1)
        assertFalse(File(p1.originalPath).exists())
        assertFalse(File(p1.annotatedPath).exists())
        assertTrue(File(p2.originalPath).exists())

        storage.deleteSessionEvidence("s1", listOf(p2.originalPath, p2.annotatedPath))
        assertFalse(File(p2.originalPath).exists())

        assertTrue(storage.cleanupDemoRun())
        assertFalse(storage.runDir.exists())
        assertTrue(storage.cleanupDemoRun())
    }

    @Test
    fun atomicTempFiles_neverRemainAfterCommitOrFailure() = runBlocking {
        val filesDir = tempFolder.newFolder("files")
        val demoRoot = File(filesDir, DemoEvidenceStorage.DEMO_EVIDENCE_FOLDER)
        val storage = DemoEvidenceStorage(demoRoot, demoRunId = "run-atomic", ioDispatcher = Dispatchers.Unconfined)

        val committed = storage.saveEvidenceFiles(
            sessionId = "s-ok",
            timestampMs = 100L,
            writeOriginal = { f ->
                assertTrue(f.name.endsWith(".tmp"))
                f.writeBytes(byteArrayOf(1))
                true
            },
            writeAnnotated = { f ->
                assertTrue(f.name.endsWith(".tmp"))
                f.writeBytes(byteArrayOf(2))
                true
            }
        )
        assertNotNull(committed)
        val okFiles = File(storage.runDir, "s-ok").listFiles().orEmpty()
        assertEquals(2, okFiles.size)
        assertTrue(okFiles.all { it.name.endsWith(".jpg") })

        // Rename failure when temp file is deleted before commit leaves no .jpg or .tmp
        val renameFailed = storage.saveEvidenceFiles(
            sessionId = "s-rename-fail",
            timestampMs = 200L,
            writeOriginal = { f -> f.writeBytes(byteArrayOf(1)); true },
            writeAnnotated = { f -> f.writeBytes(byteArrayOf(2)); f.delete(); true }
        )
        assertNull(renameFailed)
        assertTrue(File(storage.runDir, "s-rename-fail").listFiles().orEmpty().isEmpty())
    }

    @Test
    fun retirementRacingWithInFlightWrite_abortsCommitAndCleansTempFiles() = runBlocking {
        val filesDir = tempFolder.newFolder("files_${System.nanoTime()}")
        val demoRoot = File(filesDir, DemoEvidenceStorage.DEMO_EVIDENCE_FOLDER)
        val storage = DemoEvidenceStorage(demoRoot, demoRunId = "run-race", ioDispatcher = Dispatchers.IO)

        val writeStarted = CompletableDeferred<Unit>()
        val allowWriteFinish = CompletableDeferred<Unit>()
        var threwRetired = false

        val writeTask = launch(Dispatchers.IO) {
            try {
                storage.saveEvidenceFiles(
                    sessionId = "s-race",
                    timestampMs = 500L,
                    writeOriginal = { f ->
                        f.writeBytes(byteArrayOf(1, 2, 3))
                        writeStarted.complete(Unit)
                        runBlocking { allowWriteFinish.await() }
                        true
                    },
                    writeAnnotated = { f -> f.writeBytes(byteArrayOf(4, 5, 6)); true }
                )
            } catch (_: DemoStorageRetiredException) {
                threwRetired = true
            }
        }

        writeStarted.await()
        assertTrue(File(storage.runDir, "s-race").listFiles().orEmpty().any { it.name.endsWith(".tmp") })

        storage.markRetired()
        assertTrue(storage.isRetired())
        allowWriteFinish.complete(Unit)

        writeTask.join()
        assertTrue(threwRetired)
        assertTrue(File(storage.runDir, "s-race").listFiles().orEmpty().isEmpty())
    }

    @Test
    fun concurrentMarkRetiredAndWrites_underContention_leavesConsistentState() = runBlocking {
        val filesDir = tempFolder.newFolder("files_${System.nanoTime()}")
        val demoRoot = File(filesDir, DemoEvidenceStorage.DEMO_EVIDENCE_FOLDER)
        val storage = DemoEvidenceStorage(demoRoot, demoRunId = "run-concurrent", ioDispatcher = Dispatchers.IO)
        val startGate = CompletableDeferred<Unit>()
        val results = mutableListOf<Result<EvidencePaths?>>()

        val writers = (1..8).map { idx ->
            async(Dispatchers.Default) {
                startGate.await()
                runCatching {
                    storage.saveEvidenceFiles(
                        sessionId = "s-conc",
                        timestampMs = idx.toLong(),
                        writeOriginal = { f -> f.writeBytes(byteArrayOf(idx.toByte())); true },
                        writeAnnotated = { f -> f.writeBytes(byteArrayOf((idx + 10).toByte())); true }
                    )
                }
            }
        }
        val retirer = async(Dispatchers.Default) {
            startGate.await()
            storage.markRetired()
        }

        startGate.complete(Unit)
        retirer.await()
        writers.forEach { results += it.await() }

        assertTrue(storage.isRetired())
        val dirFiles = File(storage.runDir, "s-conc").listFiles().orEmpty()
        assertTrue(dirFiles.none { it.name.endsWith(".tmp") })
        results.forEach { result ->
            if (result.isSuccess) {
                val paths = result.getOrNull()
                assertNotNull(paths)
                assertTrue(File(paths!!.originalPath).exists())
                assertTrue(File(paths.annotatedPath).exists())
            } else {
                assertTrue(result.exceptionOrNull() is DemoStorageRetiredException)
            }
        }
    }

    private fun allocateDummyBitmap(): android.graphics.Bitmap {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val field = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = field.get(null)
        val alloc = unsafeClass.getMethod("allocateInstance", Class::class.java)
        return alloc.invoke(unsafe, android.graphics.Bitmap::class.java) as android.graphics.Bitmap
    }
}
