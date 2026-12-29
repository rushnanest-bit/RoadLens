package com.roadlens.app.data.mode

import com.roadlens.app.data.repository.DemoInMemoryRepository
import com.roadlens.app.data.repository.DemoRepositoryRetiredException
import com.roadlens.app.data.repository.RoadInspectionDataSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean

@OptIn(ExperimentalCoroutinesApi::class)
class ModeSessionSupportTest {

    private val ctxDemo = ModeContext(AppDataMode.DEMO, generationId = 2L, demoRunId = "run-2")
    private val ctxLive = ModeContext(AppDataMode.LIVE, generationId = 3L, demoRunId = null)

    @Test
    fun unleasedFlow_suppressesDemoRepositoryRetiredExceptionOnlyWhenContextSuperseded_andSwitchesCleanly() = runTest {
        val modeContext = MutableStateFlow(ctxDemo)
        val demoActive = AtomicBoolean(true)
        val liveSource = FlowStubDataSource(flow { emit(99) })
        val demoSource = FlowStubDataSource(
            flow {
                // Simulate preemption right as ctxDemo retires before flatMapLatest cancels upstream
                demoActive.set(false)
                throw DemoRepositoryRetiredException("superseded")
            }
        )

        val flow = buildModeAwareFlow(
            modeContext = modeContext,
            isContextActive = { ctx -> if (ctx == ctxDemo) demoActive.get() else true },
            resolveActiveSource = { ctx -> if (ctx == ctxDemo) demoSource else liveSource },
            acquirePinnedSource = { error("Unleased test should not acquire pinned source") },
            build = { it.totalSessions }
        )

        val collected = mutableListOf<Int>()
        val collector = launch { flow.collect { collected += it } }
        testScheduler.runCurrent()
        assertTrue(collected.isEmpty())
        assertTrue(collector.isActive)

        modeContext.value = ctxLive
        testScheduler.runCurrent()
        assertEquals(listOf(99), collected)
        collector.cancel()
    }

    @Test
    fun unleasedFlow_propagatesDemoRepositoryRetiredExceptionWhenContextIsStillActive() = runTest {
        val modeContext = MutableStateFlow(ctxDemo)
        val demoSource = FlowStubDataSource(flow { throw DemoRepositoryRetiredException("active-error") })

        val flow = buildModeAwareFlow(
            modeContext = modeContext,
            isContextActive = { true },
            resolveActiveSource = { demoSource },
            acquirePinnedSource = { error("Unexpected pinned acquisition") },
            build = { it.totalSessions }
        )

        val failure = runCatching { flow.first() }.exceptionOrNull()
        assertTrue(failure is DemoRepositoryRetiredException)
    }

    @Test
    fun unleasedFlow_propagatesUnrelatedExceptions_evenWhenContextSuperseded() = runTest {
        val modeContext = MutableStateFlow(ctxDemo)
        val demoActive = AtomicBoolean(true)
        val demoSource = FlowStubDataSource(
            flow {
                demoActive.set(false)
                throw IllegalStateException("unrelated-boom")
            }
        )

        val flow = buildModeAwareFlow(
            modeContext = modeContext,
            isContextActive = { ctx -> if (ctx == ctxDemo) demoActive.get() else true },
            resolveActiveSource = { demoSource },
            acquirePinnedSource = { error("Unexpected pinned acquisition") },
            build = { it.totalSessions }
        )

        val failure = runCatching { flow.first() }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
        assertEquals("unrelated-boom", failure?.message)
    }

    @Test
    fun unleasedFlow_neverSwallowsCancellationException() = runTest {
        // 1. External job cancellation on unleased flatMapLatest collector cancels cleanly without swallowing
        val modeContext = MutableStateFlow(ctxDemo)
        val started = CompletableDeferred<Unit>()
        val collected = mutableListOf<Int>()
        val waitingSource = FlowStubDataSource(
            flow {
                started.complete(Unit)
                CompletableDeferred<Int>().await()
            }
        )
        val liveSource = FlowStubDataSource(flow { emit(100) })
        val waitingFlow = buildModeAwareFlow(
            modeContext = modeContext,
            isContextActive = { false },
            resolveActiveSource = { ctx -> if (ctx == ctxDemo) waitingSource else liveSource },
            acquirePinnedSource = { error("Unexpected pinned acquisition") },
            build = { it.totalSessions }
        )
        val externalJob = launch { waitingFlow.collect { collected += it } }
        started.await()
        externalJob.cancel()
        externalJob.join()
        assertTrue(externalJob.isCancelled)
        modeContext.value = ctxLive
        testScheduler.runCurrent()
        assertTrue(collected.isEmpty())

        // 2. Explicit CancellationException thrown from upstream when !isContextActive is never swallowed
        var childReleased = false
        val fakeParentLease = object : OperationLease {
            override fun isActive(): Boolean = true
            override fun tryAcquireChild(): OperationLease = object : OperationLease {
                override fun isActive(): Boolean = !childReleased
                override fun tryAcquireChild(): OperationLease? = null
                override fun release() { childReleased = true }
            }
            override fun release() = Unit
        }
        val cancellingSource = FlowStubDataSource(flow { throw CancellationException("upstream-cancelled") })
        val pinnedFlow = buildModeAwareFlow(
            modeContext = MutableStateFlow(ctxDemo),
            isContextActive = { false },
            resolveActiveSource = { cancellingSource },
            acquirePinnedSource = { inherited -> cancellingSource to inherited.lease.tryAcquireChild()!! },
            build = { it.totalSessions }
        )
        val pinnedJob = launch(ActiveModeLease(ctxDemo, fakeParentLease)) { pinnedFlow.collect { } }
        testScheduler.runCurrent()
        assertTrue(pinnedJob.isCancelled)
        assertTrue(childReleased)
    }

    private class FlowStubDataSource(
        override val totalSessions: Flow<Int>,
        private val delegate: DemoInMemoryRepository = DemoInMemoryRepository()
    ) : RoadInspectionDataSource by delegate
}
