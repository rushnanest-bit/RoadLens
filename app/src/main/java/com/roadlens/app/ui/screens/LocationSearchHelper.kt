package com.roadlens.app.ui.screens

import android.content.Context
import android.location.Address
import android.location.Geocoder
import android.os.Build
import androidx.annotation.RequiresApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * Result model for geocoded location queries.
 */
data class SearchLocationResult(
    val title: String,
    val latitude: Double,
    val longitude: Double
)

/**
 * Geocoding search helper that resolves location queries to GPS coordinates.
 * Strictly under 200 lines per project engineering rules.
 */
object LocationSearchHelper {

    private const val DEFAULT_NOMINATIM_URL = "https://nominatim.openstreetmap.org/search"
    private const val USER_AGENT = "RoadLens/1.0 (contact: support@roadlens.app)"
    private const val TIMEOUT_MS = 4000

    suspend fun searchLocation(context: Context, query: String): SearchLocationResult? =
        searchLocationInternal(context = context, query = query)

    internal suspend fun searchLocationInternal(
        context: Context,
        query: String,
        sdkInt: Int = Build.VERSION.SDK_INT,
        api33Runner: (suspend (Geocoder, String) -> List<Address>?)? = null,
        legacyRunner: ((Geocoder, String) -> List<Address>?)? = null,
        nominatimBaseUrl: String = DEFAULT_NOMINATIM_URL
    ): SearchLocationResult? = searchLocationWithProviders(
        query = query,
        geocodeLookup = { q ->
            val geocoder = Geocoder(context, Locale.getDefault())
            if (sdkInt >= Build.VERSION_CODES.TIRAMISU) {
                when {
                    api33Runner != null -> api33Runner(geocoder, q)
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU ->
                        Api33Geocoder.getFromLocationName(geocoder, q)
                    else -> getFromLocationNameLegacy(geocoder, q)
                }
            } else {
                (legacyRunner ?: ::getFromLocationNameLegacy)(geocoder, q)
            }
        },
        nominatimBaseUrl = nominatimBaseUrl
    )

    internal suspend fun searchLocationWithProviders(
        query: String,
        geocodeLookup: suspend (String) -> List<Address>?,
        nominatimBaseUrl: String = DEFAULT_NOMINATIM_URL
    ): SearchLocationResult? = withContext(Dispatchers.IO) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return@withContext null

        // 1. Attempt Android platform Geocoder
        try {
            val results = geocodeLookup(trimmed)
            val match = results?.firstOrNull()
            if (match != null && match.hasLatitude() && match.hasLongitude()) {
                val label = match.featureName ?: match.locality ?: match.subAdminArea ?: trimmed
                return@withContext SearchLocationResult(label, match.latitude, match.longitude)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            // Fall through to Nominatim fallback on non-cancellation Geocoder failure
        }

        ensureActive()

        // 2. Fallback to open Nominatim geocoding service
        try {
            val encoded = URLEncoder.encode(trimmed, "UTF-8")
            val endpoint = URL("$nominatimBaseUrl?q=$encoded&format=json&limit=1")
            val conn = (endpoint.openConnection() as HttpURLConnection).apply {
                setRequestProperty("User-Agent", USER_AGENT)
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
            }
            try {
                if (conn.responseCode == HttpURLConnection.HTTP_OK) {
                    val body = conn.inputStream.bufferedReader().use { it.readText() }
                    val array = JSONArray(body)
                    if (array.length() > 0) {
                        val first = array.getJSONObject(0)
                        val lat = first.getDouble("lat")
                        val lon = first.getDouble("lon")
                        val name = first.optString("name").ifBlank { trimmed }
                        return@withContext SearchLocationResult(name, lat, lon)
                    }
                }
            } finally {
                conn.disconnect()
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            // Return null when fallback lookup fails
        }
        null
    }

    @Suppress("DEPRECATION")
    private fun getFromLocationNameLegacy(geocoder: Geocoder, query: String): List<Address>? =
        geocoder.getFromLocationName(query, 1)
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
internal object Api33Geocoder {

    suspend fun getFromLocationName(
        geocoder: Geocoder,
        query: String
    ): List<Address>? = awaitGeocodeListener(query) { q, listener ->
        geocoder.getFromLocationName(q, 1, listener)
    }

    suspend fun awaitGeocodeListener(
        query: String,
        requestAddresses: (String, Geocoder.GeocodeListener) -> Unit
    ): List<Address>? = suspendCancellableCoroutine { continuation ->
        val resumed = AtomicBoolean(false)
        val listener = object : Geocoder.GeocodeListener {
            override fun onGeocode(addresses: List<Address>) {
                if (resumed.compareAndSet(false, true) && continuation.isActive) {
                    continuation.resume(addresses)
                }
            }

            override fun onError(errorMessage: String?) {
                if (resumed.compareAndSet(false, true) && continuation.isActive) {
                    continuation.resume(null)
                }
            }
        }
        continuation.invokeOnCancellation {
            resumed.set(true)
        }
        try {
            requestAddresses(query, listener)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            if (resumed.compareAndSet(false, true) && continuation.isActive) {
                continuation.resume(null)
            }
        }
    }
}
