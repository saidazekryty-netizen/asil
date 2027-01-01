package com.example.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

private val DarkColors = darkColorScheme(
    primary = SignalRedDark,
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = SignalRedContainerDark,
    onPrimaryContainer = Color(0xFFFFDAD6),
    secondary = RadarBlue,
    onSecondary = Color(0xFF001F2E),
    secondaryContainer = Color(0xFF0F2B3D),
    onSecondaryContainer = Color(0xFFBAE6FD),
    tertiary = TrendEmerald,
    onTertiary = Color(0xFF002116),
    tertiaryContainer = Color(0xFF0B3528),
    onTertiaryContainer = Color(0xFFA7F3D0),
    background = ObsidianBg,
    onBackground = InkLight,
    surface = ObsidianSurface,
    onSurface = InkLight,
    surfaceVariant = ObsidianSurfaceHigh,
    onSurfaceVariant = InkMutedDark,
    surfaceContainerLowest = ObsidianBg,
    surfaceContainerLow = ObsidianSurface,
    surfaceContainer = ObsidianSurfaceHigh,
    surfaceContainerHigh = ObsidianSurfaceHighest,
    outline = ObsidianOutline,
    outlineVariant = Color(0xFF1E293B),
    error = TrendRose,
    onError = Color.White
)

private val LightColors = lightColorScheme(
    primary = SignalRed,
    onPrimary = Color.White,
    primaryContainer = SignalRedContainerLight,
    onPrimaryContainer = Color(0xFF690005),
    secondary = RadarBlueLight,
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFE0F2FE),
    onSecondaryContainer = Color(0xFF0C4A6E),
    tertiary = TrendEmeraldLight,
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFD1FAE5),
    onTertiaryContainer = Color(0xFF064E3B),
    background = SlateLightBg,
    onBackground = InkDark,
    surface = SlateLightSurface,
    onSurface = InkDark,
    surfaceVariant = SlateLightSurfaceHigh,
    onSurfaceVariant = InkMutedLight,
    surfaceContainerLowest = SlateLightSurface,
    surfaceContainerLow = Color(0xFFF8FAFC),
    surfaceContainer = SlateLightSurfaceHigh,
    surfaceContainerHigh = Color(0xFFE2E8F0),
    outline = SlateLightOutline,
    outlineVariant = Color(0xFFE2E8F0),
    error = Color(0xFFBE123C),
    onError = Color.White
)

val AppShapes = Shapes(
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(14.dp),
    large = RoundedCornerShape(20.dp),
    extraLarge = RoundedCornerShape(28.dp)
)

@Composable
fun YTMonitorTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit
) {
    val colorScheme = if (darkTheme) DarkColors else LightColors
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = AppTypography,
            shapes = AppShapes,
            content = content
        )
    }
}
