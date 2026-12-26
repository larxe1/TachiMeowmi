package app.tachimeowmi.data

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.BuildConfig

@Inject
@SingleIn(AppScope::class)
class MeowmiTrackerOAuthConfig(
    context: Context,
) {
    private val prefs: SharedPreferences = (context.applicationContext ?: context)
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val store = MeowmiTrackerOAuthStore(
        buildAniListId = BuildConfig.ANILIST_CLIENT_ID,
        buildMalId = BuildConfig.MAL_CLIENT_ID,
        readOverride = { key -> prefs.getString(key, null) },
        writeOverride = { key, value ->
            prefs.edit {
                if (value == null) {
                    remove(key)
                } else {
                    putString(key, value)
                }
            }
        },
    )

    init {
        syncCompanion()
    }

    fun resolveAniListClientId(): String? = store.resolveAniListClientId()

    fun resolveMyAnimeListClientId(): String? = store.resolveMyAnimeListClientId()

    fun setAniListClientId(clientId: String) {
        store.setAniListClientId(clientId)
        cachedAniListClientId = store.resolveAniListClientId()
        hasSyncedInstance = true
    }

    fun setMyAnimeListClientId(clientId: String) {
        store.setMyAnimeListClientId(clientId)
        cachedMalClientId = store.resolveMyAnimeListClientId()
        hasSyncedInstance = true
    }

    fun hasAniListClientId(): Boolean = store.hasAniListClientId()

    fun hasMyAnimeListClientId(): Boolean = store.hasMyAnimeListClientId()

    private fun syncCompanion() {
        cachedAniListClientId = store.resolveAniListClientId()
        cachedMalClientId = store.resolveMyAnimeListClientId()
        hasSyncedInstance = true
    }

    companion object {
        const val PREFS_NAME = "meowmi_tracker_oauth"
        const val KEY_ANILIST_CLIENT_ID = "anilist_client_id"
        const val KEY_MAL_CLIENT_ID = "mal_client_id"

        @Volatile
        private var cachedAniListClientId: String? = null

        @Volatile
        private var cachedMalClientId: String? = null

        @Volatile
        private var hasSyncedInstance: Boolean = false

        fun currentAniListClientId(): String? {
            return if (hasSyncedInstance) {
                cachedAniListClientId
            } else {
                normalize(BuildConfig.ANILIST_CLIENT_ID)
            }
        }

        fun currentMyAnimeListClientId(): String? {
            return if (hasSyncedInstance) {
                cachedMalClientId
            } else {
                normalize(BuildConfig.MAL_CLIENT_ID)
            }
        }

        internal fun normalize(raw: String?): String? = raw?.trim()?.takeIf { it.isNotBlank() }
    }
}

internal class MeowmiTrackerOAuthStore internal constructor(
    private val buildAniListId: String,
    private val buildMalId: String,
    private val readOverride: (String) -> String?,
    private val writeOverride: (String, String?) -> Unit,
) {
    internal constructor(
        buildAniListId: String,
        buildMalId: String,
        storage: MutableMap<String, String>,
    ) : this(
        buildAniListId = buildAniListId,
        buildMalId = buildMalId,
        readOverride = { key -> storage[key] },
        writeOverride = { key, value ->
            if (value == null) {
                storage.remove(key)
            } else {
                storage[key] = value
            }
        },
    )

    fun resolveAniListClientId(): String? = resolve(
        key = MeowmiTrackerOAuthConfig.KEY_ANILIST_CLIENT_ID,
        buildFallback = buildAniListId,
    )

    fun resolveMyAnimeListClientId(): String? = resolve(
        key = MeowmiTrackerOAuthConfig.KEY_MAL_CLIENT_ID,
        buildFallback = buildMalId,
    )

    fun setAniListClientId(clientId: String) {
        write(MeowmiTrackerOAuthConfig.KEY_ANILIST_CLIENT_ID, clientId)
    }

    fun setMyAnimeListClientId(clientId: String) {
        write(MeowmiTrackerOAuthConfig.KEY_MAL_CLIENT_ID, clientId)
    }

    fun hasAniListClientId(): Boolean = resolveAniListClientId() != null

    fun hasMyAnimeListClientId(): Boolean = resolveMyAnimeListClientId() != null

    private fun resolve(key: String, buildFallback: String): String? {
        return MeowmiTrackerOAuthConfig.normalize(readOverride(key))
            ?: MeowmiTrackerOAuthConfig.normalize(buildFallback)
    }

    private fun write(key: String, clientId: String) {
        val trimmed = MeowmiTrackerOAuthConfig.normalize(clientId)
        writeOverride(key, trimmed)
    }
}
