package com.roadlens.app

import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.roadlens.app.data.mode.AppDataMode
import com.roadlens.app.data.mode.ModeTransitionResult
import com.roadlens.app.ui.viewmodel.DemoModeViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DemoModeUiIntegrationTest {
    @Test
    fun successfulEntryAndExplicitExit_updateAuthoritativeModeAndGeneration() {
        val app = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
            .targetContext.applicationContext as RoadLensApplication
        val manager = app.getDemoSessionManager()
        val activity = ActivityScenario.launch(MainActivity::class.java)
        try {
            lateinit var viewModel: DemoModeViewModel
            activity.onActivity { viewModel = it.demoModeViewModelForTesting }
            runBlocking {
                app.awaitStartupOrphanCleanupForTesting()
                val entered = viewModel.enterDemoMode()
                assertTrue(entered is ModeTransitionResult.Switched)
                assertEquals(AppDataMode.DEMO, manager.currentContext.mode)
                assertNotNull(manager.currentContext.demoRunId)
                val demoGeneration = manager.currentContext.generationId

                val exited = viewModel.exitDemoMode()
                assertTrue(exited is ModeTransitionResult.Switched)
                assertEquals(AppDataMode.LIVE, manager.currentContext.mode)
                assertTrue(manager.currentContext.generationId > demoGeneration)
            }
        } finally {
            runBlocking {
                if (manager.currentContext.isDemo) manager.exitDemoMode()
            }
            activity.close()
        }
    }

    @Test
    fun entryWhileLiveScanIsActive_isRejectedAndLiveModeRemains() {
        val app = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
            .targetContext.applicationContext as RoadLensApplication
        val manager = app.getDemoSessionManager()
        val activity = ActivityScenario.launch(MainActivity::class.java)
        try {
            lateinit var viewModel: DemoModeViewModel
            activity.onActivity { viewModel = it.demoModeViewModelForTesting }
            runBlocking {
                val token = manager.tryAcquireScanAdmission()!!
                try {
                    val result = viewModel.enterDemoMode()
                    assertTrue(result is ModeTransitionResult.BlockedByActiveScan)
                    assertEquals(AppDataMode.LIVE, manager.currentContext.mode)
                    assertFalse(manager.isTransitionAdmissionBlocked())
                } finally {
                    token.close()
                }
            }
        } finally {
            activity.close()
        }
    }

    @Test
    fun duplicateTransitionIsIgnoredWhileFirstEntryDrains() {
        val app = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
            .targetContext.applicationContext as RoadLensApplication
        val manager = app.getDemoSessionManager()
        val activity = ActivityScenario.launch(MainActivity::class.java)
        try {
            lateinit var viewModel: DemoModeViewModel
            activity.onActivity { viewModel = it.demoModeViewModelForTesting }
            runBlocking {
                app.awaitStartupOrphanCleanupForTesting()
                val lease = manager.tryAcquireLease()!!
                val first = async(Dispatchers.Default) { viewModel.enterDemoMode() }
                try {
                    withTimeout(3_000L) {
                        while (!manager.isTransitionAdmissionBlocked()) yield()
                    }
                    assertTrue(viewModel.enterDemoMode() == null)
                    assertTrue(viewModel.uiState.value.transitionMessage!!.contains("already in progress"))
                } finally {
                    lease.close()
                }
                assertTrue(first.await() is ModeTransitionResult.Switched)
                assertEquals(AppDataMode.DEMO, manager.currentContext.mode)
            }
        } finally {
            runBlocking {
                if (manager.currentContext.isDemo) manager.exitDemoMode()
            }
            activity.close()
        }
    }
}
