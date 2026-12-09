package com.roadlens.app.domain.util

import com.roadlens.app.data.local.entity.DetectionEventEntity
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipInputStream

class SessionOriginalImagesZipExporterTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun fakeJpeg(dir: File, name: String, payload: ByteArray = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2, 3, 0xFF.toByte(), 0xD9.toByte())): File =
        File(dir, name).apply { writeBytes(payload) }

    private val jpegHeaderValidator: (File) -> Boolean = { file ->
        file.exists() && file.isFile && file.canRead() && file.length() >= 2L &&
            file.inputStream().use { s -> s.read() == 0xFF && s.read() == 0xD8 }
    }

    private fun event(
        id: Long,
        sessionId: String,
        originalPath: String?,
        evidencePath: String? = null,
        reviewStatus: String = "PENDING",
        capturedAt: Long = 1000L + id * 100L
    ) = DetectionEventEntity(
        eventId = id,
        sessionId = sessionId,
        capturedAt = capturedAt,
        classId = 3,
        className = "Pothole (D40)",
        confidence = 0.9f,
        left = 10f,
        top = 10f,
        right = 50f,
        bottom = 50f,
        evidencePath = evidencePath,
        reviewStatus = reviewStatus,
        originalEvidencePath = originalPath
    )

    private fun readZipEntries(bytes: ByteArray): Map<String, ByteArray> {
        val out = linkedMapOf<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                out[entry.name] = zis.readBytes()
                zis.closeEntry()
            }
        }
        return out
    }

    @Test
    fun prepareAndWriteZip_includesOnlyOriginalFolderForPendingConfirmedDismissedAndPreservesBytes() {
        val sessDir = tempFolder.newFolder("sess-1")
        val bytesPending = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 10, 20, 30)
        val bytesConfirmed = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 40, 50, 60)
        val bytesDismissed = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 70, 80, 90)
        val f1 = fakeJpeg(sessDir, "orig_1.jpg", bytesPending)
        val f2 = fakeJpeg(sessDir, "orig_2.jpg", bytesConfirmed)
        val f3 = fakeJpeg(sessDir, "orig_3.jpg", bytesDismissed)
        val annFile = fakeJpeg(sessDir, "ann_1.jpg", byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 99))

        val events = listOf(
            event(1L, "sess-1", f1.absolutePath, evidencePath = annFile.absolutePath, reviewStatus = "PENDING"),
            event(2L, "sess-1", f2.absolutePath, evidencePath = annFile.absolutePath, reviewStatus = "CONFIRMED"),
            event(3L, "sess-1", f3.absolutePath, evidencePath = annFile.absolutePath, reviewStatus = "DISMISSED")
        )

        val prepared = SessionOriginalImagesZipExporter.prepare("sess-1", events, jpegHeaderValidator)
        assertEquals(3, prepared.validFiles.size)
        assertEquals(0, prepared.skippedCount)

        val zipStream = ByteArrayOutputStream()
        val exported = SessionOriginalImagesZipExporter.writePreparedZip(prepared, zipStream)
        assertEquals(3, exported)

        val entries = readZipEntries(zipStream.toByteArray())
        assertEquals(setOf("original/orig_1.jpg", "original/orig_2.jpg", "original/orig_3.jpg"), entries.keys)
        assertTrue(entries.keys.all { it.startsWith("original/") })
        assertArrayEquals(bytesPending, entries["original/orig_1.jpg"])
        assertArrayEquals(bytesConfirmed, entries["original/orig_2.jpg"])
        assertArrayEquals(bytesDismissed, entries["original/orig_3.jpg"])
        assertArrayEquals(bytesPending, f1.readBytes())
    }

    @Test
    fun prepare_deduplicatesSameFrameByCanonicalPathAndEnforcesSessionIsolation() {
        val sessDir = tempFolder.newFolder("sess-iso")
        val otherDir = tempFolder.newFolder("sess-other")
        val shared = fakeJpeg(sessDir, "orig_shared.jpg")
        val aliasPath = File(sessDir, "./orig_shared.jpg").absolutePath
        val otherFile = fakeJpeg(otherDir, "orig_other.jpg")
        val otherAnnOnly = fakeJpeg(sessDir, "ann_only.jpg")

        val events = listOf(
            event(1L, "sess-1", shared.absolutePath, reviewStatus = "PENDING"),
            event(2L, "sess-1", aliasPath, reviewStatus = "CONFIRMED"),
            event(3L, "sess-2", otherFile.absolutePath, reviewStatus = "CONFIRMED"),
            event(4L, "sess-1", null, evidencePath = otherAnnOnly.absolutePath, reviewStatus = "CONFIRMED")
        )

        val prepared = SessionOriginalImagesZipExporter.prepare("sess-1", events, jpegHeaderValidator)
        assertEquals(1, prepared.validFiles.size)
        assertEquals(1, prepared.skippedCount)
        assertEquals("original/orig_shared.jpg", prepared.validFiles.first().entryName)
        assertFalse(prepared.validFiles.any { it.entryName.contains("other") || it.entryName.contains("ann") })
    }

    @Test
    fun prepare_skipsMissingEmptyDirectoryAndCorruptImagesWithoutFailing() {
        val dir = tempFolder.newFolder("sess-corrupt")
        val valid = fakeJpeg(dir, "orig_ok.jpg")
        val empty = File(dir, "orig_empty.jpg").apply { writeBytes(byteArrayOf()) }
        val corrupt = File(dir, "orig_bad.jpg").apply { writeText("not-a-jpeg") }
        val directory = File(dir, "subdir.jpg").apply { mkdirs() }
        val missing = File(dir, "orig_missing.jpg")

        val events = listOf(
            event(1L, "s1", valid.absolutePath),
            event(2L, "s1", empty.absolutePath),
            event(3L, "s1", corrupt.absolutePath),
            event(4L, "s1", directory.absolutePath),
            event(5L, "s1", missing.absolutePath),
            event(6L, "s1", "  ")
        )

        val prepared = SessionOriginalImagesZipExporter.prepare("s1", events, jpegHeaderValidator)
        assertEquals(1, prepared.validFiles.size)
        assertEquals(5, prepared.skippedCount)
        assertEquals("original/orig_ok.jpg", prepared.validFiles.first().entryName)
    }

    @Test
    fun prepare_disambiguatesDuplicateBasenamesFromDifferentDirectories() {
        val dirA = tempFolder.newFolder("dirA")
        val dirB = tempFolder.newFolder("dirB")
        val fileA = fakeJpeg(dirA, "orig_same.jpg", byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1))
        val fileB = fakeJpeg(dirB, "orig_same.jpg", byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 2))

        val events = listOf(
            event(1L, "s1", fileA.absolutePath),
            event(2L, "s1", fileB.absolutePath)
        )

        val prepared = SessionOriginalImagesZipExporter.prepare("s1", events, jpegHeaderValidator)
        val zipStream = ByteArrayOutputStream()
        SessionOriginalImagesZipExporter.writePreparedZip(prepared, zipStream)

        val entries = readZipEntries(zipStream.toByteArray())
        assertEquals(setOf("original/orig_same.jpg", "original/orig_same_2.jpg"), entries.keys)
        assertArrayEquals(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1), entries["original/orig_same.jpg"])
        assertArrayEquals(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 2), entries["original/orig_same_2.jpg"])
    }

    @Test(expected = CancellationException::class)
    fun writePreparedZip_checksCancellationAndThrows() {
        val dir = tempFolder.newFolder("sess-cancel")
        val f1 = fakeJpeg(dir, "orig_1.jpg")
        val prepared = SessionOriginalImagesZipExporter.prepare("s1", listOf(event(1L, "s1", f1.absolutePath)), jpegHeaderValidator)

        SessionOriginalImagesZipExporter.writePreparedZip(prepared, ByteArrayOutputStream()) {
            throw CancellationException("User cancelled")
        }
    }

    @Test(expected = IllegalStateException::class)
    fun writePreparedZip_whenFilesDisappearBeforeWrite_throwsInsteadOfWritingEmptyZip() {
        val dir = tempFolder.newFolder("sess-gone")
        val f1 = fakeJpeg(dir, "orig_1.jpg")
        val prepared = SessionOriginalImagesZipExporter.prepare("s1", listOf(event(1L, "s1", f1.absolutePath)), jpegHeaderValidator)
        assertTrue(f1.delete())

        SessionOriginalImagesZipExporter.writePreparedZip(prepared, ByteArrayOutputStream())
    }

    @Test
    fun zipFileNameAndMessages_formatExpectedStrings() {
        assertEquals("RoadLens_Session_abc-123_original_images.zip", SessionOriginalImagesZipExporter.buildZipFileName("abc-123"))
        assertEquals("RoadLens_Session_a_b_original_images.zip", SessionOriginalImagesZipExporter.buildZipFileName("a/b"))
        assertEquals(
            "Saved 2 original images to Downloads/RoadLens/out.zip. (1 missing or invalid image skipped.)",
            SessionOriginalImagesZipExporter.formatSuccessMessage(SessionZipExportResult("out.zip", 2, 1))
        )
    }
}
