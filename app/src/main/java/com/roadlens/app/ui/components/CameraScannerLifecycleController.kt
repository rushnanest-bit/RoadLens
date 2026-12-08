package com.roadlens.app.ui.components

import java.util.concurrent.ExecutorService

/**
 * Coordinates CameraX provider initialization, single-use-case-set binding, scoped unbinding,
 * and graceful executor shutdown for a single live scanner host.
 */
internal class CameraScannerLifecycleController<P, A>(
    private val executor: ExecutorService,
    private val clearAnalyzerFn: (A) -> Unit = {},
    private val onError: (error: Throwable, fallbackMessage: String) -> Unit = { _, _ -> }
) {
    @Volatile
    var isDisposed: Boolean = false
        private set

    var isBound: Boolean = false
        private set

    private var ownedPreview: P? = null
    private var ownedImageAnalysis: A? = null
    private var unbindOwned: ((P, A) -> Unit)? = null
    private var isExecutorShutdown: Boolean = false

    fun bindOwnedUseCases(
        createPreview: () -> P,
        createImageAnalysis: (ExecutorService) -> A,
        bind: (P, A) -> Unit,
        unbind: (P, A) -> Unit
    ) {
        if (isDisposed || isBound) return
        val preview = createPreview()
        val imageAnalysis = createImageAnalysis(executor)
        runCatching {
            bind(preview, imageAnalysis)
        }.onSuccess {
            if (isDisposed) {
                runCatching { clearAnalyzerFn(imageAnalysis) }
                runCatching { unbind(preview, imageAnalysis) }
            } else {
                ownedPreview = preview
                ownedImageAnalysis = imageAnalysis
                unbindOwned = unbind
                isBound = true
            }
        }.onFailure { error ->
            runCatching { clearAnalyzerFn(imageAnalysis) }
            runCatching { unbind(preview, imageAnalysis) }
            if (!isDisposed) {
                onError(error, "Failed to bind camera")
            }
        }
    }

    fun onProviderError(error: Throwable) {
        if (isDisposed) return
        onError(error, "Camera unavailable")
    }

    fun dispose() {
        if (isDisposed) return
        isDisposed = true

        val preview = ownedPreview
        val analysis = ownedImageAnalysis
        val unbind = unbindOwned
        ownedPreview = null
        ownedImageAnalysis = null
        unbindOwned = null
        isBound = false

        if (analysis != null) {
            runCatching { clearAnalyzerFn(analysis) }
        }
        if (preview != null && analysis != null && unbind != null) {
            runCatching { unbind(preview, analysis) }
        }
        if (!isExecutorShutdown) {
            isExecutorShutdown = true
            executor.shutdown()
        }
    }
}
