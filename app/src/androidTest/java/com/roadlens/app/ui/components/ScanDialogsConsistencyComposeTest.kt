package com.roadlens.app.ui.components

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.roadlens.app.ui.ComposeSemanticsTestHelper
import com.roadlens.app.ui.theme.RoadLensTheme
import com.roadlens.app.ui.viewmodel.SessionSummaryData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@OptIn(InternalComposeUiApi::class)
@RunWith(AndroidJUnit4::class)
class ScanDialogsConsistencyComposeTest {

    @get:Rule
    val activityRule = ActivityScenarioRule(ComponentActivity::class.java)

    @Test
    fun startScanDialog_darkTheme_allFourFieldsHaveDarkTextVisibleLabelsAndTealFocus() {
        var confirmed: List<String?>? = null

        activityRule.scenario.onActivity { activity ->
            activity.setContent {
                RoadLensTheme(darkTheme = true) {
                    StartScanDialog(
                        initialVehicle = "KA01AB1234",
                        onDismiss = {},
                        onConfirm = { _, _ -> },
                        onConfirmDetails = { veh, loc, route, op ->
                            confirmed = listOf(veh, loc, route, op)
                        }
                    )
                }
            }
        }

        assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Start Live Fleet Scan"))

        activityRule.scenario.onActivity {
            assertTrue(ComposeSemanticsTestHelper.hasText("Vehicle Registration"))
            assertTrue(ComposeSemanticsTestHelper.hasText("Start Location Name"))
            assertTrue(ComposeSemanticsTestHelper.hasText("Route Name (Optional)"))
            assertTrue(ComposeSemanticsTestHelper.hasText("Operator Name (Optional)"))
            assertTrue(ComposeSemanticsTestHelper.hasText("KA01AB1234"))

            assertTrue(focusEditableField(1))
        }
        assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Depot North / MG Road"))
        activityRule.scenario.onActivity {
            assertTrue(ComposeSemanticsTestHelper.setTextAtIndex(1, "Depot North"))
            assertTrue(focusEditableField(2))
        }
        assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "NH-44 Northbound"))
        activityRule.scenario.onActivity {
            assertTrue(ComposeSemanticsTestHelper.setTextAtIndex(2, "NH-44 Northbound"))
            assertTrue(focusEditableField(3))
        }
        assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Driver / Technician"))
        activityRule.scenario.onActivity {
            assertTrue(ComposeSemanticsTestHelper.setTextAtIndex(3, "Alex"))
        }
        assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Alex"))
        Thread.sleep(200L)

        var renderedBitmap: Bitmap? = null
        var dialogRect: Rect? = null
        var vehicleRect: Rect? = null
        var locationRect: Rect? = null
        var routeRect: Rect? = null
        var operatorRect: Rect? = null
        activityRule.scenario.onActivity {
            val viewRoot = findDialogViewRoot("Start Live Fleet Scan")
            assertNotNull(viewRoot)
            val vr = viewRoot!!
            val rootNode = vr.semanticsOwner.rootSemanticsNode
            dialogRect = rootNode.boundsInRoot
            vehicleRect = findNodeByText(rootNode, "KA01AB1234")?.boundsInRoot
            locationRect = findNodeByText(rootNode, "Depot North")?.boundsInRoot
            routeRect = findNodeByText(rootNode, "NH-44 Northbound")?.boundsInRoot
            operatorRect = findNodeByText(rootNode, "Alex")?.boundsInRoot
            renderedBitmap = renderViewToBitmap(vr.view)
        }

        val bitmap = renderedBitmap!!
        try {
            val rect = dialogRect!!
            val totalSampled = sampledPixelCount(bitmap, rect, step = 2)
            val whitePixels = countPixelsInRect(bitmap, rect, step = 2) { r, g, b ->
                r >= 240 && g >= 240 && b >= 240
            }
            assertTrue(
                "Expected light white dialog surface (white=$whitePixels / $totalSampled)",
                whitePixels > totalSampled / 3
            )

            assertTrue("Unfocused Vehicle field should have dark text", hasDarkTextPixels(bitmap, vehicleRect!!))
            assertTrue("Unfocused Start Location field should have dark text", hasDarkTextPixels(bitmap, locationRect!!))
            assertTrue("Unfocused Route field should have dark text", hasDarkTextPixels(bitmap, routeRect!!))

            assertTrue("Focused Operator field should have dark text", hasDarkTextPixels(bitmap, operatorRect!!))
            assertTrue("Focused Operator field should preserve teal border/cursor", hasTealPixels(bitmap, operatorRect!!, expandPx = 14))
        } finally {
            bitmap.recycle()
        }

        activityRule.scenario.onActivity {
            assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Start Scan"))
        }
        ComposeSemanticsTestHelper.waitForIdle()
        assertEquals(listOf("KA01AB1234", "Depot North", "NH-44 Northbound", "Alex"), confirmed)
    }

    @Test
    fun stopScanDialog_darkTheme_enteredTextHasDarkContrastAndTealFocus() {
        var confirmedLocation: String? = null
        var dismissed = false

        activityRule.scenario.onActivity { activity ->
            activity.setContent {
                RoadLensTheme(darkTheme = true) {
                    StopScanDialog(
                        totalDetections = 4,
                        onDismiss = { dismissed = true },
                        onConfirm = { loc -> confirmedLocation = loc }
                    )
                }
            }
        }

        assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Complete Scan Session"))
        activityRule.scenario.onActivity {
            assertTrue(ComposeSemanticsTestHelper.hasText("Stop Location Name"))
            assertTrue(focusEditableField(0))
        }
        assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Central Terminal / Indiranagar"))
        activityRule.scenario.onActivity {
            assertTrue(ComposeSemanticsTestHelper.setTextAtIndex(0, "South Terminal"))
        }
        assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "South Terminal"))
        Thread.sleep(200L)

        var renderedBitmap: Bitmap? = null
        var dialogRect: Rect? = null
        var locationRect: Rect? = null
        activityRule.scenario.onActivity {
            val viewRoot = findDialogViewRoot("Complete Scan Session")
            assertNotNull(viewRoot)
            val vr = viewRoot!!
            val rootNode = vr.semanticsOwner.rootSemanticsNode
            dialogRect = rootNode.boundsInRoot
            locationRect = findNodeByText(rootNode, "South Terminal")?.boundsInRoot
            renderedBitmap = renderViewToBitmap(vr.view)
        }

        val bitmap = renderedBitmap!!
        try {
            val rect = dialogRect!!
            val totalSampled = sampledPixelCount(bitmap, rect, step = 2)
            val whitePixels = countPixelsInRect(bitmap, rect, step = 2) { r, g, b ->
                r >= 240 && g >= 240 && b >= 240
            }
            assertTrue(
                "Expected light white dialog surface (white=$whitePixels / $totalSampled)",
                whitePixels > totalSampled / 3
            )
            assertTrue(
                "Focused Stop Location field should have dark entered text",
                hasDarkTextPixels(bitmap, locationRect!!)
            )
            assertTrue(
                "Focused Stop Location field should preserve teal border/cursor",
                hasTealPixels(bitmap, locationRect!!, expandPx = 14)
            )
        } finally {
            bitmap.recycle()
        }

        activityRule.scenario.onActivity {
            assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Finish & Save"))
        }
        ComposeSemanticsTestHelper.waitForIdle()
        assertEquals("South Terminal", confirmedLocation)

        activityRule.scenario.onActivity {
            assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Cancel"))
        }
        ComposeSemanticsTestHelper.waitForIdle()
        assertTrue(dismissed)
    }

    @Test
    fun scanCompletionDialog_darkTheme_usesLightSurfaceNavyActionsAndTealAccents() {
        var viewedReport = false
        var dismissed = false
        val summary = SessionSummaryData(
            sessionId = "sess-ui-1",
            vehicleLabel = "KA01AB1234",
            startLocation = "North Depot",
            stopLocation = "South Terminal",
            totalDetections = 12,
            potholes = 5,
            cracks = 7,
            completedAt = 1700000300000L,
            distanceM = 1450f,
            totalAnalyzedFrames = 420,
            validGpsFixCount = 38
        )

        activityRule.scenario.onActivity { activity ->
            activity.setContent {
                RoadLensTheme(darkTheme = true) {
                    ScanCompletionDialog(
                        summary = summary,
                        onViewReport = { viewedReport = true },
                        onDismiss = { dismissed = true }
                    )
                }
            }
        }

        assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Scan Session Completed"))
        activityRule.scenario.onActivity {
            assertTrue(ComposeSemanticsTestHelper.hasText("KA01AB1234"))
            assertTrue(ComposeSemanticsTestHelper.hasText("INSPECTION ROUTE"))
            assertTrue(ComposeSemanticsTestHelper.hasText("North Depot → South Terminal"))
            assertTrue(ComposeSemanticsTestHelper.hasText("Distance: 1.45 km • 420 frames • 38 GPS fixes"))
            assertTrue(ComposeSemanticsTestHelper.hasText("DETECTION STATISTICS"))
            assertTrue(ComposeSemanticsTestHelper.hasText("Total Defects"))
            assertTrue(ComposeSemanticsTestHelper.hasText("12"))
            assertTrue(ComposeSemanticsTestHelper.hasText("Potholes"))
            assertTrue(ComposeSemanticsTestHelper.hasText("5"))
            assertTrue(ComposeSemanticsTestHelper.hasText("Cracks"))
            assertTrue(ComposeSemanticsTestHelper.hasText("7"))
            assertTrue(ComposeSemanticsTestHelper.hasText("View Report"))
            assertTrue(ComposeSemanticsTestHelper.hasText("Done"))
        }
        Thread.sleep(200L)

        var renderedBitmap: Bitmap? = null
        var dialogRect: Rect? = null
        var viewReportRect: Rect? = null
        activityRule.scenario.onActivity {
            val viewRoot = findDialogViewRoot("Scan Session Completed")
            assertNotNull(viewRoot)
            val vr = viewRoot!!
            val rootNode = vr.semanticsOwner.rootSemanticsNode
            dialogRect = rootNode.boundsInRoot
            viewReportRect = findNodeByText(rootNode, "View Report")?.boundsInRoot
            renderedBitmap = renderViewToBitmap(vr.view)
        }

        val bitmap = renderedBitmap!!
        try {
            val rect = dialogRect!!
            val totalSampled = sampledPixelCount(bitmap, rect, step = 2)
            val whitePixels = countPixelsInRect(bitmap, rect, step = 2) { r, g, b ->
                r >= 240 && g >= 240 && b >= 240
            }
            val darkSurfacePixels = countPixelsInRect(bitmap, rect, step = 2) { r, g, b ->
                r < 50 && g < 50 && b < 60
            }
            assertTrue(
                "Expected light dialog surface (white=$whitePixels / $totalSampled, dark=$darkSurfacePixels)",
                whitePixels > totalSampled / 3 && whitePixels > darkSurfacePixels * 2
            )

            val tealPixels = countPixelsInRect(bitmap, rect, step = 2) { r, g, b ->
                g > r + 40 && b > r + 40 && g >= 120
            }
            assertTrue("Expected teal success accents in ScanCompletionDialog", tealPixels > 10)

            assertTrue(
                "Expected navy View Report primary button",
                hasNavyPixels(bitmap, viewReportRect!!, expandPx = 16)
            )
        } finally {
            bitmap.recycle()
        }

        activityRule.scenario.onActivity {
            assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("View Report"))
        }
        ComposeSemanticsTestHelper.waitForIdle()
        assertTrue(viewedReport)

        activityRule.scenario.onActivity {
            assertTrue(ComposeSemanticsTestHelper.clickNodeWithText("Done"))
        }
        ComposeSemanticsTestHelper.waitForIdle()
        assertTrue(dismissed)
    }

    private fun renderViewToBitmap(view: View): Bitmap {
        val bitmap = Bitmap.createBitmap(view.width.coerceAtLeast(1), view.height.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        view.draw(canvas)
        return bitmap
    }

    private fun focusEditableField(index: Int): Boolean {
        val editableNodes = ComposeSemanticsTestHelper.collectAllSemanticsNodes().filter {
            it.config.getOrNull(SemanticsActions.SetText) != null
        }
        val target = editableNodes.getOrNull(index) ?: return false
        return target.config.getOrNull(SemanticsActions.RequestFocus)?.action?.invoke() == true
    }

    private fun findDialogViewRoot(anchorText: String): ViewRootForTest? {
        val roots = mutableListOf<ViewRootForTest>()
        WindowInspector.getGlobalWindowViews().forEach { collectViewRoots(it, roots) }
        return roots.firstOrNull { findNodeByText(it.semanticsOwner.rootSemanticsNode, anchorText) != null }
    }

    private fun findNodeByText(node: SemanticsNode, text: String): SemanticsNode? {
        val texts = node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
        val editable = node.config.getOrNull(SemanticsProperties.EditableText)?.text
        if (texts.any { it == text } || editable == text) return node
        for (child in node.children) {
            val found = findNodeByText(child, text)
            if (found != null) return found
        }
        return null
    }

    private fun collectViewRoots(view: View, out: MutableList<ViewRootForTest>) {
        if (view is ViewRootForTest) out.add(view)
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) collectViewRoots(view.getChildAt(i), out)
        }
    }

    private fun hasDarkTextPixels(bitmap: Bitmap, rect: Rect): Boolean =
        countPixelsInRect(bitmap, rect, step = 1, expandPx = 4) { r, g, b ->
            r < 110 && g < 115 && b < 130
        } > 10

    private fun hasTealPixels(bitmap: Bitmap, rect: Rect, expandPx: Int): Boolean =
        countPixelsInRect(bitmap, rect, step = 1, expandPx = expandPx) { r, g, b ->
            g > r + 40 && b > r + 40 && g >= 120
        } > 10

    private fun hasNavyPixels(bitmap: Bitmap, rect: Rect, expandPx: Int): Boolean =
        countPixelsInRect(bitmap, rect, step = 1, expandPx = expandPx) { r, g, b ->
            r < 40 && g in 15..60 && b in 40..95
        } > 30

    private fun sampledPixelCount(bitmap: Bitmap, rect: Rect, step: Int): Int {
        val left = rect.left.toInt().coerceIn(0, bitmap.width - 1)
        val top = rect.top.toInt().coerceIn(0, bitmap.height - 1)
        val right = rect.right.toInt().coerceIn(left + 1, bitmap.width)
        val bottom = rect.bottom.toInt().coerceIn(top + 1, bitmap.height)
        val cols = ((right - left) + step - 1) / step
        val rows = ((bottom - top) + step - 1) / step
        return cols * rows
    }

    private inline fun countPixelsInRect(
        bitmap: Bitmap,
        rect: Rect,
        step: Int,
        expandPx: Int = 0,
        predicate: (Int, Int, Int) -> Boolean
    ): Int {
        val left = (rect.left - expandPx).toInt().coerceIn(0, bitmap.width - 1)
        val top = (rect.top - expandPx).toInt().coerceIn(0, bitmap.height - 1)
        val right = (rect.right + expandPx).toInt().coerceIn(left + 1, bitmap.width)
        val bottom = (rect.bottom + expandPx).toInt().coerceIn(top + 1, bitmap.height)
        var count = 0
        for (y in top until bottom step step) {
            for (x in left until right step step) {
                val px = bitmap.getPixel(x, y)
                if (predicate(Color.red(px), Color.green(px), Color.blue(px))) count++
            }
        }
        return count
    }
}
