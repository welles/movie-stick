package dev.welles.moviestick.ui

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val Gold = Color(0xFFF2B544)
private val GoldLight = Color(0xFFF6D79B)
private val Ink = Color(0xFF1A1205)
private val Charcoal = Color(0xFF121014)

/** "Kino": warm dark like a cinema, gold as the one accent, large type for older eyes (spec 6.2). */
@Composable
fun MovieStickTheme(content: @Composable () -> Unit) {
    val base = Typography()
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = Gold,
            onPrimary = Ink,
            primaryContainer = Color(0xFF3A2C16),
            onPrimaryContainer = GoldLight,
            secondary = GoldLight,
            onSecondary = Ink,
            secondaryContainer = Color(0xFF3D2B17),
            onSecondaryContainer = GoldLight,
            tertiary = Color(0xFF8FE09C),
            tertiaryContainer = Color(0xFF1D3322),
            onTertiaryContainer = Color(0xFF8FE09C),
            background = Charcoal,
            onBackground = Color(0xFFEEE8DF),
            surface = Charcoal,
            onSurface = Color(0xFFEEE8DF),
            onSurfaceVariant = Color(0xFFB9B0A5),
            surfaceContainerLowest = Color(0xFF0D0B0E),
            surfaceContainerLow = Color(0xFF17141A),
            surfaceContainer = Color(0xFF1C181D),
            surfaceContainerHigh = Color(0xFF241F25),
            surfaceContainerHighest = Color(0xFF2E282F),
            outline = Color(0xFF5A5158),
            outlineVariant = Color(0xFF3A3338),
        ),
        typography = base.copy(
            headlineMedium = base.headlineMedium.copy(fontSize = 28.sp, letterSpacing = (-0.2).sp),
            bodyLarge = base.bodyLarge.copy(fontSize = 18.sp, lineHeight = 26.sp),
            bodyMedium = base.bodyMedium.copy(fontSize = 16.sp, lineHeight = 22.sp),
            titleMedium = base.titleMedium.copy(fontSize = 18.sp),
            labelLarge = base.labelLarge.copy(fontSize = 16.sp),
        ),
        shapes = Shapes(
            small = RoundedCornerShape(10.dp),
            medium = RoundedCornerShape(16.dp),
            large = RoundedCornerShape(22.dp),
            extraLarge = RoundedCornerShape(28.dp),
        ),
        content = content,
    )
}
