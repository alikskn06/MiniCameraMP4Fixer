package com.albus.minicameramp4fixer.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val DarkColors = darkColorScheme(
    primary = Sky400,
    onPrimary = Slate950,
    primaryContainer = Sky900,
    onPrimaryContainer = Color(0xFFE0F2FE),
    secondary = Indigo400,
    onSecondary = Slate950,
    secondaryContainer = Indigo900,
    onSecondaryContainer = Indigo100,
    tertiary = Emerald400,
    onTertiary = Slate950,
    background = Slate950,
    onBackground = Slate100,
    surface = Slate900,
    onSurface = Slate100,
    surfaceVariant = Slate800,
    onSurfaceVariant = Slate300,
    outline = Slate600,
    outlineVariant = Slate700,
    error = Rose400,
    onError = Slate950
)

private val LightColors = lightColorScheme(
    primary = Color(0xFF0369A1),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFE0F2FE),
    onPrimaryContainer = Color(0xFF082F49),
    secondary = Indigo500,
    onSecondary = Color.White,
    secondaryContainer = Indigo100,
    onSecondaryContainer = Indigo900,
    tertiary = Emerald600,
    onTertiary = Color.White,
    background = Color(0xFFF8FAFC),
    onBackground = Slate900,
    surface = Color.White,
    onSurface = Slate900,
    surfaceVariant = Color(0xFFE2E8F0),
    onSurfaceVariant = Slate700,
    outline = Slate400,
    outlineVariant = Color(0xFFCBD5E1),
    error = Rose600,
    onError = Color.White
)

/** Tema modunu çözer: system / dark / light. Varsayılan koyu slate temadır. */
fun isDarkTheme(themeMode: String, systemDark: Boolean): Boolean =
    when (themeMode) {
        "light" -> false
        "dark" -> true
        else -> systemDark
    }

@Composable
fun MiniCameraMP4FixerTheme(
    darkTheme: Boolean = true,
    content: @Composable () -> Unit
) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkColors else LightColors,
        typography = Typography,
        content = content
    )
}