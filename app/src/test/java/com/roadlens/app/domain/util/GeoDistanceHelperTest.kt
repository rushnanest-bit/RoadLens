package com.roadlens.app.domain.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [GeoDistanceHelper] Haversine distances, formatting, and defect density.
 * Strictly under 100 lines per project engineering rules.
 */
class GeoDistanceHelperTest {

    @Test
    fun haversineMeters_identicalPoints_returnsZero() {
        assertEquals(0.0, GeoDistanceHelper.haversineMeters(12.9716, 77.5946, 12.9716, 77.5946), 0.0001)
    }

    @Test
    fun haversineMeters_knownNorthSouthStep_matchesExpectedMeters() {
        // ~0.0001 deg latitude is ~11.12 meters
        val d1 = GeoDistanceHelper.haversineMeters(12.9716, 77.5946, 12.9717, 77.5946)
        assertTrue(d1 in 10.5..11.8)

        // ~0.0003 deg latitude is ~33.36 meters (> 25 m clustering radius)
        val d2 = GeoDistanceHelper.haversineMeters(12.9716, 77.5946, 12.9719, 77.5946)
        assertTrue(d2 in 32.0..35.0)
    }

    @Test
    fun haversineMeters_nonFiniteCoordinates_returnsInfinity() {
        assertEquals(Double.POSITIVE_INFINITY, GeoDistanceHelper.haversineMeters(Double.NaN, 77.0, 12.0, 77.0), 0.0)
        assertEquals(Double.POSITIVE_INFINITY, GeoDistanceHelper.haversineMeters(12.0, 77.0, 12.0, Double.POSITIVE_INFINITY), 0.0)
    }

    @Test
    fun formatDistance_handlesMetersKilometersAndInvalidInputs() {
        assertEquals("0 m", GeoDistanceHelper.formatDistance(0f))
        assertEquals("0 m", GeoDistanceHelper.formatDistance(-12f))
        assertEquals("0 m", GeoDistanceHelper.formatDistance(Float.NaN))
        assertEquals("450 m", GeoDistanceHelper.formatDistance(450f))
        assertEquals("999 m", GeoDistanceHelper.formatDistance(999f))
        assertEquals("1.00 km", GeoDistanceHelper.formatDistance(1000f))
        assertEquals("1.50 km", GeoDistanceHelper.formatDistance(1500f))
    }

    @Test
    fun computeFindingsPerKm_handlesMinimumDistanceZeroAndNormalDivision() {
        assertNull(GeoDistanceHelper.computeFindingsPerKm(3, 0f))
        assertNull(GeoDistanceHelper.computeFindingsPerKm(3, 5f))
        assertNull(GeoDistanceHelper.computeFindingsPerKm(2, 9.9f))
        assertEquals(200.0f, GeoDistanceHelper.computeFindingsPerKm(2, 10f)!!, 0.01f)
        assertNull(GeoDistanceHelper.computeFindingsPerKm(3, -20f))
        assertNull(GeoDistanceHelper.computeFindingsPerKm(-1, 500f))
        assertNull(GeoDistanceHelper.computeFindingsPerKm(2, Float.NaN))
        assertNull(GeoDistanceHelper.computeFindingsPerKm(2, Float.POSITIVE_INFINITY))
        assertEquals(0.0f, GeoDistanceHelper.computeFindingsPerKm(0, 500f)!!, 0.01f)
        assertEquals(10.0f, GeoDistanceHelper.computeFindingsPerKm(5, 500f)!!, 0.01f)
    }

    @Test
    fun formatFindingsPerKm_formatsValidZeroAndUnavailableValues() {
        assertEquals("0.0 / km", GeoDistanceHelper.formatFindingsPerKm(0.0f))
        assertEquals("12.3 / km", GeoDistanceHelper.formatFindingsPerKm(12.34f))
        assertEquals("N/A", GeoDistanceHelper.formatFindingsPerKm(null))
        assertEquals("N/A", GeoDistanceHelper.formatFindingsPerKm(Float.NaN))
        assertEquals("N/A", GeoDistanceHelper.formatFindingsPerKm(Float.POSITIVE_INFINITY))
        assertEquals("N/A", GeoDistanceHelper.formatFindingsPerKm(-1.0f))
    }
}
