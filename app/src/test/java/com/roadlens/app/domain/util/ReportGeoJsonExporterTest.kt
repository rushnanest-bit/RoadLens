package com.roadlens.app.domain.util

import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ReviewActionEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM unit tests for [ReportGeoJsonExporter] and [JsonWriterHelper] validating RFC 7946
 * FeatureCollection output using strict structural JSON parsing.
 */
class ReportGeoJsonExporterTest {

    private val sampleSession = ScanSessionEntity(
        sessionId = "sess-geo-1",
        vehicleLabel = "PATROL-07",
        routeLabel = "Main Expressway",
        startedAt = 1700000000000L,
        endedAt = 1700003600000L,
        status = "COMPLETED",
        modelVersion = "yolo11n-v1.0",
        appVersion = "1.0",
        sourceMode = "CAMERA",
        operatorLabel = "Inspector-A"
    )

    private fun sampleEvent(
        id: Long = 101L,
        sessionId: String = "sess-geo-1",
        locationSource: String = "GPS",
        latitude: Double? = 12.9716,
        longitude: Double? = 77.5946
    ) = DetectionEventEntity(
        eventId = id,
        sessionId = sessionId,
        capturedAt = 1700000000000L,
        classId = 3,
        className = "Pothole (D40)",
        confidence = 0.875f,
        left = 10f,
        top = 20f,
        right = 50f,
        bottom = 60f,
        latitude = latitude,
        longitude = longitude,
        gpsAccuracyM = 4.5f,
        locationSource = locationSource,
        reviewStatus = "PENDING"
    )

    @Suppress("UNCHECKED_CAST")
    private fun features(json: String): List<Map<String, Any?>> {
        val root = TestJsonParser.parseObject(json)
        assertEquals("FeatureCollection", root["type"])
        return root["features"] as List<Map<String, Any?>>
    }

    @Suppress("UNCHECKED_CAST")
    private fun props(feature: Map<String, Any?>): Map<String, Any?> =
        feature["properties"] as Map<String, Any?>

    @Suppress("UNCHECKED_CAST")
    private fun coords(feature: Map<String, Any?>): List<Number> {
        val geom = feature["geometry"] as Map<String, Any?>
        assertEquals("Point", geom["type"])
        return geom["coordinates"] as List<Number>
    }

    @Test
    fun generateGeoJson_validFeatureCollectionAndMultipleFeaturesWithLonLatOrder() {
        val e1 = sampleEvent(id = 1L, latitude = 12.9716, longitude = 77.5946)
        val e2 = sampleEvent(id = 2L, latitude = -33.8688, longitude = 151.2093).copy(
            classId = 0,
            className = "Longitudinal Crack (D00)",
            capturedAt = 1700000060000L
        )

        val list = features(ReportGeoJsonExporter.generateGeoJson(listOf(sampleSession), listOf(e1, e2)))
        assertEquals(2, list.size)

        assertEquals("Feature", list[0]["type"])
        assertEquals(1L, list[0]["id"])
        val c1 = coords(list[0])
        assertEquals(2, c1.size)
        assertEquals(77.5946, c1[0].toDouble(), 1e-6)
        assertEquals(12.9716, c1[1].toDouble(), 1e-6)

        assertEquals(2L, list[1]["id"])
        val c2 = coords(list[1])
        assertEquals(151.2093, c2[0].toDouble(), 1e-6)
        assertEquals(-33.8688, c2[1].toDouble(), 1e-6)
    }

    @Test
    fun generateGeoJson_normalizesNegativeZeroCoordinatesAndPreservesZeroOrigin() {
        val e = sampleEvent(latitude = -0.0, longitude = -0.0).copy(gpsAccuracyM = -0.0f)
        val json = ReportGeoJsonExporter.generateGeoJson(listOf(sampleSession), listOf(e))
        assertFalse(json.contains("-0.0"))
        val c = coords(features(json).single())
        assertEquals(0.0, c[0].toDouble(), 0.0)
        assertEquals(0.0, c[1].toDouble(), 0.0)
    }

