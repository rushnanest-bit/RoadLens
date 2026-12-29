package com.roadlens.app

import android.app.Application
import androidx.annotation.VisibleForTesting
import com.roadlens.app.ai.OnnxYoloDetector
import com.roadlens.app.ai.RoadDefectDetector
import com.roadlens.app.data.demo.AndroidDemoVideoFrameSampler
import com.roadlens.app.data.demo.DemoVideoReplayCoordinator
import com.roadlens.app.data.local.RoadLensDatabase
import com.roadlens.app.data.mode.DemoSessionManager
import com.roadlens.app.data.mode.ModeAwareRoadInspectionRepository
import com.roadlens.app.data.repository.RoadInspectionRepository
import com.roadlens.app.data.storage.DemoEvidenceStorage
import com.roadlens.app.data.storage.DemoEvidenceStorageHelpers
import com.roadlens.app.data.storage.EvidenceStorage
import com.roadlens.app.data.storage.LocalEvidenceStorage
import com.roadlens.app.data.storage.OrphanCleanupResult
import com.roadlens.app.data.storage.StartupOrphanCleanupCoordinator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.io.File

/**
 * Application-level owner for process-wide resources whose lifetime spans
 * Activity configuration changes and retained ViewModels.
 */
class RoadLensApplication : Application() {

    private val detectorLock = Any()
    private val graphLock = Any()

    @Volatile
    private var sharedDetector: RoadDefectDetector? = null

    @Volatile
    private var sharedEvidenceStorage: EvidenceStorage? = null

    @Volatile
    private var sharedLiveRepository: RoadInspectionRepository? = null

    @Volatile
    private var sharedDemoSessionManager: DemoSessionManager? = null

    @Volatile
    private var sharedModeRepository: ModeAwareRoadInspectionRepository? = null

    @Volatile
    private var sharedVideoReplayCoordinator: DemoVideoReplayCoordinator? = null

    val appScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val startupCleanupCoordinator by lazy {
        StartupOrphanCleanupCoordinator(
            demoEvidenceRootDirProvider = { demoEvidenceRootDir() },
            cleanupScope = appScope,
            ioDispatcher = Dispatchers.IO,
            isProtectedRun = { dir ->
                val activeRunId = sharedDemoSessionManager?.currentContext?.demoRunId ?: return@StartupOrphanCleanupCoordinator false
                dir.name == DemoEvidenceStorageHelpers.sanitizeRunId(activeRunId)
            }
        )
    }

    @get:VisibleForTesting
    @Volatile
    internal var detectorCreationCountForTesting: Int = 0
        private set

    @get:VisibleForTesting
    @Volatile
    internal var demoSessionManagerCreationCountForTesting: Int = 0
        private set

    override fun onCreate() {
        super.onCreate()
        startupCleanupCoordinator.startIfNeeded()
    }

    fun getRoadDefectDetector(): RoadDefectDetector {
        sharedDetector?.let { return it }
        return synchronized(detectorLock) {
            sharedDetector ?: createDetector().also {
                sharedDetector = it
                detectorCreationCountForTesting += 1
            }
        }
    }

    fun getDatabase(): RoadLensDatabase = RoadLensDatabase.getInstance(applicationContext)

    fun getLiveEvidenceStorage(): EvidenceStorage {
        sharedEvidenceStorage?.let { return it }
        return synchronized(graphLock) {
            sharedEvidenceStorage ?: LocalEvidenceStorage(applicationContext).also { sharedEvidenceStorage = it }
        }
    }

    fun getLiveRepository(): RoadInspectionRepository {
        sharedLiveRepository?.let { return it }
        return synchronized(graphLock) {
            sharedLiveRepository ?: RoadInspectionRepository(
                database = getDatabase(),
                evidenceStorage = getLiveEvidenceStorage(),
                appVersion = resolveInstalledAppVersion(),
                modelVersion = BuildConfig.MODEL_VERSION
            ).also { sharedLiveRepository = it }
        }
    }

    fun getDemoSessionManager(): DemoSessionManager {
        startupCleanupCoordinator.startIfNeeded()
        sharedDemoSessionManager?.let { return it }
        return synchronized(graphLock) {
            sharedDemoSessionManager ?: DemoSessionManager(
                productionDataSource = getLiveRepository(),
                productionEvidenceStorage = getLiveEvidenceStorage(),
                demoEvidenceRootDir = demoEvidenceRootDir(),
                appVersion = resolveInstalledAppVersion(),
                modelVersion = BuildConfig.MODEL_VERSION,
                ioDispatcher = Dispatchers.IO,
                cleanupScope = appScope,
                onContextRetired = { retired -> sharedVideoReplayCoordinator?.onModeContextRetired(retired) },
                onModeTransitioned = { next -> sharedVideoReplayCoordinator?.onModeTransitioned(next) },
                awaitStartupCleanup = { startupCleanupCoordinator.awaitReady() }
            ).also {
                sharedDemoSessionManager = it
                demoSessionManagerCreationCountForTesting += 1
            }
        }
    }

    fun getModeAwareRepository(): ModeAwareRoadInspectionRepository {
        sharedModeRepository?.let { return it }
        return synchronized(graphLock) {
            sharedModeRepository ?: ModeAwareRoadInspectionRepository(getDemoSessionManager()).also {
                sharedModeRepository = it
            }
        }
    }

    fun getDemoVideoReplayCoordinator(): DemoVideoReplayCoordinator {
        sharedVideoReplayCoordinator?.let { return it }
        return synchronized(graphLock) {
            sharedVideoReplayCoordinator ?: DemoVideoReplayCoordinator(
                detector = getRoadDefectDetector(),
                sessionManager = getDemoSessionManager(),
                frameSampler = AndroidDemoVideoFrameSampler(applicationContext),
                scope = appScope
            ).also { sharedVideoReplayCoordinator = it }
        }
    }

    internal fun demoEvidenceRootDir(): File = File(filesDir, DemoEvidenceStorage.DEMO_EVIDENCE_FOLDER)

    internal fun createDetector(): RoadDefectDetector = OnnxYoloDetector(applicationContext)

    @VisibleForTesting
    internal suspend fun awaitStartupOrphanCleanupForTesting(): OrphanCleanupResult? {
        startupCleanupCoordinator.awaitReady()
        return startupCleanupCoordinator.lastResult
    }

    private fun resolveInstalledAppVersion(): String = runCatching {
        packageManager.getPackageInfo(packageName, 0).versionName
    }.getOrNull()?.takeIf { it.isNotBlank() } ?: BuildConfig.VERSION_NAME

    override fun onTerminate() {
        sharedVideoReplayCoordinator?.cancelReplay("Application terminated.")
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
