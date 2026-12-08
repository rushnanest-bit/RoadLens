package com.roadlens.app.domain.util

import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files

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
}
