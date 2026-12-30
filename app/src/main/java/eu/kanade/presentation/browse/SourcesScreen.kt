package eu.kanade.presentation.browse

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.tachimeowmi.data.SourceHealthRecord
import app.tachimeowmi.data.SourceHealthStatus
import app.tachimeowmi.ui.accounts.MeowmiMangaDexFollowsScreen
import app.tachimeowmi.ui.migration.MeowmiBatchMigrateScreen
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import eu.kanade.presentation.browse.components.BaseSourceItem
import eu.kanade.presentation.browse.components.SourceIcon
import eu.kanade.presentation.components.MeowmiGroupLabel
import eu.kanade.presentation.components.MeowmiGroupSegment
import eu.kanade.presentation.components.MeowmiSectionGroup
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.ui.browse.source.SourcesViewModel
import eu.kanade.tachiyomi.ui.browse.source.browse.BrowseSourceViewModel.Listing
import eu.kanade.tachiyomi.util.system.LocaleHelper
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.rounded.Favorite
import mihon.icons.materialsymbols.rounded.Keep
import mihon.icons.materialsymbols.roundedfilled.Keep
import tachiyomi.domain.source.model.Pin
import tachiyomi.domain.source.model.Source
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.ScrollbarLazyColumn
import tachiyomi.presentation.core.components.material.SECONDARY_ALPHA
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.components.material.topSmallPaddingValues
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.screens.EmptyScreen
import tachiyomi.presentation.core.screens.LoadingScreen
import tachiyomi.presentation.core.theme.MeowmiHealthColors
import tachiyomi.presentation.core.util.plus
import tachiyomi.presentation.core.util.secondaryItemAlpha
import tachiyomi.source.local.isLocal
import androidx.compose.ui.res.stringResource as androidStringResource

