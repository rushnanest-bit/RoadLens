package com.roadlens.app.ui.navigation

import androidx.compose.runtime.saveable.SaverScope
import com.roadlens.app.ui.RoadLensTabSaver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests verifying top-level RoadLens bottom navigation tab definitions and state restoration.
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

    @Test
    fun fromSavedName_restoresAllTabsAndFallsBackSafelyToHomeOnMissingOrInvalidValues() {
        RoadLensTab.entries.forEach { tab ->
            assertEquals(tab, RoadLensTab.fromSavedName(tab.name))
        }
        assertEquals(RoadLensTab.HOME, RoadLensTab.fromSavedName(null))
        assertEquals(RoadLensTab.HOME, RoadLensTab.fromSavedName(""))
        assertEquals(RoadLensTab.HOME, RoadLensTab.fromSavedName("UNKNOWN_TAB"))
        assertEquals(RoadLensTab.HOME, RoadLensTab.fromSavedName("map"))
    }

    @Test
    fun roadLensTabSaver_savesEnumNameAndRestoresSafely() {
        val scope = SaverScope { true }
        RoadLensTab.entries.forEach { tab ->
            val saved = with(RoadLensTabSaver) { scope.save(tab) }
            assertEquals(tab.name, saved)
            assertEquals(tab, RoadLensTabSaver.restore(saved!!))
        }
        assertEquals(RoadLensTab.HOME, RoadLensTabSaver.restore("CORRUPTED_TAB"))
    }
}
