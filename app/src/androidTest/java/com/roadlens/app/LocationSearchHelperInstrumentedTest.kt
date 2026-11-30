package com.roadlens.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.roadlens.app.ui.screens.LocationSearchHelper
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented test for LocationSearchHelper geocoding fallback.
 */
@RunWith(AndroidJUnit4::class)
class LocationSearchHelperInstrumentedTest {

    @Test
    fun testSearchLocation_emptyQueryReturnsNull() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val result = LocationSearchHelper.searchLocation(context, "")
        assertNull(result)
    }

    @Test
    fun testSearchLocation_blankQueryReturnsNull() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val result = LocationSearchHelper.searchLocation(context, "   ")
        assertNull(result)
    }
}
