package com.roadlens.app

import android.content.Context
import android.location.Address
import android.security.NetworkSecurityPolicy
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.roadlens.app.ui.screens.LocationSearchHelper
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException
import java.net.ServerSocket
import java.util.Locale
import kotlin.concurrent.thread

/**
 * Instrumented test for LocationSearchHelper geocoding and local fallback handling.
 */
@RunWith(AndroidJUnit4::class)
class LocationSearchHelperInstrumentedTest {

    private inline fun withLocalHttpServer(statusLine: String, body: String, block: (baseUrl: String) -> Unit) {
        ServerSocket(0).use { server ->
            val t = thread(start = true) {
                runCatching {
                    server.accept().use { socket ->
                        val reader = socket.getInputStream().bufferedReader()
                        var line = reader.readLine()
                        while (!line.isNullOrEmpty()) {
                            line = reader.readLine()
                        }
                        val bodyBytes = body.toByteArray(Charsets.UTF_8)
                        val headers = "HTTP/1.1 $statusLine\r\nContent-Type: application/json\r\nContent-Length: ${bodyBytes.size}\r\nConnection: close\r\n\r\n"
                        socket.getOutputStream().apply {
                            write(headers.toByteArray(Charsets.UTF_8))
                            write(bodyBytes)
                            flush()
                        }
                    }
                }
            }
            block("http://127.0.0.1:${server.localPort}/search")
            t.join(2000)
        }
    }

    @Test
    fun testSearchLocation_emptyQueryReturnsNull() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertNull(LocationSearchHelper.searchLocation(context, ""))
    }

    @Test
    fun testSearchLocation_blankQueryReturnsNull() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertNull(LocationSearchHelper.searchLocation(context, "   "))
    }

    @Test
    fun testSearchLocation_geocoderSuccessWithFeatureName() = runBlocking {
        val address = Address(Locale.US).apply {
            featureName = "MG Road"
            latitude = 12.9716
            longitude = 77.5946
        }
        val result = LocationSearchHelper.searchLocationWithProviders(
            query = "  MG Road  ",
            geocodeLookup = { listOf(address) }
        )
        assertNotNull(result)
        assertEquals("MG Road", result?.title)
        assertEquals(12.9716, result!!.latitude, 0.0001)
        assertEquals(77.5946, result.longitude, 0.0001)
    }

    @Test
    fun testSearchLocation_geocoderLabelFallbacks() = runBlocking {
        val localityOnly = Address(Locale.US).apply {
            locality = "Bengaluru"
            latitude = 12.97
            longitude = 77.59
        }
        val subAdminOnly = Address(Locale.US).apply {
            subAdminArea = "Bengaluru Urban"
            latitude = 12.98
            longitude = 77.60
        }
        val noLabels = Address(Locale.US).apply {
            latitude = 12.99
            longitude = 77.61
        }

        val r1 = LocationSearchHelper.searchLocationWithProviders("q1", { listOf(localityOnly) })
        val r2 = LocationSearchHelper.searchLocationWithProviders("q2", { listOf(subAdminOnly) })
        val r3 = LocationSearchHelper.searchLocationWithProviders(" Custom Query ", { listOf(noLabels) })

        assertEquals("Bengaluru", r1?.title)
        assertEquals("Bengaluru Urban", r2?.title)
        assertEquals("Custom Query", r3?.title)
    }

    @Test
    fun testSearchLocation_geocoderEmptyNullOrMissingCoords_usesLocalFallback() = runBlocking {
        assertTrue(NetworkSecurityPolicy.getInstance().isCleartextTrafficPermitted("127.0.0.1"))
        assertFalse(NetworkSecurityPolicy.getInstance().isCleartextTrafficPermitted("example.com"))

        val missingLat = Address(Locale.US).apply { longitude = 77.59 }
        val missingLon = Address(Locale.US).apply { latitude = 12.97 }

        withLocalHttpServer(
            "200 OK",
            """[{"lat":"13.0827","lon":"80.2707","name":"Chennai Central"}]"""
        ) { url ->
            val fromEmpty = LocationSearchHelper.searchLocationWithProviders("Chennai", { emptyList() }, url)
            assertEquals("Chennai Central", fromEmpty?.title)
            assertEquals(13.0827, fromEmpty!!.latitude, 0.0001)
        }

        withLocalHttpServer(
            "200 OK",
            """[{"lat":"12.9141","lon":"74.8560","name":""}]"""
        ) { url ->
            val fromNull = LocationSearchHelper.searchLocationWithProviders("Mangalore", { null }, url)
            assertEquals("Mangalore", fromNull?.title)
            assertEquals(12.9141, fromNull!!.latitude, 0.0001)
        }

        withLocalHttpServer("200 OK", "[]") { url ->
            assertNull(LocationSearchHelper.searchLocationWithProviders("Test", { listOf(missingLat) }, url))
        }

        withLocalHttpServer("200 OK", "[]") { url ->
            assertNull(LocationSearchHelper.searchLocationWithProviders("Test", { listOf(missingLon) }, url))
        }
    }

    @Test
    fun testSearchLocation_geocoderExceptionAndHttpErrorHandledGracefully() = runBlocking {
        withLocalHttpServer("500 Internal Server Error", "error") { url ->
            val result = LocationSearchHelper.searchLocationWithProviders(
                query = "Unknown Place",
                geocodeLookup = { throw IOException("Geocoder offline") },
                nominatimBaseUrl = url
            )
            assertNull(result)
        }

        withLocalHttpServer("200 OK", "not-valid-json") { url ->
            val result = LocationSearchHelper.searchLocationWithProviders(
                query = "Bad Json",
                geocodeLookup = { null },
                nominatimBaseUrl = url
            )
            assertNull(result)
        }
    }
}
