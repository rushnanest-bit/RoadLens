package com.roadlens.app.domain.util

import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.HazardClusterEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos

class SpatialClusterHelperTest {

    private fun event(
        id: Long = 1L,
        sessionId: String = "s1",
        capturedAt: Long = 1_000L,
        classId: Int = 3,
        className: String = "Pothole (D40)",
        finalClassId: Int? = null,
        latitude: Double? = 12.9716,
        longitude: Double? = 77.5946,
        locationSource: String = "GPS",
        reviewStatus: String = "PENDING",
        severity: String? = null,
        confidence: Float = 0.88f
    ) = DetectionEventEntity(
        eventId = id,
        sessionId = sessionId,
        capturedAt = capturedAt,
        classId = classId,
        className = className,
        confidence = confidence,
        left = 10f,
        top = 10f,
        right = 50f,
        bottom = 50f,
        latitude = latitude,
        longitude = longitude,
        locationSource = locationSource,
        reviewStatus = reviewStatus,
        finalClassId = finalClassId,
        severity = severity
    )

    @Test
    fun isClusterEligible_enforcesModeSourceReviewStatusAndCoordinateBounds() {
        assertEquals(25.0, SpatialClusterHelper.DEFAULT_CLUSTER_RADIUS_METERS, 0.0)

        val gpsPending = event(locationSource = "GPS", reviewStatus = "PENDING")
        val gpsConfirmed = event(locationSource = "GPS", reviewStatus = "CONFIRMED")
        val fixture = event(locationSource = "DEMO_FIXTURE")
        val paddedFixture = event(locationSource = " DEMO_FIXTURE ")
        val dismissedGps = event(locationSource = "GPS", reviewStatus = "DISMISSED")
        val dismissedFixture = event(locationSource = "DEMO_FIXTURE", reviewStatus = "DISMISSED")
        val unlocated = event(locationSource = "UNLOCATED")
        val manual = event(locationSource = "MANUAL")
        val blankSource = event(locationSource = "  ")

        // Default LIVE eligibility
        assertTrue(SpatialClusterHelper.isClusterEligible(gpsPending))
        assertTrue(SpatialClusterHelper.isClusterEligible(gpsConfirmed))
        assertFalse(SpatialClusterHelper.isClusterEligible(fixture))
        assertFalse(SpatialClusterHelper.isClusterEligible(paddedFixture))
        assertFalse(SpatialClusterHelper.isClusterEligible(dismissedGps))
        assertFalse(SpatialClusterHelper.isClusterEligible(unlocated))
        assertFalse(SpatialClusterHelper.isClusterEligible(manual))
        assertFalse(SpatialClusterHelper.isClusterEligible(blankSource))

        // Explicit DEMO eligibility
        assertTrue(SpatialClusterHelper.isClusterEligible(gpsPending, allowDemoFixture = true))
        assertTrue(SpatialClusterHelper.isClusterEligible(fixture, allowDemoFixture = true))
        assertTrue(SpatialClusterHelper.isClusterEligible(paddedFixture, allowDemoFixture = true))
        assertFalse(SpatialClusterHelper.isClusterEligible(dismissedGps, allowDemoFixture = true))
        assertFalse(SpatialClusterHelper.isClusterEligible(dismissedFixture, allowDemoFixture = true))
        assertFalse(SpatialClusterHelper.isClusterEligible(unlocated, allowDemoFixture = true))
        assertFalse(SpatialClusterHelper.isClusterEligible(manual, allowDemoFixture = true))
        assertFalse(SpatialClusterHelper.isClusterEligible(blankSource, allowDemoFixture = true))

        // Invalid coordinates rejected in both modes
        val invalidCoords = listOf(
            null to 77.59,
            12.97 to null,
            Double.NaN to 77.59,
            12.97 to Double.NaN,
            Double.POSITIVE_INFINITY to 77.59,
            12.97 to Double.NEGATIVE_INFINITY,
            90.0001 to 77.59,
            -90.0001 to 77.59,
            12.97 to 180.0001,
            12.97 to -180.0001
        )
        invalidCoords.forEach { (lat, lon) ->
            assertFalse(SpatialClusterHelper.isClusterEligible(event(locationSource = "GPS", latitude = lat, longitude = lon)))
            assertFalse(SpatialClusterHelper.isClusterEligible(event(locationSource = "DEMO_FIXTURE", latitude = lat, longitude = lon), allowDemoFixture = true))
        }

        // Exact global bounds accepted
        assertTrue(SpatialClusterHelper.isClusterEligible(event(latitude = -90.0, longitude = -180.0)))
        assertTrue(SpatialClusterHelper.isClusterEligible(event(locationSource = "DEMO_FIXTURE", latitude = 90.0, longitude = 180.0), allowDemoFixture = true))
    }