    @Test
    fun generateGeoJson_unlocatedOrInvalidCoordinates_emitNullGeometryWithoutFabrication() {
        val unlocatedWithRawCoords = sampleEvent(id = 1L, locationSource = "UNLOCATED", latitude = 12.97, longitude = 77.59)
        val missingLat = sampleEvent(id = 2L, locationSource = "GPS", latitude = null, longitude = 77.59)
        val nonFinite = sampleEvent(id = 3L, locationSource = "GPS", latitude = Double.NaN, longitude = 77.59)
        val outOfRange = sampleEvent(id = 4L, locationSource = "GPS", latitude = 95.0, longitude = 77.59)
        val nonGpsSource = sampleEvent(id = 5L, locationSource = "MANUAL", latitude = 12.97, longitude = 77.59)

        val list = features(
            ReportGeoJsonExporter.generateGeoJson(
                listOf(sampleSession),
                listOf(unlocatedWithRawCoords, missingLat, nonFinite, outOfRange, nonGpsSource)
            )
        )
        assertEquals(5, list.size)
        list.forEachIndexed { idx, feature ->
            assertTrue("Feature $idx must contain geometry key", feature.containsKey("geometry"))
            assertNull("Feature $idx must have null geometry", feature["geometry"])
            assertEquals("sess-geo-1", props(feature)["session_id"])
        }
        assertEquals("UNLOCATED", props(list[0])["location_source"])
        assertEquals("MANUAL", props(list[4])["location_source"])
    }

    @Test
    fun generateGeoJson_preservesOriginalVsReviewedClassificationAndAuditMetadata() {
        val reviewedAt = 1700000500000L
        val relabelled = sampleEvent(id = 10L).copy(
            classId = 0,
            className = "Longitudinal Crack (D00)",
            finalClassId = 3,
            reviewerClass = "Pothole (D40)",
            reviewStatus = "CONFIRMED",
            severity = "CRITICAL",
            notes = "Verified deep cavity",
            reviewedAt = reviewedAt,
            clusterId = 42L,
            observationCount = 4
        )
        val actions = listOf(
            ReviewActionEntity(1L, 10L, "RELABELLED", previousClassId = 0, newClassId = 3, reviewerLabel = "Sup-1", actionAt = 1700000400000L),
            ReviewActionEntity(2L, 10L, "CONFIRMED", reviewerLabel = "Sup-2", actionAt = reviewedAt)
        )

        val p = props(features(ReportGeoJsonExporter.generateGeoJson(listOf(sampleSession), listOf(relabelled), actions)).single())
        assertEquals(0L, p["original_class_id"])
        assertEquals("Longitudinal Crack (D00)", p["original_class_name"])
        assertEquals(3L, p["final_class_id"])
        assertEquals("Pothole (D40)", p["final_class_name"])
        assertEquals("Pothole (D40)", p["reviewer_class"])
        assertEquals(true, p["is_relabelled"])
        assertEquals("CONFIRMED", p["review_status"])
        assertEquals("CRITICAL", p["severity"])
        assertEquals("Verified deep cavity", p["notes"])
        assertEquals("Sup-2", p["reviewer"])
        assertEquals(reviewedAt, p["reviewed_at_ms"])
        assertEquals("2023-11-14T22:21:40Z", p["reviewed_at_iso"])
        assertEquals(2L, p["audit_action_count"])
        assertEquals(42L, p["cluster_id"])
        assertEquals(4L, p["observation_count"])
    }

