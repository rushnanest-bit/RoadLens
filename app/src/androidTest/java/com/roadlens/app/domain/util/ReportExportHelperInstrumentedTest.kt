package com.roadlens.app.domain.util

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.core.content.IntentCompat
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.roadlens.app.data.local.RoadLensDatabase
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ReviewActionEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import com.roadlens.app.data.repository.RoadInspectionRepository
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

/**
 * Instrumented test verifying UTF-8 BOM CSV & PDF file persistence, multi-page PdfDocument rendering,
 * stale cache cleanup, FileProvider ClipData/URI permissions, and Room transaction export snapshots.
 */
@RunWith(AndroidJUnit4::class)
class ReportExportHelperInstrumentedTest {

    @Test
    fun testShareCsvReport_writesUtf8BomExportFileCleansStaleCacheAndBuildsChooserIntent() {
        val baseContext = ApplicationProvider.getApplicationContext<Context>()
        val exportDir = File(baseContext.cacheDir, "exports").apply { mkdirs() }
        exportDir.listFiles()?.forEach { it.delete() }

        val staleFile = File(exportDir, "stale_old.csv").apply {
            writeText("old")
            setLastModified(System.currentTimeMillis() - (25L * 60L * 60L * 1000L))
        }
        val recentFile = File(exportDir, "recent_keep.csv").apply {
            writeText("recent")
        }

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
            startedAt = 1700000000000L,
            distanceM = 1500f,
            validGpsFixCount = 0,
            totalAnalyzedFrames = 90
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
            ReviewActionEntity(1L, 7L, "CONFIRMED", reviewerLabel = "Supervisor-1", actionAt = 1700000005000L)
        )
        val csv = ReportExportHelper.generateCsv(listOf(session), listOf(event), actions)

        ReportExportHelper.shareCsvReport(capturingContext, csv)

        assertFalse(staleFile.exists())
        assertTrue(recentFile.exists())

        val chooserIntent = capturedIntent
        assertNotNull(chooserIntent)
        assertEquals(Intent.ACTION_CHOOSER, chooserIntent?.action)
        assertEquals("Share Inspection Report via", chooserIntent?.getCharSequenceExtra(Intent.EXTRA_TITLE))
        assertTrue((chooserIntent?.flags ?: 0) and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)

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
        assertEquals(streamUri, targetIntent?.clipData?.getItemAt(0)?.uri)

        val exportedCsv = exportDir.listFiles()
            ?.firstOrNull { it.name.startsWith("roadlens_inspection_report_") && it.name.endsWith(".csv") }
        assertNotNull(exportedCsv)
        assertArrayEquals(ExportFileHelper.toUtf8BomBytes(csv), exportedCsv!!.readBytes())
        assertTrue(csv.contains(",CONFIRMED,HIGH,"))
        assertTrue(csv.contains("Supervisor-1"))

