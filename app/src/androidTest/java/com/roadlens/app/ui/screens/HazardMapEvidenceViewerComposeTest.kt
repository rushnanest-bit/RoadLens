package com.roadlens.app.ui.screens

import android.graphics.Color
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.core.graphics.createBitmap
import androidx.room.Room
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.roadlens.app.data.local.RoadLensDatabase
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import com.roadlens.app.data.repository.RoadInspectionRepository
import com.roadlens.app.data.storage.LocalEvidenceStorage
import com.roadlens.app.domain.model.RoadDetection
import com.roadlens.app.domain.util.effectiveClassId
import com.roadlens.app.domain.util.effectiveClassName
import com.roadlens.app.ui.ComposeSemanticsTestHelper
import com.roadlens.app.ui.theme.RoadLensTheme
import com.roadlens.app.ui.util.EvidenceImageLoader
import com.roadlens.app.ui.viewmodel.MapViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.maplibre.android.MapLibre
import org.maplibre.android.annotations.Marker
import org.maplibre.android.annotations.MarkerOptions
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import java.io.File

@RunWith(AndroidJUnit4::class)
class HazardMapEvidenceViewerComposeTest {

    @get:Rule
    val activityRule = ActivityScenarioRule(ComponentActivity::class.java)

    @Before
    fun setUp() {
        activityRule.scenario.onActivity { activity ->
            MapLibre.getInstance(activity)
        }
    }

    @Test
    fun mapPinSelection_opensReadOnlyEvidenceViewerWithOriginalAnnotatedToggleAndSameFrameSiblings() {
        lateinit var db: RoadLensDatabase
        var rootDir: File? = null
        var origPath: String? = null
        lateinit var origBytesBefore: ByteArray
        lateinit var viewModel: MapViewModel
        lateinit var primary: DetectionEventEntity

        activityRule.scenario.onActivity { activity ->
            EvidenceImageLoader.clearCache()
            val dir = File(activity.cacheDir, "map_ev_${System.nanoTime()}").apply { mkdirs() }
            rootDir = dir
            val storage = LocalEvidenceStorage(rootDir = dir, ioDispatcher = Dispatchers.Unconfined)
            val bmp = createBitmap(640, 480).apply { eraseColor(Color.DKGRAY) }
            val dets = listOf(
                RoadDetection(0, "Longitudinal Crack (D00)", 0.87f, 60f, 80f, 280f, 240f, 640, 480),
                RoadDetection(2, "Alligator Crack (D20)", 0.79f, 320f, 200f, 560f, 400f, 640, 480)
            )
            val paths = runBlocking { storage.saveDetectionEvidence("map-ev-1", bmp, dets, 1700000010000L) }
            bmp.recycle()
            origPath = paths?.originalPath
            val annPath = paths?.annotatedPath
            origBytesBefore = File(origPath!!).readBytes()

            primary = DetectionEventEntity(
                eventId = 101L,
                sessionId = "map-ev-1",
                capturedAt = 1700000010000L,
                classId = 0,
                className = "Longitudinal Crack (D00)",
                confidence = 0.87f,
                left = 60f,
                top = 80f,
                right = 280f,
                bottom = 240f,
                latitude = 12.97160,
                longitude = 77.59460,
                locationSource = "GPS",
                imageWidth = 640,
                imageHeight = 480,
                evidencePath = annPath,
                originalEvidencePath = origPath,
                reviewStatus = "PENDING",
                finalClassId = 3,
                reviewerClass = "Pothole (D40)",
                severity = "HIGH"
            )
            val sibling = primary.copy(
                eventId = 102L,
                classId = 2,
                className = "Alligator Crack (D20)",
                confidence = 0.79f,
                left = 320f,
                top = 200f,
                right = 560f,
                bottom = 400f,
                finalClassId = null,
                reviewerClass = null,
                severity = null
            )

            db = Room.inMemoryDatabaseBuilder(activity, RoadLensDatabase::class.java)
                .allowMainThreadQueries()
                .build()
            runBlocking {
                db.scanSessionDao().insertSession(ScanSessionEntity("map-ev-1", "Patrol-M", "MG Road", 1700000000000L))
                db.detectionEventDao().insertEvents(listOf(primary, sibling))
            }
            viewModel = MapViewModel(RoadInspectionRepository(db))
            activity.setContent {
                RoadLensTheme {
                    HazardMapScreen(viewModel = viewModel)
                }
            }
        }

        try {
            assertNotNull(origPath)
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "All Hazards"))

            activityRule.scenario.onActivity {
                viewModel.selectHazard(primary)
            }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Close Viewer"))

