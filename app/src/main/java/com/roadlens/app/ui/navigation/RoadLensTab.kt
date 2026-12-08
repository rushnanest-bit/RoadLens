package com.roadlens.app.ui.navigation

/**
 * Navigation destinations for the RoadLens application bottom navigation bar.
 *
 * @property title Display label shown below the icon.
 * @property symbol Distinctive visual icon or symbol.
 */
enum class RoadLensTab(
    val title: String,
    val symbol: String
) {
    HOME(title = "Home", symbol = "⌂"),
    SCAN(title = "Scan", symbol = "⌕"),
    MAP(title = "Map", symbol = "◈"),
    REPORT(title = "Report", symbol = "▤"),
    REVIEW(title = "Review", symbol = "✓");

    companion object {
        /** Restores a [RoadLensTab] from its saved enum [name], defaulting to [HOME] if missing or invalid. */
        fun fromSavedName(savedName: String?): RoadLensTab =
            entries.firstOrNull { it.name == savedName } ?: HOME
    }
}
