package com.roadlens.app.ui.components

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.room.Room
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.roadlens.app.data.local.RoadLensDatabase
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ReviewActionEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import com.roadlens.app.data.repository.RoadInspectionRepository
import com.roadlens.app.ui.ComposeSemanticsTestHelper
import com.roadlens.app.ui.screens.ReviewScreen
import com.roadlens.app.ui.theme.RoadLensTheme
import com.roadlens.app.ui.viewmodel.ReviewUiState
import com.roadlens.app.ui.viewmodel.ReviewViewModel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented Compose tests for Stage 2B: classification relabelling/reverting,
 * severity assignment/clearing, reviewer notes editing/clearing, chronological audit
 * timeline, and saving-state duplicate prevention.
 */
@RunWith(AndroidJUnit4::class)
class ReviewControlsAndTimelineComposeTest {

    @get:Rule
    val activityRule = ActivityScenarioRule(ComponentActivity::class.java)

    @Test
    fun stage2b_relabelRevertSeverityNotesAndChronologicalTimeline_persistAndUpdateReactively() {
        lateinit var db: RoadLensDatabase
        lateinit var reviewVm: ReviewViewModel

        activityRule.scenario.onActivity { activity ->
            db = Room.inMemoryDatabaseBuilder(activity, RoadLensDatabase::class.java)
                .allowMainThreadQueries()
                .build()
            runBlocking {
                db.scanSessionDao().insertSession(ScanSessionEntity("s-2b", "Fleet-12", "NH-75", 1000L))
                db.detectionEventDao().insertEvents(
                    listOf(
                        DetectionEventEntity(
                            eventId = 1L, sessionId = "s-2b", capturedAt = 2000L,
                            classId = 0, className = "Longitudinal Crack (D00)", confidence = 0.88f,
                            left = 10f, top = 10f, right = 60f, bottom = 60f, reviewStatus = "PENDING"
                        )
                    )
                )
            }
            reviewVm = ReviewViewModel(RoadInspectionRepository(db))
            activity.setContent {
                RoadLensTheme {
                    ReviewScreen(viewModel = reviewVm)
                }
            }
        }

        try {
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Pending (1)"))
            activityRule.scenario.onActivity {
                assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Longitudinal Crack (D00)"))
            }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Classification Correction"))
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "No review actions recorded yet."))

