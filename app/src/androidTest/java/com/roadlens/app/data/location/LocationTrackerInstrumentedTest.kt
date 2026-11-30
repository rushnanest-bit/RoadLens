package com.roadlens.app.data.location

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented test for LocationTracker lifecycle and StateFlow safety.
 */
@RunWith(AndroidJUnit4::class)
class LocationTrackerInstrumentedTest {

    private lateinit var context: Context
    private lateinit var tracker: LocationTracker

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        tracker = LocationTracker(context)
    }

    @Test
    fun testInitialState_isNull() {
        assertNull(tracker.currentLocation.value)
    }

    @Test
    fun testStartAndStopTracking_doesNotCrash() {
        // Must handle missing permission or mock location gracefully without uncaught exceptions
        tracker.startTracking()
        tracker.stopTracking()
        // If it reaches here without crash, lifecycle calls runCatching succeeded
        assertTrue(true)
    }
}
