package eu.kanade.presentation.more.settings

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.fastForEachIndexed
import eu.kanade.presentation.more.settings.screen.SearchableSettings
import eu.kanade.presentation.more.settings.widget.PreferenceGroupHeader
import kotlinx.coroutines.delay
import tachiyomi.presentation.core.components.ScrollbarLazyColumn
import tachiyomi.presentation.core.util.plus
import kotlin.time.Duration.Companion.seconds

/**
 * Preference Screen composable which contains a list of [Preference] items
 * @param items [Preference] items which should be displayed on the preference screen. An item can be a single [PreferenceItem] or a group ([Preference.PreferenceGroup])
 * @param modifier [Modifier] to be applied to the preferenceScreen layout
 */
@Composable
fun PreferenceScreen(
    items: List<Preference>,
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(0.dp),
) {
    val state = rememberLazyListState()
    val sections = items.toSections()
    val highlightKey = SearchableSettings.highlightKey
    if (highlightKey != null) {
        LaunchedEffect(Unit) {
            val i = sections.findHighlightedIndex(highlightKey)
            if (i >= 0) {
                delay(0.5.seconds)
                state.animateScrollToItem(i)
            }
            SearchableSettings.highlightKey = null
        }
    }

    ScrollbarLazyColumn(
        modifier = modifier,
        state = state,
        contentPadding = contentPadding + PaddingValues(bottom = 24.dp),
    ) {
        itemsIndexed(
            items = sections,
            key = { index, section ->
                when (section) {
                    is PreferenceSection.Group -> "group-$index-${section.title}"
                    is PreferenceSection.Standalone -> "standalone-$index"
                }
            },
        ) { index, section ->
            when (section) {
                is PreferenceSection.Group -> {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        PreferenceGroupHeader(
                            title = section.title,
                            highlighted = section.title == highlightKey,
                        )
                        PreferenceSectionCard(
                            items = section.items,
                            highlightKey = highlightKey,
                        )
                    }
                }

                is PreferenceSection.Standalone -> {
                    PreferenceSectionCard(
                        modifier = Modifier.padding(top = 12.dp),
                        items = section.items,
                        highlightKey = highlightKey,
                    )
                }
            }
        }
    }
}

@Composable
private fun PreferenceSectionCard(
    items: List<Preference.PreferenceItem<*, *>>,
    highlightKey: String?,
    modifier: Modifier = Modifier,
) {
    val firstVisibleIndex = items.indexOfFirst { it.visible }
    if (firstVisibleIndex == -1) return

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(
            width = 1.dp,
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
        ),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
        ) {
            items.fastForEachIndexed { index, item ->
                AnimatedVisibility(
                    visible = item.visible && index > firstVisibleIndex,
                    enter = expandVertically() + fadeIn(),
                    exit = shrinkVertically() + fadeOut(),
                ) {
                    HorizontalDivider(
                        modifier = Modifier.padding(horizontal = 16.dp),
                        thickness = 1.dp,
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f),
                    )
                }
                PreferenceItem(
                    item = item,
                    highlightKey = highlightKey,
                )
            }
        }
    }
}

private sealed interface PreferenceSection {
    data class Group(
        val title: String,
        val items: List<Preference.PreferenceItem<*, *>>,
    ) : PreferenceSection

    data class Standalone(
        val items: List<Preference.PreferenceItem<*, *>>,
    ) : PreferenceSection
}

private fun List<Preference>.toSections(): List<PreferenceSection> {
    val result = mutableListOf<PreferenceSection>()
    val pendingStandalone = mutableListOf<Preference.PreferenceItem<*, *>>()

    fun flushStandalone() {
        if (pendingStandalone.isNotEmpty()) {
            result += PreferenceSection.Standalone(pendingStandalone.toList())
            pendingStandalone.clear()
        }
    }

    for (preference in this) {
        when (preference) {
            is Preference.PreferenceGroup -> {
                flushStandalone()
                if (preference.visible) {
                    result += PreferenceSection.Group(
                        title = preference.title,
                        items = preference.preferenceItems,
                    )
                }
            }
            is Preference.PreferenceItem<*, *> -> {
                pendingStandalone += preference
            }
        }
    }
    flushStandalone()
    return result
}

private fun List<PreferenceSection>.findHighlightedIndex(highlightKey: String): Int {
    return indexOfFirst { section ->
        when (section) {
            is PreferenceSection.Group -> {
                section.title == highlightKey || section.items.any { it.visible && it.title == highlightKey }
            }
            is PreferenceSection.Standalone -> {
                section.items.any { it.visible && it.title == highlightKey }
            }
        }
    }
}