            // 1. Relabel D00 -> D40 -> D20 -> Revert to AI (D00), preserving original YOLO fields
            activityRule.scenario.onActivity { assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("D40 – Pothole")) }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Classification changed from D00 to D40."))
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Revert to AI (D00)"))

            activityRule.scenario.onActivity { assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("D20 – Alligator Crack")) }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Classification changed from D40 to D20."))

            activityRule.scenario.onActivity { assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Revert to AI (D00)")) }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Classification changed from D20 to D00."))
            assertTrue(ComposeSemanticsTestHelper.waitUntilTextGone(activityRule, "Revert to AI (D00)"))

            runBlocking {
                val ev = db.detectionEventDao().getEventById(1L)!!
                assertEquals(0, ev.classId)
                assertEquals("Longitudinal Crack (D00)", ev.className)
                assertEquals(0.88f, ev.confidence, 0.0001f)
                assertEquals(0, ev.finalClassId)
            }

            // 2. Severity: assign MEDIUM -> change to HIGH -> Clear Severity
            activityRule.scenario.onActivity { assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("MEDIUM")) }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Severity assigned: MEDIUM."))
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Clear Severity"))

            activityRule.scenario.onActivity { assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("HIGH")) }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Severity changed from MEDIUM to HIGH."))

            activityRule.scenario.onActivity { assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Clear Severity")) }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Severity cleared (was HIGH)."))
            assertTrue(ComposeSemanticsTestHelper.waitUntilTextGone(activityRule, "Clear Severity"))
            runBlocking { assertNull(db.detectionEventDao().getEventById(1L)?.severity) }

            // 3. Notes: add -> edit -> clear, preserving status & class
            activityRule.scenario.onActivity {
                assertTrue(ComposeSemanticsTestHelper.setTextAtIndex(0, "Edge spalling"))
            }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Edge spalling"))
            activityRule.scenario.onActivity { assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Save Notes")) }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Note saved: \"Edge spalling\""))

            activityRule.scenario.onActivity {
                assertTrue(ComposeSemanticsTestHelper.setTextAtIndex(0, "Urgent patch"))
            }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Urgent patch"))
            activityRule.scenario.onActivity { assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Save Notes")) }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Note saved: \"Urgent patch\""))

            activityRule.scenario.onActivity { assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Clear Notes")) }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Reviewer notes cleared."))
            runBlocking {
                val ev = db.detectionEventDao().getEventById(1L)!!
                assertNull(ev.notes)
                assertEquals("PENDING", ev.reviewStatus)
            }

            // 4. Confirm defect and verify chronological ordering (D00->D40 appears above Defect confirmed)
            activityRule.scenario.onActivity { assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Confirm Defect")) }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Defect confirmed."))
            activityRule.scenario.onActivity {
                val firstNode = ComposeSemanticsTestHelper.findNodeWithText("Classification changed from D00 to D40.")!!
                val lastNode = ComposeSemanticsTestHelper.findNodeWithText("Defect confirmed.")!!
                assertTrue(firstNode.positionInRoot.y < lastNode.positionInRoot.y)
                assertTrue(ComposeSemanticsTestHelper.hasText("10 events"))
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun stage2b_controlsDisabledWhileSaving_andAuditTimelineFormatsAllActionTypes() {
        var relabelClicks = 0
        var severityClicks = 0
        var saveNotesClicks = 0
        val sample = DetectionEventEntity(
            eventId = 2L, sessionId = "s-2b", capturedAt = 2000L,
            classId = 0, className = "Longitudinal Crack (D00)", confidence = 0.85f,
            left = 10f, top = 10f, right = 50f, bottom = 50f,
            reviewStatus = "DISMISSED", severity = "LOW", notes = "Existing note"
        )
        val actions = listOf(
            ReviewActionEntity(3L, 2L, "DISMISSED", 0, "Longitudinal Crack (D00)", 0, "Longitudinal Crack (D00)", "Lead", 3000L),
            ReviewActionEntity(1L, 2L, "REOPENED", 0, "Longitudinal Crack (D00)", 0, "Longitudinal Crack (D00)", "Lead", 1000L)
        )

        activityRule.scenario.onActivity { activity ->
            activity.setContent {
                RoadLensTheme {
                    ReviewDetailSheet(
                        uiState = ReviewUiState(selectedEvent = sample, auditHistory = actions, isSaving = true),
                        onDismiss = {},
                        onConfirm = {},
                        onDismissDetection = {},
                        onReopen = {},
                        onClearMessages = {},
                        onRelabel = { relabelClicks++ },
                        onAssignSeverity = { severityClicks++ },
                        onUpdateNotes = { saveNotesClicks++ }
                    )
                }
            }
        }

        assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Defect Dismissed"))
        activityRule.scenario.onActivity {
            assertTrue(hasDisabledAncestor("D40 – Pothole"))
            assertTrue(hasDisabledAncestor("HIGH"))
            assertTrue(hasDisabledAncestor("Clear Severity"))
            assertTrue(hasDisabledAncestor("Save Notes"))
            assertTrue(hasDisabledAncestor("Clear Notes"))
            ComposeSemanticsTestHelper.clickNodeWithText("D40 – Pothole")
            ComposeSemanticsTestHelper.clickNodeWithText("HIGH")
            // Chronological order: REOPENED (1000L) before DISMISSED (3000L)
            val reopenNode = ComposeSemanticsTestHelper.findNodeWithText("Defect reopened for review.")!!
            val dismissNode = ComposeSemanticsTestHelper.findNodeWithText("Defect dismissed.")!!
            assertTrue(reopenNode.positionInRoot.y < dismissNode.positionInRoot.y)
            assertTrue(ComposeSemanticsTestHelper.hasText("Reviewer: Lead"))
        }
        assertEquals(0, relabelClicks)
        assertEquals(0, severityClicks)
        assertEquals(0, saveNotesClicks)
    }

    private fun hasDisabledAncestor(text: String): Boolean {
        var current = ComposeSemanticsTestHelper.findNodeWithText(text)
        while (current != null) {
            if (current.config.contains(SemanticsProperties.Disabled)) return true
            current = current.parent
        }
        return false
    }
}
