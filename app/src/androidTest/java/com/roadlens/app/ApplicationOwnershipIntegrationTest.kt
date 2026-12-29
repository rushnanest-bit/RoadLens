package com.roadlens.app

import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.roadlens.app.data.mode.AppDataMode
import com.roadlens.app.data.mode.ModeTransitionResult
import com.roadlens.app.domain.util.PermissionHelper
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class ApplicationOwnershipIntegrationTest {

    @Test
    fun testApplication_ownsSingletons_andMainActivitySharesThemAcrossRecreation() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val packageName = instrumentation.targetContext.packageName
        PermissionHelper.REQUIRED_SCAN_PERMISSIONS.forEach { permission ->
            instrumentation.uiAutomation.grantRuntimePermission(packageName, permission)
        }

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var app: RoadLensApplication
            lateinit var repoBefore: Any
            lateinit var storageBefore: Any
            lateinit var sessionManagerBefore: Any
            lateinit var scanVmBefore: Any
            lateinit var mapVmBefore: Any
            lateinit var reportVmBefore: Any
            lateinit var reviewVmBefore: Any

            scenario.onActivity { activity ->
                app = activity.application as RoadLensApplication
                assertEquals(1, app.demoSessionManagerCreationCountForTesting)
                assertSame(app.getModeAwareRepository(), activity.repositoryForTesting)
                assertSame(app.getLiveEvidenceStorage(), activity.evidenceStorageForTesting)
                assertSame(app.getDemoSessionManager(), activity.sessionManagerForTesting)
                assertSame(app.getDemoSessionManager(), activity.scanViewModelForTesting.attachedSessionManager)

                repoBefore = activity.repositoryForTesting
                storageBefore = activity.evidenceStorageForTesting
                sessionManagerBefore = activity.sessionManagerForTesting
                scanVmBefore = activity.scanViewModelForTesting
                mapVmBefore = activity.mapViewModelForTesting
                reportVmBefore = activity.reportViewModelForTesting
                reviewVmBefore = activity.reviewViewModelForTesting
            }

            scenario.recreate()

            scenario.onActivity { activity ->
                assertEquals(1, app.demoSessionManagerCreationCountForTesting)
                assertSame(app.getModeAwareRepository(), activity.repositoryForTesting)
                assertSame(app.getLiveEvidenceStorage(), activity.evidenceStorageForTesting)
                assertSame(app.getDemoSessionManager(), activity.sessionManagerForTesting)

                assertSame(repoBefore, activity.repositoryForTesting)
                assertSame(storageBefore, activity.evidenceStorageForTesting)
                assertSame(sessionManagerBefore, activity.sessionManagerForTesting)
                assertSame(scanVmBefore, activity.scanViewModelForTesting)
                assertSame(mapVmBefore, activity.mapViewModelForTesting)
                assertSame(reportVmBefore, activity.reportViewModelForTesting)
                assertSame(reviewVmBefore, activity.reviewViewModelForTesting)
                assertSame(app.getDemoSessionManager(), activity.scanViewModelForTesting.attachedSessionManager)
            }
        }
    }

    @Test
    fun testApplication_startupOrphanCleanup_andDemoModeLifecyclePreserveLiveFiles() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as RoadLensApplication
        val liveDir = File(app.filesDir, "evidence").apply { mkdirs() }
        val liveSentinel = File(liveDir, "step4a_live_sentinel.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val unrelatedSentinel = File(app.filesDir, "step4a_unrelated.txt").apply { writeText("keep") }

        try {
            runBlocking {
                // Startup cleanup initiated during Application.onCreate completes cleanly
                app.awaitStartupOrphanCleanupForTesting()

                // Verify real filesDir/demo_evidence/ orphan cleanup preserves LIVE evidence & unrelated files
                val abandonedDir = File(app.demoEvidenceRootDir(), "abandoned-android-run").apply { mkdirs() }
                File(abandonedDir, "stale.tmp").writeBytes(byteArrayOf(9, 9))
                val coordinator = com.roadlens.app.data.storage.StartupOrphanCleanupCoordinator(
                    demoEvidenceRootDirProvider = { app.demoEvidenceRootDir() },
                    cleanupScope = app.appScope
                )
                coordinator.awaitReady()
                assertFalse(abandonedDir.exists())
                assertTrue(liveSentinel.exists())
                assertTrue(unrelatedSentinel.exists())

                // Verify a new DEMO run directory survives after startup cleanup barrier and cleans up on exit
                val sessionManager = app.getDemoSessionManager()
                assertEquals(AppDataMode.LIVE, sessionManager.currentContext.mode)
                val entered = sessionManager.enterDemoMode() as ModeTransitionResult.Switched
                assertEquals(AppDataMode.DEMO, entered.context.mode)
                val activeRunDir = File(app.demoEvidenceRootDir(), entered.context.demoRunId!!)
                assertFalse(activeRunDir.exists()) // created on demand when writing evidence
                activeRunDir.mkdirs()
                val activeFile = File(activeRunDir, "active.jpg").apply { writeBytes(byteArrayOf(4, 5)) }
                assertTrue(activeFile.exists())

                val exited = sessionManager.exitDemoMode() as ModeTransitionResult.Switched
                assertEquals(AppDataMode.LIVE, exited.context.mode)
            }
            assertTrue(liveSentinel.exists())
            assertTrue(unrelatedSentinel.exists())
        } finally {
            liveSentinel.delete()
            unrelatedSentinel.delete()
        }
    }
}
