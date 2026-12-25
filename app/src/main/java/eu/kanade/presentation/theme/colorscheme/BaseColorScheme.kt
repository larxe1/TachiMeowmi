package eu.kanade.presentation.theme.colorscheme

import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.Color

internal abstract class BaseColorScheme {

    abstract val darkScheme: ColorScheme
    abstract val lightScheme: ColorScheme

    // Cannot be pure black as there's content scrolling behind it
    // https://m3.material.io/components/navigation-bar/guidelines#90615a71-607e-485e-9e09-778bfc080563
    private val surfaceContainer = Color(0xFF0C0C0C)
    private val surfaceContainerHigh = Color(0xFF131313)
    private val surfaceContainerHighest = Color(0xFF1B1B1B)

    protected open val amoledOnBackground: Color = Color.White
    protected open val amoledOnSurface: Color = Color.White
    protected open val amoledSurfaceVariant: Color = surfaceContainer
    protected open val amoledSurfaceContainerLowest: Color = surfaceContainer
    protected open val amoledSurfaceContainerLow: Color = surfaceContainer
    protected open val amoledSurfaceContainer: Color = surfaceContainer
    protected open val amoledSurfaceContainerHigh: Color = surfaceContainerHigh
    protected open val amoledSurfaceContainerHighest: Color = surfaceContainerHighest

    fun getColorScheme(
        isDark: Boolean,
        isAmoled: Boolean,
        overrideDarkSurfaceContainers: Boolean,
    ): ColorScheme {
        if (!isDark) return lightScheme

        if (!isAmoled) return darkScheme

        val amoledScheme = darkScheme.copy(
            background = Color.Black,
            onBackground = amoledOnBackground,
            surface = Color.Black,
            onSurface = amoledOnSurface,
        )

        if (!overrideDarkSurfaceContainers) return amoledScheme

        return amoledScheme.copy(
            surfaceVariant = amoledSurfaceVariant, // Navigation bar background (ThemePrefWidget)
            surfaceContainerLowest = amoledSurfaceContainerLowest,
            surfaceContainerLow = amoledSurfaceContainerLow,
            surfaceContainer = amoledSurfaceContainer, // Navigation bar background
            surfaceContainerHigh = amoledSurfaceContainerHigh,
            surfaceContainerHighest = amoledSurfaceContainerHighest,
        )
    }
}
