package com.yizhen.frame.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val YizhenYellow = Color(0xFFFFD600)
val YizhenInk = Color(0xFF141400)

private val LightColors = lightColorScheme(
    primary = YizhenYellow,
    onPrimary = YizhenInk,
    primaryContainer = Color(0xFFFFF0A6),
    onPrimaryContainer = YizhenInk,
    secondary = Color(0xFF4A4600),
    onSecondary = Color.White,
    background = Color(0xFFFFFCF2),
    onBackground = Color(0xFF1C1B14),
    surface = Color(0xFFFFFEF9),
    onSurface = Color(0xFF1C1B14),
    surfaceVariant = Color(0xFFF1EDDC),
    onSurfaceVariant = Color(0xFF4F4B3A),
    outline = Color(0xFF8A8672),
    error = Color(0xFFBA1A1A),
)

private val DarkColors = darkColorScheme(
    primary = YizhenYellow,
    onPrimary = YizhenInk,
    primaryContainer = Color(0xFF494200),
    onPrimaryContainer = Color(0xFFFFE97E),
    secondary = Color(0xFFE0D98A),
    onSecondary = YizhenInk,
    background = Color(0xFF121210),
    onBackground = Color(0xFFF1EDE0),
    surface = Color(0xFF1B1B17),
    onSurface = Color(0xFFF1EDE0),
    surfaceVariant = Color(0xFF2B2A23),
    onSurfaceVariant = Color(0xFFD2CCB8),
    outline = Color(0xFF96917E),
    error = Color(0xFFFFB4AB),
)

@Composable
fun YizhenTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkColors else LightColors,
        content = content,
    )
}