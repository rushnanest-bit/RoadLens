package com.roadlens.app.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.roadlens.app.data.mode.DemoSessionManager
import com.roadlens.app.data.mode.ModeContext
import com.roadlens.app.data.mode.ModeTransitionResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

data class DemoModeUiState(
    val modeContext: ModeContext,
    val isTransitioning: Boolean = false,
    val isStoppingScan: Boolean = false,
    val transitionMessage: String? = null,
    val exitNotice: String? = null
) {
    val isDemo: Boolean get() = modeContext.isDemo
}

/** UI adapter for the authoritative, application-scoped mode transition owner. */
class DemoModeViewModel(
    private val sessionManager: DemoSessionManager
) : ViewModel() {
    private val transitionInProgress = AtomicBoolean(false)
    private val _uiState = MutableStateFlow(DemoModeUiState(sessionManager.currentContext))
    val uiState: StateFlow<DemoModeUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch {
            sessionManager.modeContext.collect { context ->
                _uiState.update { cur ->
                    val nextContext = if (context.generationId >= cur.modeContext.generationId) context else cur.modeContext
                    cur.copy(modeContext = nextContext)
                }
            }
        }
    }

    suspend fun enterDemoMode(): ModeTransitionResult? = runGuardedTransition(isStoppingScan = false) {
        sessionManager.enterDemoMode().also { res ->
            if (res is ModeTransitionResult.Switched) _uiState.update { it.copy(exitNotice = null) }
        }
    }

    suspend fun exitDemoMode(): ModeTransitionResult? = runGuardedTransition(isStoppingScan = false) {
        sessionManager.exitDemoMode()
    }

    internal fun requestExitDemoMode(
        expectedGenerationId: Long = sessionManager.currentContext.generationId,
        stopAndAwaitDrain: (suspend () -> ScanDrainResult)? = null,
    ): Job {
        if (!tryAcquireTransitionSlot(isStoppingScan = stopAndAwaitDrain != null)) return CompletableDeferred(Unit)
        val released = AtomicBoolean(false)
        val job = viewModelScope.launch {
            try {
                executeAcquiredTransition {
                    executeExitWithOptionalDrain(expectedGenerationId, stopAndAwaitDrain)
                }
            } finally {
                if (released.compareAndSet(false, true)) releaseTransitionSlot()
            }
        }
        job.invokeOnCompletion {
            if (released.compareAndSet(false, true)) releaseTransitionSlot()
        }
        return job
    }

    fun clearExitNotice() = _uiState.update { it.copy(exitNotice = null) }
    fun clearTransitionMessage() = _uiState.update { it.copy(transitionMessage = null) }

    private suspend fun runGuardedTransition(
        isStoppingScan: Boolean,
        operation: suspend () -> ModeTransitionResult?
    ): ModeTransitionResult? {
        if (!tryAcquireTransitionSlot(isStoppingScan)) return null
        return try {
            executeAcquiredTransition(operation)
        } finally {
            releaseTransitionSlot()
        }
    }

    private fun tryAcquireTransitionSlot(isStoppingScan: Boolean): Boolean {
        if (!transitionInProgress.compareAndSet(false, true)) {
            _uiState.update { it.copy(transitionMessage = "A mode change is already in progress.") }
            return false
        }
        _uiState.update { it.copy(isTransitioning = true, isStoppingScan = isStoppingScan, transitionMessage = null) }
        return true
    }

    private fun releaseTransitionSlot() {
        transitionInProgress.set(false)
        _uiState.update { it.copy(isTransitioning = false, isStoppingScan = false) }
    }

    private suspend fun executeAcquiredTransition(
        operation: suspend () -> ModeTransitionResult?
    ): ModeTransitionResult? = try {
        operation()?.also { result ->
            val context = when (result) {
                is ModeTransitionResult.Switched -> result.context
                is ModeTransitionResult.AlreadyInMode -> result.context
                is ModeTransitionResult.StaleGeneration -> result.currentContext
                else -> null
            }
            _uiState.update { cur ->
                val nextContext = if (context != null && context.generationId >= cur.modeContext.generationId) {
                    context
                } else {
                    cur.modeContext
                }
                cur.copy(
                    modeContext = nextContext,
                    transitionMessage = result.messageForUi()
                )
            }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        _uiState.update {
            it.copy(transitionMessage = failure.message ?: "The mode change could not be completed.")
        }
        null
    }

    private suspend fun executeExitWithOptionalDrain(
        expectedGenerationId: Long,
        stopAndAwaitDrain: (suspend () -> ScanDrainResult)?
    ): ModeTransitionResult? {
        val currentCtx = sessionManager.currentContext
        if (currentCtx.generationId != expectedGenerationId) {
            return ModeTransitionResult.StaleGeneration(expectedGenerationId, currentCtx)
        }
        var hadPersistenceFailure = false
        if (stopAndAwaitDrain != null) {
            when (val drainResult = stopAndAwaitDrain()) {
                is ScanDrainResult.StopRequestFailed -> {
                    _uiState.update { it.copy(transitionMessage = drainResult.message) }
                    return null
                }
                is ScanDrainResult.DrainTimedOut -> {
                    _uiState.update { it.copy(transitionMessage = drainResult.message) }
                    return null
                }
                is ScanDrainResult.Drained -> {
                    hadPersistenceFailure = drainResult.snapshot.hasPersistenceFailure
                }
            }
        }
        _uiState.update { it.copy(isStoppingScan = false) }
        val exitResult = sessionManager.exitDemoMode(expectedGenerationId = expectedGenerationId)
        if (hadPersistenceFailure && exitResult is ModeTransitionResult.Switched) {
            _uiState.update {
                it.copy(exitNotice = "Returned to LIVE Mode, but some Demo scan data could not be saved before closing.")
            }
        }
        return exitResult
    }
}

private fun ModeTransitionResult.messageForUi(): String? = when (this) {
    is ModeTransitionResult.Switched -> null
    is ModeTransitionResult.AlreadyInMode -> null
    is ModeTransitionResult.StaleGeneration -> null
    is ModeTransitionResult.BlockedByActiveScan -> reason
    is ModeTransitionResult.TransitionFailed -> message
}
