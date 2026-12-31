package app.tachimeowmi.sync

import android.content.Context
import android.content.SharedPreferences
import android.provider.Settings
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import java.util.Locale
import java.util.UUID

@Serializable
internal data class SyncStateFingerprint(
    val hash: String,
    val modifiedAt: Long,
)

internal interface SyncKeyValueStore {
    fun getString(key: String, defaultValue: String?): String?
    fun getBoolean(key: String, defaultValue: Boolean): Boolean
    fun getInt(key: String, defaultValue: Int): Int
    fun getLong(key: String, defaultValue: Long): Long
    fun putString(key: String, value: String?)
    fun putBoolean(key: String, value: Boolean)
    fun putInt(key: String, value: Int)
    fun putLong(key: String, value: Long)
    fun remove(key: String)
    fun clear()
}

private class SharedPrefsKeyValueStore(
    private val prefs: SharedPreferences,
) : SyncKeyValueStore {
    override fun getString(key: String, defaultValue: String?): String? = prefs.getString(key, defaultValue)
    override fun getBoolean(key: String, defaultValue: Boolean): Boolean = prefs.getBoolean(key, defaultValue)
    override fun getInt(key: String, defaultValue: Int): Int = prefs.getInt(key, defaultValue)
    override fun getLong(key: String, defaultValue: Long): Long = prefs.getLong(key, defaultValue)

    override fun putString(key: String, value: String?) {
        val editor = prefs.edit()
        if (value == null) editor.remove(key) else editor.putString(key, value)
        editor.apply()
    }

    override fun putBoolean(key: String, value: Boolean) {
        prefs.edit().putBoolean(key, value).apply()
    }

    override fun putInt(key: String, value: Int) {
        prefs.edit().putInt(key, value).apply()
    }

    override fun putLong(key: String, value: Long) {
        prefs.edit().putLong(key, value).apply()
    }

    override fun remove(key: String) {
        prefs.edit().remove(key).apply()
    }

    override fun clear() {
        prefs.edit().clear().apply()
    }
}

