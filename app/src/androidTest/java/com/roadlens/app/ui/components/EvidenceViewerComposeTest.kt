package com.roadlens.app.ui.components

import android.graphics.Bitmap
import android.graphics.Color
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import com.roadlens.app.data.storage.LocalEvidenceStorage
import com.roadlens.app.domain.model.RoadDetection
import com.roadlens.app.domain.model.SessionDetailReport
import com.roadlens.app.ui.ComposeSemanticsTestHelper
import com.roadlens.app.ui.theme.RoadLensTheme
import com.roadlens.app.ui.util.EvidenceImageLoader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Instrumented Compose tests for EvidenceViewerDialog dynamic overlay, classification separation,
 * severity display, multi-detection support, corrupted/missing files, and original JPEG preservation.
 */
@RunWith(AndroidJUnit4::class)
class EvidenceViewerComposeTest {

    @get:Rule
    val activityRule = ActivityScenarioRule(ComponentActivity::class.java)

    @Test
    fun evidenceViewer_displaysRelabelledAndOriginalPredictionsSeverityAndPreservesOriginalFile() {
        var rootDir: File? = null
        var origPath: String? = null
        lateinit var origBytesBefore: ByteArray

        activityRule.scenario.onActivity { activity ->
            EvidenceImageLoader.clearCache()
            val dir = File(activity.cacheDir, "dyn_ev_${System.nanoTime()}").apply { mkdirs() }
            rootDir = dir
            val storage = LocalEvidenceStorage(rootDir = dir, ioDispatcher = Dispatchers.Unconfined)
            val bmp = Bitmap.createBitmap(640, 480, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.DKGRAY) }
            val dets = listOf(
                RoadDetection(0, "Longitudinal Crack (D00)", 0.87f, 60f, 80f, 280f, 240f, 640, 480),
                RoadDetection(2, "Alligator Crack (D20)", 0.79f, 320f, 200f, 560f, 400f, 640, 480)
            )
            val paths = runBlocking { storage.saveDetectionEvidence("sess-dyn", bmp, dets, 1700000010000L) }
            bmp.recycle()
            origPath = paths?.originalPath
            val annPath = paths?.annotatedPath
            origBytesBefore = File(origPath!!).readBytes()

            val primary = DetectionEventEntity(
                eventId = 1L, sessionId = "sess-dyn", capturedAt = 1700000010000L,
                classId = 0, className = "Longitudinal Crack (D00)", confidence = 0.87f,
                left = 60f, top = 80f, right = 280f, bottom = 240f,
                imageWidth = 640, imageHeight = 480,
                evidencePath = annPath, originalEvidencePath = origPath,
                reviewStatus = "CONFIRMED", finalClassId = 3, reviewerClass = "Pothole (D40)", severity = "HIGH"
            )
            val sibling = primary.copy(
                eventId = 2L, classId = 2, className = "Alligator Crack (D20)", confidence = 0.79f,
                left = 320f, top = 200f, right = 560f, bottom = 400f,
                finalClassId = null, reviewerClass = null, severity = null
            )
            val session = ScanSessionEntity("sess-dyn", "Patrol-55", "NH-44", 1700000000000L)

            activity.setContent {
                RoadLensTheme {
                    SessionDetailDialog(detail = SessionDetailReport(session, listOf(primary, sibling)), onDismiss = {})
                }
            }
        }

        try {
            assertNotNull(origPath)
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Pothole (D40)"))
            activityRule.scenario.onActivity {
                assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Pothole (D40)"))
            }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Close Viewer"))

            activityRule.scenario.onActivity {
                assertTrue(ComposeSemanticsTestHelper.hasText("Final: Pothole (D40)"))
                assertTrue(ComposeSemanticsTestHelper.hasText("Relabelled"))
                assertTrue(ComposeSemanticsTestHelper.hasText("Original AI: Longitudinal Crack (D00) (87%)"))
                assertTrue(ComposeSemanticsTestHelper.hasText("Severity: High"))
                assertTrue(ComposeSemanticsTestHelper.hasText("2 detections in frame"))
                assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Original"))
            }
            ComposeSemanticsTestHelper.waitForIdle()

            activityRule.scenario.onActivity {
                assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Annotated"))
            }
            ComposeSemanticsTestHelper.waitForIdle()

            assertArrayEquals(origBytesBefore, File(origPath!!).readBytes())
        } finally {
            EvidenceImageLoader.clearCache()
            rootDir?.deleteRecursively()
        }
    }

    @Test
    fun evidenceViewer_handlesCorruptAndMissingOriginalFileSafely() {
        var rootDir: File? = null

        activityRule.scenario.onActivity { activity ->
            EvidenceImageLoader.clearCache()
            val dir = File(activity.cacheDir, "corrupt_ev_${System.nanoTime()}").apply { mkdirs() }
            rootDir = dir
            val localCorrupt = File(dir, "orig_corrupt.jpg").apply { writeText("not-a-valid-jpeg") }

            val event = DetectionEventEntity(
                eventId = 9L, sessionId = "sess-bad", capturedAt = 1700000020000L,
                classId = 3, className = "Pothole (D40)", confidence = 0.92f,
                left = 10f, top = 10f, right = 100f, bottom = 100f,
                imageWidth = 640, imageHeight = 480,
                evidencePath = null, originalEvidencePath = localCorrupt.absolutePath,
                severity = null
            )

            activity.setContent {
                RoadLensTheme {
                    EvidenceViewerDialog(event = event, onDismiss = {})
                }
            }
        }

        try {
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Evidence image unavailable on device."))
            activityRule.scenario.onActivity {
                assertTrue(ComposeSemanticsTestHelper.hasText("Original AI: Pothole (D40) (92%)"))
                assertTrue(!ComposeSemanticsTestHelper.hasText("Severity:", substring = true))
                assertTrue(!ComposeSemanticsTestHelper.hasText("Relabelled"))
            }
        } finally {
            EvidenceImageLoader.clearCache()
            rootDir?.deleteRecursively()
        }
    }
}
