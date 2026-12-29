package com.roadlens.app.data.mode

import kotlinx.coroutines.CompletableDeferred

/**
 * Lease handle keeping a [ModeContext] generation alive until the associated operation finishes.
 */
interface OperationLease : AutoCloseable {
    fun isActive(): Boolean
    fun tryAcquireChild(): OperationLease?
    fun release()
    override fun close() = release()
}

/**
 * Thread-safe, non-blocking per-generation operation lease gate.
 * Admission closure, lease acquisition/release, and parent-child registration are serialized
 * under a single short-lived monitor and never suspend or invoke repository/IO operations.
 */
internal class GenerationGate {
    private val lock = Any()
    private var closed: Boolean = false
    private var retired: Boolean = false
    private var activeLeases: Int = 0
    private var drainSignal: CompletableDeferred<Unit>? = null

    fun tryAcquire(): OperationLease? = synchronized(lock) {
        if (closed || retired) return null
        activeLeases += 1
        LeaseImpl()
    }

    /**
     * Stops admitting new root leases.
     * Returns null if already drained (`activeLeases == 0`), or an incomplete [CompletableDeferred]
     * that completes when the last outstanding lease releases.
     */
    fun closeAdmission(): CompletableDeferred<Unit>? {
        var signalToComplete: CompletableDeferred<Unit>? = null
        val waiter = synchronized(lock) {
            closed = true
            if (activeLeases == 0) {
                signalToComplete = drainSignal
                drainSignal = null
                null
            } else {
                val existing = drainSignal
                if (existing != null && !existing.isCompleted) {
                    existing
                } else {
                    CompletableDeferred<Unit>().also { drainSignal = it }
                }
            }
        }
        signalToComplete?.complete(Unit)
        return waiter
    }

    /**
     * Reopens admission for an unpublished generation after a failed/timed-out transition.
     * Clears [drainSignal] so subsequent close cycles never reuse a stale signal.
     */
    fun reopenIfNotRetired(): Boolean = synchronized(lock) {
        if (retired) return false
        closed = false
        drainSignal = null
        true
    }

    fun markRetired() = synchronized(lock) {
        closed = true
        retired = true
    }

    fun isClosedOrRetired(): Boolean = synchronized(lock) { closed || retired }
    fun isRetired(): Boolean = synchronized(lock) { retired }
    fun activeLeaseCount(): Int = synchronized(lock) { activeLeases }

    private inner class LeaseImpl : OperationLease {
        private var released: Boolean = false

        override fun isActive(): Boolean = synchronized(lock) { !released && !retired }

        override fun tryAcquireChild(): OperationLease? = synchronized(lock) {
            if (released || retired) return null
            check(activeLeases > 0) { "Parent lease active while activeLeases == 0" }
            activeLeases += 1
            LeaseImpl()
        }

        override fun release() {
            val signal = synchronized(lock) {
                if (released) return
                released = true
                activeLeases = (activeLeases - 1).coerceAtLeast(0)
                if (closed && activeLeases == 0) {
                    drainSignal.also { drainSignal = null }
                } else {
                    null
                }
            }
            signal?.complete(Unit)
        }
    }
}
