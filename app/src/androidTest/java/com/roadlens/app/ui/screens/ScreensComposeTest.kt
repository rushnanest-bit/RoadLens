package com.roadlens.app.ui.screens

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.core.graphics.createBitmap
import androidx.room.Room
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.roadlens.app.ai.RoadDefectDetector
import com.roadlens.app.data.local.RoadLensDatabase
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import com.roadlens.app.data.repository.RoadInspectionRepository
import com.roadlens.app.data.storage.LocalEvidenceStorage
import com.roadlens.app.domain.model.DetectionResult
import com.roadlens.app.domain.model.RoadDetection
import com.roadlens.app.ui.ComposeSemanticsTestHelper
import com.roadlens.app.ui.theme.RoadLensTheme
import com.roadlens.app.ui.viewmodel.CameraScanUiState
import com.roadlens.app.ui.viewmodel.OverviewMetricsUiState
import com.roadlens.app.ui.viewmodel.ReportViewModel
import com.roadlens.app.ui.viewmodel.ScanScreenUiState
import com.roadlens.app.ui.viewmodel.ScanViewModel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Direct Composable mounting tests for top-level RoadLens screens.
 */
@RunWith(AndroidJUnit4::class)
class ScreensComposeTest {

    @get:Rule
    val activityRule = ActivityScenarioRule(ComponentActivity::class.java)

    private val fakeDetector = object : RoadDefectDetector {
        override fun isModelLoaded(): Boolean = true
        override fun detect(bitmap: android.graphics.Bitmap): DetectionResult = DetectionResult(bitmap, emptyList())
        override fun detectOnly(bitmap: android.graphics.Bitmap): List<RoadDetection> = emptyList()
        override fun close() {}
    }

    @Test
    fun testSplashScreen_directComposition() {
        activityRule.scenario.onActivity { activity ->
            activity.setContent {
                RoadLensTheme {
                    SplashScreen()
                }
            }
        }
    }

    @Test
    fun testHomeScreen_directComposition() {
        val metrics = OverviewMetricsUiState(
            totalScans = 15,
            roadHazards = 60,
            potholes = 10,
            pendingReview = 5
        )
        activityRule.scenario.onActivity { activity ->
            activity.setContent {
                RoadLensTheme {
                    HomeScreen(
                        metrics = metrics,
                        onStartScan = {}
                    )
                }
            }
        }
    }

    @Test
    fun testHomeScreen_pendingReviewCardIsClickableAndOtherCardsRemainStatic() {
        val metrics = OverviewMetricsUiState(
            totalScans = 15,
            roadHazards = 60,
            potholes = 10,
            pendingReview = 5
        )
        var pendingReviewClicks = 0
        activityRule.scenario.onActivity { activity ->
            activity.setContent {
                RoadLensTheme {
                    HomeScreen(
                        metrics = metrics,
                        onStartScan = {},
                        onOpenPendingReview = { pendingReviewClicks++ }
                    )
                }
            }
        }
        assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Pending review"))

        activityRule.scenario.onActivity {
            assertTrue(!ComposeSemanticsTestHelper.clickNodeWithText("Total scans"))
            assertTrue(!ComposeSemanticsTestHelper.clickNodeWithText("Road hazards"))
            assertTrue(!ComposeSemanticsTestHelper.clickNodeWithText("Potholes"))
            assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Pending review"))
        }
        ComposeSemanticsTestHelper.waitForIdle()
        org.junit.Assert.assertEquals(1, pendingReviewClicks)
    }

    @Test
    fun testReportScreen_directComposition() {
        activityRule.scenario.onActivity { activity ->
            val db = RoadLensDatabase.getInstance(activity)
            val repo = RoadInspectionRepository(db)
            val reportViewModel = ReportViewModel(repo)

            activity.setContent {
                RoadLensTheme {
                    ReportScreen(
                        viewModel = reportViewModel
                    )
                }
            }
        }
    }