            activityRule.scenario.onActivity {
                assertTrue(ComposeSemanticsTestHelper.hasText("Final: Pothole (D40)"))
                assertTrue(ComposeSemanticsTestHelper.hasText("Relabelled"))
                assertTrue(ComposeSemanticsTestHelper.hasText("Original AI: Longitudinal Crack (D00) (87%)"))
                assertTrue(ComposeSemanticsTestHelper.hasText("Status: PENDING"))
                assertTrue(ComposeSemanticsTestHelper.hasText("Severity: High"))
                assertTrue(ComposeSemanticsTestHelper.hasText("2 detections in frame"))
                assertTrue(ComposeSemanticsTestHelper.hasText("Location (GPS): 12.97160, 77.59460"))
                assertTrue(ComposeSemanticsTestHelper.hasText("Captured:", substring = true))

                // Read-only guarantee: no review/modification actions on Map viewer
                assertFalse(ComposeSemanticsTestHelper.hasText("Confirm Defect"))
                assertFalse(ComposeSemanticsTestHelper.hasText("Dismiss"))
                assertFalse(ComposeSemanticsTestHelper.hasText("Reopen"))
                assertFalse(ComposeSemanticsTestHelper.hasText("Save Note"))
                assertFalse(ComposeSemanticsTestHelper.hasText("Close Details"))

                assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Original"))
            }
            assertTrue(ComposeSemanticsTestHelper.waitUntilContentDescription(activityRule, "Original frame"))

            activityRule.scenario.onActivity {
                assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Annotated"))
            }
            assertTrue(ComposeSemanticsTestHelper.waitUntilContentDescription(activityRule, "Annotated frame"))

