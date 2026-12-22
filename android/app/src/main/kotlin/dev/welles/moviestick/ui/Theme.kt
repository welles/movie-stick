package dev.welles.moviestick.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.sp

private val Navy = Color(0xFF1E2A4A)

/** Dark like a cinema, large type for older eyes (spec 6.2). */
@Composable
fun MovieStickTheme(content: @Composable () -> Unit) {
    val base = Typography()
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = Color(0xFFB9C8FF),
            onPrimary = Navy,
            primaryContainer = Color(0xFF34436B),
            onPrimaryContainer = Color.White,
            background = Color(0xFF10141F),
            surface = Color(0xFF10141F),
            surfaceContainer = Color(0xFF1A2030),
        ),
        typography = base.copy(
            bodyLarge = base.bodyLarge.copy(fontSize = 18.sp, lineHeight = 26.sp),
            bodyMedium = base.bodyMedium.copy(fontSize = 16.sp, lineHeight = 22.sp),
            titleMedium = base.titleMedium.copy(fontSize = 18.sp),
            labelLarge = base.labelLarge.copy(fontSize = 16.sp),
        ),
        content = content,
    )
}