    @Test
    fun testReportScreen_populatedSessionsOpenAndDismissDetailDialog() {
        lateinit var db: RoadLensDatabase
        activityRule.scenario.onActivity { activity ->
            db = Room.inMemoryDatabaseBuilder(activity, RoadLensDatabase::class.java)
                .allowMainThreadQueries()
                .build()
            runBlocking {
                db.scanSessionDao().insertSession(
                    ScanSessionEntity(
                        sessionId = "rep-1",
                        vehicleLabel = "Truck-A",
                        routeLabel = "Route 1",
                        startLocation = "Gate 1",
                        stopLocation = "Depot",
                        startedAt = 1000L,
                        endedAt = 5000L,
                        status = "COMPLETED"
                    )
                )
                db.scanSessionDao().insertSession(
                    ScanSessionEntity(
                        sessionId = "rep-2",
                        vehicleLabel = "Van-B",
                        routeLabel = "Route 2",
                        startedAt = 6000L,
                        status = "ACTIVE"
                    )
                )
                db.detectionEventDao().insertEvents(
                    listOf(
                        DetectionEventEntity(
                            sessionId = "rep-1",
                            capturedAt = 2000L,
                            classId = 3,
                            className = "Pothole",
                            confidence = 0.91f,
                            left = 10f,
                            top = 10f,
                            right = 50f,
                            bottom = 50f
                        ),
                        DetectionEventEntity(
                            sessionId = "rep-1",
                            capturedAt = 3000L,
                            classId = 0,
                            className = "Longitudinal Crack",
                            confidence = 0.84f,
                            left = 20f,
                            top = 20f,
                            right = 60f,
                            bottom = 60f
                        )
                    )
                )
            }
            val repo = RoadInspectionRepository(db)
            val reportViewModel = ReportViewModel(repo)

            activity.setContent {
                RoadLensTheme {
                    ReportScreen(viewModel = reportViewModel)
                }
            }
        }

        try {
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Truck-A"))

            activityRule.scenario.onActivity {
                assertTrue(ComposeSemanticsTestHelper.hasText("Van-B"))
                assertTrue(ComposeSemanticsTestHelper.hasText("Export"))
                assertTrue(ComposeSemanticsTestHelper.hasText("Gate 1 → Depot"))
                assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Truck-A"))
            }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Close"))

            activityRule.scenario.onActivity {
                assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Close"))
            }
            assertTrue(ComposeSemanticsTestHelper.waitUntilTextGone(activityRule, "Close"))
        } finally {
            db.close()
        }
    }

