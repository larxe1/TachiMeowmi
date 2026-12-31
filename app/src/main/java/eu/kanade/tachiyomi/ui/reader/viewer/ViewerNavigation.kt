package eu.kanade.tachiyomi.ui.reader.viewer

import android.graphics.Color
import android.graphics.PointF
import android.graphics.RectF
import dev.icerock.moko.resources.StringResource
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import eu.kanade.tachiyomi.util.lang.invert
import tachiyomi.i18n.MR

abstract class ViewerNavigation {

    sealed class NavigationRegion(val nameRes: StringResource, val color: Int) {
        data object MENU : NavigationRegion(MR.strings.action_menu, Color.argb(0xCC, 0x95, 0x81, 0x8D))
        data object PREV : NavigationRegion(MR.strings.nav_zone_prev, Color.argb(0xCC, 0xFF, 0x77, 0x33))
        data object NEXT : NavigationRegion(MR.strings.nav_zone_next, Color.argb(0xCC, 0x84, 0xE2, 0x96))
        data object LEFT : NavigationRegion(MR.strings.nav_zone_left, Color.argb(0xCC, 0x7D, 0x11, 0x28))
        data object RIGHT : NavigationRegion(MR.strings.nav_zone_right, Color.argb(0xCC, 0xA6, 0xCF, 0xD5))
    }

    data class Region(
        val rectF: RectF,
        val type: NavigationRegion,
    ) {
        fun invert(invertMode: ReaderPreferences.TappingInvertMode): Region {
            if (invertMode == ReaderPreferences.TappingInvertMode.NONE) return this
            return this.copy(
                rectF = this.rectF.invert(invertMode),
            )
        }
    }

    private var constantMenuRegion: RectF = RectF(0f, 0f, 1f, TOP_MENU_REGION_BOTTOM)

    var invertMode: ReaderPreferences.TappingInvertMode = ReaderPreferences.TappingInvertMode.NONE

    protected abstract var regionList: List<Region>

    /** Returns regions with applied inversion. */
    fun getRegions(): List<Region> {
        return regionList.map { it.invert(invertMode) }
    }

    fun getAction(pos: PointF): NavigationRegion {
        val topMenu = NormalizedRect(
            constantMenuRegion.left,
            constantMenuRegion.top,
            constantMenuRegion.right,
            constantMenuRegion.bottom,
        )
        val regions = regionList.map {
            NormalizedRect(it.rectF.left, it.rectF.top, it.rectF.right, it.rectF.bottom) to it.type.toKind()
        }
        return resolveNavigationAction(
            x = pos.x,
            y = pos.y,
            topMenuRect = topMenu,
            regions = regions,
            invertMode = invertMode,
        ).toRegion()
    }
}

internal const val TOP_MENU_REGION_BOTTOM = 0.16f

internal data class NormalizedRect(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
) {
    fun contains(x: Float, y: Float): Boolean {
        return left < right && top < bottom && x >= left && x < right && y >= top && y < bottom
    }

    fun invert(invertMode: ReaderPreferences.TappingInvertMode): NormalizedRect {
        val horizontal = invertMode.shouldInvertHorizontal
        val vertical = invertMode.shouldInvertVertical
        return when {
            horizontal && vertical -> NormalizedRect(1f - right, 1f - bottom, 1f - left, 1f - top)
            vertical -> NormalizedRect(left, 1f - bottom, right, 1f - top)
            horizontal -> NormalizedRect(1f - right, top, 1f - left, bottom)
            else -> this
        }
    }
}

internal val CONSTANT_TOP_MENU_RECT = NormalizedRect(0f, 0f, 1f, TOP_MENU_REGION_BOTTOM)

internal enum class NavigationKind {
    MENU,
    PREV,
    NEXT,
    LEFT,
    RIGHT,
}

internal fun resolveNavigationAction(
    x: Float,
    y: Float,
    regions: List<Pair<NormalizedRect, NavigationKind>>,
    invertMode: ReaderPreferences.TappingInvertMode,
    topMenuRect: NormalizedRect = CONSTANT_TOP_MENU_RECT,
): NavigationKind {
    if (topMenuRect.contains(x, y)) return NavigationKind.MENU
    val match = regions.find { (rect, _) -> rect.invert(invertMode).contains(x, y) }
    return match?.second ?: NavigationKind.MENU
}

private fun ViewerNavigation.NavigationRegion.toKind(): NavigationKind = when (this) {
    ViewerNavigation.NavigationRegion.MENU -> NavigationKind.MENU
    ViewerNavigation.NavigationRegion.PREV -> NavigationKind.PREV
    ViewerNavigation.NavigationRegion.NEXT -> NavigationKind.NEXT
    ViewerNavigation.NavigationRegion.LEFT -> NavigationKind.LEFT
    ViewerNavigation.NavigationRegion.RIGHT -> NavigationKind.RIGHT
}

private fun NavigationKind.toRegion(): ViewerNavigation.NavigationRegion = when (this) {
    NavigationKind.MENU -> ViewerNavigation.NavigationRegion.MENU
    NavigationKind.PREV -> ViewerNavigation.NavigationRegion.PREV
    NavigationKind.NEXT -> ViewerNavigation.NavigationRegion.NEXT
    NavigationKind.LEFT -> ViewerNavigation.NavigationRegion.LEFT
    NavigationKind.RIGHT -> ViewerNavigation.NavigationRegion.RIGHT
}