    @Test
    fun generateGeoJson_reopenedPendingCycleDoesNotLeakPriorReviewerOrTimestamp() {
        val reopenedPending = sampleEvent(id = 20L).copy(
            reviewStatus = "PENDING",
            severity = "MEDIUM",
            reviewedAt = 1700000500000L
        )
        val actions = listOf(
            ReviewActionEntity(1L, 20L, "CONFIRMED", reviewerLabel = "Old-Reviewer", actionAt = 1700000500000L),
            ReviewActionEntity(2L, 20L, "REOPENED", reviewerLabel = "Auditor", actionAt = 1700000600000L)
        )

        val p = props(features(ReportGeoJsonExporter.generateGeoJson(listOf(sampleSession), listOf(reopenedPending), actions)).single())
        assertEquals("PENDING", p["review_status"])
        assertEquals("MEDIUM", p["severity"])
        assertNull(p["reviewer"])
        assertNull(p["reviewed_at_ms"])
        assertNull(p["reviewed_at_iso"])
        assertEquals(2L, p["audit_action_count"])
    }

    @Test
    fun generateGeoJson_timestampsGpsAccuracyProvenanceAndMissingOptionals() {
        val sparseSession = ScanSessionEntity(
            sessionId = "sess-sparse",
            vehicleLabel = "   ",
            routeLabel = "",
            startedAt = 1700000000000L,
            modelVersion = "yolo11n-v2.1",
            appVersion = "2.0",
            sourceMode = "CAMERA",
            operatorLabel = null
        )
        val sparseEvent = sampleEvent(id = 30L, sessionId = "sess-sparse", locationSource = "UNLOCATED", latitude = null, longitude = null).copy(
            capturedAt = 1700000000000L,
            confidence = Float.NaN,
            gpsAccuracyM = -1f,
            notes = "   ",
            severity = null,
            clusterId = null
        )

        val json = ReportGeoJsonExporter.generateGeoJson(listOf(sparseSession), listOf(sparseEvent))
        assertFalse(json.contains("DATASET_REPLAY"))
        assertFalse(json.contains("DEMO_FIXTURE"))

        val p = props(features(json).single())
        assertEquals("2023-11-14T22:13:20Z", p["captured_at_iso"])
        assertEquals(1700000000000L, p["captured_at_ms"])
        assertEquals("CAMERA", p["source_mode"])
        assertEquals("UNLOCATED", p["location_source"])
        assertEquals("yolo11n-v2.1", p["model_version"])
        assertEquals("2.0", p["app_version"])
        assertNull(p["vehicle"])
        assertNull(p["route"])
        assertNull(p["operator"])
        assertNull(p["confidence"])
        assertNull(p["gps_accuracy_m"])
        assertNull(p["notes"])
        assertNull(p["severity"])
        assertNull(p["reviewer_class"])
        assertNull(p["cluster_id"])
    }

    @Test
    fun generateGeoJson_escapesControlCharsUnicodeAndDoesNotCsvPrefixFormulas() {
        val specialSession = sampleSession.copy(
            vehicleLabel = "Unit \"A\" \\ 1",
            routeLabel = "Strasse — Köln 🚧"
        )
        val specialEvent = sampleEvent(id = 40L).copy(
            notes = "=CMD|'/C calc'!A0\nLine2\r\t\b\u000C\u0001"
        )

        val json = ReportGeoJsonExporter.generateGeoJson(listOf(specialSession), listOf(specialEvent))
        assertFalse(json.startsWith("\uFEFF"))
        val p = props(features(json).single())
        assertEquals("Unit \"A\" \\ 1", p["vehicle"])
        assertEquals("Strasse — Köln 🚧", p["route"])
        assertEquals("=CMD|'/C calc'!A0\nLine2\r\t\b\u000C\u0001", p["notes"])
    }

