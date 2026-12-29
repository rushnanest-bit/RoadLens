package com.roadlens.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.annotation.VisibleForTesting
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.roadlens.app.ai.RoadDefectDetector
import com.roadlens.app.data.demo.DemoVideoReplayCoordinator
import com.roadlens.app.data.mode.DemoSessionManager
import com.roadlens.app.data.repository.RoadInspectionDataSource
import com.roadlens.app.data.storage.EvidenceStorage
import com.roadlens.app.ui.RoadLensApp
import com.roadlens.app.ui.theme.RoadLensTheme
import com.roadlens.app.ui.viewmodel.DemoModeViewModel
import com.roadlens.app.ui.viewmodel.DemoVideoReplayViewModel
import com.roadlens.app.ui.viewmodel.MapViewModel
import com.roadlens.app.ui.viewmodel.ReportViewModel
import com.roadlens.app.ui.viewmodel.ReviewViewModel
import com.roadlens.app.ui.viewmodel.ScanViewModel
import org.maplibre.android.MapLibre

/**
 * Main application entry point for RoadLens.
 * Maintained well below 200 lines strictly per project engineering rules.
 */
class MainActivity : ComponentActivity() {

    private lateinit var yoloDetector: RoadDefectDetector
    private lateinit var evidenceStorage: EvidenceStorage
    private lateinit var repository: RoadInspectionDataSource
    private lateinit var sessionManager: DemoSessionManager
    private lateinit var demoVideoReplayCoordinator: DemoVideoReplayCoordinator

    private val scanViewModel: ScanViewModel by viewModels {
        viewModelFactory {
            initializer { ScanViewModel(yoloDetector, repository, evidenceStorage, sessionManager = sessionManager) }
        }
    }

    private val demoModeViewModel: DemoModeViewModel by viewModels {
        viewModelFactory { initializer { DemoModeViewModel(sessionManager) } }
    }

    private val demoVideoReplayViewModel: DemoVideoReplayViewModel by viewModels {
        viewModelFactory { initializer { DemoVideoReplayViewModel(demoVideoReplayCoordinator) } }
    }

    @get:VisibleForTesting
    internal val demoModeViewModelForTesting: DemoModeViewModel
        get() = demoModeViewModel

    @get:VisibleForTesting
    internal val demoVideoReplayViewModelForTesting: DemoVideoReplayViewModel
        get() = demoVideoReplayViewModel

    @get:VisibleForTesting
    internal val detectorForTesting: RoadDefectDetector
        get() = yoloDetector

    @get:VisibleForTesting
    internal val scanViewModelForTesting: ScanViewModel
        get() = scanViewModel

    @get:VisibleForTesting
    internal val mapViewModelForTesting: MapViewModel
        get() = mapViewModel

    @get:VisibleForTesting
    internal val reportViewModelForTesting: ReportViewModel
        get() = reportViewModel

    @get:VisibleForTesting
    internal val reviewViewModelForTesting: ReviewViewModel
        get() = reviewViewModel

    @get:VisibleForTesting
    internal val repositoryForTesting: RoadInspectionDataSource
        get() = repository

    @get:VisibleForTesting
    internal val evidenceStorageForTesting: EvidenceStorage
        get() = evidenceStorage

    @get:VisibleForTesting
    internal val sessionManagerForTesting: DemoSessionManager
        get() = sessionManager

    private val mapViewModel: MapViewModel by viewModels {
        viewModelFactory {
            initializer { MapViewModel(repository, sessionManager) }
        }
    }

    private val reportViewModel: ReportViewModel by viewModels {
        viewModelFactory {
            initializer { ReportViewModel(repository, sessionManager = sessionManager) }
        }
    }

    private val reviewViewModel: ReviewViewModel by viewModels {
        viewModelFactory {
            initializer { ReviewViewModel(repository, sessionManager) }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        MapLibre.getInstance(this)
        val app = application as RoadLensApplication
        evidenceStorage = app.getLiveEvidenceStorage()
        repository = app.getModeAwareRepository()
        sessionManager = app.getDemoSessionManager()
        yoloDetector = app.getRoadDefectDetector()
        demoVideoReplayCoordinator = app.getDemoVideoReplayCoordinator()

        setContent {
            RoadLensTheme {
                RoadLensApp(
                    viewModel = scanViewModel,
                    mapViewModel = mapViewModel,
                    reportViewModel = reportViewModel,
                    reviewViewModel = reviewViewModel,
                    demoModeViewModel = demoModeViewModel,
                    demoVideoReplayViewModel = demoVideoReplayViewModel,
                    detector = yoloDetector
                )
            }
        }
    }
}
