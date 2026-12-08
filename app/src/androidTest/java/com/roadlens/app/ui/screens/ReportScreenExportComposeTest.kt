package com.roadlens.app.ui.screens

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.room.Room
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.roadlens.app.data.local.RoadLensDatabase
import com.roadlens.app.data.local.entity.ScanSessionEntity
import com.roadlens.app.data.repository.RoadInspectionRepository
import com.roadlens.app.ui.ComposeSemanticsTestHelper
import com.roadlens.app.ui.theme.RoadLensTheme
import com.roadlens.app.ui.viewmodel.ReportViewModel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException

/**
 * Instrumented Compose tests verifying P1.4 export error dialog display/dismissal
 * and zero-detection session export behavior on [ReportScreen].
 */
@RunWith(AndroidJUnit4::class)
class ReportScreenExportComposeTest {

    @get:Rule
    val activityRule = ActivityScenarioRule(ComponentActivity::class.java)

    @Test
    fun testReportScreen_exportFailureShowsDismissibleErrorDialog() {
        lateinit var db: RoadLensDatabase
        activityRule.scenario.onActivity { activity ->
            db = Room.inMemoryDatabaseBuilder(activity, RoadLensDatabase::class.java)
                .allowMainThreadQueries()
                .build()
            runBlocking {
                db.scanSessionDao().insertSession(
                    ScanSessionEntity("err-1", "Patrol-Err", "Route E", 1000L, 4000L, "COMPLETED")
                )
            }
            val vm = ReportViewModel(RoadInspectionRepository(db))
            activity.setContent {
                RoadLensTheme {
                    ReportScreen(
                        viewModel = vm,
                        onShareCsv = { _, _, _ -> throw IOException("No share target available") }
                    )
                }
            }
        }

        try {
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Patrol-Err"))
            activityRule.scenario.onActivity {
                assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Export"))
            }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Export as CSV"))
            activityRule.scenario.onActivity {
                assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Export as CSV"))
            }

            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Export Failed"))
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "No share target available"))
            activityRule.scenario.onActivity {
                assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Dismiss"))
            }
            assertTrue(ComposeSemanticsTestHelper.waitUntilTextGone(activityRule, "Export Failed"))
        } finally {
            db.close()
        }
    }

    @Test
    fun testReportScreen_zeroDetectionSessionExportsSummaryAndEventHeader() {
        lateinit var db: RoadLensDatabase
        var capturedCsv: String? = null

        activityRule.scenario.onActivity { activity ->
            db = Room.inMemoryDatabaseBuilder(activity, RoadLensDatabase::class.java)
                .allowMainThreadQueries()
                .build()
            runBlocking {
                db.scanSessionDao().insertSession(
                    ScanSessionEntity(
                        sessionId = "zero-1",
                        vehicleLabel = "Patrol-Zero",
                        routeLabel = "Route Z",
                        startedAt = 1000L,
                        endedAt = 61000L,
                        status = "COMPLETED",
                        distanceM = 1250f,
                        validGpsFixCount = 0,
                        totalAnalyzedFrames = 180
                    )
                )
            }
            val vm = ReportViewModel(RoadInspectionRepository(db))
            activity.setContent {
                RoadLensTheme {
                    ReportScreen(
                        viewModel = vm,
                        onShareCsv = { csv, _, _ -> capturedCsv = csv }
                    )
                }
            }
        }

        try {
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Patrol-Zero"))
            activityRule.scenario.onActivity {
                assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Export"))
            }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Export as CSV"))
            activityRule.scenario.onActivity {
                assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Export as CSV"))
            }
            assertTrue(ComposeSemanticsTestHelper.waitUntilTextGone(activityRule, "Export as CSV"))
            val deadline = System.currentTimeMillis() + 3000L
            while (capturedCsv == null && System.currentTimeMillis() < deadline) {
                Thread.sleep(25)
            }
            val csv = capturedCsv ?: ""
            assertTrue(csv.contains("SECTION 1: SESSION SUMMARY"))
            assertTrue(csv.contains("zero-1,COMPLETED,Patrol-Zero,Not provided,Route Z,"))
            assertTrue(csv.contains(",1m 00s,1.25 km,180,0,0,0,0.0 / km,"))
            assertTrue(csv.contains("SECTION 2: DETECTION EVENTS"))
        } finally {
            db.close()
        }
    }
}
