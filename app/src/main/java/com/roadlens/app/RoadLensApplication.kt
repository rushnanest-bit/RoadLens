package com.roadlens.app

import android.app.Application
import androidx.annotation.VisibleForTesting
import com.roadlens.app.ai.OnnxYoloDetector
import com.roadlens.app.ai.RoadDefectDetector

/**
 * Application-level owner for process-wide resources whose lifetime spans
 * Activity configuration changes and retained ViewModels.
 */
class RoadLensApplication : Application() {

    private val detectorLock = Any()

    @Volatile
    private var sharedDetector: RoadDefectDetector? = null

    @get:VisibleForTesting
    @Volatile
    internal var detectorCreationCountForTesting: Int = 0
        private set

    fun getRoadDefectDetector(): RoadDefectDetector {
        sharedDetector?.let { return it }
        return synchronized(detectorLock) {
            sharedDetector ?: createDetector().also {
                sharedDetector = it
                detectorCreationCountForTesting += 1
            }
        }
    }

    internal fun createDetector(): RoadDefectDetector = OnnxYoloDetector(applicationContext)

    override fun onTerminate() {
        closeSharedDetector()
        super.onTerminate()
    }

    internal fun closeSharedDetector() {
        val toClose = synchronized(detectorLock) {
            sharedDetector.also { sharedDetector = null }
        }
        toClose?.close()
    }
}