    @Test
    fun testReportScreen_exportAllAndIndividualSessionCsvAndPdf() {
        lateinit var db: RoadLensDatabase
        var capturedCsv: String? = null
        var capturedPrefix: String? = null
        var capturedSubject: String? = null
        var capturedPdfData: com.roadlens.app.domain.util.PdfReportDocumentData? = null
        var capturedPdfPrefix: String? = null
        var capturedPdfSubject: String? = null

        activityRule.scenario.onActivity { activity ->
            db = Room.inMemoryDatabaseBuilder(activity, RoadLensDatabase::class.java)
                .allowMainThreadQueries()
                .build()
            runBlocking {
                db.scanSessionDao().insertSession(
                    ScanSessionEntity("rep-1", "Truck-A", "Route 1", 1000L, 5000L, "COMPLETED")
                )
                db.scanSessionDao().insertSession(
                    ScanSessionEntity("rep-2", "Van-B", "Route 2", 6000L, status = "ACTIVE")
                )
                db.detectionEventDao().insertEvents(
                    listOf(
                        DetectionEventEntity(
                            1L, "rep-1", 2000L, 3, "Pothole", 0.91f, 10f, 10f, 50f, 50f,
                            reviewStatus = "CONFIRMED", severity = "CRITICAL", reviewedAt = 2500L
                        ),
                        DetectionEventEntity(2L, "rep-2", 7000L, 0, "Longitudinal Crack", 0.84f, 20f, 20f, 60f, 60f)
                    )
                )
                db.reviewActionDao().insertAction(
                    com.roadlens.app.data.local.entity.ReviewActionEntity(
                        actionId = 1L,
                        eventId = 1L,
                        action = "CONFIRMED",
                        reviewerLabel = "Supervisor-X",
                        actionAt = 2500L
                    )
                )
            }
            val repo = RoadInspectionRepository(db)
            val reportViewModel = ReportViewModel(repo)

            activity.setContent {
                RoadLensTheme {
                    ReportScreen(
                        viewModel = reportViewModel,
                        onShareCsv = { csv, prefix, subject ->
                            capturedCsv = csv
                            capturedPrefix = prefix
                            capturedSubject = subject
                        },
                        onSharePdf = { pdfData, prefix, subject ->
                            capturedPdfData = pdfData
                            capturedPdfPrefix = prefix
                            capturedPdfSubject = subject
                        }
                    )
                }
            }
        }

        try {
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Truck-A"))

            // 1. Unified Export dropdown -> Export as CSV & Export as PDF
            activityRule.scenario.onActivity {
                assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Export"))
            }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Export as CSV"))
            activityRule.scenario.onActivity {
                assertTrue(ComposeSemanticsTestHelper.hasText("Export as PDF"))
                assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Export as CSV"))
            }
            assertTrue(ComposeSemanticsTestHelper.waitUntilTextGone(activityRule, "Export as CSV"))
            assertTrue(ComposeSemanticsTestHelper.waitUntil { capturedCsv != null })
            assertTrue(capturedCsv?.contains("rep-1") == true)
            assertTrue(capturedCsv?.contains("rep-2") == true)
            assertTrue(capturedCsv?.contains(",CONFIRMED,CRITICAL,") == true)
            assertTrue(capturedCsv?.contains("Supervisor-X") == true)
            assertTrue(capturedPrefix == "roadlens_inspection_report")

            activityRule.scenario.onActivity {
                assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Export"))
            }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Export as PDF"))
            activityRule.scenario.onActivity {
                assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Export as PDF"))
            }
            assertTrue(ComposeSemanticsTestHelper.waitUntilTextGone(activityRule, "Export as PDF"))
            assertTrue(ComposeSemanticsTestHelper.waitUntil { capturedPdfData != null })
            assertTrue(capturedPdfData?.isSingleSession == false)
            assertTrue(capturedPdfData?.summary?.criticalCount == 1)
            assertTrue(capturedPdfData?.summary?.totalAuditActions == 1)
            assertTrue(capturedPdfPrefix == "roadlens_inspection_report")

            // 2. Select Individual Session and Export Session CSV & PDF
            capturedCsv = null
            capturedPdfData = null
            activityRule.scenario.onActivity {
                assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Truck-A"))
            }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Export Report"))
            activityRule.scenario.onActivity {
                assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Export Report"))
            }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Export as CSV"))
            activityRule.scenario.onActivity {
                assertTrue(ComposeSemanticsTestHelper.hasText("Export as PDF"))
                assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Export as CSV"))
            }
            assertTrue(ComposeSemanticsTestHelper.waitUntilTextGone(activityRule, "Export as CSV"))
            assertTrue(ComposeSemanticsTestHelper.waitUntil { capturedCsv != null })
            assertTrue(capturedCsv?.contains("rep-1") == true)
            assertTrue(capturedCsv?.contains("Pothole") == true)
            assertTrue(capturedCsv?.contains("CRITICAL") == true)
            assertTrue(capturedCsv?.contains("rep-2") == false)
            assertTrue(capturedCsv?.contains("Longitudinal Crack") == false)
            assertTrue(capturedPrefix == "roadlens_session_rep-1")
            assertTrue(capturedSubject == "RoadLens Session Report - Truck-A")

            activityRule.scenario.onActivity {
                assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Export Report"))
            }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Export as PDF"))
            activityRule.scenario.onActivity {
                assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Export as PDF"))
            }
            assertTrue(ComposeSemanticsTestHelper.waitUntilTextGone(activityRule, "Export as PDF"))
            assertTrue(ComposeSemanticsTestHelper.waitUntil { capturedPdfData != null })
            assertTrue(capturedPdfData?.isSingleSession == true)
            assertTrue(capturedPdfData?.defects?.size == 1)
            assertTrue(capturedPdfPrefix == "roadlens_session_rep-1")
            assertTrue(capturedPdfSubject == "RoadLens Session Report - Truck-A (PDF)")
        } finally {
            db.close()
        }
    }

    @Test
    fun testReportScreen_displaysSnapshotCountAndDeletesSessionWithEvidenceCleanup() {
        lateinit var db: RoadLensDatabase
        lateinit var evidenceRoot: java.io.File
        var sessionDir: java.io.File? = null

        activityRule.scenario.onActivity { activity ->
            evidenceRoot = java.io.File(activity.cacheDir, "report_ev_${System.nanoTime()}").apply { mkdirs() }
            val storage = LocalEvidenceStorage(rootDir = evidenceRoot, ioDispatcher = kotlinx.coroutines.Dispatchers.Unconfined)
            val bmp = createBitmap(80, 60)
            val det = RoadDetection(3, "Pothole", 0.90f, 10f, 10f, 50f, 50f, 80, 60)
            val paths = runBlocking { storage.saveDetectionEvidence("rep-snap-1", bmp, listOf(det), 2000L) }
            bmp.recycle()
            sessionDir = java.io.File(evidenceRoot, "rep-snap-1")

            db = Room.inMemoryDatabaseBuilder(activity, RoadLensDatabase::class.java)
                .allowMainThreadQueries()
                .build()
            runBlocking {
                db.scanSessionDao().insertSession(
                    ScanSessionEntity("rep-snap-1", "Rover-9", "Route 9", 1000L, 5000L, "COMPLETED")
                )
                db.detectionEventDao().insertEvents(
                    listOf(
                        DetectionEventEntity(
                            eventId = 1L,
                            sessionId = "rep-snap-1",
                            capturedAt = 2000L,
                            classId = 3,
                            className = "Pothole",
                            confidence = 0.90f,
                            left = 10f,
                            top = 10f,
                            right = 50f,
                            bottom = 50f,
                            evidencePath = paths?.annotatedPath,
                            originalEvidencePath = paths?.originalPath
                        )
                    )
                )
            }
            val repo = RoadInspectionRepository(db, evidenceStorage = storage)
            val reportViewModel = ReportViewModel(repo)

            activity.setContent {
                RoadLensTheme {
                    ReportScreen(viewModel = reportViewModel)
                }
            }
        }

        try {
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "1 visual snapshot captured"))
            assertTrue(sessionDir?.exists() == true)

