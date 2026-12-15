package org.feoearth.coda

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance

// Coda v0.1.4, DesignSystem/Theme.swift.
internal val CodaRed = Color(0xFFEC4949)
internal val CodaNight = darkColorScheme(
    primary = Color(0xFFFF706A), onPrimary = Color.Black,
    primaryContainer = Color(0xFF452627), onPrimaryContainer = Color(0xFFFFC9C6),
    secondary = Color(0xFFB6B5BD), secondaryContainer = Color(0xFF2C2C2E),
    onSecondaryContainer = Color.White, background = Color.Black, onBackground = Color.White,
    surface = Color(0xFF19191B), onSurface = Color.White, surfaceVariant = Color(0xFF28282B),
    onSurfaceVariant = Color(0xFFA6A6AD), surfaceContainer = Color(0xFF242426),
    surfaceContainerHigh = Color(0xFF29292C), outlineVariant = Color(0xFF353537),
    surfaceTint = Color.Transparent,
)
internal val CodaDay = lightColorScheme(
    primary = CodaRed, onPrimary = Color.White,
    primaryContainer = Color(0xFFFFE9E7), onPrimaryContainer = Color(0xFFAC302C),
    secondary = Color(0xFF66656B), secondaryContainer = Color(0xFFF0F0F2),
    onSecondaryContainer = Color(0xFF232326), background = Color.White, onBackground = Color(0xFF121214),
    surface = Color.White, onSurface = Color(0xFF121214), surfaceVariant = Color(0xFFF1F1F3),
    onSurfaceVariant = Color(0xFF67676F), surfaceContainer = Color(0xFFF2F2F4),
    surfaceContainerHigh = Color(0xFFF6F6F8), outlineVariant = Color(0xFFE4E4E7),
    surfaceTint = Color.Transparent,
)

internal fun ColorScheme.isDarkAppearance(): Boolean = surface.luminance() < 0.5f

internal data class SettingsThemeColors(
    val background: Color,
    val card: Color,
    val onCard: Color,
    val onCardSecondary: Color,
    val divider: Color,
    val switchTrackOff: Color,
    val progress: Color,
)

internal fun resolveSettingsThemeColors(colorScheme: ColorScheme, wide: Boolean): SettingsThemeColors {
    val dark = colorScheme.isDarkAppearance()
    val background = when {
        wide -> colorScheme.background
        dark -> Color.Black
        else -> Color(0xFFF2F2F7)
    }
    val card = when {
        dark -> Color(0xFF1C1C1E)
        wide -> Color(0xFFF2F2F7)
        else -> Color.White
    }
    return SettingsThemeColors(
        background = background,
        card = card,
        onCard = colorScheme.onSurface,
        onCardSecondary = colorScheme.onSurfaceVariant,
        divider = colorScheme.onSurface.copy(alpha = .12f),
        switchTrackOff = colorScheme.onSurface.copy(alpha = .16f),
        progress = colorScheme.primary,
    )
}

@Composable
internal fun CodaTheme(content: @Composable () -> Unit) {
    val choice = rememberAppAppearance()
    val dark = choice.selection.dark(isSystemInDarkTheme())
    CompositionLocalProvider(
        LocalPlatformStyles provides rememberPlatformStyles(),
        LocalReducedMotion provides (RuntimeSafety.mode.simpleGraphics || observeReducedMotion()),
        LocalAppAppearance provides choice,
    ) {
        MaterialTheme(colorScheme = if (dark) CodaNight else CodaDay, content = content)
    }
}
