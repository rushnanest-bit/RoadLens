package com.roadlens.app.ui.components

import android.graphics.Color
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.core.graphics.createBitmap
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.room.Room
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.roadlens.app.data.local.RoadLensDatabase
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import com.roadlens.app.data.repository.RoadInspectionRepository
import com.roadlens.app.data.storage.LocalEvidenceStorage
import com.roadlens.app.domain.model.RoadDetection
import com.roadlens.app.ui.ComposeSemanticsTestHelper
import com.roadlens.app.ui.screens.ReviewScreen
import com.roadlens.app.ui.theme.RoadLensTheme
import com.roadlens.app.ui.util.EvidenceImageLoader
import com.roadlens.app.ui.viewmodel.ReviewUiState
import com.roadlens.app.ui.viewmodel.ReviewViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Instrumented Compose tests for Stage 2A ReviewDetailSheet: metadata, dynamic evidence
 * viewer, sibling detections, confirm/dismiss/reopen persistence & audit, and failure/saving states.
 */
@RunWith(AndroidJUnit4::class)
class ReviewDetailSheetComposeTest {

    @get:Rule
    val activityRule = ActivityScenarioRule(ComponentActivity::class.java)

    @Test
    fun detailSheet_displaysEvidenceSiblingsMetadata_andConfirmThenReopenPersistsAndAudits() {
        lateinit var db: RoadLensDatabase
        lateinit var rootDir: File
        lateinit var origPath: String
        lateinit var origBytesBefore: ByteArray
        lateinit var reviewVm: ReviewViewModel

        activityRule.scenario.onActivity { activity ->
            EvidenceImageLoader.clearCache()
            rootDir = File(activity.cacheDir, "rev_stage2a_${System.nanoTime()}").apply { mkdirs() }
            val storage = LocalEvidenceStorage(rootDir = rootDir, ioDispatcher = Dispatchers.Unconfined)
            val bmp = createBitmap(640, 480).apply { eraseColor(Color.DKGRAY) }
            val dets = listOf(
                RoadDetection(0, "Longitudinal Crack (D00)", 0.91f, 40f, 50f, 260f, 220f, 640, 480),
                RoadDetection(2, "Alligator Crack (D20)", 0.79f, 300f, 180f, 540f, 390f, 640, 480)
            )
            val paths = runBlocking { storage.saveDetectionEvidence("s-det", bmp, dets, 1700000010000L) }
            bmp.recycle()
            origPath = paths!!.originalPath
            origBytesBefore = File(origPath).readBytes()

            db = Room.inMemoryDatabaseBuilder(activity, RoadLensDatabase::class.java)
                .allowMainThreadQueries()
                .build()
            runBlocking {
                db.scanSessionDao().insertSession(
                    ScanSessionEntity("s-det", "Patrol-77", "Ring Road", 1700000000000L, startLocation = "Depot", stopLocation = "Gate 4")
                )
                db.detectionEventDao().insertEvents(
                    listOf(
                        DetectionEventEntity(
                            eventId = 1L, sessionId = "s-det", capturedAt = 1700000010000L,
                            classId = 0, className = "Longitudinal Crack (D00)", confidence = 0.91f,
                            left = 40f, top = 50f, right = 260f, bottom = 220f,
                            latitude = 12.97160, longitude = 77.59460, locationSource = "GPS",
                            imageWidth = 640, imageHeight = 480,
                            evidencePath = paths.annotatedPath, originalEvidencePath = origPath,
                            reviewStatus = "PENDING", finalClassId = 3, reviewerClass = "Pothole (D40)",
                            severity = "HIGH", notes = "Check edge spalling"
                        ),
                        DetectionEventEntity(
                            eventId = 2L, sessionId = "s-det", capturedAt = 1700000010000L,
                            classId = 2, className = "Alligator Crack (D20)", confidence = 0.79f,
                            left = 300f, top = 180f, right = 540f, bottom = 390f,
                            imageWidth = 640, imageHeight = 480,
                            evidencePath = paths.annotatedPath, originalEvidencePath = origPath,
                            reviewStatus = "PENDING"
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
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Pending (2)"))
            activityRule.scenario.onActivity {
                assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Pothole (D40)"))
            }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Defect Inspection"))

            activityRule.scenario.onActivity {
                assertTrue(ComposeSemanticsTestHelper.hasText("AI Prediction: Longitudinal Crack (D00)"))
                assertTrue(ComposeSemanticsTestHelper.hasText("91.0%"))
                assertTrue(ComposeSemanticsTestHelper.hasText("High"))
                assertTrue(ComposeSemanticsTestHelper.hasText("Patrol-77 • Ring Road", substring = true))
                assertTrue(ComposeSemanticsTestHelper.hasText("Check edge spalling"))
                assertTrue(ComposeSemanticsTestHelper.hasText("12.97160, 77.59460 (GPS)"))
                assertTrue(ComposeSemanticsTestHelper.hasText("2 detections in frame"))
                assertTrue(ComposeSemanticsTestHelper.hasText("Final: Pothole (D40)"))
                assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Original"))
            }
            ComposeSemanticsTestHelper.waitForIdle()
            activityRule.scenario.onActivity {
                assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Annotated"))
            }
            ComposeSemanticsTestHelper.waitForIdle()
            assertArrayEquals(origBytesBefore, File(origPath).readBytes())

            // Confirm detection -> persists CONFIRMED and updates queue/counts
            activityRule.scenario.onActivity {
                assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Confirm Defect"))
            }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Reopen as Pending"))
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Detection confirmed."))
            runBlocking {
                assertEquals("CONFIRMED", db.detectionEventDao().getEventById(1L)?.reviewStatus)
            }

            // Close detail -> queue & counts reflect Confirmed (1), switch to Confirmed and Reopen
            activityRule.scenario.onActivity { assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Close")) }
            assertTrue(ComposeSemanticsTestHelper.waitUntilTextGone(activityRule, "Defect Inspection"))
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Confirmed (1)"))

            activityRule.scenario.onActivity { assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Confirmed (1)")) }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Pothole (D40)"))
            activityRule.scenario.onActivity { assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Pothole (D40)")) }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Reopen as Pending"))

            activityRule.scenario.onActivity { assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Reopen as Pending")) }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Reopen Detection?"))
            activityRule.scenario.onActivity { assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Confirm Reopen")) }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Detection reopened for review."))

            runBlocking {
                val reopened = db.detectionEventDao().getEventById(1L)!!
                assertEquals("PENDING", reopened.reviewStatus)
                assertEquals(3, reopened.finalClassId)
                assertEquals("Pothole (D40)", reopened.reviewerClass)
                assertEquals("HIGH", reopened.severity)
                assertEquals("Check edge spalling", reopened.notes)
                val actions = db.reviewActionDao().getActionsForEventOnce(1L).map { it.action }
                assertTrue(actions.containsAll(listOf("CONFIRMED", "REOPENED")))
            }
        } finally {
            EvidenceImageLoader.clearCache()
            db.close()
            rootDir.deleteRecursively()
        }
    }

    @Test
    fun detailSheet_corruptEvidence_dismissRequiresConfirmation_andUpdatesDismissedFilter() {
        lateinit var db: RoadLensDatabase
        lateinit var rootDir: File
        lateinit var reviewVm: ReviewViewModel

        activityRule.scenario.onActivity { activity ->
            EvidenceImageLoader.clearCache()
            rootDir = File(activity.cacheDir, "rev_corrupt_${System.nanoTime()}").apply { mkdirs() }
            val corruptFile = File(rootDir, "orig_broken.jpg").apply { writeText("corrupt-bytes") }

            db = Room.inMemoryDatabaseBuilder(activity, RoadLensDatabase::class.java)
                .allowMainThreadQueries()
                .build()
            runBlocking {
                db.scanSessionDao().insertSession(ScanSessionEntity("s-bad", "Van-2", "Loop 2", 1000L))
                db.detectionEventDao().insertEvents(
                    listOf(
                        DetectionEventEntity(
                            eventId = 10L, sessionId = "s-bad", capturedAt = 1000L,
                            classId = 3, className = "Pothole (D40)", confidence = 0.88f,
                            left = 10f, top = 10f, right = 80f, bottom = 80f,
                            latitude = null, longitude = null, locationSource = "UNLOCATED",
                            evidencePath = null, originalEvidencePath = corruptFile.absolutePath,
                            reviewStatus = "PENDING"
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
            activityRule.scenario.onActivity { assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Pothole (D40)")) }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Evidence image unavailable on device."))

            activityRule.scenario.onActivity {
                assertTrue(ComposeSemanticsTestHelper.hasText("Location unavailable (UNLOCATED)"))
                assertTrue(ComposeSemanticsTestHelper.hasText("Reviewer Notes"))
                assertTrue(ComposeSemanticsTestHelper.hasText("Not assigned"))
                assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Dismiss"))
            }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Dismiss Detection?"))

            // Cancel preserves PENDING
            activityRule.scenario.onActivity { assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Cancel")) }
            assertTrue(ComposeSemanticsTestHelper.waitUntilTextGone(activityRule, "Dismiss Detection?"))
            runBlocking { assertEquals("PENDING", db.detectionEventDao().getEventById(10L)?.reviewStatus) }

            // Confirm Dismiss -> persists DISMISSED and updates counts/Dismissed filter
            activityRule.scenario.onActivity { assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Dismiss")) }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Dismiss Detection?"))
            activityRule.scenario.onActivity { assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Confirm Dismiss")) }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Detection dismissed."))

            activityRule.scenario.onActivity { assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Close")) }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Pending (0)"))
            activityRule.scenario.onActivity {
                assertTrue(ComposeSemanticsTestHelper.hasText("Dismissed (1)"))
                assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Dismissed (1)"))
            }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Pothole (D40)"))
        } finally {
            EvidenceImageLoader.clearCache()
            db.close()
            rootDir.deleteRecursively()
        }
    }

    @Test
    fun detailSheet_failedSaveKeepsSheetOpenWithError_andSavingDisablesButtons() {
        lateinit var db: RoadLensDatabase
        lateinit var reviewVm: ReviewViewModel

        activityRule.scenario.onActivity { activity ->
            db = Room.inMemoryDatabaseBuilder(activity, RoadLensDatabase::class.java)
                .allowMainThreadQueries()
                .build()
            runBlocking {
                db.scanSessionDao().insertSession(ScanSessionEntity("s-err", "Car-1", "Route E", 1000L))
                db.detectionEventDao().insertEvents(
                    listOf(
                        DetectionEventEntity(
                            eventId = 20L, sessionId = "s-err", capturedAt = 1000L,
                            classId = 3, className = "Pothole (D40)", confidence = 0.85f,
                            left = 10f, top = 10f, right = 50f, bottom = 50f, reviewStatus = "PENDING"
                        )
                    )
                )
            }
            val delegateEventDao = db.detectionEventDao()
            val failingEventDao = object : com.roadlens.app.data.local.dao.DetectionEventDao by delegateEventDao {
                override suspend fun updateReviewDetails(
                    eventId: Long,
                    status: String,
                    finalClassId: Int?,
                    reviewerClass: String?,
                    notes: String?,
                    reviewedAt: Long
                ) {
                    throw IllegalStateException("Simulated save failure")
                }
            }
            val failingRepo = RoadInspectionRepository(
                injectedSessionDao = db.scanSessionDao(),
                injectedEventDao = failingEventDao,
                injectedReviewActionDao = db.reviewActionDao()
            )
            reviewVm = ReviewViewModel(failingRepo)
            activity.setContent {
                RoadLensTheme {
                    ReviewScreen(viewModel = reviewVm)
                }
            }
        }

        try {
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Pending (1)"))
            activityRule.scenario.onActivity { assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Pothole (D40)")) }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Defect Inspection"))

            activityRule.scenario.onActivity { assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Confirm Defect")) }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Simulated save failure"))
            activityRule.scenario.onActivity {
                assertTrue(ComposeSemanticsTestHelper.hasText("Defect Inspection"))
                assertNotNull(reviewVm.uiState.value.selectedEvent)
                assertFalse(reviewVm.uiState.value.isSaving)
            }
            runBlocking { assertEquals("PENDING", db.detectionEventDao().getEventById(20L)?.reviewStatus) }
        } finally {
            db.close()
        }

        // Direct saving state verification: buttons disabled while isSaving == true
        var confirmClicks = 0
        val savingSample = DetectionEventEntity(
            eventId = 21L, sessionId = "s-err", capturedAt = 1000L,
            classId = 3, className = "Pothole (D40)", confidence = 0.85f,
            left = 10f, top = 10f, right = 50f, bottom = 50f, reviewStatus = "PENDING"
        )
        activityRule.scenario.onActivity { activity ->
            activity.setContent {
                RoadLensTheme {
                    ReviewDetailSheet(
                        uiState = ReviewUiState(selectedEvent = savingSample, isSaving = true),
                        onDismiss = {},
                        onConfirm = { confirmClicks++ },
                        onDismissDetection = {},
                        onReopen = {},
                        onClearMessages = {}
                    )
                }
            }
        }
        assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Saving review status..."))
        activityRule.scenario.onActivity {
            assertTrue(hasDisabledAncestor("Confirm Defect"))
            assertTrue(hasDisabledAncestor("Dismiss"))
            assertTrue(hasDisabledAncestor("Close"))
            ComposeSemanticsTestHelper.clickNodeWithText("Confirm Defect")
        }
        assertEquals(0, confirmClicks)
    }

    @Test
    fun detailSheet_whenDetailLoading_displaysLoadingIndicatorInsteadOfStaleDefect() {
        val staleDefect = DetectionEventEntity(
            eventId = 99L,
            sessionId = "s-stale",
            capturedAt = 1000L,
            classId = 0,
            className = "Longitudinal Crack (D00)",
            confidence = 0.88f,
            left = 10f,
            top = 10f,
            right = 60f,
            bottom = 60f,
            reviewStatus = "PENDING"
        )

        activityRule.scenario.onActivity { activity ->
            activity.setContent {
                RoadLensTheme {
                    ReviewDetailSheet(
                        uiState = ReviewUiState(selectedEvent = staleDefect, isDetailLoading = true),
                        onDismiss = {},
                        onConfirm = {},
                        onDismissDetection = {},
                        onReopen = {},
                        onClearMessages = {}
                    )
                }
            }
        }

        assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Loading detection details..."))
        activityRule.scenario.onActivity {
            assertFalse(ComposeSemanticsTestHelper.hasText("Longitudinal Crack (D00)"))
            assertFalse(ComposeSemanticsTestHelper.hasText("Confirm Defect"))
        }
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
