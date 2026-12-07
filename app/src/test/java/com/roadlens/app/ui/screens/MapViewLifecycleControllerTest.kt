package com.roadlens.app.ui.screens

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM unit tests verifying [MapViewLifecycleController] enforces MapLibre's strict
 * lifecycle ordering, idempotent teardown, state unwinding, and post-destroy blocking.
 */
class MapViewLifecycleControllerTest {

    private class RecordingTarget : MapViewLifecycleTarget {
        val events = mutableListOf<String>()

        override fun onCreate() { events += "onCreate" }
        override fun onStart() { events += "onStart" }
        override fun onResume() { events += "onResume" }
        override fun onPause() { events += "onPause" }
        override fun onStop() { events += "onStop" }
        override fun onDestroy() { events += "onDestroy" }
    }

    private class FakeLifecycleOwner : LifecycleOwner {
        val registry: LifecycleRegistry = LifecycleRegistry.createUnsafe(this)
        override val lifecycle: Lifecycle get() = registry
    }

    @Test
    fun initialCreation_whileAlreadyResumed_callsCreateStartResumeOnceInOrder() {
        val target = RecordingTarget()
        val owner = FakeLifecycleOwner()
        owner.registry.currentState = Lifecycle.State.RESUMED

        val controller = MapViewLifecycleController(target)
        // Simulate both DisposableEffect and AndroidView.factory calling onCreate()
        controller.onCreate()
        controller.onCreate()

        val observer = LifecycleEventObserver { _, event -> controller.onLifecycleEvent(event) }
        owner.lifecycle.addObserver(observer)

        assertEquals(listOf("onCreate", "onStart", "onResume"), target.events)
        assertTrue(controller.isCreated)
        assertTrue(controller.isStarted)
        assertTrue(controller.isResumed)
        assertFalse(controller.isDestroyed)
    }

    @Test
    fun tabSwitchWhileResumed_unwindsPauseStopDestroyAndRecreatesCleanly() {
        val owner = FakeLifecycleOwner()
        owner.registry.currentState = Lifecycle.State.RESUMED

        // Enter MAP tab
        val firstTarget = RecordingTarget()
        var firstOnDestroyedCount = 0
        val firstController = MapViewLifecycleController(firstTarget) { firstOnDestroyedCount++ }
        firstController.onCreate()
        val firstObserver = LifecycleEventObserver { _, event -> firstController.onLifecycleEvent(event) }
        owner.lifecycle.addObserver(firstObserver)

        // Switch to another tab while Activity remains RESUMED -> DisposableEffect.onDispose
        owner.lifecycle.removeObserver(firstObserver)
        firstController.destroy()

        assertEquals(
            listOf("onCreate", "onStart", "onResume", "onPause", "onStop", "onDestroy"),
            firstTarget.events
        )
        assertEquals(1, firstOnDestroyedCount)
        assertTrue(firstController.isDestroyed)
        assertFalse(firstController.isStarted)
        assertFalse(firstController.isResumed)

        // Re-enter MAP tab -> brand-new MapView & controller
        val secondTarget = RecordingTarget()
        val secondController = MapViewLifecycleController(secondTarget)
        secondController.onCreate()
        val secondObserver = LifecycleEventObserver { _, event -> secondController.onLifecycleEvent(event) }
        owner.lifecycle.addObserver(secondObserver)

        assertEquals(listOf("onCreate", "onStart", "onResume"), secondTarget.events)
        assertFalse(secondController.isDestroyed)
    }

    @Test
    fun activityDestruction_executesPauseStopDestroyOnceEvenWithDisposeAfterDestroy() {
        val target = RecordingTarget()
        var onDestroyedCalls = 0
        val owner = FakeLifecycleOwner()
        owner.registry.currentState = Lifecycle.State.CREATED

        val controller = MapViewLifecycleController(target) { onDestroyedCalls++ }
        controller.onCreate()
        val observer = LifecycleEventObserver { _, event -> controller.onLifecycleEvent(event) }
        owner.lifecycle.addObserver(observer)

        owner.registry.currentState = Lifecycle.State.STARTED
        owner.registry.currentState = Lifecycle.State.RESUMED
        owner.registry.currentState = Lifecycle.State.CREATED
        owner.registry.currentState = Lifecycle.State.DESTROYED

        // Simulate Compose onDispose running after Activity ON_DESTROY
        owner.lifecycle.removeObserver(observer)
        controller.destroy()

        assertEquals(
            listOf("onCreate", "onStart", "onResume", "onPause", "onStop", "onDestroy"),
            target.events
        )
        assertEquals(1, target.events.count { it == "onDestroy" })
        assertEquals(1, onDestroyedCalls)
    }

    @Test
    fun destroyIsIdempotent_andBlocksAllSubsequentLifecycleCallbacks() {
        val target = RecordingTarget()
        var onDestroyedCalls = 0
        val controller = MapViewLifecycleController(target) { onDestroyedCalls++ }

        controller.onCreate()
        controller.onLifecycleEvent(Lifecycle.Event.ON_START)
        controller.onLifecycleEvent(Lifecycle.Event.ON_RESUME)
        controller.destroy()
        controller.destroy()
        controller.onLifecycleEvent(Lifecycle.Event.ON_DESTROY)

        // Attempt lifecycle callbacks after destruction
        controller.onCreate()
        controller.onLifecycleEvent(Lifecycle.Event.ON_CREATE)
        controller.onLifecycleEvent(Lifecycle.Event.ON_START)
        controller.onLifecycleEvent(Lifecycle.Event.ON_RESUME)
        controller.onLifecycleEvent(Lifecycle.Event.ON_PAUSE)
        controller.onLifecycleEvent(Lifecycle.Event.ON_STOP)

        assertEquals(
            listOf("onCreate", "onStart", "onResume", "onPause", "onStop", "onDestroy"),
            target.events
        )
        assertEquals(1, onDestroyedCalls)
        assertTrue(controller.isDestroyed)
    }

    @Test
    fun duplicateLifecycleEvents_doNotInvokeDuplicateTargetCallbacks() {
        val target = RecordingTarget()
        val controller = MapViewLifecycleController(target)

        controller.onCreate()
        controller.onLifecycleEvent(Lifecycle.Event.ON_CREATE)
        controller.onLifecycleEvent(Lifecycle.Event.ON_START)
        controller.onLifecycleEvent(Lifecycle.Event.ON_START)
        controller.onLifecycleEvent(Lifecycle.Event.ON_RESUME)
        controller.onLifecycleEvent(Lifecycle.Event.ON_RESUME)
        controller.onLifecycleEvent(Lifecycle.Event.ON_PAUSE)
        controller.onLifecycleEvent(Lifecycle.Event.ON_PAUSE)
        controller.onLifecycleEvent(Lifecycle.Event.ON_STOP)
        controller.onLifecycleEvent(Lifecycle.Event.ON_STOP)

        assertEquals(
            listOf("onCreate", "onStart", "onResume", "onPause", "onStop"),
            target.events
        )
    }

    @Test
    fun startBeforeExplicitCreate_stillInvokesCreateBeforeStart() {
        val target = RecordingTarget()
        val controller = MapViewLifecycleController(target)

        controller.onLifecycleEvent(Lifecycle.Event.ON_START)
        controller.onCreate() // no-op since already created before start

        assertEquals(listOf("onCreate", "onStart"), target.events)
    }
}
