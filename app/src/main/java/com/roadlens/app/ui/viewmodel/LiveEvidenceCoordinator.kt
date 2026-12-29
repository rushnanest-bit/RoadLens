package com.roadlens.app.ui.viewmodel

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.util.Log
import com.roadlens.app.data.mode.DemoSessionManager
import com.roadlens.app.data.mode.ModeLeaseInvalidException
import com.roadlens.app.data.mode.ModeTransitionInProgressException
import com.roadlens.app.data.repository.DemoRepositoryRetiredException
import com.roadlens.app.data.repository.RoadInspectionDataSource
import com.roadlens.app.data.storage.DemoStorageRetiredException
import com.roadlens.app.data.storage.EvidencePaths
import com.roadlens.app.data.storage.EvidenceStorage
import com.roadlens.app.domain.model.FrameGpsSnapshot
import com.roadlens.app.domain.model.RoadDetection
import com.roadlens.app.domain.util.LiveDetectionDeduplicator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

internal enum class EvidencePersistOutcome {
    PERSISTED,
    PERSISTED_WITHOUT_EVIDENCE,
    REJECTED_TRANSITION,
    ABORTED_RETIRED,
    FAILED_PERSISTENCE,
}

/**
 * Coordinates live detection deduplication, generation-pinned offline evidence storage,
 * repository persistence, same-generation rollback cleanup, and single-owner bitmap recycling.
 * Strictly under 200 lines per project engineering rules.
 */
internal class LiveEvidenceCoordinator(
    private val repository: RoadInspectionDataSource?,
    private val evidenceStorage: EvidenceStorage?,
    private val deduplicator: LiveDetectionDeduplicator = LiveDetectionDeduplicator(),
    private val sessionManager: DemoSessionManager? = null,
    private val onOutcome: ((EvidencePersistOutcome) -> Unit)? = null,
    private val onRollbackFailure: ((Throwable) -> Unit)? = null,
) {

    fun reset(sessionId: String?) = deduplicator.reset(sessionId)

    fun filterAccepted(
        sessionId: String,
        detections: List<RoadDetection>,
        timestampMs: Long,
    ): List<RoadDetection> = deduplicator.filterAccepted(sessionId, detections, timestampMs)

    suspend fun persistAcceptedEvidence(
        sessionId: String,
        accepted: List<RoadDetection>,
        timestampMs: Long,
        latitude: Double?,
        longitude: Double?,
        accuracy: Float?,
        frameBitmap: Bitmap?,
        gpsTimestampMs: Long? = null,
        gpsSnapshot: FrameGpsSnapshot? = null,
        recycleOnce: () -> Unit,
    ): EvidencePersistOutcome {
        val outcome = try {
            if (accepted.isEmpty()) return EvidencePersistOutcome.PERSISTED
            executePersist(
                sessionId = sessionId,
                accepted = accepted,
                timestampMs = timestampMs,
                latitude = latitude,
                longitude = longitude,
                accuracy = accuracy,
                frameBitmap = frameBitmap,
                gpsTimestampMs = gpsTimestampMs,
                gpsSnapshot = gpsSnapshot
            )
        } finally {
            recycleOnce()
        }
        onOutcome?.invoke(outcome)
        return outcome
    }

    private suspend fun executePersist(
        sessionId: String,
        accepted: List<RoadDetection>,
        timestampMs: Long,
        latitude: Double?,
        longitude: Double?,
        accuracy: Float?,
        frameBitmap: Bitmap?,
        gpsTimestampMs: Long?,
        gpsSnapshot: FrameGpsSnapshot?,
    ): EvidencePersistOutcome = try {
        sessionManager?.withStorageAndRepository { storage, repo ->
            persistWithDependencies(
                storage, repo, sessionId, accepted, timestampMs,
                latitude, longitude, accuracy, frameBitmap, gpsTimestampMs, gpsSnapshot
            )
        } ?: persistWithDependencies(
            evidenceStorage, repository, sessionId, accepted, timestampMs,
            latitude, longitude, accuracy, frameBitmap, gpsTimestampMs, gpsSnapshot
        )
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        when {
            e is ModeTransitionInProgressException -> EvidencePersistOutcome.REJECTED_TRANSITION
            e.isEvidenceRetirementFailure() -> EvidencePersistOutcome.ABORTED_RETIRED
            else -> EvidencePersistOutcome.FAILED_PERSISTENCE
        }
    }

    @SuppressLint("LogNotTimber")
    private suspend fun persistWithDependencies(
        storage: EvidenceStorage?,
        repo: RoadInspectionDataSource?,
        sessionId: String,
        accepted: List<RoadDetection>,
        timestampMs: Long,
        latitude: Double?,
        longitude: Double?,
        accuracy: Float?,
        frameBitmap: Bitmap?,
        gpsTimestampMs: Long?,
        gpsSnapshot: FrameGpsSnapshot?,
    ): EvidencePersistOutcome {
        var saved: EvidencePaths? = null
        var committed = false
        var primaryFailure: Throwable? = null
        try {
            if (frameBitmap != null && !frameBitmap.isRecycled && storage != null) {
                saved = try {
                    storage.saveDetectionEvidence(sessionId, frameBitmap, accepted, timestampMs)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (e.isEvidenceRetirementFailure()) throw e
                    Log.w(TAG, "Evidence write failed; persisting detection without evidence", e)
                    null
                }
            }
            repo?.recordDetections(
                sessionId = sessionId,
                detections = accepted,
                timestampMs = timestampMs,
                lat = latitude,
                lon = longitude,
                accuracy = accuracy,
                evidencePath = saved?.annotatedPath,
                originalEvidencePath = saved?.originalPath,
                gpsTimestampMs = gpsTimestampMs,
                gpsSnapshot = gpsSnapshot
            )
            committed = true
            return if (saved != null) EvidencePersistOutcome.PERSISTED else EvidencePersistOutcome.PERSISTED_WITHOUT_EVIDENCE
        } catch (e: CancellationException) {
            primaryFailure = e
            throw e
        } catch (e: Exception) {
            primaryFailure = e
            throw e
        } catch (err: Error) {
            primaryFailure = err
            throw err
        } finally {
            if (!committed && saved != null && storage != null) {
                withContext(NonCancellable) {
                    try {
                        storage.deleteEvidence(saved)
                    } catch (e: Exception) {
                        Log.w(TAG, "Rollback deleteEvidence failed for ${saved.originalPath}", e)
                        primaryFailure?.addSuppressed(e)
                        try { onRollbackFailure?.invoke(e) } catch (_: Exception) {}
                    }
                }
            }
        }
    }

    private fun Throwable.isEvidenceRetirementFailure(): Boolean =
        (this is DemoStorageRetiredException) ||
            (this is DemoRepositoryRetiredException) ||
            (this is ModeLeaseInvalidException) ||
            (this is ModeTransitionInProgressException)

    private companion object {
        const val TAG = "LiveEvidenceCoordinator"
    }
}
