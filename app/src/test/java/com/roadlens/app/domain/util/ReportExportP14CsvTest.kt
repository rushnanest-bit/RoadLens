package com.roadlens.app.domain.util

import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

/**
 * Unit tests for P1.4 CSV telemetry completeness, formula-injection neutralization,
 * finite coordinate formatting, and [ExportFileHelper] filename/BOM/cleanup/failure behavior.
 */
class ReportExportP14CsvTest {

    @Test
    fun generateCsv_includesZeroDetectionAndCompletedSessionTelemetryInSection1() {
        val completedEmpty = ScanSessionEntity(
            sessionId = "s-done-empty",
            vehicleLabel = "PATROL-09",
            routeLabel = "",
            startedAt = 1700000000000L,
            endedAt = 1700001800000L,
            status = "COMPLETED",
            sourceMode = "CAMERA",
            modelVersion = "yolo-v8",
            startLocation = "Gate 1",
            stopLocation = null,
            operatorLabel = "  ",
            distanceM = 1500f,
            validGpsFixCount = 0,
            totalAnalyzedFrames = 240
        )
        val activeSession = ScanSessionEntity(
            sessionId = "s-active",
            vehicleLabel = "VAN-03",
            routeLabel = "Loop West",
            startedAt = 1700002000000L,
            endedAt = null,
            status = "ACTIVE",
            distanceM = 5f,
            validGpsFixCount = 2,
            totalAnalyzedFrames = 12
        )
        val dismissedOnly = DetectionEventEntity(
            eventId = 55L,
            sessionId = "s-active",
            capturedAt = 1700002005000L,
            classId = 3,
            className = "Pothole",
            confidence = 0.8f,
            left = 1f,
            top = 2f,
            right = 3f,
            bottom = 4f,
            reviewStatus = "DISMISSED"
        )

        val csv = ReportExportHelper.generateCsv(listOf(completedEmpty, activeSession), listOf(dismissedOnly))
        val lines = csv.trim().split("\n")

        assertEquals(8, lines.size)
        val rowDone = lines[2]
        assertTrue(rowDone.contains("s-done-empty,COMPLETED,PATROL-09,Not provided,Not provided,Gate 1,Not provided,"))
        assertTrue(rowDone.contains(",30m 00s,1.50 km,240,0,0,0,0.0 / km,CAMERA,yolo-v8"))

        val rowActive = lines[3]
        assertTrue(rowActive.contains("s-active,ACTIVE,VAN-03,Not provided,Loop West,Origin,In progress,"))
        assertTrue(rowActive.contains(",In progress,In progress,5 m,12,2,0,1,N/A,"))

        // Dismissed event is still preserved in Section 2 without repeating session distance/frames
        assertTrue(lines[7].startsWith("55,s-active,"))
        assertTrue(lines[7].contains(",DISMISSED,"))
    }

    @Test
    fun generateCsv_neutralizesSpreadsheetFormulaInjectionWithoutCorruptingNegativeCoordinates() {
        val maliciousSession = ScanSessionEntity(
            sessionId = "s-sec",
            vehicleLabel = "=CMD|'/C calc'!A0",
            routeLabel = "  +Route",
            startedAt = 1700000000000L,
            operatorLabel = "@Admin",
            startLocation = " =TrimmedStart",
            stopLocation = "-MinusStop",
            status = "COMPLETED",
            endedAt = 1700000100000L
        )
        val eventWithNegativeCoords = DetectionEventEntity(
            eventId = 88L,
            sessionId = "s-sec",
            capturedAt = 1700000050000L,
            classId = 3,
            className = "Pothole",
            confidence = 0.9f,
            left = 1f,
            top = 2f,
            right = 3f,
            bottom = 4f,
            latitude = -33.8688,
            longitude = -151.2093,
            notes = "\t=HYPERLINK(\"http://bad\")"
        )
        val nonFiniteEvent = eventWithNegativeCoords.copy(
            eventId = 89L,
            latitude = Double.NaN,
            longitude = Double.POSITIVE_INFINITY,
            gpsAccuracyM = Float.NaN,
            notes = "\rCarriage"
        )

        val csv = ReportExportHelper.generateCsv(
            listOf(maliciousSession),
            listOf(eventWithNegativeCoords, nonFiniteEvent)
        )

        assertTrue(csv.contains("'=CMD|'/C calc'!A0"))
        assertTrue(csv.contains("'  +Route"))
        assertTrue(csv.contains("'@Admin"))
        assertTrue(csv.contains("'=TrimmedStart"))
        assertTrue(csv.contains("'-MinusStop"))
        assertTrue(csv.contains("\"'\t=HYPERLINK(\"\"http://bad\"\")\""))
        assertTrue(csv.contains("\"'\rCarriage\""))

        // Negative finite coordinates remain plain unprefixed numbers with 5 decimals
        assertTrue(csv.contains(",-33.86880,-151.20930,"))
        assertFalse(csv.contains("'-33.86880"))
        assertTrue(csv.contains(",N/A,N/A,N/A,"))
    }

