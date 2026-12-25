package eu.kanade.presentation.theme.colorscheme

import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color

/**
 * TachiMeowmi Editorial Design System color scheme.
 *
 * Charcoal Dark (default dark), OLED True-Black (isAmoled = true),
 * and Warm Paper Light (default light).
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
        primary = Color(0xFFE0A458),
        onPrimary = Color(0xFF231807),
        primaryContainer = Color(0xFF3B2B14),
        onPrimaryContainer = Color(0xFFFCE0B6),
        inversePrimary = Color(0xFFB87424),
        secondary = Color(0xFF8E9CB8),
        onSecondary = Color(0xFF151B27),
        secondaryContainer = Color(0xFF252D3D),
        onSecondaryContainer = Color(0xFFD6DFF2),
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
        surfaceTint = Color(0xFFE0A458),
        inverseSurface = Color(0xFFF5F0E6),
        inverseOnSurface = Color(0xFF191B22),
        error = Color(0xFFEF6B6B),
        onError = Color(0xFF2F0B0B),
        errorContainer = Color(0xFF4A191B),
        onErrorContainer = Color(0xFFFFDAD6),
        outline = Color(0xFF394052),
        outlineVariant = Color(0xFF262B38),
        surfaceContainerLowest = Color(0xFF0C0E12),
        surfaceContainerLow = Color(0xFF161920),
        surfaceContainer = Color(0xFF1B1F28),
        surfaceContainerHigh = Color(0xFF222733),
        surfaceContainerHighest = Color(0xFF2B3140),
    )

    override val lightScheme = lightColorScheme(
        primary = Color(0xFFB87424),
        onPrimary = Color(0xFFFFFFFF),
        primaryContainer = Color(0xFFF8DFBA),
        onPrimaryContainer = Color(0xFF382003),
        inversePrimary = Color(0xFFE0A458),
        secondary = Color(0xFF4D5B78),
        onSecondary = Color(0xFFFFFFFF),
        secondaryContainer = Color(0xFFDCE3F2),
        onSecondaryContainer = Color(0xFF182236),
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
        surfaceTint = Color(0xFFB87424),
        inverseSurface = Color(0xFF1B1F28),
        inverseOnSurface = Color(0xFFF5F0E6),
        error = Color(0xFFC43E3E),
        onError = Color(0xFFFFFFFF),
        errorContainer = Color(0xFFFFDAD6),
        onErrorContainer = Color(0xFF410002),
        outline = Color(0xFF8B847A),
        outlineVariant = Color(0xFFD8CFC2),
        surfaceContainerLowest = Color(0xFFFFFFFF),
        surfaceContainerLow = Color(0xFFF4EFE7),
        surfaceContainer = Color(0xFFEDE6DC),
        surfaceContainerHigh = Color(0xFFE4DCD0),
        surfaceContainerHighest = Color(0xFFDBD1C3),
    )
}
