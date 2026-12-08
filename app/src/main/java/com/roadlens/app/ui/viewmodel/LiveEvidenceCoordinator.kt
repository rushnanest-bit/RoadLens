package com.roadlens.app.ui.viewmodel

import android.graphics.Bitmap
import com.roadlens.app.data.repository.RoadInspectionRepository
import com.roadlens.app.data.storage.EvidencePaths
import com.roadlens.app.data.storage.EvidenceStorage
import com.roadlens.app.domain.model.FrameGpsSnapshot
import com.roadlens.app.domain.model.RoadDetection
import com.roadlens.app.domain.util.LiveDetectionDeduplicator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * Coordinates live detection deduplication, paired offline evidence storage, DB persistence,
 * rollback cleanup on DB failure/cancellation, and single-owner bitmap recycling.
 * Strictly under 100 lines per project engineering rules.
 */
internal class LiveEvidenceCoordinator(
    private val repository: RoadInspectionRepository?,
    private val evidenceStorage: EvidenceStorage?,
    private val deduplicator: LiveDetectionDeduplicator = LiveDetectionDeduplicator()
) {

    fun reset(sessionId: String?) = deduplicator.reset(sessionId)

    fun filterAccepted(
        sessionId: String,
        detections: List<RoadDetection>,
        timestampMs: Long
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
        recycleOnce: () -> Unit
    ) {
        var saved: EvidencePaths? = null
        var committed = false
        try {
            if (frameBitmap != null && !frameBitmap.isRecycled && evidenceStorage != null) {
                saved = try {
                    evidenceStorage.saveDetectionEvidence(sessionId, frameBitmap, accepted, timestampMs)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    null
                }
            }
            try {
                repository?.recordDetections(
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
            } catch (dbErr: Throwable) {
                if (dbErr is CancellationException) throw dbErr
            }
        } finally {
            withContext(NonCancellable) {
                if (!committed && saved != null) {
                    evidenceStorage?.deleteEvidence(saved)
                }
                recycleOnce()
            }
        }
    }
}
