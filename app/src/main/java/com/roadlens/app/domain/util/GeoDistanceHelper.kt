package com.roadlens.app.domain.util

import java.util.Locale
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure geographic distance, route length formatting, and defect-density helpers.
 * Strictly under 100 lines per project engineering rules.
 */
object GeoDistanceHelper {

    private const val EARTH_RADIUS_METERS = 6_371_000.0
    private const val MIN_DENSITY_DISTANCE_M = 10f

    fun haversineMeters(
        lat1: Double,
        lon1: Double,
        lat2: Double,
        lon2: Double
    ): Double {
        if (!lat1.isFinite() || !lon1.isFinite() || !lat2.isFinite() || !lon2.isFinite()) {
            return Double.POSITIVE_INFINITY
        }
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val rLat1 = Math.toRadians(lat1)
        val rLat2 = Math.toRadians(lat2)

        val a = sin(dLat / 2.0).pow(2) +
            cos(rLat1) * cos(rLat2) * sin(dLon / 2.0).pow(2)
        val c = 2.0 * atan2(sqrt(a), sqrt((1.0 - a).coerceAtLeast(0.0)))
        return EARTH_RADIUS_METERS * c
    }

    fun formatDistance(distanceM: Float): String {
        val safeMeters = distanceM.takeIf { it.isFinite() && it >= 0f } ?: 0f
        return if (safeMeters >= 1000f) {
            String.format(Locale.US, "%.2f km", safeMeters / 1000f)
        } else {
            String.format(Locale.US, "%.0f m", safeMeters)
        }
    }

    fun computeFindingsPerKm(defectCount: Int, distanceM: Float): Float? {
        if (defectCount < 0 || !distanceM.isFinite() || distanceM < MIN_DENSITY_DISTANCE_M) return null
        return defectCount / (distanceM / 1000f)
    }

    fun formatFindingsPerKm(findingsPerKm: Float?): String {
        val safeDensity = findingsPerKm?.takeIf { it.isFinite() && it >= 0f } ?: return "N/A"
        return String.format(Locale.US, "%.1f / km", safeDensity)
    }
}
