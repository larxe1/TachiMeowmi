package eu.kanade.presentation.theme.colorscheme

import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color

/**
 * TachiMeowmi Editorial Design System color scheme.
 *
 * Charcoal Dark (default dark), OLED True-Black (isAmoled = true),
 * and Warm Paper Light (default light).
 *
 * The accent is the seal red from the app icon, lifted on dark surfaces so it stays readable;
 * secondary is the icon's blue. Error sits on a rose hue so it never reads as the brand accent.
 */
internal object MeowmiEditorialColorScheme : BaseColorScheme() {

    override val amoledOnBackground = Color(0xFFF5F0E6)
    override val amoledOnSurface = Color(0xFFF5F0E6)
    override val amoledSurfaceVariant = Color(0xFF13161D)
    override val amoledSurfaceContainerLowest = Color(0xFF08090C)
    override val amoledSurfaceContainerLow = Color(0xFF0E1015)
    override val amoledSurfaceContainer = Color(0xFF13161D)
    override val amoledSurfaceContainerHigh = Color(0xFF1A1E27)
    override val amoledSurfaceContainerHighest = Color(0xFF232834)

    override val darkScheme = darkColorScheme(
        primary = Color(0xFFF45D58),
        onPrimary = Color(0xFF2B0706),
        primaryContainer = Color(0xFF4A1415),
        onPrimaryContainer = Color(0xFFFFDAD6),
        inversePrimary = Color(0xFFC01A1E),
        secondary = Color(0xFF86B6DE),
        onSecondary = Color(0xFF0B2238),
        secondaryContainer = Color(0xFF1D3248),
        onSecondaryContainer = Color(0xFFD3E6F8),
        tertiary = Color(0xFF6DC49A),
        onTertiary = Color(0xFF092619),
        tertiaryContainer = Color(0xFF183A2B),
        onTertiaryContainer = Color(0xFFBCEFD4),
        background = Color(0xFF111318),
        onBackground = Color(0xFFF5F0E6),
        surface = Color(0xFF111318),
        onSurface = Color(0xFFF5F0E6),
        surfaceVariant = Color(0xFF1B1F28),
        onSurfaceVariant = Color(0xFFA5ABB8),
        surfaceTint = Color(0xFFF45D58),
        inverseSurface = Color(0xFFF5F0E6),
        inverseOnSurface = Color(0xFF191B22),
        error = Color(0xFFFF8FB1),
        onError = Color(0xFF3D0A1E),
        errorContainer = Color(0xFF4D1830),
        onErrorContainer = Color(0xFFFFD9E3),
        outline = Color(0xFF394052),
        outlineVariant = Color(0xFF262B38),
        surfaceContainerLowest = Color(0xFF0C0E12),
        surfaceContainerLow = Color(0xFF161920),
        surfaceContainer = Color(0xFF1B1F28),
        surfaceContainerHigh = Color(0xFF222733),
        surfaceContainerHighest = Color(0xFF2B3140),
    )

    override val lightScheme = lightColorScheme(
        primary = Color(0xFFC01A1E),
        onPrimary = Color(0xFFFFFFFF),
        primaryContainer = Color(0xFFFFDAD6),
        onPrimaryContainer = Color(0xFF410003),
        inversePrimary = Color(0xFFF45D58),
        secondary = Color(0xFF27659C),
        onSecondary = Color(0xFFFFFFFF),
        secondaryContainer = Color(0xFFD5E6F6),
        onSecondaryContainer = Color(0xFF0C2740),
        tertiary = Color(0xFF287A56),
        onTertiary = Color(0xFFFFFFFF),
        tertiaryContainer = Color(0xFFC4EED7),
        onTertiaryContainer = Color(0xFF08291A),
        background = Color(0xFFFAF7F2),
        onBackground = Color(0xFF191B22),
        surface = Color(0xFFFAF7F2),
        onSurface = Color(0xFF191B22),
        surfaceVariant = Color(0xFFEDE6DC),
        onSurfaceVariant = Color(0xFF5B606E),
        surfaceTint = Color(0xFFC01A1E),
        inverseSurface = Color(0xFF1B1F28),
        inverseOnSurface = Color(0xFFF5F0E6),
        error = Color(0xFF9E1146),
        onError = Color(0xFFFFFFFF),
        errorContainer = Color(0xFFFFD9E2),
        onErrorContainer = Color(0xFF3F0018),
        outline = Color(0xFF8B847A),
        outlineVariant = Color(0xFFD8CFC2),
        surfaceContainerLowest = Color(0xFFFFFFFF),
        surfaceContainerLow = Color(0xFFF4EFE7),
        surfaceContainer = Color(0xFFEDE6DC),
        surfaceContainerHigh = Color(0xFFE4DCD0),
        surfaceContainerHighest = Color(0xFFDBD1C3),
    )
}