@Composable
fun SourcesScreen(
    state: SourcesViewModel.State,
    contentPadding: PaddingValues,
    onClickItem: (Source, Listing) -> Unit,
    onClickPin: (Source) -> Unit,
    onLongClickItem: (Source) -> Unit,
) {
    val navigator = LocalNavigator.currentOrThrow
    val deadEnabledSourceIds = remember(state.items, state.sourceHealthMap) {
        state.items
            .filterIsInstance<SourceUiModel.Item>()
            .map { it.source.id }
            .filter { state.sourceHealthMap[it]?.status == SourceHealthStatus.DEAD }
            .distinct()
    }
    // The language header each row sits under, so rows can drop a language line that only repeats it
    val groupLanguages = remember(state.items) {
        var current: String? = null
        state.items.map { model ->
            if (model is SourceUiModel.Header) current = model.language
            current
        }
    }

    val openFollows = { navigator.push(MeowmiMangaDexFollowsScreen) }
    when {
        state.isLoading -> LoadingScreen(Modifier.padding(contentPadding))
        state.isEmpty -> Column(modifier = Modifier.padding(contentPadding)) {
            ConnectedAccounts(openFollows)
            EmptyScreen(stringRes = MR.strings.source_empty_screen)
        }
        else -> {
            ScrollbarLazyColumn(
                contentPadding = contentPadding + topSmallPaddingValues + PaddingValues(bottom = 12.dp),
            ) {
                item(key = "meowmi-connected-accounts") {
                    ConnectedAccounts(openFollows)
                }

                if (deadEnabledSourceIds.isNotEmpty()) {
                    item(key = "meowmi-dead-sources-banner", contentType = "banner") {
                        DeadSourcesBanner(
                            count = deadEnabledSourceIds.size,
                            onClickMigrate = {
                                navigator.push(MeowmiBatchMigrateScreen(deadEnabledSourceIds.first()))
                            },
                            modifier = Modifier
                                .animateItem()
                                .padding(
                                    horizontal = MaterialTheme.padding.medium,
                                    vertical = MaterialTheme.padding.extraSmall,
                                ),
                        )
                    }
                }

                itemsIndexed(
                    items = state.items,
                    contentType = { _, model ->
                        when (model) {
                            is SourceUiModel.Header -> "header"
                            is SourceUiModel.Item -> "item"
                        }
                    },
                    key = { _, model ->
                        when (model) {
                            is SourceUiModel.Header -> model.hashCode()
                            is SourceUiModel.Item -> "source-${model.source.key()}"
                        }
                    },
                ) { index, model ->
                    when (model) {
                        is SourceUiModel.Header -> {
                            SourceHeader(
                                modifier = Modifier.animateItem(),
                                language = model.language,
                            )
                        }
                        is SourceUiModel.Item -> SourceItem(
                            modifier = Modifier.animateItem(),
                            source = model.source,
                            health = state.sourceHealthMap[model.source.id],
                            isFirst = state.items.getOrNull(index - 1) !is SourceUiModel.Item,
                            isLast = state.items.getOrNull(index + 1) !is SourceUiModel.Item,
                            showLanguage = groupLanguages.getOrNull(index) != model.source.lang,
                            onClickItem = onClickItem,
                            onLongClickItem = onLongClickItem,
                            onClickPin = onClickPin,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ConnectedAccounts(onImport: () -> Unit) {
    MeowmiSectionGroup(
        title = stringResource(MR.strings.meowmi_connected_accounts),
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
                .clickable(role = Role.Button, onClick = onImport)
                .padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = MaterialSymbols.Rounded.Favorite,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
            )
            Text(
                text = stringResource(MR.strings.meowmi_import_mangadex_follows),
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun DeadSourcesBanner(
    count: Int,
    onClickMigrate: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val deadColor = MeowmiHealthColors.dead()
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, deadColor.copy(alpha = 0.4f)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .background(color = deadColor, shape = CircleShape),
            )
            Text(
                text = pluralStringResource(R.plurals.meowmi_browse_dead_sources_banner_plurals, count, count),
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            TextButton(onClick = onClickMigrate) {
                Text(
                    text = androidStringResource(R.string.meowmi_browse_migrate),
                    color = deadColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun SourceHeader(
    language: String,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    MeowmiGroupLabel(
        text = LocaleHelper.getSourceDisplayName(language, context),
        modifier = modifier,
    )
}

@Composable
private fun SourceItem(
    source: Source,
    health: SourceHealthRecord?,
    isFirst: Boolean,
    isLast: Boolean,
    showLanguage: Boolean,
    onClickItem: (Source, Listing) -> Unit,
    onLongClickItem: (Source) -> Unit,
    onClickPin: (Source) -> Unit,
    modifier: Modifier = Modifier,
) {
    MeowmiGroupSegment(
        isFirst = isFirst,
        isLast = isLast,
        modifier = modifier.padding(horizontal = 16.dp),
        dividerStartIndent = 72.dp,
    ) {
        BaseSourceItem(
            source = source,
            showLanguageInContent = showLanguage,
            onClickItem = { onClickItem(source, Listing.Popular) },
            onLongClickItem = { onLongClickItem(source) },
            icon = { SourceIcon(source = it, modifier = Modifier.size(40.dp)) },
            content = { itemSource, sourceLangString ->
                Column(
                    modifier = Modifier
                        .padding(horizontal = MaterialTheme.padding.medium)
                        .weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = itemSource.name,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    if (sourceLangString != null || health != null) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            if (sourceLangString != null) {
                                Text(
                                    modifier = Modifier
                                        .weight(1f, fill = false)
                                        .secondaryItemAlpha(),
                                    text = sourceLangString,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                            if (health != null) {
                                SourceHealthDotPill(status = health.status)
                            }
                        }
                    }
                }
            },
            action = {
                if (source.supportsLatest) {
                    TextButton(onClick = { onClickItem(source, Listing.Latest) }) {
                        Text(
                            text = stringResource(MR.strings.latest),
                            style = LocalTextStyle.current.copy(
                                color = MaterialTheme.colorScheme.primary,
                            ),
                        )
                    }
                }
                SourcePinButton(
                    isPinned = Pin.Pinned in source.pin,
                    onClick = { onClickPin(source) },
                )
            },
        )
    }
}

@Composable
private fun SourceHealthDotPill(
    status: SourceHealthStatus,
    modifier: Modifier = Modifier,
) {
    val (color, labelRes) = when (status) {
        SourceHealthStatus.HEALTHY -> MeowmiHealthColors.healthy() to R.string.meowmi_browse_health_healthy
        SourceHealthStatus.CLOUDFLARE -> MeowmiHealthColors.warning() to R.string.meowmi_browse_health_cloudflare
        SourceHealthStatus.THROTTLED -> MeowmiHealthColors.throttled() to R.string.meowmi_browse_health_slow
        SourceHealthStatus.DEAD -> MeowmiHealthColors.dead() to R.string.meowmi_browse_health_dead
    }
    Row(
        modifier = modifier
            .background(color = color.copy(alpha = HEALTH_PILL_ALPHA), shape = MaterialTheme.shapes.small)
            .padding(horizontal = 6.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .background(color = color, shape = CircleShape),
        )
        Text(
            text = androidStringResource(labelRes),
            color = color,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.labelSmall,
        )
    }
}

@Composable
private fun SourcePinButton(
    isPinned: Boolean,
    onClick: () -> Unit,
) {
    val icon = if (isPinned) MaterialSymbols.RoundedFilled.Keep else MaterialSymbols.Rounded.Keep
    val tint = if (isPinned) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.onBackground.copy(
            alpha = SECONDARY_ALPHA,
        )
    }
    val description = if (isPinned) MR.strings.action_unpin else MR.strings.action_pin
    IconButton(onClick = onClick) {
        Icon(
            imageVector = icon,
            tint = tint,
            contentDescription = stringResource(description),
        )
    }
}

@Composable
fun SourceOptionsDialog(
    source: Source,
    onClickPin: () -> Unit,
    onClickDisable: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        title = {
            Text(text = source.visualName)
        },
        text = {
            Column {
                val textId = if (Pin.Pinned in source.pin) MR.strings.action_unpin else MR.strings.action_pin
                Text(
                    text = stringResource(textId),
                    modifier = Modifier
                        .clickable(onClick = onClickPin)
                        .fillMaxWidth()
                        .padding(vertical = 16.dp),
                )
                if (!source.isLocal()) {
                    Text(
                        text = stringResource(MR.strings.action_disable),
                        modifier = Modifier
                            .clickable(onClick = onClickDisable)
                            .fillMaxWidth()
                            .padding(vertical = 16.dp),
                    )
                }
            }
        },
        onDismissRequest = onDismiss,
        confirmButton = {},
    )
}

sealed interface SourceUiModel {
    data class Item(val source: Source) : SourceUiModel
    data class Header(val language: String) : SourceUiModel
}

private const val HEALTH_PILL_ALPHA = 0.12f
