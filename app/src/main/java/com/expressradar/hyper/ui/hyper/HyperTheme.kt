package com.expressradar.hyper.ui.hyper

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

data class HyperColors(
    val canvas: Color, val card: Color, val pill: Color, val divider: Color, val text: Color,
    val secondary: Color, val blue: Color, val orange: Color, val link: Color, val onAccent: Color,
    val switchOff: Color
)

private val light = HyperColors(
    Color(0xFFF7F7F7), Color.White, Color(0xFFF0F0F2), Color(0xFFE5E5EB), Color(0xFF19191B),
    Color(0xFF56565D), Color(0xFF3482FF), Color(0xFFFF6900), Color(0xFF175EBB), Color.White, Color(0xFFE5E5EA)
)
private val dark = HyperColors(
    Color.Black, Color(0xFF1C1C1E), Color(0xFF2C2C2E), Color(0xFF3A3A40), Color(0xFFF7F7F7),
    Color(0xFFB9B9C1), Color(0xFF3482FF), Color(0xFFFF6900), Color(0xFF8AB7FF), Color.White, Color(0xFF3A3A3C)
)
private val LocalHyper = staticCompositionLocalOf { light }
val hyper: HyperColors @Composable get() = LocalHyper.current

@Composable
fun HyperTheme(isDark: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    val c = if (isDark) dark else light
    val scheme = if (isDark) darkColorScheme(primary = c.blue, onPrimary = c.onAccent, background = c.canvas,
        surface = c.card, onSurface = c.text, onSurfaceVariant = c.secondary, outline = c.divider)
    else lightColorScheme(primary = c.blue, onPrimary = c.onAccent, background = c.canvas,
        surface = c.card, onSurface = c.text, onSurfaceVariant = c.secondary, outline = c.divider)
    CompositionLocalProvider(LocalHyper provides c) { MaterialTheme(colorScheme = scheme, content = content) }
}
