package com.roadlens.app.ui.navigation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests verifying top-level RoadLens bottom navigation tab definitions.
 */
class RoadLensTabTest {

    @Test
    fun entries_preserveOrderAndIncludeReviewAsFifthTab() {
        assertEquals(
            listOf(
                RoadLensTab.HOME,
                RoadLensTab.SCAN,
                RoadLensTab.MAP,
                RoadLensTab.REPORT,
                RoadLensTab.REVIEW
            ),
            RoadLensTab.entries
        )
        assertEquals("Review", RoadLensTab.REVIEW.title)
        assertTrue(RoadLensTab.REVIEW.symbol.isNotBlank())
    }
}
