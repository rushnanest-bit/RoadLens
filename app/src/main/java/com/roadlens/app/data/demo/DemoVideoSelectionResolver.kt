package com.roadlens.app.data.demo

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns

data class DemoVideoSelection(
    val uri: String,
    val displayName: String,
    val mimeType: String?
)

sealed interface DemoVideoSelectionResult {
    data class Valid(val selection: DemoVideoSelection) : DemoVideoSelectionResult
    data class Invalid(val message: String) : DemoVideoSelectionResult
}

fun interface DemoVideoSelectionAccess {
    fun inspect(uri: Uri): DemoVideoSelection
}

class DemoVideoSelectionResolver(private val access: DemoVideoSelectionAccess) {
    fun resolve(uri: Uri): DemoVideoSelectionResult {
        if (uri.scheme != "content") {
            return DemoVideoSelectionResult.Invalid("This video source cannot be opened.")
        }
        return try {
            val selection = access.inspect(uri)
            when {
                selection.mimeType != null &&
                    !selection.mimeType.startsWith("video/", ignoreCase = true) ->
                    DemoVideoSelectionResult.Invalid("Choose a supported video file.")
                selection.displayName.isBlank() ->
                    DemoVideoSelectionResult.Invalid("The selected video has no readable name.")
                else -> DemoVideoSelectionResult.Valid(selection)
            }
        } catch (_: SecurityException) {
            DemoVideoSelectionResult.Invalid("RoadLens cannot access this video. Select it again.")
        } catch (_: Exception) {
            DemoVideoSelectionResult.Invalid("The selected video could not be opened. Select another video.")
        }
    }

    companion object {
        fun forContentResolver(contentResolver: ContentResolver) =
            DemoVideoSelectionResolver(DemoVideoSelectionAccess { uri ->
                val mimeType = contentResolver.getType(uri)
                val displayName = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                    ?.use { cursor ->
                        if (cursor.moveToFirst()) cursor.getString(0) else null
                    }
                    ?.takeIf { it.isNotBlank() }
                    ?: uri.lastPathSegment?.substringAfterLast(':')?.takeIf { it.isNotBlank() }
                    ?: "Selected video"
                contentResolver.openFileDescriptor(uri, "r")?.use { }
                    ?: throw IllegalStateException("Video document is unavailable.")
                DemoVideoSelection(uri.toString(), displayName, mimeType)
            })
    }
}