    @Test
    fun generateGeoJson_emptyFleetAndSingleSessionIsolation() {
        val emptyFeatures = features(ReportGeoJsonExporter.generateGeoJson(emptyList(), emptyList()))
        assertTrue(emptyFeatures.isEmpty())

        val otherSession = sampleSession.copy(sessionId = "sess-other", vehicleLabel = "VAN-99")
        val e1 = sampleEvent(id = 1L, sessionId = "sess-geo-1")
        val e2 = sampleEvent(id = 2L, sessionId = "sess-other")
        val actions = listOf(
            ReviewActionEntity(1L, 1L, "CONFIRMED", reviewerLabel = "Rev-1", actionAt = 1700000100000L),
            ReviewActionEntity(2L, 2L, "DISMISSED", reviewerLabel = "Rev-2", actionAt = 1700000200000L)
        )

        val scopedJson = ReportGeoJsonExporter.generateSessionGeoJson(sampleSession, listOf(e1, e2), actions)
        val scoped = features(scopedJson)
        assertEquals(1, scoped.size)
        assertEquals(1L, scoped.single()["id"])
        assertFalse(scopedJson.contains("sess-other"))
        assertFalse(scopedJson.contains("VAN-99"))
        assertFalse(scopedJson.contains("Rev-2"))

        val zeroEventSession = features(ReportGeoJsonExporter.generateSessionGeoJson(sampleSession, listOf(e2), actions))
        assertTrue(zeroEventSession.isEmpty())
    }