    @Test
    fun findNearestCluster_preserves25mInclusiveBoundaryNearestSelectionAndRelabelledClass() {
        val baseLat = 12.9716
        val baseLon = 77.5946
        // ~11.12m north, ~22.24m north, ~25.5m north (outside 25m)
        val deltaLat11m = 0.0001
        val nearCluster = HazardClusterEntity(1L, baseLat, baseLon, "Pothole (D40)", 100L, 100L, 1, 1, "MEDIUM")
        val closerCluster = HazardClusterEntity(2L, baseLat + deltaLat11m, baseLon, "Pothole (D40)", 100L, 100L, 1, 1, "MEDIUM")
        val crackCluster = HazardClusterEntity(3L, baseLat + deltaLat11m, baseLon, "Longitudinal Crack (D00)", 100L, 100L, 1, 1, "LOW")

        // Relabelled crack -> Pothole picks closerCluster (id=2) over nearCluster (id=1)
        val queryNear2 = event(id = 10L, classId = 0, className = "Longitudinal Crack (D00)", finalClassId = 3, latitude = baseLat + 0.00012, longitude = baseLon)
        val matched = SpatialClusterHelper.findNearestCluster(queryNear2, listOf(nearCluster, closerCluster, crackCluster))
        assertEquals(2L, matched?.clusterId)

        // Exact inclusive boundary: compute distance to cluster centroid and match at exact radius
        val boundaryLon = baseLon + (25.0 / (111_319.490793 * cos(Math.toRadians(baseLat))))
        val distAtBoundary = GeoDistanceHelper.haversineMeters(baseLat, baseLon, baseLat, boundaryLon)
        assertNotNull(
            SpatialClusterHelper.findNearestCluster(
                event(latitude = baseLat, longitude = boundaryLon),
                listOf(nearCluster),
                radiusMeters = distAtBoundary
            )
        )
        assertNull(
            SpatialClusterHelper.findNearestCluster(
                event(latitude = baseLat, longitude = boundaryLon),
                listOf(nearCluster),
                radiusMeters = distAtBoundary - 0.01
            )
        )

        // Outside 25m -> null
        val farEvent = event(latitude = baseLat + 0.0003, longitude = baseLon)
        assertNull(SpatialClusterHelper.findNearestCluster(farEvent, listOf(nearCluster)))

        // Invalid radius or coordinates -> null
        assertNull(SpatialClusterHelper.findNearestCluster(event(latitude = Double.NaN), listOf(nearCluster)))
        assertNull(SpatialClusterHelper.findNearestCluster(event(), listOf(nearCluster), radiusMeters = -1.0))
        assertNull(SpatialClusterHelper.findNearestCluster(event(), listOf(nearCluster), radiusMeters = Double.NaN))
    }

    @Test
    fun buildClusterEntityAndSorting_preserveCentroidsTimestampsCountsTriageAndOrder() {
        val e1 = event(id = 5L, sessionId = "s2", capturedAt = 3_000L, latitude = 12.9718, longitude = 77.5948, reviewStatus = "CONFIRMED")
        val e2 = event(id = 2L, sessionId = "s1", capturedAt = 1_000L, latitude = 12.9716, longitude = 77.5946)
        val e3 = event(id = 1L, sessionId = "s1", capturedAt = 1_000L, latitude = 12.9714, longitude = 77.5944)

        val sorted = SpatialClusterHelper.sortForDeterministicClustering(listOf(e1, e2, e3))
        assertEquals(listOf(1L, 2L, 5L), sorted.map { it.eventId })

        val cluster = SpatialClusterHelper.buildClusterEntity(42L, "Pothole (D40)", sorted)
        assertEquals(42L, cluster.clusterId)
        assertEquals(12.9716, cluster.centroidLat, 1e-6)
        assertEquals(77.5946, cluster.centroidLon, 1e-6)
        assertEquals("Pothole (D40)", cluster.damageClass)
        assertEquals(1_000L, cluster.firstSeenAt)
        assertEquals(3_000L, cluster.lastSeenAt)
        assertEquals(3, cluster.eventCount)
        assertEquals(2, cluster.distinctSessionCount)
        assertEquals("HIGH", cluster.triageLevel)
    }
}
