package com.roadlens.app

import android.content.Context
import android.location.Address
import android.os.Build
import android.security.NetworkSecurityPolicy
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.roadlens.app.ui.screens.Api33Geocoder
import com.roadlens.app.ui.screens.LocationSearchHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException
import java.net.ServerSocket
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.seconds

/**
 * Instrumented test for LocationSearchHelper geocoding, API 29-32 / API 33+ routing,
 * cancellation safety, duplicate callback protection, and local fallback handling.
 */
@RunWith(AndroidJUnit4::class)
class LocationSearchHelperInstrumentedTest {

    private inline fun withLocalHttpServer(
        statusLine: String,
        body: String,
        requestCounter: AtomicInteger? = null,
        block: (baseUrl: String) -> Unit
    ) {
        ServerSocket(0).use { server ->
            val t = thread(start = true) {
                runCatching {
                    server.accept().use { socket ->
                        requestCounter?.incrementAndGet()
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
            try {
                block("http://127.0.0.1:${server.localPort}/search")
            } finally {
                runCatching { server.close() }
                t.join(2000)
            }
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

    @Test
    fun testSearchLocation_api29To32CompatibilityPathAndFallback() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val legacyAddress = Address(Locale.US).apply {
            featureName = "Brigade Road"
            latitude = 12.9718
            longitude = 77.6068
        }
        var legacyCalls = 0
        val api29Result = LocationSearchHelper.searchLocationInternal(
            context = context,
            query = "Brigade Road",
            sdkInt = Build.VERSION_CODES.Q,
            api33Runner = { _, _ -> fail("API 33+ path must not run on API 29"); null },
            legacyRunner = { _, _ ->
                legacyCalls++
                listOf(legacyAddress)
            }
        )
        assertEquals(1, legacyCalls)
        assertEquals("Brigade Road", api29Result?.title)
        assertEquals(12.9718, api29Result!!.latitude, 0.0001)

        withLocalHttpServer(
            "200 OK",
            """[{"lat":"12.9352","lon":"77.6245","name":"Koramangala"}]"""
        ) { url ->
            val api32Fallback = LocationSearchHelper.searchLocationInternal(
                context = context,
                query = "Koramangala",
                sdkInt = Build.VERSION_CODES.S_V2,
                api33Runner = { _, _ -> fail("API 33+ path must not run on API 32"); null },
                legacyRunner = { _, _ -> throw IOException("Legacy Geocoder offline") },
                nominatimBaseUrl = url
            )
            assertEquals("Koramangala", api32Fallback?.title)
            assertEquals(12.9352, api32Fallback!!.latitude, 0.0001)
        }
    }

    @Test
    fun testSearchLocation_api33AsyncCallbackSuccessEmptyAndErrorFallback() = runBlocking {
        assertTrue(
            "Expected API 33+ test device",
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val context = ApplicationProvider.getApplicationContext<Context>()
            val asyncAddress = Address(Locale.US).apply {
                featureName = "Indiranagar"
                latitude = 12.9784
                longitude = 77.6408
            }

            // 1. Async onGeocode success on background thread
            val success = LocationSearchHelper.searchLocationInternal(
                context = context,
                query = "Indiranagar",
                sdkInt = Build.VERSION_CODES.TIRAMISU,
                api33Runner = { _, q ->
                    Api33Geocoder.awaitGeocodeListener(q) { _, listener ->
                        thread(start = true) {
                            Thread.sleep(20)
                            listener.onGeocode(listOf(asyncAddress))
                        }
                    }
                },
                legacyRunner = { _, _ -> fail("Legacy path must not run on API 33+"); null }
            )
            assertEquals("Indiranagar", success?.title)
            assertEquals(12.9784, success!!.latitude, 0.0001)

            // 2. Async onGeocode(emptyList()) falls back to Nominatim
            withLocalHttpServer(
                "200 OK",
                """[{"lat":"12.9279","lon":"77.6271","name":"HSR Layout"}]"""
            ) { url ->
                val emptyFallback = LocationSearchHelper.searchLocationInternal(
                    context = context,
                    query = "HSR Layout",
                    sdkInt = Build.VERSION_CODES.TIRAMISU,
                    api33Runner = { _, q ->
                        Api33Geocoder.awaitGeocodeListener(q) { _, listener ->
                            thread(start = true) { listener.onGeocode(emptyList()) }
                        }
                    },
                    nominatimBaseUrl = url
                )
                assertEquals("HSR Layout", emptyFallback?.title)
            }

            // 3. Async onError falls back to Nominatim
            withLocalHttpServer(
                "200 OK",
                """[{"lat":"12.9698","lon":"77.7500","name":"Whitefield"}]"""
            ) { url ->
                val errorFallback = LocationSearchHelper.searchLocationInternal(
                    context = context,
                    query = "Whitefield",
                    sdkInt = Build.VERSION_CODES.TIRAMISU,
                    api33Runner = { _, q ->
                        Api33Geocoder.awaitGeocodeListener(q) { _, listener ->
                            thread(start = true) { listener.onError("Backend unavailable") }
                        }
                    },
                    nominatimBaseUrl = url
                )
                assertEquals("Whitefield", errorFallback?.title)
            }

            // 4. Synchronous exception from requestAddresses falls back to Nominatim
            withLocalHttpServer(
                "200 OK",
                """[{"lat":"13.0358","lon":"77.5970","name":"Hebbal"}]"""
            ) { url ->
                val syncThrowFallback = LocationSearchHelper.searchLocationInternal(
                    context = context,
                    query = "Hebbal",
                    sdkInt = Build.VERSION_CODES.TIRAMISU,
                    api33Runner = { _, q ->
                        Api33Geocoder.awaitGeocodeListener(q) { _, _ ->
                            throw IllegalArgumentException("Invalid query")
                        }
                    },
                    nominatimBaseUrl = url
                )
                assertEquals("Hebbal", syncThrowFallback?.title)
            }
        }
    }

    @Test
    fun testSearchLocation_api33DuplicateCallbackProtection() = runBlocking {
        assertTrue(
            "Expected API 33+ test device",
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val first = Address(Locale.US).apply {
                featureName = "First Match"
                latitude = 12.90
                longitude = 77.50
            }
            val second = Address(Locale.US).apply {
                featureName = "Second Match"
                latitude = 13.10
                longitude = 77.70
            }

            // Duplicate onGeocode -> keeps first, ignores second
            val dupGeocode = Api33Geocoder.awaitGeocodeListener("q") { _, listener ->
                listener.onGeocode(listOf(first))
                listener.onGeocode(listOf(second))
            }
            assertEquals("First Match", dupGeocode?.single()?.featureName)

            // onGeocode followed by onError -> keeps first, ignores onError
            val geocodeThenError = Api33Geocoder.awaitGeocodeListener("q") { _, listener ->
                listener.onGeocode(listOf(first))
                listener.onError("Late error")
            }
            assertEquals("First Match", geocodeThenError?.single()?.featureName)

            // onError followed by onGeocode -> keeps null from onError, ignores late onGeocode
            val errorThenGeocode = Api33Geocoder.awaitGeocodeListener("q") { _, listener ->
                listener.onError("Early error")
                listener.onGeocode(listOf(second))
            }
            assertNull(errorThenGeocode)
        }
    }

    @Test
    fun testSearchLocation_cancellationPropagatesAndSkipsFallbackAndIgnoresLateCallback() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()

        // 1. Direct CancellationException in geocodeLookup must propagate and never call Nominatim
        val directFallbackCalls = AtomicInteger(0)
        withLocalHttpServer("200 OK", """[{"lat":"12.0","lon":"77.0","name":"ShouldNotHit"}]""", directFallbackCalls) { url ->
            var caughtCancel = false
            try {
                LocationSearchHelper.searchLocationWithProviders(
                    query = "Cancel Direct",
                    geocodeLookup = { throw CancellationException("Cancelled") },
                    nominatimBaseUrl = url
                )
            } catch (_: CancellationException) {
                caughtCancel = true
            }
            assertTrue(caughtCancel)
        }
        assertEquals(0, directFallbackCalls.get())

        // 2. Cancelling suspended API 33+ GeocodeListener wait must not hit Nominatim and ignores late callback
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val nominatimCalls = AtomicInteger(0)
            val listenerRegistered = CompletableDeferred<android.location.Geocoder.GeocodeListener>()
            val finishedWithException = CompletableDeferred<Throwable?>()

            withLocalHttpServer("200 OK", """[{"lat":"12.0","lon":"77.0","name":"ShouldNotHit"}]""", nominatimCalls) { url ->
                val job = launch {
                    try {
                        LocationSearchHelper.searchLocationInternal(
                            context = context,
                            query = "Cancel Suspended",
                            sdkInt = Build.VERSION_CODES.TIRAMISU,
                            api33Runner = { _, q ->
                                Api33Geocoder.awaitGeocodeListener(q) { _, listener ->
                                    listenerRegistered.complete(listener)
                                }
                            },
                            nominatimBaseUrl = url
                        )
                        finishedWithException.complete(null)
                    } catch (t: Throwable) {
                        finishedWithException.complete(t)
                    }
                }

                val capturedListener = withTimeout(2.seconds) { listenerRegistered.await() }
                job.cancel()
                job.join()

                val lateAddress = Address(Locale.US).apply {
                    featureName = "Late"
                    latitude = 12.5
                    longitude = 77.5
                }
                // Late callbacks after cancellation must not throw
                capturedListener.onGeocode(listOf(lateAddress))
                capturedListener.onError("Late error after cancel")

                assertTrue(finishedWithException.await() is CancellationException)
            }
            assertEquals(0, nominatimCalls.get())
        }
    }
}
