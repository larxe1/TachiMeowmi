package eu.kanade.presentation.more.settings.screen.browse.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.tachimeowmi.extension.MeowmiKnownStores
import app.tachimeowmi.extension.StoreOverlapInfo
import mihon.domain.extension.model.ExtensionStore
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.automirroredrounded.Label
import mihon.icons.materialsymbols.rounded.ArrowDownward
import mihon.icons.materialsymbols.rounded.ArrowUpward
import mihon.icons.materialsymbols.rounded.ContentCopy
import mihon.icons.materialsymbols.rounded.Delete
import mihon.icons.materialsymbols.rounded.Public
import mihon.icons.simpleicons.Discord
import mihon.icons.simpleicons.SimpleIcons
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.i18n.stringResource

@Composable
fun ExtensionStoresContent(
    repos: List<ExtensionStore>,
    overlapsBySigningKey: Map<String, List<StoreOverlapInfo>>,
    lazyListState: LazyListState,
    paddingValues: PaddingValues,
    onMoveUp: (ExtensionStore) -> Unit,
    onMoveDown: (ExtensionStore) -> Unit,
    onCopy: (ExtensionStore) -> Unit,
    onOpenWebsite: (ExtensionStore) -> Unit,
    onOpenDiscord: (ExtensionStore) -> Unit,
    onClickDelete: (ExtensionStore) -> Unit,
    modifier: Modifier = Modifier,
) {
    val showPriorityControls = repos.size > 1
    LazyColumn(
        state = lazyListState,
        contentPadding = paddingValues,
        verticalArrangement = Arrangement.spacedBy(MaterialTheme.padding.small),
        modifier = modifier,
    ) {
        if (showPriorityControls) {
            item(key = "priority-hint") {
                Text(
                    text = stringResource(MR.strings.extensionStoresScreen_priority_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = MaterialTheme.padding.extraSmall),
                )
            }
        }

        repos.forEachIndexed { index, store ->
            item(key = store.indexUrl) {
                val overlaps = overlapsBySigningKey[
                    MeowmiKnownStores.normalizeSigningKey(store.signingKey),
                ].orEmpty()
                ExtensionStoresListItem(
                    modifier = Modifier.animateItem(),
                    store = store,
                    rank = index + 1,
                    showPriorityControls = showPriorityControls,
                    canMoveUp = index > 0,
                    canMoveDown = index < repos.lastIndex,
                    overlaps = overlaps,
                    onMoveUp = { onMoveUp(store) },
                    onMoveDown = { onMoveDown(store) },
                    onOpenWebsite = { onOpenWebsite(store) },
                    onOpenDiscord = { onOpenDiscord(store) },
                    onCopy = { onCopy(store) },
                    onDelete = { onClickDelete(store) },
                )
            }
        }
    }
}

@Composable
private fun ExtensionStoresListItem(
    store: ExtensionStore,
    rank: Int,
    showPriorityControls: Boolean,
    canMoveUp: Boolean,
    canMoveDown: Boolean,
    overlaps: List<StoreOverlapInfo>,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onOpenWebsite: () -> Unit,
    onOpenDiscord: () -> Unit,
    onCopy: () -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val storeDescription = remember(store.signingKey) { MeowmiKnownStores.descriptionFor(store.signingKey) }

    ElevatedCard(
        modifier = modifier,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    start = MaterialTheme.padding.medium,
                    top = MaterialTheme.padding.medium,
                    end = MaterialTheme.padding.medium,
                ),
            verticalAlignment = Alignment.Top,
        ) {
            Icon(
                imageVector = MaterialSymbols.AutoMirroredRounded.Label,
                contentDescription = null,
                modifier = Modifier.padding(top = 2.dp),
            )
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(start = MaterialTheme.padding.medium),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = store.name,
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.weight(1f),
                    )
                    if (showPriorityControls) {
                        Surface(
                            color = MaterialTheme.colorScheme.secondaryContainer,
                            shape = MaterialTheme.shapes.small,
                        ) {
                            Text(
                                text = stringResource(MR.strings.extensionStoresScreen_priority_rank, rank),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            )
                        }
                    }
                }
                Text(
                    text = stringResource(storeDescription.shortDescription),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
                overlaps.forEach { overlap ->
                    Text(
                        text = stringResource(
                            MR.strings.extensionStoresScreen_storeOverlap_sharedWith,
                            overlap.sharedPackageCount,
                            overlap.otherStoreName,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (showPriorityControls) {
                IconButton(
                    onClick = onMoveUp,
                    enabled = canMoveUp,
                ) {
                    Icon(
                        imageVector = MaterialSymbols.Rounded.ArrowUpward,
                        contentDescription = stringResource(MR.strings.extensionStoresScreen_priority_moveUp),
                    )
                }

                IconButton(
                    onClick = onMoveDown,
                    enabled = canMoveDown,
                ) {
                    Icon(
                        imageVector = MaterialSymbols.Rounded.ArrowDownward,
                        contentDescription = stringResource(MR.strings.extensionStoresScreen_priority_moveDown),
                    )
                }

                Spacer(modifier = Modifier.weight(1f))
            }

            IconButton(onClick = onOpenWebsite) {
                Icon(
                    imageVector = MaterialSymbols.Rounded.Public,
                    contentDescription = stringResource(MR.strings.action_open_in_browser),
                )
            }

            if (store.contact.discord != null) {
                IconButton(onClick = onOpenDiscord) {
                    Icon(
                        imageVector = SimpleIcons.Discord,
                        contentDescription = null,
                    )
                }
            }

            IconButton(onClick = onCopy) {
                Icon(
                    imageVector = MaterialSymbols.Rounded.ContentCopy,
                    contentDescription = stringResource(MR.strings.action_copy_to_clipboard),
                )
            }

            IconButton(onClick = onDelete) {
                Icon(
                    imageVector = MaterialSymbols.Rounded.Delete,
                    contentDescription = stringResource(MR.strings.action_delete),
                )
            }
        }
    }
}
