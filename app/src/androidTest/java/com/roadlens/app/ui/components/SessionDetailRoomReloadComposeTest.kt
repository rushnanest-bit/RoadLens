package com.roadlens.app.ui.components

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.room.Room
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.roadlens.app.data.local.RoadLensDatabase
import com.roadlens.app.data.repository.RoadInspectionRepository
import com.roadlens.app.domain.model.RoadDetection
import com.roadlens.app.ui.ComposeSemanticsTestHelper
import com.roadlens.app.ui.theme.RoadLensTheme
import com.roadlens.app.ui.viewmodel.ReportViewModel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Room persistence and database close/reopen reload test for [SessionDetailDialog].
 * Strictly under 200 lines per project engineering rules.
 */
@RunWith(AndroidJUnit4::class)
class SessionDetailRoomReloadComposeTest {

    @get:Rule
    val activityRule = ActivityScenarioRule(ComponentActivity::class.java)

    @Test
    fun roomPersistenceAndRestartReload_displaysPersistedSessionDetailTelemetry() {
        val dbName = "p13_reload_${System.nanoTime()}.db"
        lateinit var appContext: android.content.Context
        var savedSessionId = ""

        activityRule.scenario.onActivity { activity ->
            appContext = activity.applicationContext
            appContext.deleteDatabase(dbName)
            val db1 = Room.databaseBuilder(appContext, RoadLensDatabase::class.java, dbName)
                .allowMainThreadQueries()
                .build()
            runBlocking {
                val repo1 = RoadInspectionRepository(db1)
                savedSessionId = repo1.startSession(
                    vehicleLabel = "RELOAD-88",
                    routeLabel = "MG Road",
                    sourceMode = "CAMERA",
                    startLocation = "Gate 1",
                    operatorLabel = "Operator Maya"
                )
                val det1 = RoadDetection(3, "Pothole (D40)", 0.94f, 10f, 10f, 50f, 50f, 640, 480)
                val det2 = RoadDetection(0, "Longitudinal Crack (D00)", 0.81f, 20f, 20f, 60f, 60f, 640, 480)
                repo1.recordDetections(savedSessionId, listOf(det1, det2), 1_700_000_020_000L, 12.9716, 77.5946, 5f, gpsTimestampMs = 1_700_000_020_000L)
                val insertedEvents = repo1.getEventsForSession(savedSessionId).first()
                repo1.updateReview(insertedEvents[1].eventId, "DISMISSED", notes = "Shadow")
                repo1.finishSessionWithTelemetry(
                    sessionId = savedSessionId,
                    distanceM = 1_500f,
                    validGpsFixCount = 18,
                    totalAnalyzedFrames = 40,
                    stopLocation = "Sector 9"
                )
            }
            db1.close()
        }

        // Reopen database with fresh repository and ViewModel to simulate app restart
        var db2: RoadLensDatabase? = null
        try {
            activityRule.scenario.onActivity { activity ->
                val reopenedDb = Room.databaseBuilder(appContext, RoadLensDatabase::class.java, dbName)
                    .allowMainThreadQueries()
                    .build()
                db2 = reopenedDb
                val repo2 = RoadInspectionRepository(reopenedDb)
                val vm2 = ReportViewModel(repo2)
                val reloadedSession = runBlocking { repo2.getSessionById(savedSessionId)!! }
                vm2.selectSession(reloadedSession)

                activity.setContent {
                    RoadLensTheme {
                        val detail by vm2.selectedSessionDetail.collectAsState()
                        detail?.let { d -> SessionDetailDialog(detail = d, onDismiss = {}) }
                    }
                }
            }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "RELOAD-88"))
            activityRule.scenario.onActivity {
                assertTrue(ComposeSemanticsTestHelper.hasText("COMPLETED"))
                assertTrue(ComposeSemanticsTestHelper.hasText("Gate 1 → Sector 9"))
                assertTrue(ComposeSemanticsTestHelper.hasText("Operator Maya"))
                assertTrue(ComposeSemanticsTestHelper.hasText("MG Road"))
                assertTrue(ComposeSemanticsTestHelper.hasText("1.50 km"))
                assertTrue(ComposeSemanticsTestHelper.hasText("40 frames"))
                assertTrue(ComposeSemanticsTestHelper.hasText("18 GPS fixes"))
                assertTrue(ComposeSemanticsTestHelper.hasText("1 active"))
                assertTrue(ComposeSemanticsTestHelper.hasText("1 dismissed"))
                assertTrue(ComposeSemanticsTestHelper.hasText("1 hazard"))
                assertTrue(ComposeSemanticsTestHelper.hasText("0.7 / km"))
            }
        } finally {
            db2?.close()
            appContext.deleteDatabase(dbName)
        }
    }
}
