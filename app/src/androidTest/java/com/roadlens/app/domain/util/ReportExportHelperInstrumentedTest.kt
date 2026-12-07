package com.roadlens.app.domain.util

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.core.content.IntentCompat
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ReviewActionEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Instrumented test verifying CSV & PDF file persistence, multi-page PdfDocument rendering,
 * FileProvider URI creation, and share chooser Intent construction.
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
            reviewStatus = "CONFIRMED",
            severity = "HIGH",
            reviewedAt = 1700000005000L
        )
        val actions = listOf(
            ReviewActionEntity(
                actionId = 1L,
                eventId = 7L,
                action = "CONFIRMED",
                reviewerLabel = "Supervisor-1",
                actionAt = 1700000005000L
            )
        )
        val csv = ReportExportHelper.generateCsv(listOf(session), listOf(event), actions)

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
        assertTrue(csv.contains(",CONFIRMED,HIGH,"))
        assertTrue(csv.contains("Supervisor-1"))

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

    @Test
    fun testSharePdfReport_writesMultiPageValidPdfAndBuildsChooserIntent() {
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
            sessionId = "pdf-sess-1",
            vehicleLabel = "Patrol-PDF",
            routeLabel = "Expressway",
            startedAt = 1700000000000L,
            endedAt = 1700003600000L,
            status = "COMPLETED"
        )
        val events = (1..25).map { idx ->
            DetectionEventEntity(
                eventId = idx.toLong(),
                sessionId = "pdf-sess-1",
                capturedAt = 1700000000000L + idx * 1000L,
                classId = if (idx % 2 == 0) 3 else 0,
                className = if (idx % 2 == 0) "Pothole (D40)" else "Longitudinal Crack (D00)",
                confidence = 0.85f,
                left = 10f,
                top = 10f,
                right = 50f,
                bottom = 50f,
                latitude = 12.9716,
                longitude = 77.5946,
                reviewStatus = "CONFIRMED",
                severity = "HIGH",
                reviewedAt = 1700000100000L,
                notes = "Verified distress #$idx"
            )
        }
        val actions = listOf(
            ReviewActionEntity(
                actionId = 1L,
                eventId = 1L,
                action = "CONFIRMED",
                reviewerLabel = "QA-Lead",
                actionAt = 1700000100000L
            )
        )
        val pdfData = ReportPdfFormatter.buildDocument(listOf(session), events, actions, targetSession = session)

        val stream = ByteArrayOutputStream()
        ReportPdfExporter.writePdfReport(pdfData, stream)
        val bytes = stream.toByteArray()
        assertTrue(bytes.size > 500)
        assertEquals("%PDF-", String(bytes, 0, 5))

        ReportExportHelper.sharePdfReport(
            context = capturingContext,
            pdfData = pdfData,
            fileNamePrefix = ReportExportHelper.sessionFilePrefix(session),
            subject = "${ReportExportHelper.sessionShareSubject(session)} (PDF)"
        )

        val chooserIntent = capturedIntent
        assertNotNull(chooserIntent)
        assertEquals(Intent.ACTION_CHOOSER, chooserIntent?.action)
        val targetIntent = chooserIntent?.let {
            IntentCompat.getParcelableExtra(it, Intent.EXTRA_INTENT, Intent::class.java)
        }
        assertEquals("application/pdf", targetIntent?.type)
        assertEquals("RoadLens Session Report - Patrol-PDF (PDF)", targetIntent?.getStringExtra(Intent.EXTRA_SUBJECT))
        assertTrue((targetIntent?.flags ?: 0) and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)

        val exportedPdfs = exportDir.listFiles()?.filter { it.name.endsWith(".pdf") }.orEmpty()
        assertEquals(1, exportedPdfs.size)
        val pdfFile = exportedPdfs.first()
        ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
            PdfRenderer(pfd).use { renderer ->
                assertTrue("Expected multi-page PDF for 25 defects", renderer.pageCount >= 2)
            }
        }

        exportedPdfs.forEach { it.delete() }
    }

    @Test
    fun testWritePdfReport_handlesFleetMultiSessionAndEmptyDefectScopesCleanly() {
        val baseContext = ApplicationProvider.getApplicationContext<Context>()
        val s1 = ScanSessionEntity(
            sessionId = "fleet-1",
            vehicleLabel = "Truck-A",
            routeLabel = "North Corridor",
            startedAt = 1700000000000L,
            endedAt = 1700003600000L,
            status = "COMPLETED",
            operatorLabel = "Inspector-1",
            startLocation = "Yard",
            stopLocation = "Mile 12"
        )
        val s2 = ScanSessionEntity(
            sessionId = "fleet-2",
            vehicleLabel = "Van-B",
            routeLabel = "South Loop",
            startedAt = 1700010000000L,
            status = "ACTIVE"
        )
        val defect = DetectionEventEntity(
            eventId = 10L,
            sessionId = "fleet-1",
            capturedAt = 1700000500000L,
            classId = 0,
            className = "Longitudinal Crack",
            finalClassId = 3,
            reviewerClass = "Pothole",
            confidence = 0.92f,
            left = 10f,
            top = 10f,
            right = 60f,
            bottom = 60f,
            reviewStatus = "CONFIRMED",
            severity = "CRITICAL",
            reviewedAt = 1700000900000L,
            notes = "Long detailed supervisor inspection note verifying graceful line wrapping inside the defect table and audit trail."
        )
        val actions = (1..8).map { i ->
            ReviewActionEntity(
                actionId = i.toLong(),
                eventId = 10L,
                action = if (i % 2 == 0) "NOTE_UPDATED" else "SEVERITY_UPDATED",
                newSeverity = if (i % 2 == 0) null else "CRITICAL",
                note = if (i % 2 == 0) "Audit verification step #$i recorded during supervisor review." else null,
                reviewerLabel = "Supervisor-$i",
                actionAt = 1700000900000L + i * 1000L
            )
        }

        val fleetPdf = ReportPdfFormatter.buildDocument(listOf(s1, s2), listOf(defect), actions, targetSession = null)
        val fleetOut = ByteArrayOutputStream()
        ReportPdfExporter.writePdfReport(fleetPdf, fleetOut)
        val fleetBytes = fleetOut.toByteArray()
        assertEquals("%PDF-", String(fleetBytes, 0, 5))

        val emptySessionPdf = ReportPdfFormatter.buildDocument(listOf(s2), emptyList(), emptyList(), targetSession = s2)
        val emptyFile = ReportPdfExporter.exportPdfFile(baseContext, emptySessionPdf, "empty_session_test")
        try {
            ParcelFileDescriptor.open(emptyFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                PdfRenderer(pfd).use { renderer ->
                    assertEquals(1, renderer.pageCount)
                }
            }
        } finally {
            emptyFile.delete()
        }
    }
}
