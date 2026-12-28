package eu.kanade.presentation.more.settings.widget

import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import eu.kanade.domain.ui.model.ThemeMode
import eu.kanade.presentation.components.MeowmiThemeModeSelector

@Composable
internal fun AppThemeModePreferenceWidget(
    value: ThemeMode,
    onItemClick: (ThemeMode) -> Unit,
) {
    BasePreferenceWidget(
        subcomponent = {
            MeowmiThemeModeSelector(
                value = value,
                onSelect = onItemClick,
                modifier = Modifier.padding(horizontal = PrefsHorizontalPadding),
            )
        },
    )
}