    @Test
    fun sanitizeUntrustedText_andGenerateCsv_handleNbspControlCharsAndLegitimateText() {
        assertEquals("'\u00A0=1+1", CsvSessionSummaryFormatter.sanitizeUntrustedText("\u00A0=1+1"))
        assertEquals("'\u0000=1+1", CsvSessionSummaryFormatter.sanitizeUntrustedText("\u0000=1+1"))
        assertEquals("'\u0000\u00A0 +SUM(A1)", CsvSessionSummaryFormatter.sanitizeUntrustedText("\u0000\u00A0 +SUM(A1)"))
        assertEquals("'  -CMD", CsvSessionSummaryFormatter.sanitizeUntrustedText("  -CMD"))
        assertEquals("'\u0007@HYPERLINK", CsvSessionSummaryFormatter.sanitizeUntrustedText("\u0007@HYPERLINK"))
        assertEquals("'\tSafeTab", CsvSessionSummaryFormatter.sanitizeUntrustedText("\tSafeTab"))
        assertEquals("'\rSafeCr", CsvSessionSummaryFormatter.sanitizeUntrustedText("\rSafeCr"))

        // Legitimate text with ordinary or leading non-breaking/control prefix is preserved
        assertEquals("Route 42 - Northbound", CsvSessionSummaryFormatter.sanitizeUntrustedText("Route 42 - Northbound"))
        assertEquals("\u00A0Normal Street", CsvSessionSummaryFormatter.sanitizeUntrustedText("\u00A0Normal Street"))
        assertEquals("\u0000Normal Note", CsvSessionSummaryFormatter.sanitizeUntrustedText("\u0000Normal Note"))

        val session = ScanSessionEntity(
            sessionId = "s-ctrl",
            vehicleLabel = "\u00A0=1+1",
            routeLabel = "Route 42 - Northbound",
            startedAt = 1700000000000L,
            endedAt = 1700000060000L,
            status = "COMPLETED"
        )
        val event = DetectionEventEntity(
            eventId = 90L,
            sessionId = "s-ctrl",
            capturedAt = 1700000010000L,
            classId = 3,
            className = "Pothole",
            confidence = 0.85f,
            left = 1f,
            top = 2f,
            right = 3f,
            bottom = 4f,
            latitude = -12.34567,
            longitude = -98.76543,
            notes = "\u0000=1+1"
        )

        val csv = ReportExportHelper.generateCsv(listOf(session), listOf(event))
        assertTrue(csv.contains("'\u00A0=1+1"))
        assertTrue(csv.contains("'\u0000=1+1"))
        assertTrue(csv.contains(",Route 42 - Northbound,"))
        assertTrue(csv.contains(",-12.34567,-98.76543,"))
        assertFalse(csv.contains("'-12.34567"))
    }

