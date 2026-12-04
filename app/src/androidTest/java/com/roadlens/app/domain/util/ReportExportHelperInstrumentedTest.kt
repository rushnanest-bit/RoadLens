package com.roadlens.app.domain.util

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import androidx.core.content.IntentCompat
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Instrumented test verifying CSV file persistence, FileProvider URI creation,
 * and share chooser Intent construction without requiring an external app.
 */
@RunWith(AndroidJUnit4::class)
class ReportExportHelperInstrumentedTest {

    @Test
    fun testShareCsvReport_writesExportFileAndBuildsChooserIntent() {
        val baseContext = ApplicationProvider.getApplicationContext<Context>()
        val exportDir = File(baseContext.cacheDir, "exports")
        exportDir.listFiles()?.forEach { it.delete() }

        var capturedIntent: Intent? = null
        val capturingContext = object : ContextWrapper(baseContext) {
            override fun startActivity(intent: Intent?) {
                capturedIntent = intent
            }
        }

        val session = ScanSessionEntity(
            sessionId = "export-sess-1",
            vehicleLabel = "Patrol-01",
            routeLabel = "Outer Ring Road",
            startedAt = 1700000000000L
        )
        val event = DetectionEventEntity(
            eventId = 7L,
            sessionId = "export-sess-1",
            capturedAt = 1700000001000L,
            classId = 3,
            className = "Pothole",
            confidence = 0.94f,
            left = 10f,
            top = 10f,
            right = 90f,
            bottom = 90f,
            latitude = 12.9716,
            longitude = 77.5946,
            reviewStatus = "CONFIRMED"
        )
        val csv = ReportExportHelper.generateCsv(listOf(session), listOf(event))

        ReportExportHelper.shareCsvReport(capturingContext, csv)

        val chooserIntent = capturedIntent
        assertNotNull(chooserIntent)
        assertEquals(Intent.ACTION_CHOOSER, chooserIntent?.action)
        assertEquals("Share Inspection Report via", chooserIntent?.getCharSequenceExtra(Intent.EXTRA_TITLE))

        val targetIntent = chooserIntent?.let {
            IntentCompat.getParcelableExtra(it, Intent.EXTRA_INTENT, Intent::class.java)
        }
        assertNotNull(targetIntent)
        assertEquals(Intent.ACTION_SEND, targetIntent?.action)
        assertEquals("text/csv", targetIntent?.type)
        assertEquals("RoadLens Road Inspection Report", targetIntent?.getStringExtra(Intent.EXTRA_SUBJECT))
        assertTrue((targetIntent?.flags ?: 0) and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)

        val streamUri = targetIntent?.let {
            IntentCompat.getParcelableExtra(it, Intent.EXTRA_STREAM, Uri::class.java)
        }
        assertNotNull(streamUri)
        assertEquals("${baseContext.packageName}.fileprovider", streamUri?.authority)
        assertTrue(streamUri?.path?.contains("exports/roadlens_inspection_report_") == true)

        val exportedFiles = exportDir.listFiles()?.filter { it.name.endsWith(".csv") }.orEmpty()
        assertEquals(1, exportedFiles.size)
        assertEquals(csv, exportedFiles.first().readText())

        exportedFiles.forEach { it.delete() }
    }

    @Test
    fun testShareCsvReport_withSessionPrefixAndSubject_usesSessionMetadata() {
        val baseContext = ApplicationProvider.getApplicationContext<Context>()
        val exportDir = File(baseContext.cacheDir, "exports")
        exportDir.listFiles()?.forEach { it.delete() }

        var capturedIntent: Intent? = null
        val capturingContext = object : ContextWrapper(baseContext) {
            override fun startActivity(intent: Intent?) {
                capturedIntent = intent
            }
        }

        val session = ScanSessionEntity(
            sessionId = "sess/42",
            vehicleLabel = "Truck-09",
            routeLabel = "Ring Road",
            startedAt = 1700000000000L
        )
        val csv = ReportExportHelper.generateSessionCsv(session, emptyList())
        ReportExportHelper.shareCsvReport(
            context = capturingContext,
            csvContent = csv,
            fileNamePrefix = ReportExportHelper.sessionFilePrefix(session),
            subject = ReportExportHelper.sessionShareSubject(session)
        )

        val targetIntent = capturedIntent?.let {
            IntentCompat.getParcelableExtra(it, Intent.EXTRA_INTENT, Intent::class.java)
        }
        assertEquals("RoadLens Session Report - Truck-09", targetIntent?.getStringExtra(Intent.EXTRA_SUBJECT))

        val exportedFiles = exportDir.listFiles()?.filter { it.name.endsWith(".csv") }.orEmpty()
        assertEquals(1, exportedFiles.size)
        assertTrue(exportedFiles.first().name.startsWith("roadlens_session_sess_42_"))

        exportedFiles.forEach { it.delete() }
    }
}
