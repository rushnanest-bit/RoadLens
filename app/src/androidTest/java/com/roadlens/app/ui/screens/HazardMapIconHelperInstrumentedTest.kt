package com.roadlens.app.ui.screens

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented test for HazardMapIconHelper drawing Skia Canvas pins and caching markers.
 */
@RunWith(AndroidJUnit4::class)
class HazardMapIconHelperInstrumentedTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
    }

    @Test
    fun testGetIconForClass_pothole_returnsValidIcon() {
        val icon = HazardMapIconHelper.getIconForClass(context, 3)
        assertNotNull(icon)
        // Verify caching returns same instance
        val cachedIcon = HazardMapIconHelper.getIconForClass(context, 3)
        assertSame(icon, cachedIcon)
    }

    @Test
    fun testGetIconForClass_crack_returnsValidIcon() {
        val icon = HazardMapIconHelper.getIconForClass(context, 1)
        assertNotNull(icon)
        val cachedIcon = HazardMapIconHelper.getIconForClass(context, 2)
        assertSame(icon, cachedIcon)
    }

    @Test
    fun testGetIconForClass_other_returnsValidIcon() {
        val icon = HazardMapIconHelper.getIconForClass(context, 9)
        assertNotNull(icon)
        val cachedIcon = HazardMapIconHelper.getIconForClass(context, 10)
        assertSame(icon, cachedIcon)
    }

    @Test
    fun testGetSearchPinIcon_returnsValidIcon() {
        val icon = HazardMapIconHelper.getSearchPinIcon(context)
        assertNotNull(icon)
        val cachedIcon = HazardMapIconHelper.getSearchPinIcon(context)
        assertSame(icon, cachedIcon)
    }

    @Test
    fun testGetUserLocationIcon_returnsValidIcon() {
        val icon = HazardMapIconHelper.getUserLocationIcon(context)
        assertNotNull(icon)
        val cachedIcon = HazardMapIconHelper.getUserLocationIcon(context)
        assertSame(icon, cachedIcon)
    }
}
