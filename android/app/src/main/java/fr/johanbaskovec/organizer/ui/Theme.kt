package fr.johanbaskovec.organizer.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

// The websites' colours (todo/static/style.css).
private val Light = lightColorScheme(
    primary = Color(0xFF2563EB), onPrimary = Color.White,
    primaryContainer = Color(0xFFDBEAFE), onPrimaryContainer = Color(0xFF1E3A8A),
    secondaryContainer = Color(0xFFDBEAFE), onSecondaryContainer = Color(0xFF1E3A8A),
    tertiary = Color(0xFFB45309), // due today
    background = Color.White, onBackground = Color(0xFF18181B),
    surface = Color.White, onSurface = Color(0xFF18181B), onSurfaceVariant = Color(0xFF71717A),
    surfaceVariant = Color(0xFFF4F4F5), surfaceContainerLowest = Color.White, surfaceContainerLow = Color.White,
    surfaceContainer = Color(0xFFF4F4F5), surfaceContainerHigh = Color(0xFFF4F4F5), surfaceContainerHighest = Color(0xFFE4E4E7),
    outline = Color(0xFFA1A1AA), outlineVariant = Color(0xFFE4E4E7),
    error = Color(0xFFB91C1C), onError = Color.White, errorContainer = Color(0xFFFEE2E2), onErrorContainer = Color(0xFF7F1D1D),
)
private val Dark = darkColorScheme(
    primary = Color(0xFF60A5FA), onPrimary = Color(0xFF0B1B3B),
    primaryContainer = Color(0xFF1E3A8A), onPrimaryContainer = Color(0xFFDBEAFE),
    secondaryContainer = Color(0xFF1E3A8A), onSecondaryContainer = Color(0xFFDBEAFE),
    tertiary = Color(0xFFFBBF24),
    background = Color(0xFF18181B), onBackground = Color(0xFFF4F4F5),
    surface = Color(0xFF18181B), onSurface = Color(0xFFF4F4F5), onSurfaceVariant = Color(0xFFA1A1AA),
    surfaceVariant = Color(0xFF27272A), surfaceContainerLowest = Color(0xFF09090B), surfaceContainerLow = Color(0xFF1F1F23),
    surfaceContainer = Color(0xFF27272A), surfaceContainerHigh = Color(0xFF27272A), surfaceContainerHighest = Color(0xFF3F3F46),
    outline = Color(0xFF71717A), outlineVariant = Color(0xFF3F3F46),
    error = Color(0xFFF87171), onError = Color(0xFF450A0A), errorContainer = Color(0xFF450A0A), onErrorContainer = Color(0xFFFECACA),
)

@Composable
fun OrganizerTheme(dark: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) =
    MaterialTheme(colorScheme = if (dark) Dark else Light, content = content)
