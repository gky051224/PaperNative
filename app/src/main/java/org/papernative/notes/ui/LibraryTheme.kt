package org.papernative.notes.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import org.papernative.notes.R

/** Library-only palette: the writing canvas keeps its own theme. */
@Composable
internal fun LibraryTheme(content: @Composable () -> Unit) {
    val scheme = if (isSystemInDarkTheme()) darkColorScheme(
        primary = Color(0xFFAFCBFF), onPrimary = Color(0xFF102E58),
        primaryContainer = Color(0xFF263F62), onPrimaryContainer = Color(0xFFDCE8FF),
        secondaryContainer = Color(0xFF2D3A49), onSecondaryContainer = Color(0xFFE3EBF6),
        background = Color(0xFF14191F), onBackground = Color(0xFFE9EDF3),
        surface = Color(0xFF1C232B), onSurface = Color(0xFFE9EDF3),
        surfaceContainerLowest = Color(0xFF11161C), surfaceContainerLow = Color(0xFF1A2129),
        surfaceContainer = Color(0xFF222A34), surfaceContainerHigh = Color(0xFF29333F),
        surfaceContainerHighest = Color(0xFF333E4B),
        surfaceVariant = Color(0xFF29333F), onSurfaceVariant = Color(0xFFBEC8D5),
        outline = Color(0xFF8B99AA), outlineVariant = Color(0xFF414C59),
        error = Color(0xFFFFB4AB), errorContainer = Color(0xFF58302D),
    ) else lightColorScheme(
        primary = Color(0xFF295A99), onPrimary = Color.White,
        primaryContainer = Color(0xFFE0EBFC), onPrimaryContainer = Color(0xFF173D6B),
        secondaryContainer = Color(0xFFE8EDF4), onSecondaryContainer = Color(0xFF253B55),
        background = Color(0xFFF5F7FA), onBackground = Color(0xFF202D3D),
        surface = Color(0xFFFFFFFF), onSurface = Color(0xFF202D3D),
        surfaceContainerLowest = Color(0xFFFFFFFF), surfaceContainerLow = Color(0xFFF0F4FA),
        surfaceContainer = Color(0xFFEBF0F7), surfaceContainerHigh = Color(0xFFE5ECF5),
        surfaceContainerHighest = Color(0xFFDDE6F1),
        surfaceVariant = Color(0xFFE9EEF5), onSurfaceVariant = Color(0xFF4E6075),
        outline = Color(0xFF738398), outlineVariant = Color(0xFFD4DCE7),
        error = Color(0xFFAA302D), errorContainer = Color(0xFFFFDAD6),
    )
    MaterialTheme(colorScheme = scheme, typography = MaterialTheme.typography, content = content)
}

internal data class LibraryFolderColor(val key: String, val label: Int, val light: Color, val dark: Color)

/** Stable persistence keys; unknown keys intentionally fall back to ink gray. */
internal val LibraryFolderColors = listOf(
    LibraryFolderColor("ink", R.string.library_color_ink, Color(0xFF62758F), Color(0xFF8293AD)),
    LibraryFolderColor("blue", R.string.library_color_blue, Color(0xFF497EBB), Color(0xFF638BBF)),
    LibraryFolderColor("teal", R.string.library_color_teal, Color(0xFF508B91), Color(0xFF6B9DA1)),
    LibraryFolderColor("green", R.string.library_color_green, Color(0xFF6F927F), Color(0xFF719986)),
    LibraryFolderColor("amber", R.string.library_color_amber, Color(0xFFB69765), Color(0xFFB39B75)),
    LibraryFolderColor("rose", R.string.library_color_rose, Color(0xFFB47F88), Color(0xFFB18591)),
    LibraryFolderColor("purple", R.string.library_color_purple, Color(0xFF8D7CA6), Color(0xFF9B8CB3)),
)

@Composable
internal fun libraryFolderColor(key: String): Color {
    val color = LibraryFolderColors.firstOrNull { it.key == key } ?: LibraryFolderColors.first()
    return if (isSystemInDarkTheme()) color.dark else color.light
}