@Inject
@SingleIn(AppScope::class)
class MeowmiSyncPreferences(
    context: Context,
) {
    private val appContext = context.applicationContext
    private val core = MeowmiSyncPreferencesCore(
        prefs = SharedPrefsKeyValueStore(appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)),
        fingerprintPrefs = SharedPrefsKeyValueStore(
            appContext.getSharedPreferences(FINGERPRINT_PREFS_NAME, Context.MODE_PRIVATE),
        ),
        deviceFingerprintProvider = { readAndroidIdFingerprint(appContext) },
    )

    val deviceId: String
        get() = core.deviceId

    var isSignedIn: Boolean
        get() = core.isSignedIn
        set(value) {
            core.isSignedIn = value
        }

    var accountEmail: String?
        get() = core.accountEmail
        set(value) {
            core.accountEmail = value
        }

    var accountDisplayName: String?
        get() = core.accountDisplayName
        set(value) {
            core.accountDisplayName = value
        }

    var lastSyncedAt: Long
        get() = core.lastSyncedAt
        set(value) {
            core.lastSyncedAt = value
        }

    var autoSyncEnabled: Boolean
        get() = core.autoSyncEnabled
        set(value) {
            core.autoSyncEnabled = value
        }

    var autoSyncIntervalHours: Int
        get() = core.autoSyncIntervalHours
        set(value) {
            core.autoSyncIntervalHours = value
        }

    var autoSyncIntervalMinutes: Int
        get() = core.autoSyncIntervalMinutes
        set(value) {
            core.autoSyncIntervalMinutes = value
        }

    var autoSyncOnOpen: Boolean
        get() = core.autoSyncOnOpen
        set(value) {
            core.autoSyncOnOpen = value
        }

    var syncLibraryAndProgress: Boolean
        get() = core.syncLibraryAndProgress
        set(value) {
            core.syncLibraryAndProgress = value
        }

    var syncShelvesAndVault: Boolean
        get() = core.syncShelvesAndVault
        set(value) {
            core.syncShelvesAndVault = value
        }

    var syncMultiSourceLinks: Boolean
        get() = core.syncMultiSourceLinks
        set(value) {
            core.syncMultiSourceLinks = value
        }

    var syncPanelBookmarks: Boolean
        get() = core.syncPanelBookmarks
        set(value) {
            core.syncPanelBookmarks = value
        }

    var backupDownloadedChapters: Boolean
        get() = core.backupDownloadedChapters
        set(value) {
            core.backupDownloadedChapters = value
        }

    var cloudDeletePolicyVersion: Int
        get() = core.cloudDeletePolicyVersion
        set(value) {
            core.cloudDeletePolicyVersion = value
        }

    var deleteDriveBackupOnLocalDelete: Boolean
        get() = core.deleteDriveBackupOnLocalDelete
        set(value) {
            core.deleteDriveBackupOnLocalDelete = value
        }

    var backupWifiOnly: Boolean
        get() = core.backupWifiOnly
        set(value) {
            core.backupWifiOnly = value
        }

    var hasDriveFileAccess: Boolean
        get() = core.hasDriveFileAccess
        set(value) {
            core.hasDriveFileAccess = value
        }

    var lastDriveFileId: String?
        get() = core.lastDriveFileId
        set(value) {
            core.lastDriveFileId = value
        }

    var oldWriterWarning: String?
        get() = core.oldWriterWarning
        set(value) {
            core.oldWriterWarning = value
        }

    var lastCounts: SyncCounts
        get() = core.lastCounts
        set(value) {
            core.lastCounts = value
        }

    fun getDeviceSyncFileId(
        accountEmail: String? = this.accountEmail,
        deviceId: String = this.deviceId,
    ): String? = core.getDeviceSyncFileId(accountEmail = accountEmail, deviceId = deviceId)

    fun setDeviceSyncFileId(
        accountEmail: String? = this.accountEmail,
        fileId: String?,
        deviceId: String = this.deviceId,
    ) = core.setDeviceSyncFileId(accountEmail = accountEmail, fileId = fileId, deviceId = deviceId)

    fun getLegacySyncFileFingerprints(
        accountEmail: String? = this.accountEmail,
    ): Map<String, String>? = core.getLegacySyncFileFingerprints(accountEmail = accountEmail)

    fun setLegacySyncFileFingerprints(
        accountEmail: String? = this.accountEmail,
        fingerprints: Map<String, String>,
    ) = core.setLegacySyncFileFingerprints(accountEmail = accountEmail, fingerprints = fingerprints)

    fun clearAccountSession() = core.clearAccountSession()

    internal fun getMangaMetaHashes(): Map<String, String> = core.getMangaMetaHashes()

    internal fun setMangaMetaHashes(hashes: Map<String, String>) = core.setMangaMetaHashes(hashes)

    internal fun getCategoryMetaHashes(): Map<String, String> = core.getCategoryMetaHashes()

    internal fun setCategoryMetaHashes(hashes: Map<String, String>) = core.setCategoryMetaHashes(hashes)

    internal fun getExtensionRepoMetaHashes(): Map<String, String> = core.getExtensionRepoMetaHashes()

    internal fun setExtensionRepoMetaHashes(hashes: Map<String, String>) =
        core.setExtensionRepoMetaHashes(hashes)

    internal fun getExtensionMetaHashes(): Map<String, String> = core.getExtensionMetaHashes()

    internal fun setExtensionMetaHashes(hashes: Map<String, String>) = core.setExtensionMetaHashes(hashes)

    internal var extensionStorePriorityHash: String?
        get() = core.extensionStorePriorityHash
        set(value) {
            core.extensionStorePriorityHash = value
        }

    internal var extensionStorePriorityUpdatedAt: Long
        get() = core.extensionStorePriorityUpdatedAt
        set(value) {
            core.extensionStorePriorityUpdatedAt = value
        }

    internal fun getChapterFingerprints(): Map<String, SyncStateFingerprint> = core.getChapterFingerprints()

    internal fun setChapterFingerprints(fingerprints: Map<String, SyncStateFingerprint>) =
        core.setChapterFingerprints(fingerprints)

    internal fun getTrackFingerprints(): Map<String, SyncStateFingerprint> = core.getTrackFingerprints()

    internal fun setTrackFingerprints(fingerprints: Map<String, SyncStateFingerprint>) =
        core.setTrackFingerprints(fingerprints)

    internal fun clearFingerprints() = core.clearFingerprints()

    companion object {
        const val PREFS_NAME = "meowmi_cloud_sync"
        private const val FINGERPRINT_PREFS_NAME = "meowmi_cloud_sync_fingerprints"
        const val DEFAULT_INTERVAL_HOURS = 6
        val VALID_INTERVAL_HOURS = setOf(0, 1, 6, 12, 24)
        const val DEFAULT_INTERVAL_MINUTES = 15
        val VALID_INTERVAL_MINUTES = setOf(15, 30, 60, 360, 720, 1440)
        const val CURRENT_CLOUD_DELETE_POLICY_VERSION = 2

        private fun readAndroidIdFingerprint(context: Context): String? {
            return runCatching {
                val androidId = Settings.Secure.getString(
                    context.contentResolver,
                    Settings.Secure.ANDROID_ID,
                )?.trim()?.takeIf { it.isNotEmpty() } ?: return@runCatching null
                MeowmiSyncCodec.sha256Hex("android_id|$androidId")
            }.getOrNull()
        }
    }
}

