package com.phantom.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/**
 * PHANTOM's dark Material3 theme for the on-phone control panel.
 * Black/charcoal surfaces, a single restrained violet accent, generous
 * spacing. The React dashboard mirrors this palette (see website).
 */
private val PhantomDarkColors = darkColorScheme(
    primary = Color(0xFF8B7CFF),
    onPrimary = Color(0xFF0A0A0C),
    secondary = Color(0xFF9B93C8),
    background = Color(0xFF0A0A0C),
    onBackground = Color(0xFFF2F2F5),
    surface = Color(0xFF141419),
    onSurface = Color(0xFFF2F2F5),
    surfaceVariant = Color(0xFF1C1C22),
    onSurfaceVariant = Color(0xFFB9B9C4),
    outline = Color(0xFF2A2A33),
    error = Color(0xFFFF6B6B),
)

@Composable
fun PhantomTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = PhantomDarkColors,
        content = content,
    )
}
