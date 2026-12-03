package com.roadlens.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.roadlens.app.ai.OnnxYoloDetector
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
        object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T =
                ScanViewModel(yoloDetector, repository, evidenceStorage) as T
        }
    }

    private val mapViewModel: MapViewModel by viewModels {
        object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = MapViewModel(repository) as T
        }
    }

    private val reportViewModel: ReportViewModel by viewModels {
        object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = ReportViewModel(repository) as T
        }
    }

    private val reviewViewModel: ReviewViewModel by viewModels {
        object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = ReviewViewModel(repository) as T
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
        yoloDetector = OnnxYoloDetector(applicationContext)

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

    override fun onDestroy() {
        super.onDestroy()
        if (::yoloDetector.isInitialized) {
            yoloDetector.close()
        }
    }
}