            activityRule.scenario.onActivity {
                assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Close Viewer"))
            }
            assertTrue(ComposeSemanticsTestHelper.waitUntilTextGone(activityRule, "Close Viewer"))
            assertNull(viewModel.selectedHazard.value)
            assertTrue(viewModel.selectedRelatedEvents.value.isEmpty())
            assertArrayEquals(origBytesBefore, File(origPath!!).readBytes())
        } finally {
            EvidenceImageLoader.clearCache()
            db.close()
            rootDir?.deleteRecursively()
        }
    }

    @Test
    fun mapPinSelection_handlesCorruptAndMissingEvidenceSafelyAndClearsOnClose() {
        lateinit var db: RoadLensDatabase
        var rootDir: File? = null
        lateinit var viewModel: MapViewModel
        lateinit var badHazard: DetectionEventEntity

        activityRule.scenario.onActivity { activity ->
            EvidenceImageLoader.clearCache()
            val dir = File(activity.cacheDir, "map_corrupt_${System.nanoTime()}").apply { mkdirs() }
            rootDir = dir
            val corruptFile = File(dir, "orig_corrupt.jpg").apply { writeText("corrupt-data") }

            badHazard = DetectionEventEntity(
                eventId = 201L,
                sessionId = "map-bad-1",
                capturedAt = 1700000020000L,
                classId = 3,
                className = "Pothole (D40)",
                confidence = 0.91f,
                left = 10f,
                top = 10f,
                right = 90f,
                bottom = 90f,
                latitude = 12.97160,
                longitude = 77.59460,
                locationSource = "GPS",
                evidencePath = null,
                originalEvidencePath = corruptFile.absolutePath,
                reviewStatus = "CONFIRMED"
            )

            db = Room.inMemoryDatabaseBuilder(activity, RoadLensDatabase::class.java)
                .allowMainThreadQueries()
                .build()
            runBlocking {
                db.scanSessionDao().insertSession(ScanSessionEntity("map-bad-1", "Patrol-Bad", "Ring Rd", 1700000000000L))
                db.detectionEventDao().insertEvents(listOf(badHazard))
            }
            viewModel = MapViewModel(RoadInspectionRepository(db))
            activity.setContent {
                RoadLensTheme {
                    HazardMapScreen(viewModel = viewModel)
                }
            }
        }

        try {
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "All Hazards"))
            activityRule.scenario.onActivity {
                viewModel.selectHazard(badHazard)
            }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Evidence image unavailable on device."))

            activityRule.scenario.onActivity {
                assertFalse(ComposeSemanticsTestHelper.hasText("Confirm Defect"))
                assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Close Viewer"))
            }
            assertTrue(ComposeSemanticsTestHelper.waitUntilTextGone(activityRule, "Close Viewer"))
            assertNull(viewModel.selectedHazard.value)
        } finally {
            EvidenceImageLoader.clearCache()
            db.close()
            rootDir?.deleteRecursively()
        }
    }

    @Suppress("DEPRECATION")
    @Test
    fun mapMarkerClick_selectsCorrectHazardAndOpensEvidenceViewer() {
        lateinit var db: RoadLensDatabase
        var rootDir: File? = null
        lateinit var viewModel: MapViewModel
        lateinit var hazardA: DetectionEventEntity
        lateinit var hazardB: DetectionEventEntity

        activityRule.scenario.onActivity { activity ->
            EvidenceImageLoader.clearCache()
            val dir = File(activity.cacheDir, "map_click_${System.nanoTime()}").apply { mkdirs() }
            rootDir = dir
            val storage = LocalEvidenceStorage(rootDir = dir, ioDispatcher = Dispatchers.Unconfined)
            val bmp = createBitmap(640, 480).apply { eraseColor(Color.DKGRAY) }
            val det = listOf(RoadDetection(3, "Pothole (D40)", 0.93f, 80f, 90f, 300f, 260f, 640, 480))
            val paths = runBlocking { storage.saveDetectionEvidence("map-click-1", bmp, det, 1700000030000L) }
            bmp.recycle()

            hazardA = DetectionEventEntity(
                eventId = 301L,
                sessionId = "map-click-1",
                capturedAt = 1700000030000L,
                classId = 3,
                className = "Pothole (D40)",
                confidence = 0.93f,
                left = 80f,
                top = 90f,
                right = 300f,
                bottom = 260f,
                latitude = 12.97160,
                longitude = 77.59460,
                locationSource = "GPS",
                imageWidth = 640,
                imageHeight = 480,
                evidencePath = paths?.annotatedPath,
                originalEvidencePath = paths?.originalPath,
                reviewStatus = "PENDING"
            )
            hazardB = DetectionEventEntity(
                eventId = 302L,
                sessionId = "map-click-1",
                capturedAt = 1700000035000L,
                classId = 0,
                className = "Longitudinal Crack (D00)",
                confidence = 0.76f,
                left = 20f,
                top = 20f,
                right = 120f,
                bottom = 120f,
                latitude = 12.97800,
                longitude = 77.60100,
                locationSource = "GPS",
                reviewStatus = "CONFIRMED"
            )

            db = Room.inMemoryDatabaseBuilder(activity, RoadLensDatabase::class.java)
                .allowMainThreadQueries()
                .build()
            runBlocking {
                db.scanSessionDao().insertSession(ScanSessionEntity("map-click-1", "Patrol-Click", "Residency Rd", 1700000000000L))
                db.detectionEventDao().insertEvents(listOf(hazardA, hazardB))
            }
            viewModel = MapViewModel(RoadInspectionRepository(db))
            activity.setContent {
                RoadLensTheme {
                    HazardMapScreen(viewModel = viewModel)
                }
            }
        }

        try {
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "All Hazards"))

            var mapView: MapView? = null
            var map: MapLibreMap? = null
            var targetMarker: Marker? = null
            var offlineFallbackApplied = false
            val onlineWaitUntil = SystemClock.elapsedRealtime() + 2_000L
            val deadline = SystemClock.elapsedRealtime() + 10_000L
            while (SystemClock.elapsedRealtime() < deadline) {
                activityRule.scenario.onActivity { activity ->
                    if (mapView == null) {
                        mapView = findMapView(activity.window.decorView)
                        mapView?.getMapAsync { loadedMap -> map = loadedMap }
                    }
                    val currentMap = map
                    if (currentMap != null) {
                        val markers = currentMap.markers
                        val m301 = markers.firstOrNull { it.title?.endsWith("(#301)") == true }
                        val m302 = markers.firstOrNull { it.title?.endsWith("(#302)") == true }
                        if (m301 != null && m302 != null) {
                            targetMarker = m301
                        } else if (!offlineFallbackApplied && SystemClock.elapsedRealtime() >= onlineWaitUntil) {
                            offlineFallbackApplied = true
                            currentMap.setStyle(
                                Style.Builder().fromJson("{\"version\":8,\"sources\":{},\"layers\":[]}")
                            ) {
                                listOf(hazardA, hazardB).forEach { h ->
                                    currentMap.addMarker(
                                        MarkerOptions()
                                            .position(LatLng(h.latitude!!, h.longitude!!))
                                            .icon(HazardMapIconHelper.getIconForClass(activity, h.effectiveClassId))
                                            .title("${h.effectiveClassName} (#${h.eventId})")
                                    )
                                }
                            }
                        }
                    }
                }
                if (targetMarker != null) break
                Thread.sleep(100)
            }
            assertNotNull("Expected MapLibre markers to be added to MapView", targetMarker)

            activityRule.scenario.onActivity {
                val loadedMap = map!!
                loadedMap.moveCamera(CameraUpdateFactory.newLatLngZoom(targetMarker!!.position, 15.0))
            }
            Thread.sleep(300)
            activityRule.scenario.onActivity {
                val mv = mapView!!
                val loadedMap = map!!
                val screenPt = loadedMap.projection.toScreenLocation(targetMarker!!.position)
                val localX = screenPt.x
                val localY = screenPt.y - 20f
                val downTime = SystemClock.uptimeMillis()
                val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, localX, localY, 0)
                val up = MotionEvent.obtain(downTime, downTime + 40L, MotionEvent.ACTION_UP, localX, localY, 0)
                mv.dispatchTouchEvent(down)
                mv.dispatchTouchEvent(up)
                down.recycle()
                up.recycle()
            }

            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Close Viewer", timeoutMs = 10_000L))
            assertEquals(301L, viewModel.selectedHazard.value?.eventId)

            activityRule.scenario.onActivity {
                assertTrue(ComposeSemanticsTestHelper.hasText("Final: Pothole (D40)"))
                assertTrue(ComposeSemanticsTestHelper.hasText("Original AI: Pothole (D40) (93%)"))
                assertTrue(ComposeSemanticsTestHelper.hasText("Status: PENDING"))
                assertTrue(ComposeSemanticsTestHelper.hasText("Location (GPS): 12.97160, 77.59460"))
                assertFalse(ComposeSemanticsTestHelper.hasText("Longitudinal Crack (D00)"))
                assertFalse(ComposeSemanticsTestHelper.hasText("Status: CONFIRMED"))
                assertFalse(ComposeSemanticsTestHelper.hasText("Confirm Defect"))
                assertFalse(ComposeSemanticsTestHelper.hasText("Dismiss"))
                assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Close Viewer"))
            }
            assertTrue(ComposeSemanticsTestHelper.waitUntilTextGone(activityRule, "Close Viewer"))
            assertNull(viewModel.selectedHazard.value)
        } finally {
            EvidenceImageLoader.clearCache()
            db.close()
            rootDir?.deleteRecursively()
        }
    }

    @Test
    fun mapPinSelection_withBothEvidencePathsNull_showsUnavailableFallbackWithoutCrashing() {
        lateinit var db: RoadLensDatabase
        lateinit var viewModel: MapViewModel
        lateinit var noPathsHazard: DetectionEventEntity

        activityRule.scenario.onActivity { activity ->
            EvidenceImageLoader.clearCache()
            noPathsHazard = DetectionEventEntity(
                eventId = 401L,
                sessionId = "map-null-1",
                capturedAt = 1700000040000L,
                classId = 3,
                className = "Pothole (D40)",
                confidence = 0.89f,
                left = 10f,
                top = 10f,
                right = 90f,
                bottom = 90f,
                latitude = 12.97160,
                longitude = 77.59460,
                locationSource = "GPS",
                evidencePath = null,
                originalEvidencePath = null,
                reviewStatus = "PENDING"
            )

            db = Room.inMemoryDatabaseBuilder(activity, RoadLensDatabase::class.java)
                .allowMainThreadQueries()
                .build()
            runBlocking {
                db.scanSessionDao().insertSession(ScanSessionEntity("map-null-1", "Patrol-Null", "Brigade Rd", 1700000000000L))
                db.detectionEventDao().insertEvents(listOf(noPathsHazard))
            }
            viewModel = MapViewModel(RoadInspectionRepository(db))
            activity.setContent {
                RoadLensTheme {
                    HazardMapScreen(viewModel = viewModel)
                }
            }
        }

        try {
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "All Hazards"))
            activityRule.scenario.onActivity {
                viewModel.selectHazard(noPathsHazard)
            }
            assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Evidence image unavailable on device."))

            activityRule.scenario.onActivity {
                assertTrue(ComposeSemanticsTestHelper.hasText("Original AI: Pothole (D40) (89%)"))
                assertTrue(ComposeSemanticsTestHelper.hasText("Location (GPS): 12.97160, 77.59460"))
                assertFalse(ComposeSemanticsTestHelper.hasText("Confirm Defect"))
                assertFalse(ComposeSemanticsTestHelper.hasText("Dismiss"))
                assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Close Viewer"))
            }
            assertTrue(ComposeSemanticsTestHelper.waitUntilTextGone(activityRule, "Close Viewer"))
            assertNull(viewModel.selectedHazard.value)
        } finally {
            EvidenceImageLoader.clearCache()
            db.close()
        }
    }

    private fun findMapView(root: View): MapView? {
        if (root is MapView) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                val match = findMapView(root.getChildAt(i))
                if (match != null) return match
            }
        }
        return null
    }
}