            activityRule.scenario.onActivity {
                assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Rover-9"))
            }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Delete Session"))

            activityRule.scenario.onActivity {
                assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Delete Session"))
            }
            assertTrue(ComposeSemanticsTestHelper.waitUntilTextGone(activityRule, "Rover-9"))
            assertTrue(sessionDir?.exists() == false)
        } finally {
            db.close()
            evidenceRoot.deleteRecursively()
        }
    }

    @Test
    fun testScanScreen_directComposition() {
        activityRule.scenario.onActivity { activity ->
            val db = RoadLensDatabase.getInstance(activity)
            val repo = RoadInspectionRepository(db)
            val scanViewModel = ScanViewModel(fakeDetector, repo)

            activity.setContent {
                RoadLensTheme {
                    ScanScreen(
                        uiState = ScanScreenUiState(),
                        viewModel = scanViewModel,
                        detector = fakeDetector,
                        onChooseImage = {},
                        onChooseVideo = {},
                        scannerContent = { _, _, _ ->
                            androidx.compose.material3.Text("Fake Camera Scanner")
                        }
                    )
                }
            }
        }
        assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Start New Scan"))
        activityRule.scenario.onActivity {
            org.junit.Assert.assertFalse(ComposeSemanticsTestHelper.hasText("Live Fleet Scan"))
            org.junit.Assert.assertFalse(ComposeSemanticsTestHelper.hasText("Dataset Lab"))
            org.junit.Assert.assertFalse(ComposeSemanticsTestHelper.hasText("Play Sample Demo"))
        }
    }

    @Test
    fun testScanScreen_demoModeComposition() {
        activityRule.scenario.onActivity { activity ->
            val db = RoadLensDatabase.getInstance(activity)
            val repo = RoadInspectionRepository(db)
            val scanViewModel = ScanViewModel(fakeDetector, repo)

            activity.setContent {
                RoadLensTheme {
                    ScanScreen(
                        uiState = ScanScreenUiState(),
                        viewModel = scanViewModel,
                        detector = fakeDetector,
                        onChooseImage = {},
                        onChooseVideo = {},
                        scannerContent = { _, _, _ ->
                            androidx.compose.material3.Text("Fake Camera Scanner")
                        },
                        isDemoMode = true
                    )
                }
            }
        }
        assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Play Sample Demo"))
        activityRule.scenario.onActivity {
            assertTrue(ComposeSemanticsTestHelper.hasText("Live Fleet Scan"))
            assertTrue(ComposeSemanticsTestHelper.hasText("Dataset Lab"))
            assertTrue(ComposeSemanticsTestHelper.hasText("Start New Scan"))
        }
    }

    @Test
    fun testScanScreen_activeScanningUsesInjectedScannerContentWithoutCameraX() {
        activityRule.scenario.onActivity { activity ->
            val db = RoadLensDatabase.getInstance(activity)
            val repo = RoadInspectionRepository(db)
            val scanViewModel = ScanViewModel(fakeDetector, repo)

            activity.setContent {
                RoadLensTheme {
                    ScanScreen(
                        uiState = ScanScreenUiState(
                            cameraState = CameraScanUiState(isScanning = true, isPaused = false, statusMessage = "Scanning live")
                        ),
                        viewModel = scanViewModel,
                        detector = fakeDetector,
                        onChooseImage = {},
                        onChooseVideo = {},
                        scannerContent = { _, _, _ ->
                            androidx.compose.material3.Text("Fake Camera Scanner")
                        }
                    )
                }
            }
        }
        assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Fake Camera Scanner"))
        activityRule.scenario.onActivity {
            assertTrue(ComposeSemanticsTestHelper.hasText("Pause Scan"))
            assertTrue(ComposeSemanticsTestHelper.hasText("Stop Scan"))
        }
    }
}
