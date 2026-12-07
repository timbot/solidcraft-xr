package com.solidcraft.xr.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val SolidCraftColors = darkColorScheme(
    primary = Color(0xFF4DD0E1),
    onPrimary = Color(0xFF002024),
    primaryContainer = Color(0xFF004F58),
    onPrimaryContainer = Color(0xFFB2EBF2),
    secondary = Color(0xFFFFB74D),
    onSecondary = Color(0xFF2B1700),
    background = Color(0xFF0B1016),
    onBackground = Color(0xFFE8EEF5),
    surface = Color(0xFF131B24),
    onSurface = Color(0xFFE8EEF5),
    surfaceVariant = Color(0xFF1D2936),
    onSurfaceVariant = Color(0xFF9EB0C4),
    outline = Color(0xFF334457),
    error = Color(0xFFFF6B6B),
)

@Composable
fun SolidCraftXrTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = SolidCraftColors,
        content = content,
    )
}
