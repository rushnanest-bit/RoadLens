package com.roadlens.app.ui.components

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import com.roadlens.app.domain.model.SessionDetailReport
import com.roadlens.app.ui.ComposeSemanticsTestHelper
import com.roadlens.app.ui.theme.RoadLensTheme
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Compose UI tests for [SessionDetailDialog] telemetry completeness, fallbacks, and compact scrolling.
 * Strictly under 200 lines per project engineering rules.
 */
@RunWith(AndroidJUnit4::class)
class SessionDetailDialogComposeTest {

    @get:Rule
    val activityRule = ActivityScenarioRule(ComponentActivity::class.java)

    private fun event(id: Long, sid: String, classId: Int = 3, name: String = "Pothole (D40)", status: String = "PENDING") =
        DetectionEventEntity(
            eventId = id, sessionId = sid, capturedAt = 1_700_000_010_000L + id * 1000L,
            classId = classId, className = name, confidence = 0.89f,
            left = 10f, top = 10f, right = 50f, bottom = 50f,
            latitude = 12.97160, longitude = 77.59460, reviewStatus = status
        )

    @Test
    fun completedSessionWithFullTelemetryAndDismissedFinding_rendersAllFieldsCorrectly() {
        val session = ScanSessionEntity(
            sessionId = "s-full", vehicleLabel = "TRUCK-77", routeLabel = "NH-44 Express",
            startedAt = 1_700_000_000_000L, endedAt = 1_700_003_665_000L, status = "COMPLETED",
            distanceM = 2_000f, startLocation = "Depot A", stopLocation = null,
            operatorLabel = "Driver Arjun", validGpsFixCount = 35, totalAnalyzedFrames = 110
        )
        val events = listOf(
            event(1L, "s-full", 3, "Pothole (D40)", "CONFIRMED"),
            event(2L, "s-full", 0, "Longitudinal Crack (D00)", "DISMISSED")
        )
        val detail = SessionDetailReport.from(session, events)

        activityRule.scenario.onActivity { activity ->
            activity.setContent {
                RoadLensTheme {
                    SessionDetailDialog(detail = detail, onDismiss = {})
                }
            }
        }
        assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "TRUCK-77"))
        activityRule.scenario.onActivity {
            assertTrue(ComposeSemanticsTestHelper.hasText("COMPLETED"))
            assertTrue(ComposeSemanticsTestHelper.hasText("Depot A → Not provided"))
            assertFalse(ComposeSemanticsTestHelper.hasText("In progress"))
            assertTrue(ComposeSemanticsTestHelper.hasText("NH-44 Express"))
            assertTrue(ComposeSemanticsTestHelper.hasText("Driver Arjun"))
            assertTrue(ComposeSemanticsTestHelper.hasText("1h 01m 05s"))
            assertTrue(ComposeSemanticsTestHelper.hasText(detail.formattedStartedAt))
            assertTrue(ComposeSemanticsTestHelper.hasText(detail.formattedEndedAt))
            assertTrue(ComposeSemanticsTestHelper.hasText("2.00 km"))
            assertTrue(ComposeSemanticsTestHelper.hasText("0.5 / km"))
            assertTrue(ComposeSemanticsTestHelper.hasText("110 frames"))
            assertTrue(ComposeSemanticsTestHelper.hasText("35 GPS fixes"))
            assertTrue(ComposeSemanticsTestHelper.hasText("1 active"))
            assertTrue(ComposeSemanticsTestHelper.hasText("1 dismissed"))
            assertTrue(ComposeSemanticsTestHelper.hasText("1 hazard"))
            assertTrue(ComposeSemanticsTestHelper.hasText("Pothole (D40)"))
            assertTrue(ComposeSemanticsTestHelper.hasText("Longitudinal Crack (D00)"))
            assertTrue(ComposeSemanticsTestHelper.hasText("DISMISSED"))
        }
    }

    @Test
    fun zeroTelemetryAndMissingOptionals_renderExplicitZeroesAndFallbacks() {
        val zeroActiveSufficientDist = ScanSessionEntity(
            sessionId = "s-zero", vehicleLabel = "VAN-03", routeLabel = "  ",
            startedAt = 1_700_000_000_000L, endedAt = null, status = "PAUSED",
            distanceM = 500f, operatorLabel = null, validGpsFixCount = 0, totalAnalyzedFrames = 0
        )
        val zeroAll = zeroActiveSufficientDist.copy(sessionId = "s-zero-dist", distanceM = 0f, status = "COMPLETED", endedAt = 1_700_000_045_000L)
        val stateHolder = androidx.compose.runtime.mutableStateOf(SessionDetailReport.from(zeroActiveSufficientDist, emptyList()))

        activityRule.scenario.onActivity { activity ->
            activity.setContent {
                RoadLensTheme {
                    SessionDetailDialog(detail = stateHolder.value, onDismiss = {})
                }
            }
        }
        assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "PAUSED"))
        activityRule.scenario.onActivity {
            assertTrue(ComposeSemanticsTestHelper.hasText("0 frames"))
            assertTrue(ComposeSemanticsTestHelper.hasText("0 GPS fixes"))
            assertTrue(ComposeSemanticsTestHelper.hasText("500 m"))
            assertTrue(ComposeSemanticsTestHelper.hasText("0.0 / km"))
            assertTrue(ComposeSemanticsTestHelper.hasText("Not provided"))
            assertTrue(ComposeSemanticsTestHelper.hasText("In progress"))
            assertTrue(ComposeSemanticsTestHelper.hasText("0 active"))
            assertTrue(ComposeSemanticsTestHelper.hasText("0 dismissed"))
            assertTrue(ComposeSemanticsTestHelper.hasText("0 hazards"))
        }

        stateHolder.value = SessionDetailReport.from(zeroAll, emptyList())
        assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "0 m"))
        activityRule.scenario.onActivity {
            assertTrue(ComposeSemanticsTestHelper.hasText("N/A"))
            assertTrue(ComposeSemanticsTestHelper.hasText("45s"))
            assertTrue(ComposeSemanticsTestHelper.hasText("Origin → Not provided"))
        }
    }

    @Test
    fun compactHeightWithManyDetections_scrollsFullDialogAndPreservesActions() {
        val session = ScanSessionEntity(
            sessionId = "s-scroll", vehicleLabel = "SCROLL-01", routeLabel = "Outer Loop",
            startedAt = 1_700_000_000_000L, endedAt = 1_700_000_120_000L, status = "COMPLETED",
            distanceM = 1_000f, validGpsFixCount = 10, totalAnalyzedFrames = 20
        )
        val events = (1..20).map { idx -> event(idx.toLong(), "s-scroll", 3, "Hazard-$idx") }
        val detail = SessionDetailReport.from(session, events)
        var dismissed = false
        var exportedCsv = false
        var deleted = false

        activityRule.scenario.onActivity { activity ->
            activity.setContent {
                RoadLensTheme {
                    SessionDetailDialog(
                        detail = detail,
                        onDismiss = { dismissed = true },
                        onExportCsv = { exportedCsv = true },
                        onDeleteSession = { deleted = true },
                        maxContentHeight = 200.dp
                    )
                }
            }
        }
        assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "SESSION OVERVIEW"))
        activityRule.scenario.onActivity {
            val scrollNode = ComposeSemanticsTestHelper.collectAllSemanticsNodes()
                .firstOrNull { it.config.getOrNull(SemanticsActions.ScrollToIndex) != null }
            assertNotNull("Expected scrollable LazyColumn in SessionDetailDialog", scrollNode)
            val scrolled = scrollNode!!.config.getOrNull(SemanticsActions.ScrollToIndex)?.action?.invoke(22) == true
            assertTrue("Expected ScrollToIndex to succeed", scrolled)
        }
        assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Hazard-20"))
        activityRule.scenario.onActivity {
            assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Delete Session"))
            assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Export Report"))
        }
        assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Export as CSV"))
        activityRule.scenario.onActivity {
            assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Export as CSV"))
        }
        assertTrue(ComposeSemanticsTestHelper.waitUntilTextGone(activityRule, "Export as CSV"))
        activityRule.scenario.onActivity {
            assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Close"))
        }
        ComposeSemanticsTestHelper.waitForIdle()
        assertTrue(deleted)
        assertTrue(exportedCsv)
        assertTrue(dismissed)
    }
}