    @Test
    fun exportFileHelper_producesUniqueNamesBomBytesAndCleansOnlyStaleFiles() {
        val name1 = ExportFileHelper.buildExportFileName("sess/1", "csv", timestampMs = 12345L)
        val name2 = ExportFileHelper.buildExportFileName("sess/1", "csv", timestampMs = 12345L)
        assertTrue(name1.startsWith("sess_1_12345_"))
        assertTrue(name1 != name2)

        val bomBytes = ExportFileHelper.toUtf8BomBytes("A,B\n1,2\n")
        assertEquals(0xEF.toByte(), bomBytes[0])
        assertEquals(0xBB.toByte(), bomBytes[1])
        assertEquals(0xBF.toByte(), bomBytes[2])
        assertEquals("A,B\n1,2\n", String(bomBytes, 3, bomBytes.size - 3, Charsets.UTF_8))

        val tempDir = Files.createTempDirectory("export_cleanup_test").toFile()
        try {
            val staleFile = File(tempDir, "old_report.csv").apply {
                writeText("old")
                setLastModified(1_000L)
            }
            val freshFile = File(tempDir, "fresh_report.csv").apply {
                writeText("fresh")
                setLastModified(100_000_000L)
            }
            ExportFileHelper.cleanupStaleExports(
                exportDir = tempDir,
                maxAgeMs = 86_400_000L,
                nowMs = 100_000_500L
            )
            assertFalse(staleFile.exists())
            assertTrue(freshFile.exists())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun exportFileHelper_buildExportFileName_isDeterministicallyUniqueAcrossRapidRepeatedCalls() {
        val generated = (1..50).map {
            ExportFileHelper.buildExportFileName(
                fileNamePrefix = "report",
                extension = "csv",
                timestampMs = 1_700_000_000_000L
            )
        }

        assertEquals(50, generated.size)
        assertEquals(50, generated.toSet().size)
        val seqNumbers = generated.map { name ->
            assertTrue(name.startsWith("report_1700000000000_"))
            assertTrue(name.endsWith(".csv"))
            name.removePrefix("report_1700000000000_").removeSuffix(".csv").toLong()
        }
        assertEquals(seqNumbers.sorted(), seqNumbers)
        assertEquals(49, seqNumbers.zipWithNext().count { (a, b) -> b > a })
    }

    @Test
    fun exportFileHelper_writeBinarySafely_deletesPartialFileOnMidWriteFailureAndPreservesSiblings() {
        val tempDir = Files.createTempDirectory("export_write_failure_test").toFile()
        try {
            val unrelatedFile = File(tempDir, "unrelated_existing.csv").apply {
                writeText("keep me intact")
            }
            val targetFile = File(tempDir, "failed_export.csv")

            var caught: IOException? = null
            try {
                ExportFileHelper.writeBinarySafely(targetFile) { out ->
                    out.write("partial header,".toByteArray(Charsets.UTF_8))
                    throw IOException("boom")
                }
            } catch (e: IOException) {
                caught = e
            }

            assertEquals("boom", caught?.message)
            assertFalse("Partial export file should be deleted on failure", targetFile.exists())
            assertTrue("Unrelated sibling file must remain", unrelatedFile.exists())
            assertEquals("keep me intact", unrelatedFile.readText())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun exportAndShareSafely_cancellationAndErrors_cleanUpOnlyCreatedFileAndNeverMask() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("export_safe_share_test").toFile()
        val sibling = File(tempDir, "unrelated_sibling.csv").apply { writeText("keep") }
        try {
            // 1. Success launches chooser once and retains generated file
            val successFile = File(tempDir, "success.csv")
            var chooserCount = 0
            var deleteCount = 0
            ExportFileHelper.exportAndShareSafely(
                ioDispatcher = dispatcher,
                deleteFile = { f -> deleteCount++; f.delete() },
                writeExportFile = { ExportFileHelper.writeUtf8BomText(successFile, "ok") },
                launchChooser = { f ->
                    assertEquals(successFile, f)
                    chooserCount++
                }
            )
            assertEquals(1, chooserCount)
            assertEquals(0, deleteCount)
            assertTrue(successFile.exists())
            assertTrue(sibling.exists())

            // 2. Cancellation after cache-file creation and immediately before chooser handoff deletes only generated file
            suspend fun verifyCancellationAtCheck(targetCheckNumber: Int) {
                val cancelledFile = File(tempDir, "cancel_$targetCheckNumber.csv")
                val checks = AtomicInteger(0)
                val paused = CompletableDeferred<Unit>()
                var launched = false
                var caught: Throwable? = null
                val job = launch(dispatcher) {
                    try {
                        ExportFileHelper.exportAndShareSafely(
                            ioDispatcher = dispatcher,
                            isExportOwned = {
                                if (checks.incrementAndGet() == targetCheckNumber) {
                                    paused.complete(Unit)
                                    CompletableDeferred<Unit>().await()
                                }
                                true
                            },
                            writeExportFile = { ExportFileHelper.writeUtf8Text(cancelledFile, "{\"type\":\"FeatureCollection\"}") },
                            launchChooser = { launched = true }
                        )
                    } catch (t: Throwable) {
                        caught = t
                    }
                }
                paused.await()
                assertTrue(cancelledFile.exists())
                job.cancel(CancellationException("cancelled at check $targetCheckNumber"))
                advanceUntilIdle()
                assertTrue(caught is CancellationException)
                assertFalse(launched)
                assertFalse(cancelledFile.exists())
                assertTrue(sibling.exists())
            }
            verifyCancellationAtCheck(targetCheckNumber = 3) // immediately after file creation
            verifyCancellationAtCheck(targetCheckNumber = 4) // immediately before chooser handoff

            // 3. Cleanup executes under NonCancellable even when cancellation already occurred during write
            val midWriteCancelledFile = File(tempDir, "already_cancelled.csv")
            var midWriteLaunched = false
            var midWriteDeleteCalls = 0
            var midWriteCaught: Throwable? = null
            lateinit var runningJob: Job
            runningJob = launch(dispatcher) {
                try {
                    ExportFileHelper.exportAndShareSafely(
                        ioDispatcher = dispatcher,
                        deleteFile = { f -> midWriteDeleteCalls++; f.delete() },
                        writeExportFile = {
                            ExportFileHelper.writeUtf8Text(midWriteCancelledFile, "partial").also {
                                runningJob.cancel(CancellationException("cancelled mid-write"))
                            }
                        },
                        launchChooser = { midWriteLaunched = true }
                    )
                } catch (t: Throwable) {
                    midWriteCaught = t
                }
            }
            advanceUntilIdle()
            assertTrue(midWriteCaught is CancellationException)
            assertFalse(midWriteLaunched)
            assertEquals(1, midWriteDeleteCalls)
            assertFalse(midWriteCancelledFile.exists())
            assertTrue(sibling.exists())

            // 4. Chooser preparation failure cleans up generated file once; cleanup exception never masks original exception
            val chooserFailFile = File(tempDir, "chooser_fail.pdf")
            val cleanupCalls = AtomicInteger(0)
            var maskedCheckError: Throwable? = null
            try {
                ExportFileHelper.exportAndShareSafely(
                    ioDispatcher = dispatcher,
                    deleteFile = { f ->
                        cleanupCalls.incrementAndGet()
                        f.delete()
                        throw IOException("cleanup error must not mask")
                    },
                    writeExportFile = { ExportFileHelper.writeUtf8Text(chooserFailFile, "pdf") },
                    launchChooser = { throw IllegalStateException("No share target") }
                )
            } catch (t: Throwable) {
                maskedCheckError = t
            }
            assertTrue(maskedCheckError is IllegalStateException)
            assertEquals("No share target", maskedCheckError?.message)
            assertEquals(1, cleanupCalls.get())
            assertFalse(chooserFailFile.exists())
            assertTrue(sibling.exists())

            // 5. Missing or unreadable file prevents chooser launch and cleans up existing unreadable file
            val unreadableFile = File(tempDir, "unreadable.csv")
            var unreadableLaunched = false
            var unreadableError: Throwable? = null
            try {
                ExportFileHelper.exportAndShareSafely(
                    ioDispatcher = dispatcher,
                    isFileReadable = { false },
                    writeExportFile = { ExportFileHelper.writeUtf8Text(unreadableFile, "data") },
                    launchChooser = { unreadableLaunched = true }
                )
            } catch (t: Throwable) {
                unreadableError = t
            }
            assertTrue(unreadableError is IOException)
            assertFalse(unreadableLaunched)
            assertFalse(unreadableFile.exists())
            assertEquals("keep", sibling.readText())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun demoCsv_addsSafeDisclosureBeforeSection1_andDemoPrefixesSubjects_whileLiveRemainsIdentical() {
        val session = ScanSessionEntity(
            sessionId = "sess-42",
            vehicleLabel = "=PATROL-42",
            routeLabel = "Demo Route",
            startedAt = 1700000000000L,
            endedAt = 1700000600000L,
            status = "COMPLETED",
            sourceMode = "CAMERA",
            distanceM = 1000f,
            validGpsFixCount = 3,
            totalAnalyzedFrames = 120
        )
        val event = DetectionEventEntity(
            eventId = 10L,
            sessionId = "sess-42",
            capturedAt = 1700000050000L,
            classId = 3,
            className = "Pothole",
            confidence = 0.91f,
            left = 1f,
            top = 2f,
            right = 3f,
            bottom = 4f,
            latitude = -12.34567,
            longitude = -98.76543,
            locationSource = "GPS",
            reviewStatus = "CONFIRMED",
            notes = "+check"
        )

        // 1. Filename prefixes and share subjects for LIVE vs DEMO
        assertEquals("roadlens_inspection_report", DemoExportLabeling.fleetFilePrefix(isDemo = false))
        assertEquals("roadlens_demo_inspection_report", DemoExportLabeling.fleetFilePrefix(isDemo = true))
        assertEquals("roadlens_session_sess-42", ReportExportHelper.sessionFilePrefix(session))
        assertEquals("roadlens_session_sess-42", ReportExportHelper.sessionFilePrefix(session, isDemo = false))
        assertEquals("roadlens_demo_session_sess-42", ReportExportHelper.sessionFilePrefix(session, isDemo = true))
        assertEquals("RoadLens Session Report - =PATROL-42", ReportExportHelper.sessionShareSubject(session, isDemo = false))
        assertEquals("[DEMO] RoadLens Session Report - =PATROL-42", ReportExportHelper.sessionShareSubject(session, isDemo = true))
        assertEquals("RoadLens Road Inspection Report", DemoExportLabeling.fleetShareSubject(DemoExportLabeling.LIVE_FLEET_CSV_SUBJECT, isDemo = false))
        assertEquals("[DEMO] RoadLens Road Inspection Report", DemoExportLabeling.fleetShareSubject(DemoExportLabeling.LIVE_FLEET_CSV_SUBJECT, isDemo = true))

        // 2. LIVE byte-for-byte compatibility
        val liveDefault = ReportExportHelper.generateCsv(listOf(session), listOf(event))
        val liveExplicit = ReportExportHelper.generateCsv(listOf(session), listOf(event), isDemo = false)
        assertEquals(liveDefault, liveExplicit)
        assertArrayEquals(ExportFileHelper.toUtf8BomBytes(liveDefault), ExportFileHelper.toUtf8BomBytes(liveExplicit))
        assertTrue(liveDefault.startsWith("SECTION 1: SESSION SUMMARY\n"))
        assertFalse(liveDefault.contains("DEMONSTRATION"))
        assertFalse(liveDefault.contains("Data Mode,DEMO"))

        // 3. DEMO CSV places safe disclosure before Section 1 while preserving both sections, BOM, and formula protection
        val demoCsv = ReportExportHelper.generateSessionCsv(session, listOf(event), isDemo = true)
        val demoLines = demoCsv.trim().split("\n")
        assertEquals("ROADLENS DEMONSTRATION EXPORT", demoLines[0])
        assertEquals("Data Mode,DEMO", demoLines[1])
        assertEquals("Disclosure,${DemoExportLabeling.DEMO_DISCLOSURE}", demoLines[2])
        assertEquals("", demoLines[3])
        assertEquals("SECTION 1: SESSION SUMMARY", demoLines[4])
        assertEquals(18, demoLines[5].split(",").size)
        assertEquals("SECTION 2: DETECTION EVENTS", demoLines[8])
        assertEquals(29, demoLines[9].split(",").size)

        // Disclosure lines cannot introduce formula triggers; existing data cells remain sanitized
        for (idx in 0..2) {
            val firstChar = demoLines[idx].first()
            assertFalse("Disclosure line $idx must not start with formula char", firstChar in charArrayOf('=', '+', '-', '@', '\t', '\r'))
        }
        assertTrue(demoCsv.contains("'=PATROL-42"))
        assertTrue(demoCsv.contains("'+check"))
        assertTrue(demoCsv.contains(",-12.34567,-98.76543,"))

        val bomBytes = ExportFileHelper.toUtf8BomBytes(demoCsv)
        assertEquals(0xEF.toByte(), bomBytes[0])
        assertEquals(0xBB.toByte(), bomBytes[1])
        assertEquals(0xBF.toByte(), bomBytes[2])
    }
}
