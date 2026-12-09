package com.lab.ringcollect.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext

internal val LightColors = lightColorScheme(
    primary = PrimaryGreen,
    onPrimary = Color.White,
    primaryContainer = PrimaryContainer,
    onPrimaryContainer = PrimaryGreen,
    secondary = CompanionBlue,
    error = Error,
    errorContainer = ErrorContainer,
    background = Bg,
    surface = Surface,
    onSurface = TextPrimary,
    onSurfaceVariant = TextSecondary,
    outline = Outline,
)

private val DarkColors = darkColorScheme(
    primary = PrimaryContainer,
    onPrimary = PrimaryGreen,
    primaryContainer = PrimaryGreen,
    onPrimaryContainer = PrimaryContainer,
    background = Color(0xFF121416),
    surface = Color(0xFF1A1C1E),
    onSurface = Color(0xFFE2E4E8),
    onSurfaceVariant = Color(0xFF9AA0A6),
)

@Composable
fun RingCollectTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    dynamicColor: Boolean = false,
    content: @Composable () -> Unit,
) {
    val colorScheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            val context = LocalContext.current
            if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }
        darkTheme -> DarkColors
        else -> LightColors
    }
    MaterialTheme(
        colorScheme = colorScheme,
        content = content,
    )
}
