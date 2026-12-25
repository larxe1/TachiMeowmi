package eu.kanade.presentation.theme

import androidx.compose.ui.graphics.Color
import eu.kanade.domain.ui.model.AppTheme
import io.kotest.assertions.throwables.shouldNotThrowAny
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode

@Execution(ExecutionMode.CONCURRENT)
class MeowmiThemeTest {

    @Test
    fun `all historical AppTheme entries remain intact for backup compatibility`() {
        val expectedEntries = listOf(
            "DEFAULT",
            "MONET",
            "CATPPUCCIN",
            "GREEN_APPLE",
            "LAVENDER",
            "MIDNIGHT_DUSK",
            "NORD",
            "STRAWBERRY_DAIQUIRI",
            "TAKO",
            "TEALTURQUOISE",
            "TIDAL_WAVE",
            "YINYANG",
            "YOTSUBA",
            "TOKYONIGHT",
            "MONOCHROME",
            "DARK_BLUE",
            "HOT_PINK",
            "BLUE",
        )

        AppTheme.entries.map { it.name } shouldBe expectedEntries
    }

    @Test
    fun `every non-Monet AppTheme resolves safely in light dark and AMOLED modes`() {
        val nonMonetThemes = AppTheme.entries.filter { it != AppTheme.MONET }
        val modes = listOf(
            false to false,
            true to false,
            true to true,
        )

        nonMonetThemes.forEach { theme ->
            modes.forEach { (isDark, isAmoled) ->
                shouldNotThrowAny {
                    resolveColorScheme(
                        appTheme = theme,
                        isDark = isDark,
                        isAmoled = isAmoled,
                    )
                }
            }
        }
    }

    @Test
    fun `deprecated AppTheme entries fall back to DEFAULT editorial scheme`() {
        val deprecatedThemes = listOf(AppTheme.DARK_BLUE, AppTheme.HOT_PINK, AppTheme.BLUE)
        val modes = listOf(
            false to false,
            true to false,
            true to true,
        )

        deprecatedThemes.forEach { theme ->
            modes.forEach { (isDark, isAmoled) ->
                val actual = resolveColorScheme(theme, isDark = isDark, isAmoled = isAmoled)
                val expected = resolveColorScheme(AppTheme.DEFAULT, isDark = isDark, isAmoled = isAmoled)
                actual.background shouldBe expected.background
                actual.surface shouldBe expected.surface
                actual.primary shouldBe expected.primary
                actual.onSurface shouldBe expected.onSurface
            }
        }
    }

    @Test
    fun `DEFAULT Charcoal Dark matches editorial design system tokens`() {
        val scheme = resolveColorScheme(AppTheme.DEFAULT, isDark = true, isAmoled = false)

        scheme.background shouldBe Color(0xFF111318)
        scheme.surface shouldBe Color(0xFF111318)
        scheme.surfaceContainerLowest shouldBe Color(0xFF0C0E12)
        scheme.surfaceContainerLow shouldBe Color(0xFF161920)
        scheme.surfaceContainer shouldBe Color(0xFF1B1F28)
        scheme.surfaceContainerHigh shouldBe Color(0xFF222733)
        scheme.surfaceContainerHighest shouldBe Color(0xFF2B3140)
        scheme.onBackground shouldBe Color(0xFFF5F0E6)
        scheme.onSurface shouldBe Color(0xFFF5F0E6)
        scheme.onSurfaceVariant shouldBe Color(0xFFA5ABB8)
        scheme.primary shouldBe Color(0xFFE0A458)
        scheme.onPrimary shouldBe Color(0xFF231807)
        scheme.primaryContainer shouldBe Color(0xFF3B2B14)
        scheme.onPrimaryContainer shouldBe Color(0xFFFCE0B6)
        scheme.secondary shouldBe Color(0xFF8E9CB8)
        scheme.tertiary shouldBe Color(0xFF6DC49A)
        scheme.error shouldBe Color(0xFFEF6B6B)
        scheme.outline shouldBe Color(0xFF394052)
        scheme.outlineVariant shouldBe Color(0xFF262B38)
    }

    @Test
    fun `DEFAULT OLED True-Black matches editorial design system tokens`() {
        val scheme = resolveColorScheme(AppTheme.DEFAULT, isDark = true, isAmoled = true)

        scheme.background shouldBe Color(0xFF000000)
        scheme.surface shouldBe Color(0xFF000000)
        scheme.onBackground shouldBe Color(0xFFF5F0E6)
        scheme.onSurface shouldBe Color(0xFFF5F0E6)
        scheme.surfaceContainerLowest shouldBe Color(0xFF08090C)
        scheme.surfaceContainerLow shouldBe Color(0xFF0E1015)
        scheme.surfaceContainer shouldBe Color(0xFF13161D)
        scheme.surfaceContainerHigh shouldBe Color(0xFF1A1E27)
        scheme.surfaceContainerHighest shouldBe Color(0xFF232834)
        scheme.primary shouldBe Color(0xFFE0A458)
        scheme.secondary shouldBe Color(0xFF8E9CB8)
        scheme.tertiary shouldBe Color(0xFF6DC49A)
        scheme.error shouldBe Color(0xFFEF6B6B)
    }

    @Test
    fun `DEFAULT Warm Paper Light matches editorial design system tokens`() {
        val scheme = resolveColorScheme(AppTheme.DEFAULT, isDark = false, isAmoled = false)

        scheme.background shouldBe Color(0xFFFAF7F2)
        scheme.surface shouldBe Color(0xFFFAF7F2)
        scheme.surfaceContainerLowest shouldBe Color(0xFFFFFFFF)
        scheme.surfaceContainerLow shouldBe Color(0xFFF4EFE7)
        scheme.surfaceContainer shouldBe Color(0xFFEDE6DC)
        scheme.surfaceContainerHigh shouldBe Color(0xFFE4DCD0)
        scheme.surfaceContainerHighest shouldBe Color(0xFFDBD1C3)
        scheme.onBackground shouldBe Color(0xFF191B22)
        scheme.onSurface shouldBe Color(0xFF191B22)
        scheme.onSurfaceVariant shouldBe Color(0xFF5B606E)
        scheme.primary shouldBe Color(0xFFB87424)
        scheme.onPrimary shouldBe Color(0xFFFFFFFF)
        scheme.primaryContainer shouldBe Color(0xFFF8DFBA)
        scheme.onPrimaryContainer shouldBe Color(0xFF382003)
        scheme.secondary shouldBe Color(0xFF4D5B78)
        scheme.tertiary shouldBe Color(0xFF287A56)
        scheme.error shouldBe Color(0xFFC43E3E)
        scheme.outline shouldBe Color(0xFF8B847A)
        scheme.outlineVariant shouldBe Color(0xFFD8CFC2)
    }
}
