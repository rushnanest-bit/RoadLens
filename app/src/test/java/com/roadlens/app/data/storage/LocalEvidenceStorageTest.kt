package com.roadlens.app.data.storage

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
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

/**
 * Unit tests for LocalEvidenceStorage covering atomic paired writes, partial failure cleanup,
 * collision-resistant filenames, session deletion, and cancellation safety.
 * Strictly under 200 lines per project engineering rules.
 */
class LocalEvidenceStorageTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun saveEvidenceFiles_createsBothOriginalAndAnnotatedFilesWithUniqueNames() = runBlocking {
        val root = tempFolder.newFolder("evidence")
        val storage = LocalEvidenceStorage(rootDir = root, ioDispatcher = Dispatchers.Unconfined)

        val first = storage.saveEvidenceFiles(
            sessionId = "sess-1",
            timestampMs = 1000L,
            writeOriginal = { file -> file.writeBytes(byteArrayOf(1, 2)); true },
            writeAnnotated = { file -> file.writeBytes(byteArrayOf(3, 4)); true }
        )
        val second = storage.saveEvidenceFiles(
            sessionId = "sess-1",
            timestampMs = 1000L,
            writeOriginal = { file -> file.writeBytes(byteArrayOf(5, 6)); true },
            writeAnnotated = { file -> file.writeBytes(byteArrayOf(7, 8)); true }
        )

        assertNotNull(first)
        assertNotNull(second)
        assertTrue(File(first!!.originalPath).exists())
        assertTrue(File(first.annotatedPath).exists())
        assertNotEquals(first.originalPath, second!!.originalPath)
        assertNotEquals(first.annotatedPath, second.annotatedPath)
    }

    @Test
    fun saveEvidenceFiles_whenAnnotatedWriteFails_cleansUpPartialOriginalFile() = runBlocking {
        val root = tempFolder.newFolder("evidence")
        val storage = LocalEvidenceStorage(rootDir = root, ioDispatcher = Dispatchers.Unconfined)

        val result = storage.saveEvidenceFiles(
            sessionId = "sess-fail",
            timestampMs = 2000L,
            writeOriginal = { file -> file.writeBytes(byteArrayOf(1, 2, 3)); true },
            writeAnnotated = { file -> file.writeBytes(byteArrayOf(9)); false }
        )

        assertNull(result)
        assertTrue(File(root, "sess-fail").listFiles().orEmpty().isEmpty())
    }

    @Test
    fun saveEvidenceFiles_whenAnnotationThrows_cleansUpOriginalFile() = runBlocking {
        val root = tempFolder.newFolder("evidence")
        val storage = LocalEvidenceStorage(rootDir = root, ioDispatcher = Dispatchers.Unconfined)

        val result = storage.saveEvidenceFiles(
            sessionId = "sess-err",
            timestampMs = 3000L,
            writeOriginal = { file -> file.writeBytes(byteArrayOf(1, 2, 3)); true },
            writeAnnotated = { throw IllegalStateException("Canvas failure") }
        )

        assertNull(result)
        assertTrue(File(root, "sess-err").listFiles().orEmpty().isEmpty())
    }

    @Test(expected = CancellationException::class)
    fun saveEvidenceFiles_whenCancelled_cleansUpPartialFilesAndRethrows() {
        runBlocking {
            val root = tempFolder.newFolder("evidence")
            val storage = LocalEvidenceStorage(rootDir = root, ioDispatcher = Dispatchers.Unconfined)
            try {
                storage.saveEvidenceFiles(
                    sessionId = "sess-cancel",
                    timestampMs = 4000L,
                    writeOriginal = { file -> file.writeBytes(byteArrayOf(1, 2, 3)); true },
                    writeAnnotated = { throw CancellationException("Cancelled") }
                )
            } finally {
                assertTrue(File(root, "sess-cancel").listFiles().orEmpty().isEmpty())
            }
        }
    }

    @Test
    fun deleteEvidence_andDeleteSessionEvidence_removesFilesAndDirectory() = runBlocking {
        val root = tempFolder.newFolder("evidence")
        val storage = LocalEvidenceStorage(rootDir = root, ioDispatcher = Dispatchers.Unconfined)

        val p1 = storage.saveEvidenceFiles(
            sessionId = "sess-del",
            timestampMs = 100L,
            writeOriginal = { file -> file.writeBytes(byteArrayOf(1)); true },
            writeAnnotated = { file -> file.writeBytes(byteArrayOf(2)); true }
        )!!
        val p2 = storage.saveEvidenceFiles(
            sessionId = "sess-del",
            timestampMs = 200L,
            writeOriginal = { file -> file.writeBytes(byteArrayOf(3)); true },
            writeAnnotated = { file -> file.writeBytes(byteArrayOf(4)); true }
        )!!

        storage.deleteEvidence(p1)
        assertFalse(File(p1.originalPath).exists())
        assertFalse(File(p1.annotatedPath).exists())
        assertTrue(File(p2.originalPath).exists())

        storage.deleteSessionEvidence("sess-del", listOf(p2.originalPath, p2.annotatedPath))
        assertFalse(File(root, "sess-del").exists())
        assertEquals(0, root.listFiles().orEmpty().size)
    }
}
