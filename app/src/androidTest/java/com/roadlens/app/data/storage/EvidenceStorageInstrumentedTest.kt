package com.roadlens.app.data.storage

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.roadlens.app.domain.model.RoadDetection
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Instrumented tests verifying real Android Bitmap JPEG encoding, YoloAnnotationDrawer overlay,
 * atomic partial-failure cleanup, and session directory cleanup.
 */
@RunWith(AndroidJUnit4::class)
class EvidenceStorageInstrumentedTest {

    private lateinit var testRootDir: File

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        testRootDir = File(context.filesDir, "evidence_test_${System.currentTimeMillis()}")
        testRootDir.mkdirs()
    }

    @After
    fun tearDown() {
        testRootDir.deleteRecursively()
    }

    @Test
    fun testSaveDetectionEvidence_producesDistinctOriginalAndAnnotatedJpegsWithoutRecyclingInput() = runBlocking {
        val storage = LocalEvidenceStorage(rootDir = testRootDir)
        val inputBitmap = Bitmap.createBitmap(640, 480, Bitmap.Config.ARGB_8888).apply {
            Canvas(this).drawColor(Color.DKGRAY)
        }
        val detections = listOf(
            RoadDetection(3, "Pothole (D40)", 0.93f, 80f, 100f, 240f, 260f, 640, 480),
            RoadDetection(0, "Longitudinal Crack (D00)", 0.81f, 320f, 60f, 400f, 380f, 640, 480)
        )

        val paths = storage.saveDetectionEvidence("sess-inst-1", inputBitmap, detections, 1700000000000L)
        assertNotNull(paths)
        assertFalse("Caller retains ownership of inputBitmap", inputBitmap.isRecycled)

        val origFile = File(paths!!.originalPath)
        val annFile = File(paths.annotatedPath)
        assertTrue(origFile.exists() && origFile.length() > 0L)
        assertTrue(annFile.exists() && annFile.length() > 0L)
        assertNotEquals(origFile.absolutePath, annFile.absolutePath)

        val decodedOrig = BitmapFactory.decodeFile(origFile.absolutePath)
        val decodedAnn = BitmapFactory.decodeFile(annFile.absolutePath)
        assertNotNull(decodedOrig)
        assertNotNull(decodedAnn)
        assertEquals(640, decodedOrig.width)
        assertEquals(480, decodedOrig.height)
        assertEquals(640, decodedAnn.width)
        assertEquals(480, decodedAnn.height)

        // Annotated image must differ visually from uniform DKGRAY original due to bounding boxes & labels
        assertNotEquals(decodedOrig.getPixel(80, 100), decodedAnn.getPixel(80, 100))

        decodedOrig.recycle()
        decodedAnn.recycle()
        inputBitmap.recycle()
    }

    @Test
    fun testSaveDetectionEvidence_partialWriteFailure_cleansUpOriginalFile() = runBlocking {
        var calls = 0
        val storage = LocalEvidenceStorage(
            rootDir = testRootDir,
            bitmapWriter = { bmp, file ->
                calls++
                if (calls == 1) {
                    file.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 90, it) }
                } else {
                    false // Simulate second write failure
                }
            }
        )
        val inputBitmap = Bitmap.createBitmap(320, 240, Bitmap.Config.ARGB_8888)
        val detections = listOf(RoadDetection(3, "Pothole", 0.9f, 20f, 20f, 100f, 100f, 320, 240))

        val paths = storage.saveDetectionEvidence("sess-partial", inputBitmap, detections, 5000L)
        assertNull(paths)
        assertTrue(File(testRootDir, "sess-partial").listFiles().orEmpty().isEmpty())
        inputBitmap.recycle()
    }
}
