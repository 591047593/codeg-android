package app.codeg.android.shell.display

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

internal val LightSurfaceBackground = Color(0xFFF4F4F6)
internal val DarkSurfaceBackground = Color(0xFF09090B)

// Layered neutral palette: soft page canvas with elevated crisp cards/dialogs.
private val LightColors = lightColorScheme(
    primary = Color(0xFF18181B), onPrimary = Color(0xFFFAFAFA),
    primaryContainer = Color(0xFFE4E4E7), onPrimaryContainer = Color(0xFF18181B),
    inversePrimary = Color(0xFFD4D4D8),
    secondary = Color(0xFFECECF0), onSecondary = Color(0xFF18181B),
    secondaryContainer = Color(0xFFECECF0), onSecondaryContainer = Color(0xFF18181B),
    tertiary = Color(0xFF71717A), onTertiary = Color.White,
    tertiaryContainer = Color(0xFFF4F4F5), onTertiaryContainer = Color(0xFF18181B),
    background = LightSurfaceBackground, onBackground = Color(0xFF09090B),
    surface = Color.White, onSurface = Color(0xFF09090B),
    surfaceVariant = Color(0xFFF1F1F4), onSurfaceVariant = Color(0xFF6B7280),
    surfaceTint = Color.Transparent,
    surfaceDim = Color(0xFFE4E4E7), surfaceBright = Color.White,
    surfaceContainerLowest = Color.White, surfaceContainerLow = Color(0xFFFAFAFC),
    surfaceContainer = Color(0xFFF4F4F6), surfaceContainerHigh = Color(0xFFECECF0),
    surfaceContainerHighest = Color(0xFFE4E4E7),
    outline = Color(0xFFE2E2E7), outlineVariant = Color(0xFFECECF0),
    inverseSurface = Color(0xFF18181B), inverseOnSurface = Color(0xFFFAFAFA),
    error = Color(0xFFDC2626), onError = Color.White,
    errorContainer = Color(0xFFFEE2E2), onErrorContainer = Color(0xFF7F1D1D),
    scrim = Color.Black,
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFFF4F4F5), onPrimary = Color(0xFF18181B),
    primaryContainer = Color(0xFF3F3F46), onPrimaryContainer = Color(0xFFFAFAFA),
    inversePrimary = Color(0xFF18181B),
    secondary = Color(0xFF27272A), onSecondary = Color(0xFFFAFAFA),
    secondaryContainer = Color(0xFF27272A), onSecondaryContainer = Color(0xFFFAFAFA),
    tertiary = Color(0xFFA1A1AA), onTertiary = Color(0xFF18181B),
    tertiaryContainer = Color(0xFF27272A), onTertiaryContainer = Color(0xFFFAFAFA),
    background = DarkSurfaceBackground, onBackground = Color(0xFFFAFAFA),
    surface = Color(0xFF16161A), onSurface = Color(0xFFFAFAFA),
    surfaceVariant = Color(0xFF232329), onSurfaceVariant = Color(0xFFA1A1AA),
    surfaceTint = Color.Transparent,
    surfaceDim = Color(0xFF09090B), surfaceBright = Color(0xFF232329),
    surfaceContainerLowest = Color(0xFF0E0E11), surfaceContainerLow = Color(0xFF1C1C22),
    surfaceContainer = Color(0xFF16161A), surfaceContainerHigh = Color(0xFF232329),
    surfaceContainerHighest = Color(0xFF32323A),
    outline = Color(0xFF2C2C34), outlineVariant = Color(0xFF23232A),
    inverseSurface = Color(0xFFFAFAFA), inverseOnSurface = Color(0xFF18181B),
    error = Color(0xFFF87171), onError = Color(0xFF450A0A),
    errorContainer = Color(0xFF7F1D1D), onErrorContainer = Color(0xFFFEE2E2),
    scrim = Color.Black,
)

/** Shared by the native server screens, error page and update dialogs. */
@Composable
fun ShellTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (isSystemInDarkTheme()) DarkColors else LightColors,
        content = content,
    )
}
