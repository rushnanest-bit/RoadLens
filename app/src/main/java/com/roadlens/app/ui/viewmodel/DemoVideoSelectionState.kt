package com.roadlens.app.ui.viewmodel

import androidx.core.net.toUri
import com.roadlens.app.data.demo.DemoVideoSelection
import com.roadlens.app.data.demo.DemoVideoSource

data class DemoVideoSelectionState(
    val selection: DemoVideoSelection? = null,
    val errorMessage: String? = null
)

internal fun createContentUriSource(selection: DemoVideoSelection): DemoVideoSource.ContentUri? {
    if (!selection.uri.startsWith("content://", ignoreCase = true) || selection.displayName.isBlank()) return null
    val parsed = runCatching { selection.uri.toUri() }.getOrNull() ?: return null
    val scheme = runCatching { parsed.scheme }.getOrNull()
    if (!scheme.equals("content", ignoreCase = true)) return null
    return DemoVideoSource.ContentUri(uri = parsed, label = selection.displayName)
}
