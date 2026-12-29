package com.roadlens.app.ui.viewmodel

import com.roadlens.app.data.mode.ScanAdmissionToken
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Tracks a single admitted camera scan attempt's in-flight evidence coroutines and
 * queue persistence completion, releasing its [ScanAdmissionToken] and finalizing its
 * persistence outcome exactly once after scan admission closes and all work drains.
 */
internal class ScanAdmissionTracker(
    val attemptToken: Long,
    private val admissionToken: ScanAdmissionToken?,
    val generationId: Long = admissionToken?.generationId ?: 0L,
    private val onFinalized: ((ScanAdmissionTracker, Boolean) -> Unit)? = null,
    private val onDrained: (() -> Unit)? = null,
) {
    private val lock = Any()
    private var draining: Boolean = false
    private var inFlightEvidenceCount: Int = 0
    private var queueDrained: Boolean = false
    private var tokenReleased: Boolean = false
    private var finalized: Boolean = false
    private var persistenceFailed: Boolean = false

    fun isDraining(): Boolean = synchronized(lock) { draining }
    fun inFlightEvidenceCount(): Int = synchronized(lock) { inFlightEvidenceCount }
    fun isTokenReleased(): Boolean = synchronized(lock) { tokenReleased }
    fun isFinalized(): Boolean = synchronized(lock) { finalized }
    fun hasPersistenceFailure(): Boolean = synchronized(lock) { persistenceFailed }

    fun recordPersistenceFailure(): Boolean = synchronized(lock) {
        if (finalized || tokenReleased) return@synchronized false
        persistenceFailed = true
        true
    }

    fun launchEvidence(
        scope: CoroutineScope,
        recycleOnce: () -> Unit,
        block: suspend () -> Unit
    ): Boolean {
        val started = synchronized(lock) {
            if (draining || !scope.isActive) false else { inFlightEvidenceCount += 1; true }
        }
        if (!started) {
            recycleOnce()
            return false
        }
        val completed = AtomicBoolean(false)
        fun completeOnce() {
            if (completed.compareAndSet(false, true)) finishEvidenceWork()
        }
        try {
            val job = scope.launch {
                try {
                    block()
                } finally {
                    completeOnce()
                }
            }
            job.invokeOnCompletion {
                recycleOnce()
                completeOnce()
            }
        } catch (t: Throwable) {
            recycleOnce()
            completeOnce()
            throw t
        }
        return true
    }

    fun markDraining() {
        synchronized(lock) { draining = true }
        releaseTokenIfReady()
    }

    fun markQueueDrained() {
        synchronized(lock) { queueDrained = true }
        releaseTokenIfReady()
    }

    private fun finishEvidenceWork() {
        synchronized(lock) {
            check(inFlightEvidenceCount > 0) { "In-flight evidence count underflow" }
            inFlightEvidenceCount -= 1
        }
        releaseTokenIfReady()
    }

    private fun releaseTokenIfReady() {
        var failedSnapshot = false
        val shouldRelease = synchronized(lock) {
            if (!tokenReleased && draining && inFlightEvidenceCount == 0 && queueDrained) {
                tokenReleased = true
                finalized = true
                failedSnapshot = persistenceFailed
                true
            } else {
                false
            }
        }
        if (shouldRelease) {
            try {
                admissionToken?.close()
            } finally {
                try {
                    onFinalized?.invoke(this, failedSnapshot)
                } finally {
                    onDrained?.let { notifyDrainCallbacksSafely(listOf(it)) }
                }
            }
        }
    }
}