    @Suppress("UNCHECKED_CAST")
    @Test
    fun demoGeoJson_emitsMetadataAndOnlyAuthoritativeFixtureProvenance_whilePreservingLive() {
        val cameraSession = sampleSession.copy(sessionId = "demo-cam", sourceMode = "CAMERA")
        val videoSession = sampleSession.copy(sessionId = "demo-video", sourceMode = "VIDEO")
        val imageSession = sampleSession.copy(sessionId = "demo-image", sourceMode = "IMAGE")
        val replayLabeledSession = sampleSession.copy(sessionId = "demo-replay", sourceMode = "AI_REPLAY")
        val blankSourceSession = sampleSession.copy(sessionId = "demo-blank", sourceMode = "  ")

        val camFixture = sampleEvent(id = 1L, sessionId = "demo-cam", locationSource = "DEMO_FIXTURE", latitude = 12.9716, longitude = 77.5946)
        val camGps = sampleEvent(id = 2L, sessionId = "demo-cam", locationSource = "GPS", latitude = 12.9800, longitude = 77.6000)
        val videoFixture = sampleEvent(id = 3L, sessionId = "demo-video", locationSource = " DEMO_FIXTURE ", latitude = 12.9850, longitude = 77.6050)
        val videoGps = sampleEvent(id = 4L, sessionId = "demo-video", locationSource = "GPS", latitude = 12.9900, longitude = 77.6100)
        val videoUnlocated = sampleEvent(id = 5L, sessionId = "demo-video", locationSource = "UNLOCATED", latitude = null, longitude = null)
        val imageGps = sampleEvent(id = 6L, sessionId = "demo-image", locationSource = "GPS", latitude = 12.9950, longitude = 77.6150)
        val replayGps = sampleEvent(id = 7L, sessionId = "demo-replay", locationSource = "GPS", latitude = 13.0000, longitude = 77.6200)
        val unknownSourceEvent = sampleEvent(id = 8L, sessionId = "demo-blank", locationSource = "UNKNOWN", latitude = null, longitude = null)
        val missingSessionEvent = sampleEvent(id = 9L, sessionId = "missing-sess", locationSource = "", latitude = null, longitude = null)

        val allSessions = listOf(cameraSession, videoSession, imageSession, replayLabeledSession, blankSourceSession)
        val allEvents = listOf(camFixture, camGps, videoFixture, videoGps, videoUnlocated, imageGps, replayGps, unknownSourceEvent, missingSessionEvent)

        // 1. LIVE output (default and explicit isDemo=false) remains completely unpolluted
        val liveDefault = ReportGeoJsonExporter.generateGeoJson(allSessions, allEvents)
        val liveExplicit = ReportGeoJsonExporter.generateGeoJson(allSessions, allEvents, isDemo = false)
        assertEquals(liveDefault, liveExplicit)
        val liveRoot = TestJsonParser.parseObject(liveDefault)
        assertFalse(liveRoot.containsKey("metadata"))
        val liveFeatures = liveRoot["features"] as List<Map<String, Any?>>
        liveFeatures.forEach { feature ->
            val p = props(feature)
            assertFalse(p.containsKey("is_demonstration"))
            assertFalse(p.containsKey("data_mode"))
            assertFalse(p.containsKey("data_provenance"))
        }

        // 2. DEMO fleet output includes FeatureCollection metadata and strict per-event provenance
        val demoJson = ReportGeoJsonExporter.generateGeoJson(allSessions, allEvents, isDemo = true)
        val demoRoot = TestJsonParser.parseObject(demoJson)
        assertEquals("FeatureCollection", demoRoot["type"])
        val metadata = demoRoot["metadata"] as Map<String, Any?>
        assertEquals("DEMO", metadata["data_mode"])
        assertEquals(true, metadata["is_demonstration_data"])
        assertTrue((metadata["disclosure"] as String).contains("DEMONSTRATION DATA"))

        val demoFeatures = demoRoot["features"] as List<Map<String, Any?>>
        assertEquals(9, demoFeatures.size)

        // Authoritative DEMO_FIXTURE marker emits DEMO_FIXTURE and valid Point geometry in DEMO mode
        val pCamFixture = props(demoFeatures[0])
        assertEquals(true, pCamFixture["is_demonstration"])
        assertEquals("DEMO", pCamFixture["data_mode"])
        assertEquals("DEMO_FIXTURE", pCamFixture["data_provenance"])
        assertEquals("DEMO_FIXTURE", pCamFixture["location_source"])
        val cCamFixture = coords(demoFeatures[0])
        assertEquals(77.5946, cCamFixture[0].toDouble(), 1e-6)
        assertEquals(12.9716, cCamFixture[1].toDouble(), 1e-6)

        val pVideoFixture = props(demoFeatures[2])
        assertEquals("DEMO_FIXTURE", pVideoFixture["data_provenance"])
        assertEquals("VIDEO", pVideoFixture["source_mode"])
        val cVideoFixture = coords(demoFeatures[2])
        assertEquals(77.6050, cVideoFixture[0].toDouble(), 1e-6)
        assertEquals(12.9850, cVideoFixture[1].toDouble(), 1e-6)

        // LIVE export must still emit null geometry for DEMO_FIXTURE even with valid coordinates
        assertNull(liveFeatures[0]["geometry"])
        assertNull(liveFeatures[2]["geometry"])

        // Non-fixture events in CAMERA, VIDEO, IMAGE, AI_REPLAY, blank, or missing-session contexts emit null data_provenance
        listOf(1, 3, 4, 5, 6, 7, 8).forEach { idx ->
            val p = props(demoFeatures[idx])
            assertEquals("Feature $idx must have is_demonstration=true", true, p["is_demonstration"])
            assertEquals("Feature $idx must have data_mode=DEMO", "DEMO", p["data_mode"])
            assertTrue("Feature $idx must contain data_provenance key", p.containsKey("data_provenance"))
            assertNull("Feature $idx must not infer AI_REPLAY without authoritative marker", p["data_provenance"])
        }
        assertFalse(demoJson.contains("\"data_provenance\":\"AI_REPLAY\""))

        // Coordinates remain intact for valid GPS non-fixture events
        val cVideoGps = coords(demoFeatures[3])
        assertEquals(77.6100, cVideoGps[0].toDouble(), 1e-6)
        assertEquals(12.9900, cVideoGps[1].toDouble(), 1e-6)

        // 3. Single-session Demo GeoJSON isolates session and evaluates mixture independently per event
        val scopedDemo = TestJsonParser.parseObject(
            ReportGeoJsonExporter.generateSessionGeoJson(videoSession, allEvents, isDemo = true)
        )
        assertEquals("DEMO", (scopedDemo["metadata"] as Map<String, Any?>)["data_mode"])
        val scopedFeatures = scopedDemo["features"] as List<Map<String, Any?>>
        assertEquals(3, scopedFeatures.size)
        assertEquals("DEMO_FIXTURE", props(scopedFeatures[0])["data_provenance"])
        assertEquals(77.6050, coords(scopedFeatures[0])[0].toDouble(), 1e-6)
        assertEquals(12.9850, coords(scopedFeatures[0])[1].toDouble(), 1e-6)
        assertNull(props(scopedFeatures[1])["data_provenance"])
        assertNull(props(scopedFeatures[2])["data_provenance"])
    }

