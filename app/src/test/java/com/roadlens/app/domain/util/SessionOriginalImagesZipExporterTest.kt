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
        assertEquals("RoadLens_DEMO_Session_abc-123_original_images.zip", SessionOriginalImagesZipExporter.buildZipFileName("abc-123", isDemo = true))
        assertEquals("RoadLens_DEMO_Session_a_b_original_images.zip", SessionOriginalImagesZipExporter.buildZipFileName("a/b", isDemo = true))
        assertEquals(
            "Saved 2 original images to Downloads/RoadLens/out.zip. (1 missing or invalid image skipped.)",
            SessionOriginalImagesZipExporter.formatSuccessMessage(SessionZipExportResult("out.zip", 2, 1))
        )
    }

    @Test
    fun demoZip_writesRootDemoReadmeOnlyWhenValidImagesExist_andKeepsImageCountAndBytesUnchanged() {
        val dir = tempFolder.newFolder("sess-demo-zip")
        val rawBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 11, 22, 33, 44)
        val valid = fakeJpeg(dir, "orig_demo_1.jpg", rawBytes)
        val events = listOf(
            event(1L, "demo-zip-1", valid.absolutePath, reviewStatus = "CONFIRMED"),
            event(2L, "demo-zip-1", "/does/not/exist.jpg", reviewStatus = "PENDING")
        )

        val prepared = SessionOriginalImagesZipExporter.prepare("demo-zip-1", events, jpegHeaderValidator)
        assertEquals(1, prepared.validFiles.size)
        assertEquals(1, prepared.skippedCount)

        // LIVE archive contains only original/ entry and no DEMO_README.txt
        val liveOut = ByteArrayOutputStream()
        val liveCount = SessionOriginalImagesZipExporter.writePreparedZip(prepared, liveOut, isDemo = false, sessionId = "demo-zip-1")
        assertEquals(1, liveCount)
        assertEquals(setOf("original/orig_demo_1.jpg"), readZipEntries(liveOut.toByteArray()).keys)

        // DEMO archive includes root DEMO_README.txt without changing exportedCount or image bytes
        val demoOut = ByteArrayOutputStream()
        val demoCount = SessionOriginalImagesZipExporter.writePreparedZip(prepared, demoOut, isDemo = true, sessionId = "demo-zip-1")
        assertEquals(1, demoCount)

        val demoEntries = readZipEntries(demoOut.toByteArray())
        assertEquals(setOf("original/orig_demo_1.jpg", "DEMO_README.txt"), demoEntries.keys)
        assertArrayEquals(rawBytes, demoEntries["original/orig_demo_1.jpg"])
        val readmeText = String(demoEntries.getValue("DEMO_README.txt"), Charsets.UTF_8)
        assertTrue(readmeText.contains("DEMONSTRATION DATA"))
        assertTrue(readmeText.contains("not official"))
        assertTrue(readmeText.contains("demo-zip-1"))

        val msg = SessionOriginalImagesZipExporter.formatSuccessMessage(
            SessionZipExportResult(SessionOriginalImagesZipExporter.buildZipFileName("demo-zip-1", isDemo = true), demoCount, prepared.skippedCount)
        )
        assertEquals(
            "Saved 1 original image to Downloads/RoadLens/RoadLens_DEMO_Session_demo-zip-1_original_images.zip. (1 missing or invalid image skipped.)",
            msg
        )

        // If valid images vanish before write, Demo ZIP must fail and NOT emit a README-only archive
        assertTrue(valid.delete())
        val emptyOut = ByteArrayOutputStream()
        var threw = false
        try {
            SessionOriginalImagesZipExporter.writePreparedZip(prepared, emptyOut, isDemo = true, sessionId = "demo-zip-1")
        } catch (_: IllegalStateException) {
            threw = true
        }
        assertTrue(threw)
        assertEquals(0, emptyOut.size())
    }

    @Test
    fun writePreparedZip_preservesLegacyThreeArgPositionalCall() {
        val dir = tempFolder.newFolder("sess-pos-compat")
        val rawBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 5, 6, 7)
        val f1 = fakeJpeg(dir, "orig_pos.jpg", rawBytes)
        val prepared = SessionOriginalImagesZipExporter.prepare("s-pos", listOf(event(1L, "s-pos", f1.absolutePath)), jpegHeaderValidator)

        var checkInvocations = 0
        val positionalCallback: () -> Unit = { checkInvocations++ }
        val zipOut = ByteArrayOutputStream()
        val count = SessionOriginalImagesZipExporter.writePreparedZip(prepared, zipOut, positionalCallback)
        assertEquals(1, count)
        assertTrue(checkInvocations >= 3)
        val entries = readZipEntries(zipOut.toByteArray())
        assertEquals(setOf("original/orig_pos.jpg"), entries.keys)
        assertArrayEquals(rawBytes, entries["original/orig_pos.jpg"])

        val cancellingCallback: () -> Unit = { throw CancellationException("positional cancel") }
        var caughtCancel: Throwable? = null
        try {
            SessionOriginalImagesZipExporter.writePreparedZip(prepared, ByteArrayOutputStream(), cancellingCallback)
        } catch (t: Throwable) {
            caughtCancel = t
        }
        assertTrue(caughtCancel is CancellationException)
    }

    @Test
    fun demoZip_cancellationAtReadmeCheckpoint_propagatesLeavesNoPublishedZipAndPreservesLiveBehavior() {
        val dir = tempFolder.newFolder("sess-readme-cancel")
        val rawBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 12, 34, 56, 78)
        val imgFile = fakeJpeg(dir, "orig_readme_cancel.jpg", rawBytes)
        val prepared = SessionOriginalImagesZipExporter.prepare(
            "demo-readme-cancel",
            listOf(event(1L, "demo-readme-cancel", imgFile.absolutePath)),
            jpegHeaderValidator
        )

        val pendingDir = tempFolder.newFolder("pending_downloads")
        val publishedDir = tempFolder.newFolder("published_downloads")

        fun writeTransactionalZip(fileName: String, writeZip: (java.io.OutputStream) -> Unit) {
            val pending = File(pendingDir, "$fileName.pending")
            try {
                pending.outputStream().use { out ->
                    writeZip(out)
                    out.flush()
                }
                val published = File(publishedDir, fileName)
                check(pending.renameTo(published))
            } catch (t: Throwable) {
                pending.delete()
                throw t
            }
        }

        // For 1 small image (<8KB), checkCancelled runs 3 times during image streaming and 4th time right before DEMO_README.txt
        var checkCalls = 0
        var cancelException: Throwable? = null
        try {
            writeTransactionalZip(SessionOriginalImagesZipExporter.buildZipFileName("demo-readme-cancel", isDemo = true)) { out ->
                SessionOriginalImagesZipExporter.writePreparedZip(
                    prepared = prepared,
                    outputStream = out,
                    isDemo = true,
                    sessionId = "demo-readme-cancel"
                ) {
                    if (++checkCalls == 4) {
                        throw CancellationException("Cancelled at DEMO_README.txt checkpoint")
                    }
                }
            }
        } catch (t: Throwable) {
            cancelException = t
        }

        assertTrue(cancelException is CancellationException)
        assertEquals(4, checkCalls)
        assertTrue("Pending file must be cleaned up on README cancellation", pendingDir.listFiles().orEmpty().isEmpty())
        assertTrue("No partial archive may be published", publishedDir.listFiles().orEmpty().isEmpty())
        assertArrayEquals("Original image bytes must remain untouched", rawBytes, imgFile.readBytes())

        // Verify partial ZIP buffer did not write DEMO_README.txt or complete central directory when cancelled at check 4
        var partialChecks = 0
        val partialBuffer = ByteArrayOutputStream()
        runCatching {
            SessionOriginalImagesZipExporter.writePreparedZip(prepared, partialBuffer, isDemo = true, sessionId = "demo-readme-cancel") {
                if (++partialChecks == 4) throw CancellationException("Cancelled at DEMO_README.txt")
            }
        }
        assertFalse(partialBuffer.toString(Charsets.UTF_8.name()).contains("DEMO_README.txt"))

        // LIVE ZIP with identical check threshold completes normally (only 3 checks, no DEMO_README.txt)
        var liveChecks = 0
        val liveZipName = SessionOriginalImagesZipExporter.buildZipFileName("demo-readme-cancel", isDemo = false)
        writeTransactionalZip(liveZipName) { out ->
            val liveCount = SessionOriginalImagesZipExporter.writePreparedZip(
                prepared = prepared,
                outputStream = out,
                isDemo = false,
                sessionId = "demo-readme-cancel"
            ) {
                if (++liveChecks == 4) throw CancellationException("Should not hit 4th check in LIVE")
            }
            assertEquals(1, liveCount)
        }
        assertEquals(3, liveChecks)
        val publishedLive = File(publishedDir, liveZipName)
        assertTrue(publishedLive.exists())
        val liveEntries = readZipEntries(publishedLive.readBytes())
        assertEquals(setOf("original/orig_readme_cancel.jpg"), liveEntries.keys)
        assertArrayEquals(rawBytes, liveEntries["original/orig_readme_cancel.jpg"])

        // Uncancelled DEMO ZIP succeeds normally with exportedCount == 1 and DEMO_README.txt
        val demoZipOut = ByteArrayOutputStream()
        val demoCount = SessionOriginalImagesZipExporter.writePreparedZip(prepared, demoZipOut, isDemo = true, sessionId = "demo-readme-cancel")
        assertEquals(1, demoCount)
        val demoEntries = readZipEntries(demoZipOut.toByteArray())
        assertEquals(setOf("original/orig_readme_cancel.jpg", "DEMO_README.txt"), demoEntries.keys)
        assertArrayEquals(rawBytes, demoEntries["original/orig_readme_cancel.jpg"])
    }
}
