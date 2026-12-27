package app.tachimeowmi.sync

import android.content.Context
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import java.util.UUID

@Serializable
internal data class SyncStateFingerprint(
    val hash: String,
    val modifiedAt: Long,
)

@Inject
@SingleIn(AppScope::class)
class MeowmiSyncPreferences(
    context: Context,
) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val fingerprintPrefs = context.applicationContext.getSharedPreferences(
        FINGERPRINT_PREFS_NAME,
        Context.MODE_PRIVATE,
    )

    val deviceId: String
        get() {
            val existing = prefs.getString(KEY_DEVICE_ID, null)
            if (!existing.isNullOrBlank()) return existing
            val created = UUID.randomUUID().toString()
            prefs.edit().putString(KEY_DEVICE_ID, created).apply()
            return created
        }

    var isSignedIn: Boolean
        get() = prefs.getBoolean(KEY_IS_SIGNED_IN, false)
        set(value) = prefs.edit().putBoolean(KEY_IS_SIGNED_IN, value).apply()

    var accountEmail: String?
        get() = prefs.getString(KEY_ACCOUNT_EMAIL, null)
        set(value) = prefs.edit().putString(KEY_ACCOUNT_EMAIL, value).apply()

    var accountDisplayName: String?
        get() = prefs.getString(KEY_ACCOUNT_DISPLAY_NAME, null)
        set(value) = prefs.edit().putString(KEY_ACCOUNT_DISPLAY_NAME, value).apply()

    var lastSyncedAt: Long
        get() = prefs.getLong(KEY_LAST_SYNCED_AT, 0L)
        set(value) = prefs.edit().putLong(KEY_LAST_SYNCED_AT, value).apply()

    var autoSyncEnabled: Boolean
        get() = prefs.getBoolean(KEY_AUTO_SYNC_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_SYNC_ENABLED, value).apply()

    var autoSyncIntervalHours: Int
        get() = prefs.getInt(KEY_AUTO_SYNC_INTERVAL_HOURS, DEFAULT_INTERVAL_HOURS)
        set(value) = prefs.edit().putInt(KEY_AUTO_SYNC_INTERVAL_HOURS, value).apply()

    var autoSyncOnOpen: Boolean
        get() = prefs.getBoolean(KEY_AUTO_SYNC_ON_OPEN, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_SYNC_ON_OPEN, value).apply()

    var syncLibraryAndProgress: Boolean
        get() = prefs.getBoolean(KEY_SYNC_LIBRARY_AND_PROGRESS, true)
        set(value) = prefs.edit().putBoolean(KEY_SYNC_LIBRARY_AND_PROGRESS, value).apply()

    var syncShelvesAndVault: Boolean
        get() = prefs.getBoolean(KEY_SYNC_SHELVES_AND_VAULT, true)
        set(value) = prefs.edit().putBoolean(KEY_SYNC_SHELVES_AND_VAULT, value).apply()

    var syncMultiSourceLinks: Boolean
        get() = prefs.getBoolean(KEY_SYNC_MULTI_SOURCE_LINKS, true)
        set(value) = prefs.edit().putBoolean(KEY_SYNC_MULTI_SOURCE_LINKS, value).apply()

    var syncPanelBookmarks: Boolean
        get() = prefs.getBoolean(KEY_SYNC_PANEL_BOOKMARKS, true)
        set(value) = prefs.edit().putBoolean(KEY_SYNC_PANEL_BOOKMARKS, value).apply()

    var backupDownloadedChapters: Boolean
        get() = prefs.getBoolean(KEY_BACKUP_DOWNLOADED_CHAPTERS, false)
        set(value) = prefs.edit().putBoolean(KEY_BACKUP_DOWNLOADED_CHAPTERS, value).apply()

    var deleteDriveBackupOnLocalDelete: Boolean
        get() = prefs.getBoolean(KEY_DELETE_DRIVE_BACKUP_ON_LOCAL_DELETE, true)
        set(value) = prefs.edit().putBoolean(KEY_DELETE_DRIVE_BACKUP_ON_LOCAL_DELETE, value).apply()

    var backupWifiOnly: Boolean
        get() = prefs.getBoolean(KEY_BACKUP_WIFI_ONLY, true)
        set(value) = prefs.edit().putBoolean(KEY_BACKUP_WIFI_ONLY, value).apply()

    var hasDriveFileAccess: Boolean
        get() = prefs.getBoolean(KEY_HAS_DRIVE_FILE_ACCESS, false)
        set(value) = prefs.edit().putBoolean(KEY_HAS_DRIVE_FILE_ACCESS, value).apply()

    var lastDriveFileId: String?
        get() = prefs.getString(KEY_LAST_DRIVE_FILE_ID, null)
        set(value) = prefs.edit().putString(KEY_LAST_DRIVE_FILE_ID, value).apply()

    var lastCounts: SyncCounts
        get() = SyncCounts(
            mangaCount = prefs.getInt(KEY_LAST_COUNT_MANGA, 0),
            chapterCount = prefs.getInt(KEY_LAST_COUNT_CHAPTER, 0),
            categoryCount = prefs.getInt(KEY_LAST_COUNT_CATEGORY, 0),
            unifiedWorkCount = prefs.getInt(KEY_LAST_COUNT_WORK, 0),
            panelBookmarkCount = prefs.getInt(KEY_LAST_COUNT_BOOKMARK, 0),
            extensionRepoCount = prefs.getInt(KEY_LAST_COUNT_EXTENSION_REPO, 0),
            extensionCount = prefs.getInt(KEY_LAST_COUNT_EXTENSION, 0),
        )
        set(value) {
            prefs.edit()
                .putInt(KEY_LAST_COUNT_MANGA, value.mangaCount)
                .putInt(KEY_LAST_COUNT_CHAPTER, value.chapterCount)
                .putInt(KEY_LAST_COUNT_CATEGORY, value.categoryCount)
                .putInt(KEY_LAST_COUNT_WORK, value.unifiedWorkCount)
                .putInt(KEY_LAST_COUNT_BOOKMARK, value.panelBookmarkCount)
                .putInt(KEY_LAST_COUNT_EXTENSION_REPO, value.extensionRepoCount)
                .putInt(KEY_LAST_COUNT_EXTENSION, value.extensionCount)
                .apply()
        }

    fun clearAccountSession() {
        prefs.edit()
            .putBoolean(KEY_IS_SIGNED_IN, false)
            .putBoolean(KEY_HAS_DRIVE_FILE_ACCESS, false)
            .remove(KEY_ACCOUNT_EMAIL)
            .remove(KEY_ACCOUNT_DISPLAY_NAME)
            .remove(KEY_LAST_DRIVE_FILE_ID)
            .remove(KEY_LAST_SYNCED_AT)
            .remove(KEY_LAST_COUNT_MANGA)
            .remove(KEY_LAST_COUNT_CHAPTER)
            .remove(KEY_LAST_COUNT_CATEGORY)
            .remove(KEY_LAST_COUNT_WORK)
            .remove(KEY_LAST_COUNT_BOOKMARK)
            .remove(KEY_LAST_COUNT_EXTENSION_REPO)
            .remove(KEY_LAST_COUNT_EXTENSION)
            .apply()
        clearFingerprints()
    }

    internal fun getMangaMetaHashes(): Map<String, String> = readStringMap(KEY_FP_MANGA_META)

    internal fun setMangaMetaHashes(hashes: Map<String, String>) = writeStringMap(KEY_FP_MANGA_META, hashes)

    internal fun getCategoryMetaHashes(): Map<String, String> = readStringMap(KEY_FP_CATEGORY_META)

    internal fun setCategoryMetaHashes(hashes: Map<String, String>) = writeStringMap(KEY_FP_CATEGORY_META, hashes)

    internal fun getExtensionRepoMetaHashes(): Map<String, String> = readStringMap(KEY_FP_EXTENSION_REPO_META)

    internal fun setExtensionRepoMetaHashes(hashes: Map<String, String>) =
        writeStringMap(KEY_FP_EXTENSION_REPO_META, hashes)

    internal fun getExtensionMetaHashes(): Map<String, String> = readStringMap(KEY_FP_EXTENSION_META)

    internal fun setExtensionMetaHashes(hashes: Map<String, String>) = writeStringMap(KEY_FP_EXTENSION_META, hashes)

    internal var extensionStorePriorityHash: String?
        get() = fingerprintPrefs.getString(KEY_FP_EXTENSION_STORE_PRIORITY_HASH, null)
        set(value) {
            val editor = fingerprintPrefs.edit()
            if (value == null) {
                editor.remove(KEY_FP_EXTENSION_STORE_PRIORITY_HASH)
            } else {
                editor.putString(KEY_FP_EXTENSION_STORE_PRIORITY_HASH, value)
            }
            editor.apply()
        }

    internal var extensionStorePriorityUpdatedAt: Long
        get() = fingerprintPrefs.getLong(KEY_FP_EXTENSION_STORE_PRIORITY_UPDATED_AT, 0L)
        set(value) = fingerprintPrefs.edit().putLong(KEY_FP_EXTENSION_STORE_PRIORITY_UPDATED_AT, value).apply()

    internal fun getChapterFingerprints(): Map<String, SyncStateFingerprint> = readFingerprintMap(KEY_FP_CHAPTERS)

    internal fun setChapterFingerprints(fingerprints: Map<String, SyncStateFingerprint>) =
        writeFingerprintMap(KEY_FP_CHAPTERS, fingerprints)

    internal fun getTrackFingerprints(): Map<String, SyncStateFingerprint> = readFingerprintMap(KEY_FP_TRACKS)

    internal fun setTrackFingerprints(fingerprints: Map<String, SyncStateFingerprint>) =
        writeFingerprintMap(KEY_FP_TRACKS, fingerprints)

    internal fun clearFingerprints() {
        fingerprintPrefs.edit().clear().apply()
    }

    private fun readStringMap(key: String): Map<String, String> {
        val raw = fingerprintPrefs.getString(key, null) ?: return emptyMap()
        return runCatching {
            MeowmiSyncJson.decodeFromString(stringMapSerializer, raw)
        }.getOrDefault(emptyMap())
    }

    private fun writeStringMap(key: String, map: Map<String, String>) {
        val encoded = MeowmiSyncJson.encodeToString(stringMapSerializer, map)
        fingerprintPrefs.edit().putString(key, encoded).apply()
    }

    private fun readFingerprintMap(key: String): Map<String, SyncStateFingerprint> {
        val raw = fingerprintPrefs.getString(key, null) ?: return emptyMap()
        return runCatching {
            MeowmiSyncJson.decodeFromString(fingerprintMapSerializer, raw)
        }.getOrDefault(emptyMap())
    }

    private fun writeFingerprintMap(key: String, map: Map<String, SyncStateFingerprint>) {
        val encoded = MeowmiSyncJson.encodeToString(fingerprintMapSerializer, map)
        fingerprintPrefs.edit().putString(key, encoded).apply()
    }

    companion object {
        const val PREFS_NAME = "meowmi_cloud_sync"
        private const val FINGERPRINT_PREFS_NAME = "meowmi_cloud_sync_fingerprints"
        const val DEFAULT_INTERVAL_HOURS = 6
        val VALID_INTERVAL_HOURS = setOf(0, 1, 6, 12, 24)

        private const val KEY_DEVICE_ID = "device_id"
        private const val KEY_IS_SIGNED_IN = "is_signed_in"
        private const val KEY_ACCOUNT_EMAIL = "account_email"
        private const val KEY_ACCOUNT_DISPLAY_NAME = "account_display_name"
        private const val KEY_LAST_SYNCED_AT = "last_synced_at"
        private const val KEY_AUTO_SYNC_ENABLED = "auto_sync_enabled"
        private const val KEY_AUTO_SYNC_INTERVAL_HOURS = "auto_sync_interval_hours"
        private const val KEY_AUTO_SYNC_ON_OPEN = "auto_sync_on_open"
        private const val KEY_SYNC_LIBRARY_AND_PROGRESS = "sync_library_and_progress"
        private const val KEY_SYNC_SHELVES_AND_VAULT = "sync_shelves_and_vault"
        private const val KEY_SYNC_MULTI_SOURCE_LINKS = "sync_multi_source_links"
        private const val KEY_SYNC_PANEL_BOOKMARKS = "sync_panel_bookmarks"
        private const val KEY_BACKUP_DOWNLOADED_CHAPTERS = "backup_downloaded_chapters"
        private const val KEY_DELETE_DRIVE_BACKUP_ON_LOCAL_DELETE = "delete_drive_backup_on_local_delete"
        private const val KEY_BACKUP_WIFI_ONLY = "backup_wifi_only"
        private const val KEY_HAS_DRIVE_FILE_ACCESS = "has_drive_file_access"
        private const val KEY_LAST_DRIVE_FILE_ID = "last_drive_file_id"
        private const val KEY_LAST_COUNT_MANGA = "last_count_manga"
        private const val KEY_LAST_COUNT_CHAPTER = "last_count_chapter"
        private const val KEY_LAST_COUNT_CATEGORY = "last_count_category"
        private const val KEY_LAST_COUNT_WORK = "last_count_work"
        private const val KEY_LAST_COUNT_BOOKMARK = "last_count_bookmark"
        private const val KEY_LAST_COUNT_EXTENSION_REPO = "last_count_extension_repo"
        private const val KEY_LAST_COUNT_EXTENSION = "last_count_extension"

        private const val KEY_FP_MANGA_META = "fp_manga_meta"
        private const val KEY_FP_CATEGORY_META = "fp_category_meta"
        private const val KEY_FP_EXTENSION_REPO_META = "fp_extension_repo_meta"
        private const val KEY_FP_EXTENSION_META = "fp_extension_meta"
        private const val KEY_FP_EXTENSION_STORE_PRIORITY_HASH = "fp_extension_store_priority_hash"
        private const val KEY_FP_EXTENSION_STORE_PRIORITY_UPDATED_AT = "fp_extension_store_priority_updated_at"
        private const val KEY_FP_CHAPTERS = "fp_chapters"
        private const val KEY_FP_TRACKS = "fp_tracks"

        private val stringMapSerializer = MapSerializer(String.serializer(), String.serializer())
        private val fingerprintMapSerializer = MapSerializer(
            String.serializer(),
            SyncStateFingerprint.serializer(),
        )
    }
}
