package eu.kanade.presentation.more.settings.screen

import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.icerock.moko.resources.StringResource
import eu.kanade.domain.track.model.AutoTrackState
import eu.kanade.presentation.more.settings.Preference
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.data.track.EnhancedTracker
import eu.kanade.tachiyomi.data.track.Tracker
import eu.kanade.tachiyomi.data.track.anilist.AnilistApi
import eu.kanade.tachiyomi.data.track.bangumi.BangumiApi
import eu.kanade.tachiyomi.data.track.comick.ComickApi
import eu.kanade.tachiyomi.data.track.hikka.HikkaApi
import eu.kanade.tachiyomi.data.track.mangabaka.MangaBakaApi
import eu.kanade.tachiyomi.data.track.myanimelist.MyAnimeListApi
import eu.kanade.tachiyomi.data.track.shikimori.ShikimoriApi
import eu.kanade.tachiyomi.util.system.copyToClipboard
import eu.kanade.tachiyomi.util.system.openInBrowser
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mihon.app.di.appGraph
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.automirroredrounded.Help
import mihon.icons.materialsymbols.automirroredrounded.OpenInNew
import mihon.icons.materialsymbols.rounded.Close
import mihon.icons.materialsymbols.rounded.ContentCopy
import mihon.icons.materialsymbols.roundedfilled.Visibility
import mihon.icons.materialsymbols.roundedfilled.VisibilityOff
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.i18n.stringResource
import androidx.compose.ui.res.stringResource as androidStringResource

object SettingsTrackingScreen : SearchableSettings {

    @ReadOnlyComposable
    @Composable
    override fun getTitleRes() = MR.strings.pref_category_tracking

