package com.roadlens.app.ui.screens

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.roadlens.app.data.local.RoadLensDatabase
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.repository.RoadInspectionRepository
import com.roadlens.app.domain.model.MapDefectFilter
import com.roadlens.app.domain.model.MapStatusFilter
import com.roadlens.app.ui.theme.RoadLensTheme
import com.roadlens.app.ui.viewmodel.MapViewModel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.maplibre.android.MapLibre

@RunWith(AndroidJUnit4::class)
class HazardMapScreenComposeTest {

    @get:Rule
    val activityRule = ActivityScenarioRule(ComponentActivity::class.java)

    @Before
    fun setUp() {
        activityRule.scenario.onActivity { activity ->
            MapLibre.getInstance(activity)
        }
    }

    @Test
    fun testHazardMapScreen_directCompositionAndFilterState() {
        activityRule.scenario.onActivity { activity ->
            val db = RoadLensDatabase.getInstance(activity)
            val repo = RoadInspectionRepository(db)
            val viewModel = MapViewModel(repo)

            activity.setContent {
                RoadLensTheme {
                    HazardMapScreen(viewModel = viewModel)
                }
            }

            viewModel.setDefectFilter(MapDefectFilter.POTHOLES)
            assertEquals(MapDefectFilter.POTHOLES, viewModel.defectFilter.value)

            viewModel.setStatusFilter(MapStatusFilter.CONFIRMED)
            assertEquals(MapStatusFilter.CONFIRMED, viewModel.statusFilter.value)
        }
    }

    @Test
    fun testHazardMapScreen_hazardSelectionAndDetailCard(): Unit = runBlocking {
        val sampleHazard = DetectionEventEntity(
            eventId = 501L,
            sessionId = "map-session-1",
            capturedAt = 5000L,
            classId = 3,
            className = "Pothole",
            confidence = 0.94f,
            left = 10f,
            top = 10f,
            right = 80f,
            bottom = 80f,
            latitude = 12.9716,
            longitude = 77.5946,
            reviewStatus = "PENDING"
        )

        activityRule.scenario.onActivity { activity ->
            val db = RoadLensDatabase.getInstance(activity)
            val repo = RoadInspectionRepository(db)
            val viewModel = MapViewModel(repo)

            activity.setContent {
                RoadLensTheme {
                    HazardMapScreen(viewModel = viewModel)
                }
            }

            assertNull(viewModel.selectedHazard.value)

            viewModel.selectHazard(sampleHazard)
            assertEquals(sampleHazard, viewModel.selectedHazard.value)

            viewModel.selectHazard(null)
            assertNull(viewModel.selectedHazard.value)
        }
    }
}
