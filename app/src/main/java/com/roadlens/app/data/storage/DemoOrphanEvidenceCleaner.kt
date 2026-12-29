package com.roadlens.app.data.storage

import android.annotation.SuppressLint
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

internal data class OrphanCleanupResult(
    val deletedCount: Int = 0,
    val failedCount: Int = 0,
    val skippedProtectedCount: Int = 0
)

/**
 * Safely deletes abandoned `filesDir/demo_evidence/<demoRunId>/` directories at startup
 * without touching LIVE `evidence/`, unrelated files, or any active protected DEMO run.
 */
internal object DemoOrphanEvidenceCleaner {

    private const val TAG = "DemoOrphanCleaner"

    @SuppressLint("LogNotTimber")
    suspend fun cleanupAbandonedRuns(
        demoEvidenceRootDir: File,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        isProtectedRun: (File) -> Boolean = { false },
        deleteDirectory: (File) -> Boolean = { it.deleteRecursively() }
    ): OrphanCleanupResult = withContext(ioDispatcher) {
        val existsAndDir = runCatching { demoEvidenceRootDir.exists() && demoEvidenceRootDir.isDirectory }
            .getOrElse { t ->
                if (t is CancellationException) throw t
                Log.w(TAG, "Unable to inspect demo evidence root directory", t)
                return@withContext OrphanCleanupResult(failedCount = 1)
            }
        if (!existsAndDir) return@withContext OrphanCleanupResult()

        val children = try {
            demoEvidenceRootDir.listFiles().orEmpty()
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Log.w(TAG, "Unable to list abandoned demo evidence directories", t)
            return@withContext OrphanCleanupResult(failedCount = 1)
        }

        var deleted = 0
        var failed = 0
        var skippedProtected = 0

        for (entry in children) {
            val isDir = runCatching { entry.isDirectory }.getOrDefault(false)
            if (!isDir) continue
            if (!DemoEvidenceStorageHelpers.isStrictlyWithin(entry, demoEvidenceRootDir)) {
                failed += 1
                Log.w(TAG, "Skipping out-of-root candidate during orphan demo cleanup: ${entry.name}")
                continue
            }
            if (isProtectedRun(entry)) {
                skippedProtected += 1
                continue
            }
            try {
                if (!entry.exists() || deleteDirectory(entry)) {
                    deleted += 1
                } else {
                    failed += 1
                    Log.w(TAG, "Failed to remove abandoned demo directory: ${entry.name}")
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                failed += 1
                Log.w(TAG, "Error removing abandoned demo directory: ${entry.name}", t)
            }
        }
        OrphanCleanupResult(deletedCount = deleted, failedCount = failed, skippedProtectedCount = skippedProtected)
    }
}

/**
 * Single-flight asynchronous startup cleanup coordinator providing a readiness barrier
 * that guarantees abandoned DEMO directories finish sweeping before any new DEMO run starts,
 * while never retaining a cancelled or unexpectedly failed attempt.
 */
internal class StartupOrphanCleanupCoordinator(
    private val demoEvidenceRootDirProvider: () -> File,
    private val cleanupScope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val isProtectedRun: (File) -> Boolean = { false },
    private val deleteDirectory: (File) -> Boolean = { it.deleteRecursively() }
) {
    private enum class AttemptState { RUNNING, SUCCEEDED, FAILED_OR_CANCELLED }

    private class CleanupAttempt(
        val outcome: CompletableDeferred<OrphanCleanupResult>,
        var state: AttemptState = AttemptState.RUNNING
    ) {
        lateinit var job: Job
    }

    private val lock = Any()
    private var currentAttempt: CleanupAttempt? = null

    @Volatile
    var lastResult: OrphanCleanupResult? = null
        private set

    fun startIfNeeded(): Job = ensureAttempt().job

    suspend fun awaitReady() {
        ensureAttempt().outcome.await()
    }

    fun isCompleted(): Boolean = synchronized(lock) {
        currentAttempt?.state == AttemptState.SUCCEEDED
    }

    private fun ensureAttempt(): CleanupAttempt {
        var attemptToStart: CleanupAttempt? = null
        val attempt = synchronized(lock) {
            val existing = currentAttempt
            if (existing != null && existing.state != AttemptState.FAILED_OR_CANCELLED) {
                return existing
            }
            val newAttempt = CleanupAttempt(CompletableDeferred())
            val job = cleanupScope.launch(ioDispatcher, start = CoroutineStart.LAZY) {
                try {
                    val result = DemoOrphanEvidenceCleaner.cleanupAbandonedRuns(
                        demoEvidenceRootDir = demoEvidenceRootDirProvider(),
                        ioDispatcher = ioDispatcher,
                        isProtectedRun = isProtectedRun,
                        deleteDirectory = deleteDirectory
                    )
                    synchronized(lock) {
                        lastResult = result
                        newAttempt.state = AttemptState.SUCCEEDED
                    }
                    newAttempt.outcome.complete(result)
                } catch (ce: CancellationException) {
                    markFailedOrCancelled(newAttempt, ce)
                    throw ce
                } catch (t: Throwable) {
                    markFailedOrCancelled(newAttempt, t)
                }
            }
            newAttempt.job = job
            job.invokeOnCompletion { cause ->
                if (cause != null) {
                    val ce = (cause as? CancellationException)
                        ?: CancellationException("Startup cleanup failed", cause)
                    markFailedOrCancelled(newAttempt, ce)
                } else if (!newAttempt.outcome.isCompleted) {
                    markFailedOrCancelled(
                        newAttempt,
                        IllegalStateException("Startup cleanup completed without producing a result.")
                    )
                }
            }
            if (newAttempt.state == AttemptState.RUNNING && !job.isCancelled) {
                currentAttempt = newAttempt
                attemptToStart = newAttempt
            }
            newAttempt
        }
        attemptToStart?.job?.start()
        return attempt
    }

    private fun markFailedOrCancelled(attempt: CleanupAttempt, failure: Throwable) {
        synchronized(lock) {
            if (attempt.state == AttemptState.RUNNING) {
                attempt.state = AttemptState.FAILED_OR_CANCELLED
            }
            if (currentAttempt === attempt) {
                currentAttempt = null
            }
        }
        if (failure is CancellationException) {
            attempt.outcome.cancel(failure)
        } else {
            attempt.outcome.completeExceptionally(failure)
        }
    }
}