    @Test
    fun demoGeoJson_rejectsInvalidDemoFixtureCoordinatesAndNonFixtureSourcesInBothModes() {
        val validFixture = sampleEvent(id = 1L, locationSource = "DEMO_FIXTURE", latitude = 13.0827, longitude = 80.2707)
        val nullLatFixture = sampleEvent(id = 2L, locationSource = "DEMO_FIXTURE", latitude = null, longitude = 80.2707)
        val nanFixture = sampleEvent(id = 3L, locationSource = "DEMO_FIXTURE", latitude = Double.NaN, longitude = 80.2707)
        val infFixture = sampleEvent(id = 4L, locationSource = "DEMO_FIXTURE", latitude = 13.0827, longitude = Double.POSITIVE_INFINITY)
        val outOfBoundsLat = sampleEvent(id = 5L, locationSource = "DEMO_FIXTURE", latitude = 95.0, longitude = 80.2707)
        val outOfBoundsLon = sampleEvent(id = 6L, locationSource = "DEMO_FIXTURE", latitude = 13.0827, longitude = -185.0)
        val unlocatedWithCoords = sampleEvent(id = 7L, locationSource = "UNLOCATED", latitude = 13.0827, longitude = 80.2707)
        val validGps = sampleEvent(id = 8L, locationSource = "GPS", latitude = 12.9716, longitude = 77.5946)

        val events = listOf(validFixture, nullLatFixture, nanFixture, infFixture, outOfBoundsLat, outOfBoundsLon, unlocatedWithCoords, validGps)

        val liveFeatures = features(ReportGeoJsonExporter.generateGeoJson(listOf(sampleSession), events, isDemo = false))
        assertEquals(8, liveFeatures.size)
        (0..6).forEach { idx -> assertNull("LIVE feature $idx must have null geometry", liveFeatures[idx]["geometry"]) }
        assertEquals(77.5946, coords(liveFeatures[7])[0].toDouble(), 1e-6)
        assertEquals(12.9716, coords(liveFeatures[7])[1].toDouble(), 1e-6)

        val demoFeatures = features(ReportGeoJsonExporter.generateGeoJson(listOf(sampleSession), events, isDemo = true))
        assertEquals(8, demoFeatures.size)
        assertEquals(80.2707, coords(demoFeatures[0])[0].toDouble(), 1e-6)
        assertEquals(13.0827, coords(demoFeatures[0])[1].toDouble(), 1e-6)
        assertEquals("DEMO_FIXTURE", props(demoFeatures[0])["location_source"])
        assertEquals("DEMO_FIXTURE", props(demoFeatures[0])["data_provenance"])
        (1..6).forEach { idx -> assertNull("Invalid or unlocated DEMO feature $idx must have null geometry", demoFeatures[idx]["geometry"]) }
        assertEquals(77.5946, coords(demoFeatures[7])[0].toDouble(), 1e-6)
        assertEquals(12.9716, coords(demoFeatures[7])[1].toDouble(), 1e-6)
        assertNull(props(demoFeatures[7])["data_provenance"])
    }
}