        exportDir.listFiles()?.forEach { it.delete() }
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
            status = "COMPLETED",
            distanceM = 4500f,
            validGpsFixCount = 40,
            totalAnalyzedFrames = 900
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
                gpsAccuracyM = 3.2f,
                reviewStatus = "CONFIRMED",
                severity = "HIGH",
                reviewedAt = 1700000100000L,
                notes = "Verified distress #$idx",
                evidencePath = "/cache/ev_$idx.jpg"
            )
        }
        val actions = listOf(
            ReviewActionEntity(1L, 1L, "CONFIRMED", reviewerLabel = "QA-Lead", actionAt = 1700000100000L)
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
        assertEquals("Share Inspection PDF via", chooserIntent?.getCharSequenceExtra(Intent.EXTRA_TITLE))
        val targetIntent = chooserIntent?.let {
            IntentCompat.getParcelableExtra(it, Intent.EXTRA_INTENT, Intent::class.java)
        }
        assertEquals("application/pdf", targetIntent?.type)
        assertEquals("RoadLens Session Report - Patrol-PDF (PDF)", targetIntent?.getStringExtra(Intent.EXTRA_SUBJECT))
        assertTrue((targetIntent?.flags ?: 0) and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        assertNotNull(targetIntent?.clipData)

        val exportedPdfs = exportDir.listFiles()?.filter { it.name.endsWith(".pdf") }.orEmpty()
        assertEquals(1, exportedPdfs.size)
        ParcelFileDescriptor.open(exportedPdfs.first(), ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
            PdfRenderer(pfd).use { renderer ->
                assertTrue("Expected multi-page PDF for 25 defects", renderer.pageCount >= 2)
            }
        }

        exportedPdfs.forEach { it.delete() }
    }

    @Test
    fun testWritePdfReport_handlesEmptyFleetSessionsAndEmptyDefectScopesCleanly() {
        val baseContext = ApplicationProvider.getApplicationContext<Context>()
        val s1 = ScanSessionEntity(
            sessionId = "fleet-1", vehicleLabel = "Truck-A", routeLabel = "North Corridor",
            startedAt = 1700000000000L, endedAt = 1700003600000L, status = "COMPLETED",
            operatorLabel = "Inspector-1", startLocation = "Yard", stopLocation = "Mile 12",
            distanceM = 3000f, validGpsFixCount = 0, totalAnalyzedFrames = 150
        )
        val s2 = ScanSessionEntity(
            sessionId = "fleet-2", vehicleLabel = "Van-B", routeLabel = "South Loop",
            startedAt = 1700010000000L, status = "ACTIVE"
        )
        val defect = DetectionEventEntity(
            eventId = 10L, sessionId = "fleet-1", capturedAt = 1700000500000L,
            classId = 0, className = "Longitudinal Crack", finalClassId = 3, reviewerClass = "Pothole",
            confidence = 0.92f, left = 10f, top = 10f, right = 60f, bottom = 60f,
            gpsAccuracyM = 6.4f, reviewStatus = "CONFIRMED", severity = "CRITICAL", reviewedAt = 1700000900000L,
            notes = "Long detailed supervisor inspection note verifying graceful line wrapping inside the defect table and audit trail."
        )
        val actions = (1..8).map { i ->
            ReviewActionEntity(
                actionId = i.toLong(), eventId = 10L,
                action = if (i % 2 == 0) "NOTE_UPDATED" else "SEVERITY_UPDATED",
                newSeverity = if (i % 2 == 0) null else "CRITICAL",
                note = if (i % 2 == 0) "Audit verification step #$i recorded during supervisor review." else null,
                reviewerLabel = "Supervisor-$i", actionAt = 1700000900000L + i * 1000L
            )
        }

        val fleetPdf = ReportPdfFormatter.buildDocument(listOf(s1, s2), listOf(defect), actions, targetSession = null)
        val fleetOut = ByteArrayOutputStream()
        ReportPdfExporter.writePdfReport(fleetPdf, fleetOut)
        assertEquals("%PDF-", String(fleetOut.toByteArray(), 0, 5))

        val emptyFleetPdf = ReportPdfFormatter.buildDocument(emptyList(), emptyList(), emptyList(), targetSession = null)
        val emptyFile = ReportPdfExporter.exportPdfFile(baseContext, emptyFleetPdf, "empty_fleet_test")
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

    @Test
    fun testRoomTransactionExportSnapshots_returnConsistentFleetAndSessionSnapshots() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, RoadLensDatabase::class.java).build()
        try {
            val repo = RoadInspectionRepository(db)
            val s1 = ScanSessionEntity("tx-1", "Rig-1", "Route X", 1000L, 4000L, "COMPLETED", distanceM = 800f, validGpsFixCount = 0, totalAnalyzedFrames = 50)
            val s2 = ScanSessionEntity("tx-2", "Rig-2", "Route Y", 2000L, status = "ACTIVE")
            db.scanSessionDao().insertSession(s1)
            db.scanSessionDao().insertSession(s2)
            db.detectionEventDao().insertEvents(
                listOf(
                    DetectionEventEntity(11L, "tx-1", 1500L, 3, "Pothole", 0.9f, 1f, 2f, 3f, 4f, reviewStatus = "CONFIRMED"),
                    DetectionEventEntity(12L, "tx-2", 2500L, 0, "Crack", 0.8f, 1f, 2f, 3f, 4f)
                )
            )
            db.reviewActionDao().insertAction(ReviewActionEntity(1L, 11L, "CONFIRMED", reviewerLabel = "Auditor", actionAt = 1600L))

            val fleet = repo.getFleetExportSnapshot()
            assertEquals(2, fleet.sessions.size)
            assertEquals(2, fleet.events.size)
            assertEquals(1, fleet.reviewActions.size)

            val single = repo.getSessionExportSnapshot("tx-1")
            assertNotNull(single)
            assertEquals(listOf("tx-1"), single!!.sessions.map { it.sessionId })
            assertEquals(listOf(11L), single.events.map { it.eventId })
            assertEquals(1, single.reviewActions.size)

            assertNull(repo.getSessionExportSnapshot("does-not-exist"))
        } finally {
            db.close()
        }
    }

    @Test
    fun testShareGeoJsonReport_writesUtf8WithoutBomCleansStaleCacheAndBuildsChooserIntent() {
        val baseContext = ApplicationProvider.getApplicationContext<Context>()
        val exportDir = File(baseContext.cacheDir, "exports").apply { mkdirs() }
        exportDir.listFiles()?.forEach { it.delete() }

        val staleFile = File(exportDir, "stale_old.geojson").apply {
            writeText("{}")
            setLastModified(System.currentTimeMillis() - (25L * 60L * 60L * 1000L))
        }
        var capturedIntent: Intent? = null
        val capturingContext = object : ContextWrapper(baseContext) {
            override fun startActivity(intent: Intent?) {
                capturedIntent = intent
            }
        }

        val session = ScanSessionEntity(
            sessionId = "geo-sess-1",
            vehicleLabel = "Patrol-Geo",
            routeLabel = "Outer Ring",
            startedAt = 1700000000000L
        )
        val located = DetectionEventEntity(
            eventId = 1L, sessionId = "geo-sess-1", capturedAt = 1700000001000L,
            classId = 3, className = "Pothole", confidence = 0.91f,
            left = 0f, top = 0f, right = 10f, bottom = 10f,
            latitude = 12.9716, longitude = 77.5946, gpsAccuracyM = 4.2f,
            locationSource = "GPS", reviewStatus = "CONFIRMED", severity = "HIGH", reviewedAt = 1700000005000L
        )
        val unlocated = DetectionEventEntity(
            eventId = 2L, sessionId = "geo-sess-1", capturedAt = 1700000002000L,
            classId = 0, className = "Crack", confidence = 0.77f,
            left = 0f, top = 0f, right = 10f, bottom = 10f,
            latitude = null, longitude = null, locationSource = "UNLOCATED"
        )
        val actions = listOf(
            ReviewActionEntity(1L, 1L, "CONFIRMED", reviewerLabel = "Geo-Lead", actionAt = 1700000005000L)
        )
        val geoJson = ReportGeoJsonExporter.generateSessionGeoJson(session, listOf(located, unlocated), actions)

        ReportGeoJsonExporter.shareGeoJsonReport(
            context = capturingContext,
            geoJsonContent = geoJson,
            fileNamePrefix = ReportExportHelper.sessionFilePrefix(session),
            subject = "${ReportExportHelper.sessionShareSubject(session)} (GeoJSON)"
        )

        assertFalse(staleFile.exists())
        val chooserIntent = capturedIntent!!
        assertEquals(Intent.ACTION_CHOOSER, chooserIntent.action)
        assertEquals("Share Inspection GeoJSON via", chooserIntent.getCharSequenceExtra(Intent.EXTRA_TITLE))
        val targetIntent = IntentCompat.getParcelableExtra(chooserIntent, Intent.EXTRA_INTENT, Intent::class.java)!!
        assertEquals("application/geo+json", targetIntent.type)
        assertEquals("RoadLens Session Report - Patrol-Geo (GeoJSON)", targetIntent.getStringExtra(Intent.EXTRA_SUBJECT))
        assertTrue(targetIntent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        val streamUri = IntentCompat.getParcelableExtra(targetIntent, Intent.EXTRA_STREAM, Uri::class.java)!!
        assertEquals(streamUri, targetIntent.clipData?.getItemAt(0)?.uri)

        val exportedFile = exportDir.listFiles()
            ?.firstOrNull { it.name.startsWith("roadlens_session_geo-sess-1_") && it.name.endsWith(".geojson") }
        assertNotNull(exportedFile)
        val rawBytes = exportedFile!!.readBytes()
        assertFalse(rawBytes.size >= 3 && rawBytes[0] == 0xEF.toByte() && rawBytes[1] == 0xBB.toByte() && rawBytes[2] == 0xBF.toByte())
        assertArrayEquals(geoJson.toByteArray(Charsets.UTF_8), rawBytes)

        val parsed = JSONObject(String(rawBytes, Charsets.UTF_8))
        assertEquals("FeatureCollection", parsed.getString("type"))
        val features = parsed.getJSONArray("features")
        assertEquals(2, features.length())
        val f0 = features.getJSONObject(0)
        val coords0 = f0.getJSONObject("geometry").getJSONArray("coordinates")
        assertEquals(77.5946, coords0.getDouble(0), 1e-6)
        assertEquals(12.9716, coords0.getDouble(1), 1e-6)
        assertEquals("Geo-Lead", f0.getJSONObject("properties").getString("reviewer"))
        val f1 = features.getJSONObject(1)
        assertTrue(f1.isNull("geometry"))

        exportDir.listFiles()?.forEach { it.delete() }
    }

    @Test
    fun testWriteBinarySafely_deletesPartialFileOnMidWriteFailure() {
        val baseContext = ApplicationProvider.getApplicationContext<Context>()
        val target = File(baseContext.cacheDir, "partial_fail_${System.nanoTime()}.geojson")
        try {
            var threw = false
            try {
                ExportFileHelper.writeBinarySafely(target) { out ->
                    out.write("{\"type\":\"FeatureCollection\"".toByteArray())
                    throw IOException("Simulated disk error")
                }
            } catch (_: IOException) {
                threw = true
            }
            assertTrue(threw)
            assertFalse(target.exists())
        } finally {
            target.delete()
        }
    }

    @Test
    fun testShareExportFile_missingFileThrowsIOExceptionWithoutLaunchingChooser() {
        val baseContext = ApplicationProvider.getApplicationContext<Context>()
        var startActivityCalled = false
        val capturingContext = object : ContextWrapper(baseContext) {
            override fun startActivity(intent: Intent?) {
                startActivityCalled = true
            }
        }
        val missingFile = File(File(baseContext.cacheDir, "exports"), "does_not_exist_${System.nanoTime()}.csv")
        var caught: Throwable? = null
        try {
            ExportFileHelper.shareExportFile(
                context = capturingContext,
                file = missingFile,
                mimeType = "text/csv",
                subject = "Subject",
                chooserTitle = "Share Inspection Report via"
            )
        } catch (t: Throwable) {
            caught = t
        }
        assertTrue(caught is IOException)
        assertFalse(startActivityCalled)
    }

    @Test
    fun testDemoPdfRendering_rendersWatermarkBannerDisclosureAndConsistentPaginationAcrossPages() {
        val baseContext = ApplicationProvider.getApplicationContext<Context>()
        val exportDir = File(baseContext.cacheDir, "exports").apply { mkdirs() }
        exportDir.listFiles()?.forEach { it.delete() }

        var capturedIntent: Intent? = null
        val capturingContext = object : ContextWrapper(baseContext) {
            override fun startActivity(intent: Intent?) {
                capturedIntent = intent
            }
        }

        val session = ScanSessionEntity(
            sessionId = "demo-pdf-1",
            vehicleLabel = "Demo-Patrol",
            routeLabel = "Demo Corridor",
            startedAt = 1700000000000L,
            endedAt = 1700003600000L,
            status = "COMPLETED",
            distanceM = 4500f,
            validGpsFixCount = 40,
            totalAnalyzedFrames = 900
        )
        val events = (1..25).map { idx ->
            DetectionEventEntity(
                eventId = idx.toLong(),
                sessionId = "demo-pdf-1",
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
                gpsAccuracyM = 3.2f,
                locationSource = "DEMO_FIXTURE",
                reviewStatus = "CONFIRMED",
                severity = "HIGH",
                reviewedAt = 1700000100000L,
                notes = "Demo distress #$idx",
                evidencePath = "/cache/demo_ev_$idx.jpg"
            )
        }
        val actions = listOf(
            ReviewActionEntity(1L, 1L, "CONFIRMED", reviewerLabel = "Demo-Lead", actionAt = 1700000100000L)
        )

        val fixedTs = 1700020000000L
        val liveMultiDoc = ReportPdfFormatter.buildDocument(listOf(session), events, actions, targetSession = session, generatedAtMs = fixedTs, isDemo = false)
        val demoMultiDoc = ReportPdfFormatter.buildDocument(listOf(session), events, actions, targetSession = session, generatedAtMs = fixedTs, isDemo = true)

        // Verify Pass 1 measure helper matches actual rendered page count
        val measureHelper = ReportPdfCanvasHelper(document = null, data = demoMultiDoc, totalPages = 0)
        measureHelper.startNewPage(firstPage = true)
        ReportPdfSummaryRenderer(measureHelper).render(demoMultiDoc)
        ReportPdfDetailRenderer(measureHelper).render(demoMultiDoc)
        measureHelper.finishCurrentPage()
        val measuredPages = maxOf(1, measureHelper.pageNumber)
        assertTrue("Expected multi-page DEMO PDF for 25 defects", measuredPages >= 2)

        // Verify sharePdfReport writes valid DEMO PDF, uses DEMO prefix/subject, and builds valid FileProvider chooser
        ReportExportHelper.sharePdfReport(
            context = capturingContext,
            pdfData = demoMultiDoc,
            fileNamePrefix = DemoExportLabeling.sessionFilePrefix(session.sessionId, isDemo = true),
            subject = "${DemoExportLabeling.sessionShareSubject(session.vehicleLabel, isDemo = true)} (PDF)"
        )
        val chooserIntent = capturedIntent!!
        assertEquals(Intent.ACTION_CHOOSER, chooserIntent.action)
        val targetIntent = IntentCompat.getParcelableExtra(chooserIntent, Intent.EXTRA_INTENT, Intent::class.java)!!
        assertEquals("application/pdf", targetIntent.type)
        assertEquals("[DEMO] RoadLens Session Report - Demo-Patrol (PDF)", targetIntent.getStringExtra(Intent.EXTRA_SUBJECT))
        assertTrue(targetIntent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        assertNotNull(targetIntent.clipData)

        val demoPdfFile = exportDir.listFiles()
            ?.firstOrNull { it.name.startsWith("roadlens_demo_session_demo-pdf-1_") && it.name.endsWith(".pdf") }!!
        assertEquals("%PDF-", String(demoPdfFile.readBytes().copyOfRange(0, 5)))

        val livePdfFile = ReportPdfExporter.exportPdfFile(baseContext, liveMultiDoc, "live_compare_test")
        try {
            val demoPage1Bitmap = renderPageBitmap(demoPdfFile, 0)
            val livePage1Bitmap = renderPageBitmap(livePdfFile, 0)
            val demoPage2Bitmap = renderPageBitmap(demoPdfFile, 1)

            ParcelFileDescriptor.open(demoPdfFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                PdfRenderer(pfd).use { renderer ->
                    assertEquals(measuredPages, renderer.pageCount)
                }
            }

            // Banner & footer regions differ visually between LIVE and DEMO, while main content remains visible
            assertTrue(countDiffPixels(livePage1Bitmap, demoPage1Bitmap, 38, 12, 557, 90) > 50)
            assertTrue(countDiffPixels(livePage1Bitmap, demoPage1Bitmap, 38, 810, 557, 836) > 50)
            assertTrue(countNonWhitePixels(demoPage1Bitmap, 40, 220, 550, 760) > 1000)
            assertTrue(countNonWhitePixels(demoPage2Bitmap, 40, 70, 550, 760) > 1000)

            demoPage1Bitmap.recycle()
            livePage1Bitmap.recycle()
            demoPage2Bitmap.recycle()
        } finally {
            demoPdfFile.delete()
            livePdfFile.delete()
        }

        // Empty fleet comparison isolates center watermark region (y=400..520 is empty white in LIVE, amber watermark in DEMO)
        val emptyLiveDoc = ReportPdfFormatter.buildDocument(emptyList(), emptyList(), emptyList(), generatedAtMs = fixedTs, isDemo = false)
        val emptyDemoDoc = ReportPdfFormatter.buildDocument(emptyList(), emptyList(), emptyList(), generatedAtMs = fixedTs, isDemo = true)
        val emptyLiveFile = ReportPdfExporter.exportPdfFile(baseContext, emptyLiveDoc, "empty_live_cmp")
        val emptyDemoFile = ReportPdfExporter.exportPdfFile(baseContext, emptyDemoDoc, "empty_demo_cmp")
        try {
            val emptyLiveBmp = renderPageBitmap(emptyLiveFile, 0)
            val emptyDemoBmp = renderPageBitmap(emptyDemoFile, 0)
            // Below Detection Summary (y=425..495), LIVE page has zero amber pixels; DEMO page renders translucent amber watermark
            assertEquals(0, countAmberTintPixels(emptyLiveBmp, 150, 425, 445, 495))
            val watermarkPixels = countAmberTintPixels(emptyDemoBmp, 150, 425, 445, 495)
            assertTrue("Expected translucent amber watermark pixels in DEMO PDF center, found $watermarkPixels", watermarkPixels > 100)
            emptyLiveBmp.recycle()
            emptyDemoBmp.recycle()
        } finally {
            emptyLiveFile.delete()
            emptyDemoFile.delete()
        }
    }

    private fun renderPageBitmap(pdfFile: File, pageIndex: Int): Bitmap =
        ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
            PdfRenderer(pfd).use { renderer ->
                renderer.openPage(pageIndex).use { page ->
                    Bitmap.createBitmap(page.width, page.height, Bitmap.Config.ARGB_8888).apply {
                        eraseColor(Color.WHITE)
                        page.render(this, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    }
                }
            }
        }

    private fun countDiffPixels(a: Bitmap, b: Bitmap, left: Int, top: Int, right: Int, bottom: Int): Int {
        var diffs = 0
        for (y in top until bottom) {
            for (x in left until right) {
                if (a.getPixel(x, y) != b.getPixel(x, y)) diffs++
            }
        }
        return diffs
    }

    private fun countNonWhitePixels(bmp: Bitmap, left: Int, top: Int, right: Int, bottom: Int): Int {
        var count = 0
        for (y in top until bottom) {
            for (x in left until right) {
                if (bmp.getPixel(x, y) != Color.WHITE) count++
            }
        }
        return count
    }

    private fun countAmberTintPixels(bmp: Bitmap, left: Int, top: Int, right: Int, bottom: Int): Int {
        var count = 0
        for (y in top until bottom) {
            for (x in left until right) {
                val px = bmp.getPixel(x, y)
                if (px != Color.WHITE && Color.red(px) > Color.blue(px) + 5) count++
            }
        }
        return count
    }
}