internal class MeowmiSyncPreferencesCore(
    private val prefs: SyncKeyValueStore,
    private val fingerprintPrefs: SyncKeyValueStore,
    private val deviceFingerprintProvider: () -> String? = { null },
) {
    init {
        migrateCloudDeletePolicy()
    }

    fun migrateCloudDeletePolicy() {
        val currentVersion = prefs.getInt(KEY_CLOUD_DELETE_POLICY_VERSION, 0)
        if (currentVersion < MeowmiSyncPreferences.CURRENT_CLOUD_DELETE_POLICY_VERSION) {
            prefs.putBoolean(KEY_DELETE_DRIVE_BACKUP_ON_LOCAL_DELETE, false)
            prefs.putInt(
                KEY_CLOUD_DELETE_POLICY_VERSION,
                MeowmiSyncPreferences.CURRENT_CLOUD_DELETE_POLICY_VERSION,
            )
        }
    }

    val deviceId: String
        get() {
            val existing = prefs.getString(KEY_DEVICE_ID, null)?.trim()?.lowercase(Locale.ROOT)
            val storedFp = prefs.getString(KEY_DEVICE_FINGERPRINT, null)?.trim()?.takeIf { it.isNotEmpty() }
            val currentFp = deviceFingerprintProvider()?.trim()?.takeIf { it.isNotEmpty() }

            val fingerprintChanged = currentFp != null && storedFp != null && storedFp != currentFp
            if (existing.isNullOrBlank() || fingerprintChanged) {
                val created = UUID.randomUUID().toString().lowercase(Locale.ROOT)
                prefs.putString(KEY_DEVICE_ID, created)
                if (currentFp != null) {
                    prefs.putString(KEY_DEVICE_FINGERPRINT, currentFp)
                }
                return created
            }

            if (currentFp != null && storedFp == null) {
                prefs.putString(KEY_DEVICE_FINGERPRINT, currentFp)
            }
            return existing
        }

    var isSignedIn: Boolean
        get() = prefs.getBoolean(KEY_IS_SIGNED_IN, false)
        set(value) = prefs.putBoolean(KEY_IS_SIGNED_IN, value)

    var accountEmail: String?
        get() = prefs.getString(KEY_ACCOUNT_EMAIL, null)
        set(value) = prefs.putString(KEY_ACCOUNT_EMAIL, value)

    var accountDisplayName: String?
        get() = prefs.getString(KEY_ACCOUNT_DISPLAY_NAME, null)
        set(value) = prefs.putString(KEY_ACCOUNT_DISPLAY_NAME, value)

    var lastSyncedAt: Long
        get() = prefs.getLong(KEY_LAST_SYNCED_AT, 0L)
        set(value) = prefs.putLong(KEY_LAST_SYNCED_AT, value)

    var autoSyncEnabled: Boolean
        get() = prefs.getBoolean(KEY_AUTO_SYNC_ENABLED, true)
        set(value) = prefs.putBoolean(KEY_AUTO_SYNC_ENABLED, value)

    var autoSyncIntervalMinutes: Int
        get() {
            val storedMinutes = prefs.getInt(KEY_AUTO_SYNC_INTERVAL_MINUTES, -1)
            if (storedMinutes in MeowmiSyncPreferences.VALID_INTERVAL_MINUTES) {
                return storedMinutes
            }
            val legacyHours = prefs.getInt(KEY_AUTO_SYNC_INTERVAL_HOURS, -1)
            return if (legacyHours > 0 && legacyHours != MeowmiSyncPreferences.DEFAULT_INTERVAL_HOURS) {
                (legacyHours * 60).takeIf { it in MeowmiSyncPreferences.VALID_INTERVAL_MINUTES }
                    ?: MeowmiSyncPreferences.DEFAULT_INTERVAL_MINUTES
            } else {
                MeowmiSyncPreferences.DEFAULT_INTERVAL_MINUTES
            }
        }
        set(value) {
            val normalized = if (value in MeowmiSyncPreferences.VALID_INTERVAL_MINUTES) {
                value
            } else {
                MeowmiSyncPreferences.DEFAULT_INTERVAL_MINUTES
            }
            prefs.putInt(KEY_AUTO_SYNC_INTERVAL_MINUTES, normalized)
            prefs.putInt(KEY_AUTO_SYNC_INTERVAL_HOURS, (normalized / 60).coerceAtLeast(1))
        }

    var autoSyncIntervalHours: Int
        get() = (autoSyncIntervalMinutes / 60).coerceAtLeast(1)
        set(value) {
            val minutes = if (value > 0) value * 60 else MeowmiSyncPreferences.DEFAULT_INTERVAL_MINUTES
            autoSyncIntervalMinutes = minutes
        }

    var autoSyncOnOpen: Boolean
        get() = prefs.getBoolean(KEY_AUTO_SYNC_ON_OPEN, true)
        set(value) = prefs.putBoolean(KEY_AUTO_SYNC_ON_OPEN, value)

    var syncLibraryAndProgress: Boolean
        get() = prefs.getBoolean(KEY_SYNC_LIBRARY_AND_PROGRESS, true)
        set(value) = prefs.putBoolean(KEY_SYNC_LIBRARY_AND_PROGRESS, value)

    var syncShelvesAndVault: Boolean
        get() = prefs.getBoolean(KEY_SYNC_SHELVES_AND_VAULT, true)
        set(value) = prefs.putBoolean(KEY_SYNC_SHELVES_AND_VAULT, value)

    var syncMultiSourceLinks: Boolean
        get() = prefs.getBoolean(KEY_SYNC_MULTI_SOURCE_LINKS, true)
        set(value) = prefs.putBoolean(KEY_SYNC_MULTI_SOURCE_LINKS, value)

    var syncPanelBookmarks: Boolean
        get() = prefs.getBoolean(KEY_SYNC_PANEL_BOOKMARKS, true)
        set(value) = prefs.putBoolean(KEY_SYNC_PANEL_BOOKMARKS, value)

    var backupDownloadedChapters: Boolean
        get() = prefs.getBoolean(KEY_BACKUP_DOWNLOADED_CHAPTERS, false)
        set(value) = prefs.putBoolean(KEY_BACKUP_DOWNLOADED_CHAPTERS, value)

    var cloudDeletePolicyVersion: Int
        get() = prefs.getInt(KEY_CLOUD_DELETE_POLICY_VERSION, 0)
        set(value) = prefs.putInt(KEY_CLOUD_DELETE_POLICY_VERSION, value)

    var deleteDriveBackupOnLocalDelete: Boolean
        get() = prefs.getBoolean(KEY_DELETE_DRIVE_BACKUP_ON_LOCAL_DELETE, false)
        set(value) = prefs.putBoolean(KEY_DELETE_DRIVE_BACKUP_ON_LOCAL_DELETE, value)

    var backupWifiOnly: Boolean
        get() = prefs.getBoolean(KEY_BACKUP_WIFI_ONLY, true)
        set(value) = prefs.putBoolean(KEY_BACKUP_WIFI_ONLY, value)

    var hasDriveFileAccess: Boolean
        get() = prefs.getBoolean(KEY_HAS_DRIVE_FILE_ACCESS, false)
        set(value) = prefs.putBoolean(KEY_HAS_DRIVE_FILE_ACCESS, value)

    var lastDriveFileId: String?
        get() = prefs.getString(KEY_LAST_DRIVE_FILE_ID, null)
        set(value) = prefs.putString(KEY_LAST_DRIVE_FILE_ID, value)

    var oldWriterWarning: String?
        get() = prefs.getString(KEY_OLD_WRITER_WARNING, null)
        set(value) = prefs.putString(KEY_OLD_WRITER_WARNING, value)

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
            prefs.putInt(KEY_LAST_COUNT_MANGA, value.mangaCount)
            prefs.putInt(KEY_LAST_COUNT_CHAPTER, value.chapterCount)
            prefs.putInt(KEY_LAST_COUNT_CATEGORY, value.categoryCount)
            prefs.putInt(KEY_LAST_COUNT_WORK, value.unifiedWorkCount)
            prefs.putInt(KEY_LAST_COUNT_BOOKMARK, value.panelBookmarkCount)
            prefs.putInt(KEY_LAST_COUNT_EXTENSION_REPO, value.extensionRepoCount)
            prefs.putInt(KEY_LAST_COUNT_EXTENSION, value.extensionCount)
        }

    fun getDeviceSyncFileId(
        accountEmail: String? = this.accountEmail,
        deviceId: String = this.deviceId,
    ): String? {
        val normalizedEmail = MeowmiSyncCodec.normalizeAccountEmail(accountEmail) ?: return null
        val normalizedDevice = deviceId.trim().lowercase(Locale.ROOT)
        if (normalizedDevice.isEmpty()) return null
        val map = readPrefsStringMap(KEY_ACCOUNT_DEVICE_FILE_IDS)
        return map["$normalizedEmail|$normalizedDevice"]?.takeIf { it.isNotBlank() }
    }

    fun setDeviceSyncFileId(
        accountEmail: String? = this.accountEmail,
        fileId: String?,
        deviceId: String = this.deviceId,
    ) {
        val normalizedEmail = MeowmiSyncCodec.normalizeAccountEmail(accountEmail) ?: return
        val normalizedDevice = deviceId.trim().lowercase(Locale.ROOT)
        if (normalizedDevice.isEmpty()) return
        val map = readPrefsStringMap(KEY_ACCOUNT_DEVICE_FILE_IDS).toMutableMap()
        val key = "$normalizedEmail|$normalizedDevice"
        val cleanId = fileId?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanId == null) {
            map.remove(key)
        } else {
            map[key] = cleanId
        }
        writePrefsStringMap(KEY_ACCOUNT_DEVICE_FILE_IDS, map)
    }

    fun getLegacySyncFileFingerprints(
        accountEmail: String? = this.accountEmail,
    ): Map<String, String>? {
        val normalizedEmail = MeowmiSyncCodec.normalizeAccountEmail(accountEmail) ?: return null
        val prefix = "$normalizedEmail|"
        val all = readPrefsStringMap(KEY_LEGACY_SYNC_FILE_FINGERPRINTS)
        val scoped = LinkedHashMap<String, String>()
        for ((k, v) in all) {
            if (k.startsWith(prefix)) {
                val fileId = k.removePrefix(prefix)
                if (fileId.isNotEmpty()) {
                    scoped[fileId] = v
                }
            }
        }
        val initialized = readPrefsStringMap(KEY_LEGACY_SYNC_FILE_INITIALIZED)
        if (scoped.isEmpty() && normalizedEmail !in initialized) {
            return null
        }
        return scoped
    }

    fun setLegacySyncFileFingerprints(
        accountEmail: String? = this.accountEmail,
        fingerprints: Map<String, String>,
    ) {
        val normalizedEmail = MeowmiSyncCodec.normalizeAccountEmail(accountEmail) ?: return
        val prefix = "$normalizedEmail|"
        val updated = readPrefsStringMap(KEY_LEGACY_SYNC_FILE_FINGERPRINTS)
            .filterKeys { !it.startsWith(prefix) }
            .toMutableMap()
        for ((fileId, fp) in fingerprints) {
            if (fileId.isNotBlank()) {
                updated["$prefix$fileId"] = fp
            }
        }
        writePrefsStringMap(KEY_LEGACY_SYNC_FILE_FINGERPRINTS, updated)
        val initialized = readPrefsStringMap(KEY_LEGACY_SYNC_FILE_INITIALIZED).toMutableMap()
        initialized[normalizedEmail] = "1"
        writePrefsStringMap(KEY_LEGACY_SYNC_FILE_INITIALIZED, initialized)
    }

    fun clearAccountSession() {
        prefs.putBoolean(KEY_IS_SIGNED_IN, false)
        prefs.putBoolean(KEY_HAS_DRIVE_FILE_ACCESS, false)
        prefs.remove(KEY_ACCOUNT_EMAIL)
        prefs.remove(KEY_ACCOUNT_DISPLAY_NAME)
        prefs.remove(KEY_LAST_DRIVE_FILE_ID)
        prefs.remove(KEY_OLD_WRITER_WARNING)
        prefs.remove(KEY_LAST_SYNCED_AT)
        prefs.remove(KEY_LAST_COUNT_MANGA)
        prefs.remove(KEY_LAST_COUNT_CHAPTER)
        prefs.remove(KEY_LAST_COUNT_CATEGORY)
        prefs.remove(KEY_LAST_COUNT_WORK)
        prefs.remove(KEY_LAST_COUNT_BOOKMARK)
        prefs.remove(KEY_LAST_COUNT_EXTENSION_REPO)
        prefs.remove(KEY_LAST_COUNT_EXTENSION)
        clearFingerprints()
    }

    fun getMangaMetaHashes(): Map<String, String> = readFingerprintStringMap(KEY_FP_MANGA_META)
    fun setMangaMetaHashes(hashes: Map<String, String>) = writeFingerprintStringMap(KEY_FP_MANGA_META, hashes)
    fun getCategoryMetaHashes(): Map<String, String> = readFingerprintStringMap(KEY_FP_CATEGORY_META)
    fun setCategoryMetaHashes(hashes: Map<String, String>) = writeFingerprintStringMap(KEY_FP_CATEGORY_META, hashes)
    fun getExtensionRepoMetaHashes(): Map<String, String> = readFingerprintStringMap(KEY_FP_EXTENSION_REPO_META)

    fun setExtensionRepoMetaHashes(hashes: Map<String, String>) =
        writeFingerprintStringMap(KEY_FP_EXTENSION_REPO_META, hashes)

    fun getExtensionMetaHashes(): Map<String, String> = readFingerprintStringMap(KEY_FP_EXTENSION_META)
    fun setExtensionMetaHashes(hashes: Map<String, String>) = writeFingerprintStringMap(KEY_FP_EXTENSION_META, hashes)

    var extensionStorePriorityHash: String?
        get() = fingerprintPrefs.getString(KEY_FP_EXTENSION_STORE_PRIORITY_HASH, null)
        set(value) = fingerprintPrefs.putString(KEY_FP_EXTENSION_STORE_PRIORITY_HASH, value)

    var extensionStorePriorityUpdatedAt: Long
        get() = fingerprintPrefs.getLong(KEY_FP_EXTENSION_STORE_PRIORITY_UPDATED_AT, 0L)
        set(value) = fingerprintPrefs.putLong(KEY_FP_EXTENSION_STORE_PRIORITY_UPDATED_AT, value)

    fun getChapterFingerprints(): Map<String, SyncStateFingerprint> = readFingerprintMap(KEY_FP_CHAPTERS)

    fun setChapterFingerprints(fingerprints: Map<String, SyncStateFingerprint>) =
        writeFingerprintMap(KEY_FP_CHAPTERS, fingerprints)

    fun getTrackFingerprints(): Map<String, SyncStateFingerprint> = readFingerprintMap(KEY_FP_TRACKS)

    fun setTrackFingerprints(fingerprints: Map<String, SyncStateFingerprint>) =
        writeFingerprintMap(KEY_FP_TRACKS, fingerprints)

    fun clearFingerprints() {
        fingerprintPrefs.clear()
    }

    private fun readPrefsStringMap(key: String): Map<String, String> {
        val raw = prefs.getString(key, null) ?: return emptyMap()
        return runCatching {
            MeowmiSyncJson.decodeFromString(stringMapSerializer, raw)
        }.getOrDefault(emptyMap())
    }

    private fun writePrefsStringMap(key: String, map: Map<String, String>) {
        val encoded = MeowmiSyncJson.encodeToString(stringMapSerializer, map)
        prefs.putString(key, encoded)
    }

    private fun readFingerprintStringMap(key: String): Map<String, String> {
        val raw = fingerprintPrefs.getString(key, null) ?: return emptyMap()
        return runCatching {
            MeowmiSyncJson.decodeFromString(stringMapSerializer, raw)
        }.getOrDefault(emptyMap())
    }

    private fun writeFingerprintStringMap(key: String, map: Map<String, String>) {
        val encoded = MeowmiSyncJson.encodeToString(stringMapSerializer, map)
        fingerprintPrefs.putString(key, encoded)
    }

    private fun readFingerprintMap(key: String): Map<String, SyncStateFingerprint> {
        val raw = fingerprintPrefs.getString(key, null) ?: return emptyMap()
        return runCatching {
            MeowmiSyncJson.decodeFromString(fingerprintMapSerializer, raw)
        }.getOrDefault(emptyMap())
    }

    private fun writeFingerprintMap(key: String, map: Map<String, SyncStateFingerprint>) {
        val encoded = MeowmiSyncJson.encodeToString(fingerprintMapSerializer, map)
        fingerprintPrefs.putString(key, encoded)
    }

    companion object {
        internal const val KEY_DEVICE_ID = "device_id"
        internal const val KEY_DEVICE_FINGERPRINT = "device_fingerprint"
        private const val KEY_IS_SIGNED_IN = "is_signed_in"
        private const val KEY_ACCOUNT_EMAIL = "account_email"
        private const val KEY_ACCOUNT_DISPLAY_NAME = "account_display_name"
        private const val KEY_LAST_SYNCED_AT = "last_synced_at"
        private const val KEY_AUTO_SYNC_ENABLED = "auto_sync_enabled"
        internal const val KEY_AUTO_SYNC_INTERVAL_HOURS = "auto_sync_interval_hours"
        internal const val KEY_AUTO_SYNC_INTERVAL_MINUTES = "auto_sync_interval_minutes"
        private const val KEY_AUTO_SYNC_ON_OPEN = "auto_sync_on_open"
        private const val KEY_SYNC_LIBRARY_AND_PROGRESS = "sync_library_and_progress"
        private const val KEY_SYNC_SHELVES_AND_VAULT = "sync_shelves_and_vault"
        private const val KEY_SYNC_MULTI_SOURCE_LINKS = "sync_multi_source_links"
        private const val KEY_SYNC_PANEL_BOOKMARKS = "sync_panel_bookmarks"
        private const val KEY_BACKUP_DOWNLOADED_CHAPTERS = "backup_downloaded_chapters"
        internal const val KEY_CLOUD_DELETE_POLICY_VERSION = "cloud_delete_policy_version"
        internal const val KEY_DELETE_DRIVE_BACKUP_ON_LOCAL_DELETE = "delete_drive_backup_on_local_delete"
        private const val KEY_BACKUP_WIFI_ONLY = "backup_wifi_only"
        private const val KEY_HAS_DRIVE_FILE_ACCESS = "has_drive_file_access"
        private const val KEY_LAST_DRIVE_FILE_ID = "last_drive_file_id"
        private const val KEY_OLD_WRITER_WARNING = "old_writer_warning"
        private const val KEY_ACCOUNT_DEVICE_FILE_IDS = "account_device_file_ids"
        private const val KEY_LEGACY_SYNC_FILE_FINGERPRINTS = "legacy_sync_file_fingerprints"
        private const val KEY_LEGACY_SYNC_FILE_INITIALIZED = "legacy_sync_file_initialized"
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
