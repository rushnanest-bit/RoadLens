package com.roadlens.app.data.mode

import com.roadlens.app.BuildConfig
import com.roadlens.app.data.repository.DemoInMemoryRepository
import com.roadlens.app.data.repository.RoadInspectionDataSource
import com.roadlens.app.data.storage.DemoEvidenceStorage
import com.roadlens.app.data.storage.EvidenceStorage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

/**
 * Coordinates LIVE/DEMO mode transitions, generation-scoped leases, and deferred demo cleanup.
 */
class DemoSessionManager(
    private val productionDataSource: RoadInspectionDataSource,
    private val productionEvidenceStorage: EvidenceStorage,
    private val demoEvidenceRootDir: File,
    private val appVersion: String = BuildConfig.VERSION_NAME,
    private val modelVersion: String = BuildConfig.MODEL_VERSION,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val cleanupScope: CoroutineScope = CoroutineScope(SupervisorJob() + ioDispatcher),
    private val drainTimeoutMs: Long = DEFAULT_DRAIN_TIMEOUT_MS,
    private val demoStorageFactory: (File, String) -> DemoEvidenceStorage = { root, runId -> DemoEvidenceStorage(root, demoRunId = runId, ioDispatcher = ioDispatcher) },
    private val demoRepositoryFactory: (DemoEvidenceStorage, String, String) -> RoadInspectionDataSource = { storage, appVer, modelVer -> DemoInMemoryRepository(storage, appVer, modelVer) },
    private val onContextRetired: (ModeContext) -> Unit = {},
    private val onModeTransitioned: (ModeContext) -> Unit = {},
    private val awaitStartupCleanup: suspend () -> Unit = {}
) {
    private val stateLock = Any()
    private val transitionMutex = Mutex()
    private val generationCounter = AtomicLong(1L)
    private var scanGuard: ActiveScanGuard? = null
    private val activeScanTokens = HashSet<ScanAdmissionToken>()
    private var transitionAdmissionBlocked: Boolean = false
    private var activeEntry = createLiveEntry(1L)

    private val _modeContext = MutableStateFlow(activeEntry.context)
    val modeContext: StateFlow<ModeContext> = _modeContext.asStateFlow()
    val currentContext: ModeContext get() = _modeContext.value

    fun attachScanGuard(guard: ActiveScanGuard?) { synchronized(stateLock) { scanGuard = guard } }
    fun detachScanGuard(guard: ActiveScanGuard) { synchronized(stateLock) { if (scanGuard === guard) scanGuard = null } }
    fun hasActiveScan(): Boolean = synchronized(stateLock) { activeScanTokens.isNotEmpty() }
    fun isTransitionAdmissionBlocked(): Boolean = synchronized(stateLock) { transitionAdmissionBlocked }

    fun tryAcquireScanAdmission(): ScanAdmissionToken? = synchronized(stateLock) {
        val entry = activeEntry
        if (transitionAdmissionBlocked || entry.gate.isClosedOrRetired()) return@synchronized null
        if (entry.context.generationId != _modeContext.value.generationId) return@synchronized null
        ScanAdmissionToken(entry.context, ::releaseScanAdmissionToken).also { activeScanTokens.add(it) }
    }

    private fun releaseScanAdmissionToken(token: ScanAdmissionToken) { synchronized(stateLock) { activeScanTokens.remove(token) } }
    fun isContextActive(captured: ModeContext): Boolean = synchronized(stateLock) { activeEntry.context.generationId == captured.generationId && !activeEntry.gate.isRetired() }

    fun tryAcquireLease(): LeasedModeContext? = tryAcquireEntryLease()?.let { (entry, lease) -> LeasedModeContext(entry.context, lease) }
    suspend fun <T> withActiveLease(block: suspend (ModeContext) -> T): T = withEntryLease { entry -> block(entry.context) }
    internal suspend fun <T> withRepository(block: suspend (RoadInspectionDataSource) -> T): T = withEntryLease { entry -> block(entry.dataSource) }
    internal suspend fun <T> withStorageAndRepository(block: suspend (EvidenceStorage, RoadInspectionDataSource) -> T): T = withEntryLease { entry -> block(entry.evidenceStorage, entry.dataSource) }

    internal fun <T> observeModeFlow(build: (RoadInspectionDataSource) -> Flow<T>): Flow<T> = buildModeAwareFlow(
        modeContext = modeContext, isContextActive = ::isContextActive,
        resolveActiveSource = { ctx -> activeEntryFor(ctx)?.dataSource },
        acquirePinnedSource = { inherited -> acquireChildEntry(inherited).let { (e, l) -> e.dataSource to l } },
        build = build
    )

    private suspend fun <T> withEntryLease(block: suspend (GenerationEntry) -> T): T {
        val inherited = currentCoroutineContext()[ActiveModeLease]
        val (entry, lease) = if (inherited != null) acquireChildEntry(inherited) else tryAcquireEntryLease() ?: throw ModeTransitionInProgressException()
        return lease.use { activeLease -> withContext(ActiveModeLease(entry.context, activeLease)) { block(entry) } }
    }

    private fun tryAcquireEntryLease(): Pair<GenerationEntry, OperationLease>? = synchronized(stateLock) { activeEntry.gate.tryAcquire()?.let { activeEntry to it } }
    private fun activeEntryFor(captured: ModeContext): GenerationEntry? = synchronized(stateLock) { activeEntry.takeIf { it.context.generationId == captured.generationId && !it.gate.isRetired() } }

    private fun acquireChildEntry(inherited: ActiveModeLease): Pair<GenerationEntry, OperationLease> {
        val entry = activeEntryFor(inherited.context) ?: throw ModeLeaseInvalidException(inherited.context.generationId)
        val childLease = inherited.lease.tryAcquireChild() ?: throw ModeLeaseInvalidException(inherited.context.generationId)
        return entry to childLease
    }

    suspend fun enterDemoMode(): ModeTransitionResult {
        ensureNotInsideActiveLease()
        return transitionMutex.withLock {
            tryBlockScanAdmissionForDemo()?.let { return@withLock it }
            awaitBarrierOrRestoreAdmission(awaitStartupCleanup, ::restoreScanAdmission)?.let { return@withLock it }
            val gateCheck = tryBeginGateTransition(AppDataMode.DEMO, "Cannot enter Demo Mode while a camera scan is active or draining.")
            if (gateCheck is AtomicGateCheck.Rejected) return@withLock gateCheck.result
            val (oldEntry, drainWaiter) = (gateCheck as AtomicGateCheck.Proceed<GenerationEntry>)
            var demoStorage: DemoEvidenceStorage? = null
            try {
                if (!awaitDrainWithinTimeout(drainWaiter, drainTimeoutMs)) {
                    rollbackEnterDemo(oldEntry.gate, null, ::restoreScanAdmission)
                    return@withLock ModeTransitionResult.TransitionFailed("Timed out waiting for active LIVE operations to drain.", rolledBackToLive = true)
                }
                demoStorage = demoStorageFactory(demoEvidenceRootDir, UUID.randomUUID().toString())
                val newDemoEntry = GenerationEntry(
                    ModeContext(AppDataMode.DEMO, generationCounter.incrementAndGet(), demoStorage.demoRunId),
                    demoRepositoryFactory(demoStorage, appVersion, modelVersion), demoStorage,
                    onCleanup = { demoStorage.cleanupDemoRun() }
                )
                synchronized(stateLock) {
                    oldEntry.gate.markRetired()
                    activeEntry = newDemoEntry; _modeContext.value = newDemoEntry.context; transitionAdmissionBlocked = false
                }
                notifyTransition(oldEntry.context, newDemoEntry.context)
                ModeTransitionResult.Switched(newDemoEntry.context)
            } catch (ce: CancellationException) {
                rollbackEnterDemo(oldEntry.gate, demoStorage, ::restoreScanAdmission); throw ce
            } catch (t: Throwable) {
                rollbackEnterDemo(oldEntry.gate, demoStorage, ::restoreScanAdmission)
                ModeTransitionResult.TransitionFailed(t.message ?: "Failed to initialize Demo Mode.", rolledBackToLive = true)
            }
        }
    }

    suspend fun exitDemoMode(expectedGenerationId: Long? = null): ModeTransitionResult {
        ensureNotInsideActiveLease()
        return transitionMutex.withLock {
            val gateCheck = tryBeginGateTransition(AppDataMode.LIVE, "Cannot exit Demo Mode while a camera scan is active or draining.", expectedGenerationId)
            if (gateCheck is AtomicGateCheck.Rejected) return@withLock gateCheck.result
            val (oldEntry, drainWaiter) = (gateCheck as AtomicGateCheck.Proceed<GenerationEntry>)
            var published: ModeContext? = null
            try { awaitDrainWithinTimeout(drainWaiter, drainTimeoutMs) }
            finally { withContext(NonCancellable) { published = retireDemoAndPublishLive(oldEntry, drainWaiter) } }
            ModeTransitionResult.Switched(published!!)
        }
    }

    private fun tryBlockScanAdmissionForDemo(): ModeTransitionResult? = synchronized(stateLock) {
        val ctx = activeEntry.context
        when {
            ctx.mode == AppDataMode.DEMO -> ModeTransitionResult.AlreadyInMode(ctx)
            hasBlockingScanLocked() -> ModeTransitionResult.BlockedByActiveScan("Cannot enter Demo Mode while a camera scan is active or draining.")
            else -> { transitionAdmissionBlocked = true; null }
        }
    }

    private fun tryBeginGateTransition(targetMode: AppDataMode, blockedReason: String, expectedGenerationId: Long? = null): AtomicGateCheck<GenerationEntry> = synchronized(stateLock) {
        val ctx = activeEntry.context
        when {
            expectedGenerationId != null && ctx.generationId != expectedGenerationId -> {
                transitionAdmissionBlocked = false
                AtomicGateCheck.Rejected(ModeTransitionResult.StaleGeneration(expectedGenerationId, ctx))
            }
            ctx.mode == targetMode -> { transitionAdmissionBlocked = false; AtomicGateCheck.Rejected(ModeTransitionResult.AlreadyInMode(ctx)) }
            hasBlockingScanLocked() -> { transitionAdmissionBlocked = false; AtomicGateCheck.Rejected(ModeTransitionResult.BlockedByActiveScan(blockedReason)) }
            else -> { transitionAdmissionBlocked = true; AtomicGateCheck.Proceed(activeEntry, activeEntry.gate.closeAdmission()) }
        }
    }

    private fun restoreScanAdmission() { synchronized(stateLock) { transitionAdmissionBlocked = false } }

    private fun retireDemoAndPublishLive(oldDemoEntry: GenerationEntry, drainWaiter: CompletableDeferred<Unit>?): ModeContext {
        val newLiveEntry = createLiveEntry(generationCounter.incrementAndGet())
        synchronized(stateLock) {
            check(activeScanTokens.isEmpty()) { "Cannot publish LIVE while active scan tokens remain" }
            oldDemoEntry.gate.markRetired()
        }
        retireDemoResources(oldDemoEntry.evidenceStorage, oldDemoEntry.dataSource)
        synchronized(stateLock) {
            activeEntry = newLiveEntry; _modeContext.value = newLiveEntry.context; transitionAdmissionBlocked = false
        }
        notifyTransition(oldDemoEntry.context, newLiveEntry.context)
        launchDeferredCleanup(cleanupScope, drainWaiter, oldDemoEntry.onCleanup)
        return newLiveEntry.context
    }

    private fun notifyTransition(retired: ModeContext, next: ModeContext) {
        runModeSafely { onContextRetired(retired) }; runModeSafely { onModeTransitioned(next) }
    }

    private fun hasBlockingScanLocked(): Boolean = activeScanTokens.isNotEmpty() || scanGuard?.hasBlockingScanActivity() == true
    private fun createLiveEntry(generationId: Long): GenerationEntry =
        GenerationEntry(ModeContext(AppDataMode.LIVE, generationId, null), productionDataSource, productionEvidenceStorage)

    companion object { const val DEFAULT_DRAIN_TIMEOUT_MS: Long = 5_000L }
}
