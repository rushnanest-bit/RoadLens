package com.roadlens.app.ui.screens

import android.content.ContextWrapper
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalContext
import androidx.room.Room
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.roadlens.app.data.local.RoadLensDatabase
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import com.roadlens.app.data.repository.RoadInspectionRepository
import com.roadlens.app.ui.ComposeSemanticsTestHelper
import com.roadlens.app.ui.theme.RoadLensTheme
import com.roadlens.app.ui.viewmodel.ReportViewModel
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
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

    @Test
    fun testReportScreen_fleetAndSessionGeoJsonExportAndFailure() {
        lateinit var db: RoadLensDatabase
        var capturedGeoJson: String? = null
        var capturedPrefix: String? = null
        var capturedSubject: String? = null
        var shouldFail = false

        activityRule.scenario.onActivity { activity ->
            db = Room.inMemoryDatabaseBuilder(activity, RoadLensDatabase::class.java)
                .allowMainThreadQueries()
                .build()
            runBlocking {
                db.scanSessionDao().insertSession(
                    ScanSessionEntity("gj-1", "Patrol-G1", "Route G1", 1000L, 4000L, "COMPLETED")
                )
                db.scanSessionDao().insertSession(
                    ScanSessionEntity("gj-2", "Van-G2", "Route G2", 5000L, status = "ACTIVE")
                )
                db.detectionEventDao().insertEvents(
                    listOf(
                        DetectionEventEntity(
                            1L, "gj-1", 2000L, 3, "Pothole", 0.90f, 0f, 0f, 10f, 10f,
                            latitude = 12.9716, longitude = 77.5946, locationSource = "GPS",
                            reviewStatus = "CONFIRMED", severity = "HIGH", reviewedAt = 2500L
                        ),
                        DetectionEventEntity(2L, "gj-2", 6000L, 0, "Crack", 0.75f, 0f, 0f, 10f, 10f)
                    )
                )
            }
            val vm = ReportViewModel(RoadInspectionRepository(db))
            activity.setContent {
                RoadLensTheme {
                    ReportScreen(
                        viewModel = vm,
                        onShareGeoJson = { geoJson, prefix, subject ->
                            if (shouldFail) throw IOException("GeoJSON share failed")
                            capturedGeoJson = geoJson
                            capturedPrefix = prefix
                            capturedSubject = subject
                        }
                    )
                }
            }
        }

        try {
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Patrol-G1"))

            // Fleet GeoJSON
            activityRule.scenario.onActivity { assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Export")) }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Export as GeoJSON"))
            activityRule.scenario.onActivity { assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Export as GeoJSON")) }
            assertTrue(ComposeSemanticsTestHelper.waitUntilTextGone(activityRule, "Export as GeoJSON"))
            assertTrue(ComposeSemanticsTestHelper.waitUntil { capturedGeoJson != null })
            val fleetRoot = JSONObject(capturedGeoJson!!)
            assertEquals("FeatureCollection", fleetRoot.getString("type"))
            assertEquals(2, fleetRoot.getJSONArray("features").length())
            assertEquals("roadlens_inspection_report", capturedPrefix)
            assertEquals("RoadLens Road Inspection Report (GeoJSON)", capturedSubject)

            // Session GeoJSON
            capturedGeoJson = null
            activityRule.scenario.onActivity { assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Patrol-G1")) }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Export Report"))
            activityRule.scenario.onActivity { assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Export Report")) }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Export as GeoJSON"))
            activityRule.scenario.onActivity { assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Export as GeoJSON")) }
            assertTrue(ComposeSemanticsTestHelper.waitUntilTextGone(activityRule, "Export as GeoJSON"))
            assertTrue(ComposeSemanticsTestHelper.waitUntil { capturedGeoJson != null })
            val sessionRoot = JSONObject(capturedGeoJson!!)
            assertEquals(1, sessionRoot.getJSONArray("features").length())
            assertEquals("roadlens_session_gj-1", capturedPrefix)
            assertEquals("RoadLens Session Report - Patrol-G1 (GeoJSON)", capturedSubject)

            // Failure shows dismissible dialog
            shouldFail = true
            activityRule.scenario.onActivity { assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Export Report")) }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Export as GeoJSON"))
            activityRule.scenario.onActivity { assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Export as GeoJSON")) }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Export Failed"))
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "GeoJSON share failed"))
            activityRule.scenario.onActivity { assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Dismiss")) }
            assertTrue(ComposeSemanticsTestHelper.waitUntilTextGone(activityRule, "Export Failed"))
        } finally {
            db.close()
        }
    }

    @Test
    fun testReportScreen_defaultChooserHandoff_launchesChooserOnceAndRetainsCacheFile() {
        lateinit var db: RoadLensDatabase
        lateinit var exportDir: File
        val capturedIntents = mutableListOf<Intent>()

        activityRule.scenario.onActivity { activity ->
            exportDir = File(activity.cacheDir, "exports").apply {
                mkdirs()
                listFiles()?.forEach { it.delete() }
            }
            db = Room.inMemoryDatabaseBuilder(activity, RoadLensDatabase::class.java)
                .allowMainThreadQueries()
                .build()
            runBlocking {
                db.scanSessionDao().insertSession(
                    ScanSessionEntity("rs-1", "Patrol-Chooser", "Route C", 1000L, 4000L, "COMPLETED")
                )
            }
            val vm = ReportViewModel(RoadInspectionRepository(db))
            val capturingContext = object : ContextWrapper(activity) {
                override fun startActivity(intent: Intent?) {
                    if (intent != null) capturedIntents.add(intent)
                }
            }
            activity.setContent {
                RoadLensTheme {
                    CompositionLocalProvider(LocalContext provides capturingContext) {
                        ReportScreen(viewModel = vm)
                    }
                }
            }
        }

        try {
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Patrol-Chooser"))
            activityRule.scenario.onActivity { assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Export")) }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Export as CSV"))
            activityRule.scenario.onActivity { assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Export as CSV")) }

            assertTrue(ComposeSemanticsTestHelper.waitUntil { capturedIntents.isNotEmpty() })
            assertEquals(1, capturedIntents.size)
            assertEquals(Intent.ACTION_CHOOSER, capturedIntents.single().action)
            val createdCsv = exportDir.listFiles()?.firstOrNull { it.name.endsWith(".csv") }
            assertNotNull(createdCsv)
            assertTrue(createdCsv!!.exists())
        } finally {
            exportDir.listFiles()?.forEach { it.delete() }
            db.close()
        }
    }
}
