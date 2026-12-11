/*
 * Тёмная цветовая тема приложения.
 * Содержит палитру акцентных и служебных цветов и Composable-обёртку KiaMonitorTheme,
 * которая подключает тёмную схему Material 3.
 */
package com.kiamonitor.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val Amber = Color(0xFFFFB300)
val AmberSoft = Color(0xFFFFD166)
val Background = Color(0xFF0E1114)
val SurfaceDark = Color(0xFF171B1F)
val SurfaceVariantDark = Color(0xFF222A30)
val OnSurfaceDark = Color(0xFFE6E9EC)
val OnSurfaceMuted = Color(0xFF9AA6B2)
val Success = Color(0xFF5BD68A)
val Warning = Color(0xFFFFC857)
val Danger = Color(0xFFFF6B6B)

private val DarkColors = darkColorScheme(
    primary = Amber,
    onPrimary = Color(0xFF241A00),
    primaryContainer = Color(0xFF4A3400),
    onPrimaryContainer = Color(0xFFFFDF9E),
    secondary = Color(0xFF8FD3FF),
    onSecondary = Color(0xFF00344A),
    secondaryContainer = Color(0xFF004D69),
    onSecondaryContainer = Color(0xFFC9E9FF),
    tertiary = Success,
    onTertiary = Color(0xFF00391B),
    background = Background,
    onBackground = OnSurfaceDark,
    surface = SurfaceDark,
    onSurface = OnSurfaceDark,
    surfaceVariant = SurfaceVariantDark,
    onSurfaceVariant = OnSurfaceMuted,
    outline = Color(0xFF3A4650),
    outlineVariant = Color(0xFF2A343C),
    error = Danger,
    onError = Color(0xFF3A0000),
    errorContainer = Color(0xFF5A1010),
    onErrorContainer = Color(0xFFFFDAD6),
)

/**
 * Оборачивает содержимое в тёмную тему Material 3 с общей палитрой приложения.
 *
 * @param content содержимое, к которому применяется тема.
 */
@Composable
fun KiaMonitorTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = DarkColors,
        content = content,
    )
}
