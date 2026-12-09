package com.roadlens.app.domain.util

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.net.Uri
import android.provider.MediaStore
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.core.graphics.createBitmap
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.roadlens.app.data.local.RoadLensDatabase
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import com.roadlens.app.data.repository.RoadInspectionRepository
import com.roadlens.app.data.storage.LocalEvidenceStorage
import com.roadlens.app.domain.model.RoadDetection
import com.roadlens.app.ui.ComposeSemanticsTestHelper
import com.roadlens.app.ui.screens.ReportScreen
import com.roadlens.app.ui.theme.RoadLensTheme
import com.roadlens.app.ui.viewmodel.ReportViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.zip.ZipInputStream

@RunWith(AndroidJUnit4::class)
class SessionOriginalZipInstrumentedTest {

    @get:Rule
    val activityRule = ActivityScenarioRule(ComponentActivity::class.java)

    @Test
    fun testMediaStoreDownloadsWriter_writesReadableZipAndCleansUpOnFailureAndCancellation() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val storageRoot = File(context.cacheDir, "zip_inst_${System.nanoTime()}").apply { mkdirs() }
        val storage = LocalEvidenceStorage(rootDir = storageRoot, ioDispatcher = Dispatchers.Unconfined)
        var createdUri: Uri? = null

        try {
            val bmp = createBitmap(160, 120).apply { Canvas(this).drawColor(Color.DKGRAY) }
            val det = RoadDetection(3, "Pothole (D40)", 0.92f, 10f, 10f, 60f, 60f, 160, 120)
            val paths = storage.saveDetectionEvidence("inst-sess-1", bmp, listOf(det), 1700000000000L)!!
            bmp.recycle()

            val corruptFile = File(storageRoot, "corrupt.jpg").apply { writeText("corrupt-bytes") }
            val events = listOf(
                DetectionEventEntity(1L, "inst-sess-1", 1000L, 3, "Pothole", 0.92f, 10f, 10f, 60f, 60f, evidencePath = paths.annotatedPath, originalEvidencePath = paths.originalPath, reviewStatus = "PENDING"),
                DetectionEventEntity(2L, "inst-sess-1", 1000L, 0, "Crack", 0.85f, 70f, 20f, 120f, 80f, evidencePath = paths.annotatedPath, originalEvidencePath = paths.originalPath, reviewStatus = "DISMISSED"),
                DetectionEventEntity(3L, "inst-sess-1", 1100L, 1, "Crack", 0.80f, 10f, 10f, 40f, 40f, originalEvidencePath = corruptFile.absolutePath, reviewStatus = "CONFIRMED")
            )

            val prepared = SessionOriginalImagesZipExporter.prepare("inst-sess-1", events)
            assertEquals(1, prepared.validFiles.size)
            assertEquals(1, prepared.skippedCount)

            val writer = MediaStoreDownloadsWriter(context)
            val zipName = "RoadLens_Session_inst_test_${System.nanoTime()}_original_images.zip"
            createdUri = writer.writeZip(zipName) { out ->
                val count = SessionOriginalImagesZipExporter.writePreparedZip(prepared, out)
                assertEquals(1, count)
            }

            context.contentResolver.query(
                createdUri,
                arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.IS_PENDING),
                null,
                null,
                null
            )?.use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(0, cursor.getInt(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.IS_PENDING)))
            }

            val zipBytes = context.contentResolver.openInputStream(createdUri)!!.use { it.readBytes() }
            val entries = linkedMapOf<String, ByteArray>()
            ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    entries[entry.name] = zis.readBytes()
                    zis.closeEntry()
                }
            }
            val expectedEntryName = "original/${File(paths.originalPath).name}"
            assertEquals(setOf(expectedEntryName), entries.keys)
            assertArrayEquals(File(paths.originalPath).readBytes(), entries[expectedEntryName])

            // Failure cleanup deletes pending entry
            val failedName = "RoadLens_Session_fail_${System.nanoTime()}.zip"
            val failed = runCatching {
                writer.writeZip(failedName) { throw IOException("Simulated write failure") }
            }
            assertTrue(failed.isFailure)
            assertFalse(downloadsEntryExists(context, failedName))

            // Cancellation cleanup deletes pending entry
            val cancelledName = "RoadLens_Session_cancel_${System.nanoTime()}.zip"
            val cancelled = runCatching {
                writer.writeZip(cancelledName) { throw CancellationException("Cancelled") }
            }
            assertTrue(cancelled.exceptionOrNull() is CancellationException)
            assertFalse(downloadsEntryExists(context, cancelledName))
        } finally {
            createdUri?.let { runCatching { context.contentResolver.delete(it, null, null) } }
            storageRoot.deleteRecursively()
        }
    }

    @Test
    fun testReportScreen_imagesZipActionExportsSessionAndPreservesCsvExport() {
        lateinit var db: RoadLensDatabase
        lateinit var storageRoot: File
        var exportedZipName: String? = null
        val exportedZipStream = ByteArrayOutputStream()
        var exportedCsv: String? = null

        activityRule.scenario.onActivity { activity ->
            storageRoot = File(activity.cacheDir, "ui_zip_${System.nanoTime()}").apply { mkdirs() }
            val storage = LocalEvidenceStorage(rootDir = storageRoot, ioDispatcher = Dispatchers.Unconfined)
            val bmp = createBitmap(120, 90).apply { Canvas(this).drawColor(Color.GRAY) }
            val det = RoadDetection(3, "Pothole", 0.91f, 10f, 10f, 50f, 50f, 120, 90)
            val paths = runBlocking { storage.saveDetectionEvidence("ui-zip-1", bmp, listOf(det), 2000L) }
            bmp.recycle()

            db = Room.inMemoryDatabaseBuilder(activity, RoadLensDatabase::class.java)
                .allowMainThreadQueries()
                .build()
            runBlocking {
                db.scanSessionDao().insertSession(
                    ScanSessionEntity("ui-zip-1", "ZipTruck-1", "Route Z", 1000L, 5000L, "COMPLETED")
                )
                db.detectionEventDao().insertEvents(
                    listOf(
                        DetectionEventEntity(
                            eventId = 1L,
                            sessionId = "ui-zip-1",
                            capturedAt = 2000L,
                            classId = 3,
                            className = "Pothole",
                            confidence = 0.91f,
                            left = 10f,
                            top = 10f,
                            right = 50f,
                            bottom = 50f,
                            evidencePath = paths?.annotatedPath,
                            originalEvidencePath = paths?.originalPath,
                            reviewStatus = "DISMISSED"
                        )
                    )
                )
            }

            val vm = ReportViewModel(RoadInspectionRepository(db, evidenceStorage = storage))
            activity.setContent {
                RoadLensTheme {
                    ReportScreen(
                        viewModel = vm,
                        onShareCsv = { csv, _, _ -> exportedCsv = csv },
                        onDownloadSessionOriginalZip = { fileName, writeZip ->
                            exportedZipName = fileName
                            writeZip(exportedZipStream)
                        }
                    )
                }
            }
        }

        try {
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "ZipTruck-1"))
            activityRule.scenario.onActivity {
                assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Images ZIP"))
            }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "ZIP Saved"))
            assertNotNull(exportedZipName)
            assertEquals("RoadLens_Session_ui-zip-1_original_images.zip", exportedZipName)
            assertTrue(exportedZipStream.size() > 0)

            activityRule.scenario.onActivity {
                assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("OK"))
            }
            assertTrue(ComposeSemanticsTestHelper.waitUntilTextGone(activityRule, "ZIP Saved"))

            // Existing Export -> Export as CSV still works
            activityRule.scenario.onActivity {
                assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Export"))
            }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Export as CSV"))
            activityRule.scenario.onActivity {
                assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Export as CSV"))
            }
            assertTrue(ComposeSemanticsTestHelper.waitUntil { exportedCsv != null })
            assertTrue(exportedCsv!!.contains("ui-zip-1"))
        } finally {
            db.close()
            storageRoot.deleteRecursively()
        }
    }

    private fun downloadsEntryExists(context: Context, displayName: String): Boolean {
        context.contentResolver.query(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            arrayOf(MediaStore.MediaColumns._ID),
            "${MediaStore.MediaColumns.DISPLAY_NAME} = ?",
            arrayOf(displayName),
            null
        )?.use { cursor ->
            return cursor.count > 0
        }
        return false
    }
}
