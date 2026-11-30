package com.roadlens.app.ui.screens

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented test for RoadMapStyle builder.
 */
@RunWith(AndroidJUnit4::class)
class RoadMapStyleInstrumentedTest {

    @Test
    fun testRoadMapStyle_voyagerUri() {
        assertNotNull(RoadMapStyle.VOYAGER_STYLE_URI)
        val builder = RoadMapStyle.createStyleBuilder()
        assertNotNull(builder)
    }

    @Test
    fun testRoadMapStyle_customUri() {
        val customBuilder = RoadMapStyle.createStyleBuilder("https://example.com/custom-style.json")
        assertNotNull(customBuilder)
    }
}