    @Composable
    override fun RowScope.AppBarAction() {
        var showHelpDialog by remember { mutableStateOf(false) }

        IconButton(onClick = { showHelpDialog = true }) {
            Icon(
                imageVector = MaterialSymbols.AutoMirroredRounded.Help,
                contentDescription = stringResource(MR.strings.tracking_guide),
            )
        }

        if (showHelpDialog) {
            AlertDialog(
                onDismissRequest = { showHelpDialog = false },
                shape = RoundedCornerShape(20.dp),
                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                title = {
                    Text(text = androidStringResource(R.string.meowmi_tracking_help_title))
                },
                text = {
                    Text(
                        text = androidStringResource(R.string.meowmi_tracking_help_body),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                },
                confirmButton = {
                    TextButton(onClick = { showHelpDialog = false }) {
                        Text(text = androidStringResource(R.string.meowmi_tracking_help_close))
                    }
                },
            )
        }
    }

    @Composable
    override fun getPreferences(): List<Preference> {
        val context = LocalContext.current
        val trackPreferences = remember { context.appGraph.trackPreferences }
        val trackerManager = remember { context.appGraph.trackerManager }
        val sourceManager = remember { context.appGraph.sourceManager }
        val oauthConfig = remember { context.appGraph.meowmiTrackerOAuthConfig }

        var oauthVersion by remember { mutableIntStateOf(0) }
        var dialog by remember { mutableStateOf<Any?>(null) }
        dialog?.run {
            when (this) {
                is LoginDialog -> {
                    TrackingLoginDialog(
                        tracker = tracker,
                        uNameStringRes = uNameStringRes,
                        onDismissRequest = { dialog = null },
                    )
                }
                is LogoutDialog -> {
                    TrackingLogoutDialog(
                        tracker = tracker,
                        onDismissRequest = { dialog = null },
                    )
                }
                is OAuthSetupDialogState -> {
                    val existingId = when (provider) {
                        OAuthProvider.ANILIST -> oauthConfig.resolveAniListClientId().orEmpty()
                        OAuthProvider.MYANIMELIST -> oauthConfig.resolveMyAnimeListClientId().orEmpty()
                    }
                    OAuthClientIdDialog(
                        provider = provider,
                        initialClientId = existingId,
                        launchAfterSave = launchAfterSave,
                        onSave = { clientId ->
                            when (provider) {
                                OAuthProvider.ANILIST -> {
                                    oauthConfig.setAniListClientId(clientId)
                                    oauthVersion++
                                    if (launchAfterSave) {
                                        oauthConfig.resolveAniListClientId()?.let { resolved ->
                                            context.openInBrowser(
                                                AnilistApi.authUrl(resolved),
                                                forceDefaultBrowser = true,
                                            )
                                        }
                                    } else {
                                        context.toast(
                                            context.getString(R.string.meowmi_tracking_oauth_saved, provider.label),
                                        )
                                    }
                                }
                                OAuthProvider.MYANIMELIST -> {
                                    oauthConfig.setMyAnimeListClientId(clientId)
                                    oauthVersion++
                                    if (launchAfterSave) {
                                        oauthConfig.resolveMyAnimeListClientId()?.let { resolved ->
                                            context.openInBrowser(
                                                MyAnimeListApi.authUrl(resolved),
                                                forceDefaultBrowser = true,
                                            )
                                        }
                                    } else {
                                        context.toast(
                                            context.getString(R.string.meowmi_tracking_oauth_saved, provider.label),
                                        )
                                    }
                                }
                            }
                            dialog = null
                        },
                        onClear = {
                            when (provider) {
                                OAuthProvider.ANILIST -> oauthConfig.setAniListClientId("")
                                OAuthProvider.MYANIMELIST -> oauthConfig.setMyAnimeListClientId("")
                            }
                            oauthVersion++
                            context.toast(context.getString(R.string.meowmi_tracking_oauth_cleared, provider.label))
                            dialog = null
                        },
                        onDismissRequest = { dialog = null },
                    )
                }
            }
        }

        val aniListClientId = remember(oauthVersion) { oauthConfig.resolveAniListClientId() }
        val malClientId = remember(oauthVersion) { oauthConfig.resolveMyAnimeListClientId() }

        val installedSources by produceState(initialValue = emptyList()) { value = sourceManager.getAll() }
        val enhancedTrackers = trackerManager.trackers
            .filter { it is EnhancedTracker }
            .partition { service ->
                val acceptedSources = (service as EnhancedTracker).getAcceptedSources()
                installedSources.any { it::class.qualifiedName in acceptedSources }
            }
        var enhancedTrackerInfo = stringResource(MR.strings.enhanced_tracking_info)
        if (enhancedTrackers.second.isNotEmpty()) {
            val missingSourcesInfo = stringResource(
                MR.strings.enhanced_services_not_installed,
                enhancedTrackers.second.joinToString { it.name },
            )
            enhancedTrackerInfo += "\n\n$missingSourcesInfo"
        }

        val visibleServices = listOf(
            Preference.PreferenceItem.TrackerPreference(
                tracker = trackerManager.aniList,
                login = {
                    val resolved = oauthConfig.resolveAniListClientId()
                    if (resolved != null) {
                        context.openInBrowser(AnilistApi.authUrl(resolved), forceDefaultBrowser = true)
                    } else {
                        dialog = OAuthSetupDialogState(
                            provider = OAuthProvider.ANILIST,
                            launchAfterSave = true,
                        )
                    }
                },
                logout = { dialog = LogoutDialog(trackerManager.aniList) },
            ),
            Preference.PreferenceItem.TrackerPreference(
                tracker = trackerManager.myAnimeList,
                login = {
                    val resolved = oauthConfig.resolveMyAnimeListClientId()
                    if (resolved != null) {
                        context.openInBrowser(MyAnimeListApi.authUrl(resolved), forceDefaultBrowser = true)
                    } else {
                        dialog = OAuthSetupDialogState(
                            provider = OAuthProvider.MYANIMELIST,
                            launchAfterSave = true,
                        )
                    }
                },
                logout = { dialog = LogoutDialog(trackerManager.myAnimeList) },
            ),
            Preference.PreferenceItem.TrackerPreference(
                tracker = trackerManager.mangaUpdates,
                login = { dialog = LoginDialog(trackerManager.mangaUpdates, MR.strings.username) },
                logout = { dialog = LogoutDialog(trackerManager.mangaUpdates) },
            ),
            Preference.PreferenceItem.TrackerPreference(
                tracker = trackerManager.mangaBaka,
                login = { context.openInBrowser(MangaBakaApi.authUrl(), forceDefaultBrowser = true) },
                logout = { dialog = LogoutDialog(trackerManager.mangaBaka) },
            ),
            Preference.PreferenceItem.TrackerPreference(
                tracker = trackerManager.kitsu,
                login = { dialog = LoginDialog(trackerManager.kitsu, MR.strings.email) },
                logout = { dialog = LogoutDialog(trackerManager.kitsu) },
            ),
            Preference.PreferenceItem.TrackerPreference(
                tracker = trackerManager.shikimori,
                login = { context.openInBrowser(ShikimoriApi.authUrl(), forceDefaultBrowser = true) },
                logout = { dialog = LogoutDialog(trackerManager.shikimori) },
            ),
            Preference.PreferenceItem.TrackerPreference(
                tracker = trackerManager.bangumi,
                login = { context.openInBrowser(BangumiApi.authUrl(), forceDefaultBrowser = true) },
                logout = { dialog = LogoutDialog(trackerManager.bangumi) },
            ),
            Preference.PreferenceItem.TrackerPreference(
                tracker = trackerManager.hikka,
                login = { context.openInBrowser(HikkaApi.authUrl(), forceDefaultBrowser = true) },
                logout = { dialog = LogoutDialog(trackerManager.hikka) },
            ),
            Preference.PreferenceItem.TrackerPreference(
                tracker = trackerManager.comick,
                login = { context.openInBrowser(ComickApi.authUrl(), forceDefaultBrowser = true) },
                logout = { dialog = LogoutDialog(trackerManager.comick) },
            ),
        ).filter { trackerManager.isVisible(it.tracker) }
        val visibleEnhancedTrackers = enhancedTrackers.first.filter { trackerManager.isVisible(it) }

        return listOf(
            Preference.PreferenceItem.SwitchPreference(
                preference = trackPreferences.autoUpdateTrack,
                title = stringResource(MR.strings.pref_auto_update_manga_sync),
            ),
            Preference.PreferenceItem.ListPreference(
                preference = trackPreferences.autoUpdateTrackOnMarkRead,
                entries = AutoTrackState.entries
                    .associateWith { stringResource(it.titleRes) },
                title = stringResource(MR.strings.pref_auto_update_manga_on_mark_read),
            ),
            Preference.PreferenceGroup(
                title = stringResource(MR.strings.services),
                preferenceItems = visibleServices + listOf(
                    Preference.PreferenceItem.InfoPreference(stringResource(MR.strings.tracking_info)),
                ),
            ),
            Preference.PreferenceGroup(
                title = androidStringResource(R.string.meowmi_tracking_oauth_section),
                preferenceItems = listOf(
                    Preference.PreferenceItem.TextPreference(
                        title = androidStringResource(R.string.meowmi_tracking_oauth_anilist_title),
                        subtitle = formatClientIdStatus(aniListClientId),
                        onClick = {
                            dialog = OAuthSetupDialogState(
                                provider = OAuthProvider.ANILIST,
                                launchAfterSave = false,
                            )
                        },
                    ),
                    Preference.PreferenceItem.TextPreference(
                        title = androidStringResource(R.string.meowmi_tracking_oauth_mal_title),
                        subtitle = formatClientIdStatus(malClientId),
                        onClick = {
                            dialog = OAuthSetupDialogState(
                                provider = OAuthProvider.MYANIMELIST,
                                launchAfterSave = false,
                            )
                        },
                    ),
                    Preference.PreferenceItem.InfoPreference(
                        androidStringResource(R.string.meowmi_tracking_oauth_info),
                    ),
                ),
            ),
            Preference.PreferenceGroup(
                title = stringResource(MR.strings.enhanced_services),
                visible = visibleEnhancedTrackers.isNotEmpty(),
                preferenceItems = (
                    visibleEnhancedTrackers
                        .map { service ->
                            Preference.PreferenceItem.TrackerPreference(
                                tracker = service,
                                login = { (service as EnhancedTracker).loginNoop() },
                                logout = service::logout,
                            )
                        } + listOf(Preference.PreferenceItem.InfoPreference(enhancedTrackerInfo))
                    ),
            ),
        )
    }

    @Composable
    private fun formatClientIdStatus(clientId: String?): String {
        return if (clientId.isNullOrBlank()) {
            androidStringResource(R.string.meowmi_tracking_oauth_not_configured)
        } else {
            val masked = if (clientId.length > 4) "****${clientId.takeLast(4)}" else "****"
            androidStringResource(R.string.meowmi_tracking_oauth_configured_masked, masked)
        }
    }

    @Composable
    private fun OAuthClientIdDialog(
        provider: OAuthProvider,
        initialClientId: String,
        launchAfterSave: Boolean,
        onSave: (String) -> Unit,
        onClear: () -> Unit,
        onDismissRequest: () -> Unit,
    ) {
        val context = LocalContext.current
        val clientIdState = rememberTextFieldState(initialClientId)
        val trimmedValue = clientIdState.text.toString().trim()
        val redirectLabel = androidStringResource(R.string.meowmi_tracking_oauth_redirect_label)

        AlertDialog(
            onDismissRequest = onDismissRequest,
            shape = RoundedCornerShape(20.dp),
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            title = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = androidStringResource(
                            if (launchAfterSave) {
                                R.string.meowmi_tracking_oauth_dialog_title
                            } else {
                                R.string.meowmi_tracking_oauth_dialog_edit_title
                            },
                            provider.label,
                        ),
                        style = MaterialTheme.typography.titleLarge,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    IconButton(onClick = onDismissRequest) {
                        Icon(
                            imageVector = MaterialSymbols.Rounded.Close,
                            contentDescription = stringResource(MR.strings.action_close),
                        )
                    }
                }
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        text = androidStringResource(
                            R.string.meowmi_tracking_oauth_dialog_step_1,
                            provider.label,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLowest,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 12.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = redirectLabel,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Text(
                                    text = provider.redirectUri,
                                    style = MaterialTheme.typography.bodySmall.copy(
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = FontWeight.Medium,
                                    ),
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            IconButton(
                                onClick = {
                                    context.copyToClipboard(redirectLabel, provider.redirectUri)
                                    context.toast(context.getString(R.string.meowmi_tracking_oauth_redirect_copied))
                                },
                            ) {
                                Icon(
                                    imageVector = MaterialSymbols.Rounded.ContentCopy,
                                    contentDescription = androidStringResource(
                                        R.string.meowmi_tracking_oauth_copy_redirect,
                                    ),
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                    }

                    OutlinedButton(
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { context.openInBrowser(provider.developerUrl, forceDefaultBrowser = true) },
                    ) {
                        Icon(
                            imageVector = MaterialSymbols.AutoMirroredRounded.OpenInNew,
                            contentDescription = null,
                            modifier = Modifier
                                .padding(end = 8.dp)
                                .size(16.dp),
                        )
                        Text(
                            text = androidStringResource(R.string.meowmi_tracking_oauth_open_dev_page),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }

                    Text(
                        text = androidStringResource(R.string.meowmi_tracking_oauth_dialog_step_2),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    OutlinedTextField(
                        modifier = Modifier.fillMaxWidth(),
                        state = clientIdState,
                        label = { Text(text = androidStringResource(R.string.meowmi_tracking_oauth_client_id_label)) },
                        placeholder = {
                            Text(text = androidStringResource(R.string.meowmi_tracking_oauth_client_id_hint))
                        },
                        lineLimits = TextFieldLineLimits.SingleLine,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    )
                }
            },
            confirmButton = {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (initialClientId.isNotBlank()) {
                        TextButton(onClick = onClear) {
                            Text(
                                text = androidStringResource(R.string.meowmi_tracking_oauth_clear),
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                    Button(
                        modifier = Modifier.weight(1f),
                        enabled = trimmedValue.isNotBlank(),
                        onClick = { onSave(trimmedValue) },
                    ) {
                        Text(
                            text = androidStringResource(
                                if (launchAfterSave) {
                                    R.string.meowmi_tracking_oauth_save_and_sign_in
                                } else {
                                    R.string.meowmi_tracking_oauth_save
                                },
                            ),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            },
        )
    }

    @Composable
    private fun TrackingLoginDialog(
        tracker: Tracker,
        uNameStringRes: StringResource,
        onDismissRequest: () -> Unit,
    ) {
        val context = LocalContext.current
        val scope = rememberCoroutineScope()

        val username = rememberTextFieldState(tracker.getUsername())
        val password = rememberTextFieldState(tracker.getPassword())
        var processing by remember { mutableStateOf(false) }
        var inputError by remember { mutableStateOf(false) }

        AlertDialog(
            onDismissRequest = onDismissRequest,
            title = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = stringResource(MR.strings.login_title, tracker.name),
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(onClick = onDismissRequest) {
                        Icon(
                            imageVector = MaterialSymbols.Rounded.Close,
                            contentDescription = stringResource(MR.strings.action_close),
                        )
                    }
                }
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedTextField(
                        modifier = Modifier
                            .fillMaxWidth()
                            .semantics { contentType = ContentType.Username + ContentType.EmailAddress },
                        state = username,
                        label = { Text(text = stringResource(uNameStringRes)) },
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                        lineLimits = TextFieldLineLimits.SingleLine,
                        isError = inputError && !processing,
                    )

                    var hidePassword by remember { mutableStateOf(true) }
                    OutlinedSecureTextField(
                        modifier = Modifier
                            .fillMaxWidth()
                            .semantics { contentType = ContentType.Password },
                        state = password,
                        label = { Text(text = stringResource(MR.strings.password)) },
                        trailingIcon = {
                            IconButton(onClick = { hidePassword = !hidePassword }) {
                                Icon(
                                    imageVector = if (hidePassword) {
                                        MaterialSymbols.RoundedFilled.Visibility
                                    } else {
                                        MaterialSymbols.RoundedFilled.VisibilityOff
                                    },
                                    contentDescription = null,
                                )
                            }
                        },
                        textObfuscationMode = if (hidePassword) {
                            TextObfuscationMode.Hidden
                        } else {
                            TextObfuscationMode.Visible
                        },
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Password,
                            imeAction = ImeAction.Done,
                        ),
                        isError = inputError && !processing,
                    )
                }
            },
            confirmButton = {
                Button(
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !processing && username.text.isNotBlank() && password.text.isNotBlank(),
                    onClick = {
                        scope.launch(Dispatchers.IO) {
                            processing = true
                            val result = checkLogin(
                                context = context,
                                tracker = tracker,
                                username = username.text.toString(),
                                password = password.text.toString(),
                            )
                            inputError = !result
                            if (result) onDismissRequest()
                            processing = false
                        }
                    },
                ) {
                    val id = if (processing) MR.strings.logging_in else MR.strings.login
                    Text(text = stringResource(id))
                }
            },
        )
    }

    private suspend fun checkLogin(
        context: Context,
        tracker: Tracker,
        username: String,
        password: String,
    ): Boolean {
        return try {
            tracker.login(username, password)
            withContext(Dispatchers.Main) { context.toast(MR.strings.login_success) }
            true
        } catch (e: Throwable) {
            tracker.logout()
            withContext(Dispatchers.Main) { context.toast(e.message.toString()) }
            false
        }
    }

    @Composable
    private fun TrackingLogoutDialog(
        tracker: Tracker,
        onDismissRequest: () -> Unit,
    ) {
        val context = LocalContext.current
        AlertDialog(
            onDismissRequest = onDismissRequest,
            title = {
                Text(
                    text = stringResource(MR.strings.logout_title, tracker.name),
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.extraSmall)) {
                    OutlinedButton(
                        modifier = Modifier.weight(1f),
                        onClick = onDismissRequest,
                    ) {
                        Text(text = stringResource(MR.strings.action_cancel))
                    }
                    Button(
                        modifier = Modifier.weight(1f),
                        onClick = {
                            tracker.logout()
                            onDismissRequest()
                            context.toast(MR.strings.logout_success)
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error,
                            contentColor = MaterialTheme.colorScheme.onError,
                        ),
                    ) {
                        Text(text = stringResource(MR.strings.logout))
                    }
                }
            },
        )
    }
}

private enum class OAuthProvider(
    val label: String,
    val developerUrl: String,
    val redirectUri: String,
) {
    ANILIST(
        label = "AniList",
        developerUrl = "https://anilist.co/settings/developer",
        redirectUri = AnilistApi.REDIRECT_URI,
    ),
    MYANIMELIST(
        label = "MyAnimeList",
        developerUrl = "https://myanimelist.net/apiconfig",
        redirectUri = MyAnimeListApi.REDIRECT_URI,
    ),
}

private data class OAuthSetupDialogState(
    val provider: OAuthProvider,
    val launchAfterSave: Boolean,
)

private data class LoginDialog(
    val tracker: Tracker,
    val uNameStringRes: StringResource,
)

private data class LogoutDialog(
    val tracker: Tracker,
)
