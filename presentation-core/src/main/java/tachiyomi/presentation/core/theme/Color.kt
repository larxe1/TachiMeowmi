package tachiyomi.presentation.core.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val ColorScheme.active: Color
    @Composable
    get() {
        return if (isSystemInDarkTheme()) Color(255, 235, 59) else Color(255, 193, 7)
    }

object MeowmiHealthColors {
    val HealthyDark = Color(0xFF6DC49A)
    val HealthyLight = Color(0xFF287A56)

    val WarningDark = Color(0xFFE0A458)
    val WarningLight = Color(0xFFB87424)

    val ThrottledDark = Color(0xFFE88D4F)
    val ThrottledLight = Color(0xFFC25E1A)

    val DeadDark = Color(0xFFEF6B6B)
    val DeadLight = Color(0xFFC43E3E)

    @Composable
    fun healthy(isDark: Boolean = isSystemInDarkTheme()): Color =
        if (isDark) HealthyDark else HealthyLight

    @Composable
    fun warning(isDark: Boolean = isSystemInDarkTheme()): Color =
        if (isDark) WarningDark else WarningLight

    @Composable
    fun throttled(isDark: Boolean = isSystemInDarkTheme()): Color =
        if (isDark) ThrottledDark else ThrottledLight

    @Composable
    fun dead(isDark: Boolean = isSystemInDarkTheme()): Color =
        if (isDark) DeadDark else DeadLight
}
