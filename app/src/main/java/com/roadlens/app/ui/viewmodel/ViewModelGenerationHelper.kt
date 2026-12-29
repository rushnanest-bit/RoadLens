package com.roadlens.app.ui.viewmodel

import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ReviewActionEntity
import com.roadlens.app.data.mode.ActiveModeLease
import com.roadlens.app.data.mode.DemoSessionManager
import com.roadlens.app.data.mode.LeasedModeContext
import com.roadlens.app.domain.model.MapDefectFilter
import com.roadlens.app.domain.model.MapStatusFilter
import com.roadlens.app.domain.util.DemoExportLabeling
import com.roadlens.app.domain.util.GpsQualityHelper
import com.roadlens.app.domain.util.effectiveClassId
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/**
 * Result of synchronously acquiring a generation lease at a ViewModel operation boundary.
 */
internal sealed interface GenerationLeaseAcquisition {
    data class Acquired(val generationId: Long, val lease: LeasedModeContext?) : GenerationLeaseAcquisition
    data object RejectedTransitionInProgress : GenerationLeaseAcquisition
}

internal data class OptimisticStatusKey(val generationId: Long, val eventId: Long)

internal data class SelectionProjection(
    val hazard: DetectionEventEntity?,
    val related: List<DetectionEventEntity>,
    val actions: List<ReviewActionEntity>,
) {
    companion object { val EMPTY = SelectionProjection(null, emptyList(), emptyList()) }
}

internal data class ModeEventsSnapshot(
    val isDemo: Boolean,
    val events: List<DetectionEventEntity>,
)

/**
 * Shared generation-lease acquisition and pure hazard-filtering helpers for ViewModels (<= 200 lines).
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal object ViewModelGenerationHelper {

    fun currentGenerationId(sessionManager: DemoSessionManager?): Long =
        sessionManager?.currentContext?.generationId ?: 0L

    fun tryAcquireLease(sessionManager: DemoSessionManager?): GenerationLeaseAcquisition {
        if (sessionManager == null) return GenerationLeaseAcquisition.Acquired(0L, null)
        val leased = sessionManager.tryAcquireLease()
            ?: return GenerationLeaseAcquisition.RejectedTransitionInProgress
        return GenerationLeaseAcquisition.Acquired(leased.context.generationId, leased)
    }

    fun <T> generationScopedFlow(
        sessionManager: DemoSessionManager?,
        onGeneration: (Long) -> Unit,
        build: () -> Flow<T>,
    ): Flow<Pair<Long, T>> = sessionManager?.modeContext?.flatMapLatest { ctx ->
        flow {
            onGeneration(ctx.generationId)
            emitAll(build().map { ctx.generationId to it })
        }
    } ?: build().map { 0L to it }

    fun modeEventsFlow(
        sessionManager: DemoSessionManager?,
        onGeneration: (Long) -> Unit,
        build: () -> Flow<List<DetectionEventEntity>>,
    ): Flow<ModeEventsSnapshot> = sessionManager?.modeContext?.flatMapLatest { ctx ->
        flow {
            onGeneration(ctx.generationId)
            emit(ModeEventsSnapshot(ctx.isDemo, emptyList()))
            emitAll(build().map { ModeEventsSnapshot(ctx.isDemo, it) })
        }
    } ?: build().map { ModeEventsSnapshot(false, it) }

    inline fun <T> holdRootLease(
        lease: LeasedModeContext?,
        block: () -> T,
    ): T = if (lease == null) block() else lease.use { block() }

    suspend fun <T> withActiveLeaseContext(
        lease: LeasedModeContext?,
        block: suspend () -> T,
    ): T = if (lease == null) block() else withContext(ActiveModeLease(lease.context, lease.lease)) { block() }

    fun attachLeaseCleanup(
        job: Job,
        lease: LeasedModeContext?,
        onCancelBeforeStart: (() -> Unit)? = null,
    ) {
        job.invokeOnCompletion { cause ->
            if (cause != null) onCancelBeforeStart?.invoke()
            lease?.close()
        }
    }

    fun resolveSelection(
        hazard: DetectionEventEntity,
        events: List<DetectionEventEntity>,
        actions: List<ReviewActionEntity>,
        optimisticStatus: String?,
    ): SelectionProjection {
        val latest = events.firstOrNull { it.eventId == hazard.eventId } ?: hazard
        val resolved = if (optimisticStatus != null) latest.copy(reviewStatus = optimisticStatus) else latest
        return SelectionProjection(resolved, findRelatedEvents(resolved, events), filterActionsFor(resolved, actions))
    }

    fun filterActionsFor(selected: DetectionEventEntity?, actions: List<ReviewActionEntity>): List<ReviewActionEntity> =
        if (selected == null) emptyList() else actions.filter { it.eventId == selected.eventId }

    fun filterMapHazards(
        events: List<DetectionEventEntity>,
        defectFilter: MapDefectFilter,
        statusFilter: MapStatusFilter,
        isDemoMode: Boolean = false,
    ): List<DetectionEventEntity> = events.filter { event ->
        val validSource = event.locationSource == "GPS" ||
            (isDemoMode && event.locationSource.trim() == DemoExportLabeling.PROVENANCE_DEMO_FIXTURE)
        validSource &&
            GpsQualityHelper.areCoordinatesValid(event.latitude, event.longitude) &&
            matchesDefectFilter(event, defectFilter) && matchesStatusFilter(event, statusFilter)
    }

    fun findRelatedEvents(
        selected: DetectionEventEntity?,
        allEvents: List<DetectionEventEntity>,
    ): List<DetectionEventEntity> {
        if (selected == null) return emptyList()
        val orig = selected.originalEvidencePath?.takeIf { it.isNotBlank() }
        val ann = selected.evidencePath?.takeIf { it.isNotBlank() }
        if (orig == null && ann == null) return emptyList()
        return allEvents.filter {
            it.eventId != selected.eventId && it.sessionId == selected.sessionId &&
                ((orig != null && it.originalEvidencePath == orig) || (ann != null && it.evidencePath == ann))
        }
    }

    private fun matchesDefectFilter(event: DetectionEventEntity, filter: MapDefectFilter): Boolean = when (filter) {
        MapDefectFilter.ALL -> true
        MapDefectFilter.POTHOLES -> event.effectiveClassId == 3
        MapDefectFilter.CRACKS_ALL -> event.effectiveClassId in listOf(0, 1, 2)
        MapDefectFilter.ALLIGATOR -> event.effectiveClassId == 2
        MapDefectFilter.LONGITUDINAL -> event.effectiveClassId == 0
        MapDefectFilter.TRANSVERSE -> event.effectiveClassId == 1
    }

    private fun matchesStatusFilter(event: DetectionEventEntity, filter: MapStatusFilter): Boolean = when (filter) {
        MapStatusFilter.ALL -> true
        MapStatusFilter.PENDING -> event.reviewStatus == "PENDING"
        MapStatusFilter.CONFIRMED -> event.reviewStatus == "CONFIRMED"
        MapStatusFilter.DISMISSED -> event.reviewStatus == "DISMISSED"
    }
}
