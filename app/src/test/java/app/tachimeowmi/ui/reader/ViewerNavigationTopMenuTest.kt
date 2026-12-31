package app.tachimeowmi.ui.reader

import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import eu.kanade.tachiyomi.ui.reader.viewer.CONSTANT_TOP_MENU_RECT
import eu.kanade.tachiyomi.ui.reader.viewer.NavigationKind
import eu.kanade.tachiyomi.ui.reader.viewer.NormalizedRect
import eu.kanade.tachiyomi.ui.reader.viewer.TOP_MENU_REGION_BOTTOM
import eu.kanade.tachiyomi.ui.reader.viewer.resolveNavigationAction
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode

@Execution(ExecutionMode.CONCURRENT)
class ViewerNavigationTopMenuTest {

    // Mirrors the exact normalized region definitions of the 5 ViewerNavigation subclasses.
    private val navigators: Map<String, List<Pair<NormalizedRect, NavigationKind>>> = mapOf(
        "LNavigation" to listOf(
            NormalizedRect(0f, 0.33f, 0.33f, 0.66f) to NavigationKind.PREV,
            NormalizedRect(0f, 0f, 1f, 0.33f) to NavigationKind.PREV,
            NormalizedRect(0.66f, 0.33f, 1f, 0.66f) to NavigationKind.NEXT,
            NormalizedRect(0f, 0.66f, 1f, 1f) to NavigationKind.NEXT,
        ),
        "EdgeNavigation" to listOf(
            NormalizedRect(0f, 0f, 0.33f, 1f) to NavigationKind.NEXT,
            NormalizedRect(0.33f, 0.66f, 0.66f, 1f) to NavigationKind.PREV,
            NormalizedRect(0.66f, 0f, 1f, 1f) to NavigationKind.NEXT,
        ),
        "RightAndLeftNavigation" to listOf(
            NormalizedRect(0f, 0f, 0.33f, 1f) to NavigationKind.LEFT,
            NormalizedRect(0.66f, 0f, 1f, 1f) to NavigationKind.RIGHT,
        ),
        "KindlishNavigation" to listOf(
            NormalizedRect(0.33f, 0.33f, 1f, 1f) to NavigationKind.NEXT,
            NormalizedRect(0f, 0.33f, 0.33f, 1f) to NavigationKind.PREV,
        ),
        "DisabledNavigation" to emptyList(),
    )

    @Test
    fun `top 16 percent strip always opens menu across all navigators and invert modes`() {
        TOP_MENU_REGION_BOTTOM shouldBe 0.16f
        CONSTANT_TOP_MENU_RECT shouldBe NormalizedRect(0f, 0f, 1f, 0.16f)

        val xs = listOf(0.1f, 0.5f, 0.9f)
        val ys = listOf(0.02f, 0.08f, 0.15f)

        for ((_, regions) in navigators) {
            for (invertMode in ReaderPreferences.TappingInvertMode.entries) {
                for (x in xs) {
                    for (y in ys) {
                        resolveNavigationAction(
                            x = x,
                            y = y,
                            regions = regions,
                            invertMode = invertMode,
                        ) shouldBe NavigationKind.MENU
                    }
                }
            }
        }
    }

    @Test
    fun `lower page turn zones keep working below top menu strip`() {
        val none = ReaderPreferences.TappingInvertMode.NONE

        val lRegions = navigators.getValue("LNavigation")
        resolveNavigationAction(0.5f, 0.16f, lRegions, none) shouldBe NavigationKind.PREV
        resolveNavigationAction(0.15f, 0.5f, lRegions, none) shouldBe NavigationKind.PREV
        resolveNavigationAction(0.5f, 0.5f, lRegions, none) shouldBe NavigationKind.MENU
        resolveNavigationAction(0.85f, 0.5f, lRegions, none) shouldBe NavigationKind.NEXT
        resolveNavigationAction(0.5f, 0.8f, lRegions, none) shouldBe NavigationKind.NEXT

        val edgeRegions = navigators.getValue("EdgeNavigation")
        resolveNavigationAction(0.15f, 0.5f, edgeRegions, none) shouldBe NavigationKind.NEXT
        resolveNavigationAction(0.5f, 0.8f, edgeRegions, none) shouldBe NavigationKind.PREV
        resolveNavigationAction(0.85f, 0.5f, edgeRegions, none) shouldBe NavigationKind.NEXT

        val rlRegions = navigators.getValue("RightAndLeftNavigation")
        resolveNavigationAction(0.15f, 0.5f, rlRegions, none) shouldBe NavigationKind.LEFT
        resolveNavigationAction(0.5f, 0.5f, rlRegions, none) shouldBe NavigationKind.MENU
        resolveNavigationAction(0.85f, 0.5f, rlRegions, none) shouldBe NavigationKind.RIGHT

        val kindlishRegions = navigators.getValue("KindlishNavigation")
        resolveNavigationAction(0.15f, 0.5f, kindlishRegions, none) shouldBe NavigationKind.PREV
        resolveNavigationAction(0.5f, 0.5f, kindlishRegions, none) shouldBe NavigationKind.NEXT

        val disabledRegions = navigators.getValue("DisabledNavigation")
        resolveNavigationAction(0.5f, 0.5f, disabledRegions, none) shouldBe NavigationKind.MENU
        resolveNavigationAction(0.85f, 0.85f, disabledRegions, none) shouldBe NavigationKind.MENU
    }
}
