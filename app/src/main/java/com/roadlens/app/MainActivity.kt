package com.roadlens.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.annotation.VisibleForTesting
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.roadlens.app.ai.RoadDefectDetector
import com.roadlens.app.data.local.RoadLensDatabase
import com.roadlens.app.data.repository.RoadInspectionRepository
import com.roadlens.app.data.storage.EvidenceStorage
import com.roadlens.app.data.storage.LocalEvidenceStorage
import com.roadlens.app.ui.RoadLensApp
import com.roadlens.app.ui.theme.RoadLensTheme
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
    private lateinit var repository: RoadInspectionRepository

    private val scanViewModel: ScanViewModel by viewModels {
        viewModelFactory {
            initializer { ScanViewModel(yoloDetector, repository, evidenceStorage) }
        }
    }

    @get:VisibleForTesting
    internal val detectorForTesting: RoadDefectDetector
        get() = yoloDetector

    @get:VisibleForTesting
    internal val scanViewModelForTesting: ScanViewModel
        get() = scanViewModel

    private val mapViewModel: MapViewModel by viewModels {
        viewModelFactory {
            initializer { MapViewModel(repository) }
        }
    }

    private val reportViewModel: ReportViewModel by viewModels {
        viewModelFactory {
            initializer { ReportViewModel(repository) }
        }
    }

    private val reviewViewModel: ReviewViewModel by viewModels {
        viewModelFactory {
            initializer { ReviewViewModel(repository) }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        MapLibre.getInstance(this)
        val database = RoadLensDatabase.getInstance(applicationContext)
        evidenceStorage = LocalEvidenceStorage(applicationContext)
        val installedAppVersion = runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: BuildConfig.VERSION_NAME
        repository = RoadInspectionRepository(
            database = database,
            evidenceStorage = evidenceStorage,
            appVersion = installedAppVersion,
            modelVersion = BuildConfig.MODEL_VERSION
        )
        yoloDetector = (application as RoadLensApplication).getRoadDefectDetector()

        setContent {
            RoadLensTheme {
                RoadLensApp(
                    viewModel = scanViewModel,
                    mapViewModel = mapViewModel,
                    reportViewModel = reportViewModel,
                    reviewViewModel = reviewViewModel,
                    detector = yoloDetector
                )
            }
        }
    }
}
