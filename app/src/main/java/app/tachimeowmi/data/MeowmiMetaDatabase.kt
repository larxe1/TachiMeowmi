package app.tachimeowmi.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

data class PanelBookmarkRecord(
    val bookmarkId: Long,
    val mangaId: Long,
    val chapterId: Long,
    val pageIndex: Int,
    val note: String?,
    val createdAt: Long,
    val snapshotPath: String? = null,
    val mangaTitle: String? = null,
    val chapterTitle: String? = null,
)

enum class SyncEntityType {
    MANGA,
    CATEGORY,
    UNIFIED_WORK,
    PANEL_BOOKMARK,
    EXTENSION_REPO,
    EXTENSION,
}

data class SyncTombstoneRecord(
    val entityType: SyncEntityType,
    val entityKey: String,
    val deletedAt: Long,
)

data class SyncSnapshotRecord(
    val entityType: SyncEntityType,
    val entityKey: String,
    val updatedAt: Long,
)

data class DriveChapterBackupRecord(
    val chapterHash: String,
    val mangaKey: String,
    val chapterUrl: String,
    val driveFileId: String,
    val folderId: String,
    val fileName: String,
    val sizeBytes: Long,
    val uploadedAt: Long,
)

data class DriveTrashIntentRecord(
    val intentId: String,
    val accountEmail: String,
    val status: String,
    val createdAt: Long,
    val completedAt: Long? = null,
)

data class DriveTrashIntentItemRecord(
    val intentId: String,
    val driveFileId: String,
    val chapterHash: String,
    val mangaKey: String,
    val status: String,
    val errorMessage: String? = null,
)

internal interface MeowmiMetaStore {
    fun getAllShelfCategoryMeta(): Map<Long, ShelfCategoryMeta>
    fun upsertShelfCategoryMeta(meta: ShelfCategoryMeta)
    fun deleteShelfCategoryMeta(categoryId: Long)

    fun getAllWorks(): Map<Long, UnifiedWork>
    fun getWorkById(workId: Long): UnifiedWork?
    fun getWorkByMangaId(mangaId: Long): UnifiedWork?
    fun createWork(
        primaryMangaId: Long,
        primarySourceId: Long,
        downloadMode: DownloadMode,
        checkAllSources: Boolean,
        now: Long,
    ): UnifiedWork
    fun upsertWorkSourceLink(link: WorkSourceLink)
    fun deleteWorkSourceLink(workId: Long, mangaId: Long)
    fun deleteWork(workId: Long)
    fun updateWorkPrimaryAndPriorities(
        workId: Long,
        primaryMangaId: Long,
        orderedMangaIds: List<Long>,
        now: Long,
    )
    fun updateWorkDownloadMode(workId: Long, mode: DownloadMode, now: Long)
    fun updateWorkCheckAllSources(workId: Long, enabled: Boolean, now: Long)
    fun touchWork(workId: Long, now: Long)

    fun getAllSourceHealth(): Map<Long, SourceHealthRecord>
    fun upsertSourceHealth(record: SourceHealthRecord)

    fun getPanelBookmarks(mangaId: Long): List<PanelBookmarkRecord>
    fun getAllPanelBookmarks(): List<PanelBookmarkRecord>
    fun insertPanelBookmark(
        mangaId: Long,
        chapterId: Long,
        pageIndex: Int,
        note: String?,
        createdAt: Long,
        snapshotPath: String? = null,
        mangaTitle: String? = null,
        chapterTitle: String? = null,
    ): Long
    fun updatePanelBookmarkSnapshotPath(bookmarkId: Long, snapshotPath: String)
    fun deletePanelBookmark(bookmarkId: Long)

    fun getWorkUpdatedAtMap(): Map<Long, Long>
    fun getSyncTombstones(entityType: SyncEntityType? = null): List<SyncTombstoneRecord>
    fun upsertSyncTombstone(record: SyncTombstoneRecord)
    fun upsertSyncTombstones(records: List<SyncTombstoneRecord>)
    fun deleteSyncTombstone(entityType: SyncEntityType, entityKey: String)
    fun replaceSyncTombstones(records: List<SyncTombstoneRecord>)
    fun clearSyncTombstones()
    fun getSyncSnapshots(entityType: SyncEntityType? = null): List<SyncSnapshotRecord>
    fun upsertSyncSnapshots(records: List<SyncSnapshotRecord>)
    fun replaceSyncSnapshots(entityType: SyncEntityType, records: List<SyncSnapshotRecord>)
    fun clearSyncMetadata()

    fun upsertDriveChapterBackup(record: DriveChapterBackupRecord)
    fun getDriveChapterBackup(chapterHash: String): DriveChapterBackupRecord?
    fun getAllDriveChapterBackups(): List<DriveChapterBackupRecord>
    fun deleteDriveChapterBackup(chapterHash: String)
    fun countDriveChapterBackups(): Int

    fun createDriveTrashIntent(intent: DriveTrashIntentRecord, items: List<DriveTrashIntentItemRecord>)
    fun getDriveTrashIntent(intentId: String): DriveTrashIntentRecord?
    fun getDriveTrashIntentItems(intentId: String): List<DriveTrashIntentItemRecord>
    fun updateDriveTrashIntentItemStatus(
        intentId: String,
        driveFileId: String,
        status: String,
        errorMessage: String?,
    )
    fun markTrashItemTrashedAndDeleteBackup(
        intentId: String,
        driveFileId: String,
        chapterHash: String,
        errorMessage: String? = null,
    )
    fun completeDriveTrashIntent(intentId: String, status: String, completedAt: Long)
}

/**
 * Standalone side-table metadata store backed by `meowmi_meta.db` (SQLite WAL mode) with zero
 * modifications to Mihon's `tachiyomi.db` or SQLDelight schemas.
 */
class MeowmiMetaDatabase internal constructor(
    private val store: MeowmiMetaStore,
) {
    constructor(context: Context) : this(SqliteMeowmiMetaStore(context.applicationContext))

    private val lock = Any()

    fun getAllShelfCategoryMeta(): Map<Long, ShelfCategoryMeta> = synchronized(lock) {
        store.getAllShelfCategoryMeta()
    }

    fun upsertShelfCategoryMeta(meta: ShelfCategoryMeta) = synchronized(lock) {
        store.upsertShelfCategoryMeta(meta)
    }

    fun deleteShelfCategoryMeta(categoryId: Long) = synchronized(lock) {
        store.deleteShelfCategoryMeta(categoryId)
    }

    fun getAllWorks(): Map<Long, UnifiedWork> = synchronized(lock) {
        store.getAllWorks()
    }

    fun getWorkById(workId: Long): UnifiedWork? = synchronized(lock) {
        store.getWorkById(workId)
    }

    fun getWorkByMangaId(mangaId: Long): UnifiedWork? = synchronized(lock) {
        store.getWorkByMangaId(mangaId)
    }

    fun createWork(
        primaryMangaId: Long,
        primarySourceId: Long,
        downloadMode: DownloadMode = DownloadMode.WATERFALL_FAILOVER,
        checkAllSources: Boolean = false,
        now: Long = System.currentTimeMillis(),
    ): UnifiedWork = synchronized(lock) {
        store.createWork(
            primaryMangaId = primaryMangaId,
            primarySourceId = primarySourceId,
            downloadMode = downloadMode,
            checkAllSources = checkAllSources,
            now = now,
        )
    }

    fun upsertWorkSourceLink(link: WorkSourceLink) = synchronized(lock) {
        store.upsertWorkSourceLink(link)
    }

    fun deleteWorkSourceLink(workId: Long, mangaId: Long) = synchronized(lock) {
        store.deleteWorkSourceLink(workId, mangaId)
    }

    fun deleteWork(workId: Long) = synchronized(lock) {
        store.deleteWork(workId)
    }

    fun updateWorkPrimaryAndPriorities(
        workId: Long,
        primaryMangaId: Long,
        orderedMangaIds: List<Long>,
        now: Long = System.currentTimeMillis(),
    ) = synchronized(lock) {
        store.updateWorkPrimaryAndPriorities(workId, primaryMangaId, orderedMangaIds, now)
    }

    fun updateWorkDownloadMode(
        workId: Long,
        mode: DownloadMode,
        now: Long = System.currentTimeMillis(),
    ) = synchronized(lock) {
        store.updateWorkDownloadMode(workId, mode, now)
    }

    fun updateWorkCheckAllSources(
        workId: Long,
        enabled: Boolean,
        now: Long = System.currentTimeMillis(),
    ) = synchronized(lock) {
        store.updateWorkCheckAllSources(workId, enabled, now)
    }

    /** Records when the links of a work last changed, and changes nothing else about it. */
    fun touchWork(
        workId: Long,
        now: Long = System.currentTimeMillis(),
    ) = synchronized(lock) {
        store.touchWork(workId, now)
    }

    fun getAllSourceHealth(): Map<Long, SourceHealthRecord> = synchronized(lock) {
        store.getAllSourceHealth()
    }

    fun upsertSourceHealth(record: SourceHealthRecord) = synchronized(lock) {
        store.upsertSourceHealth(record)
    }

    fun getPanelBookmarks(mangaId: Long): List<PanelBookmarkRecord> = synchronized(lock) {
        store.getPanelBookmarks(mangaId)
    }

    fun getAllPanelBookmarks(): List<PanelBookmarkRecord> = synchronized(lock) {
        store.getAllPanelBookmarks()
    }

    fun insertPanelBookmark(
        mangaId: Long,
        chapterId: Long,
        pageIndex: Int,
        note: String? = null,
        createdAt: Long = System.currentTimeMillis(),
        snapshotPath: String? = null,
        mangaTitle: String? = null,
        chapterTitle: String? = null,
    ): Long = synchronized(lock) {
        store.insertPanelBookmark(
            mangaId = mangaId,
            chapterId = chapterId,
            pageIndex = pageIndex,
            note = note,
            createdAt = createdAt,
            snapshotPath = snapshotPath,
            mangaTitle = mangaTitle,
            chapterTitle = chapterTitle,
        )
    }

    fun updatePanelBookmarkSnapshotPath(bookmarkId: Long, snapshotPath: String) = synchronized(lock) {
        store.updatePanelBookmarkSnapshotPath(bookmarkId, snapshotPath)
    }

    fun deletePanelBookmark(bookmarkId: Long) = synchronized(lock) {
        store.deletePanelBookmark(bookmarkId)
    }

    fun getWorkUpdatedAtMap(): Map<Long, Long> = synchronized(lock) {
        store.getWorkUpdatedAtMap()
    }

    fun getSyncTombstones(entityType: SyncEntityType? = null): List<SyncTombstoneRecord> = synchronized(lock) {
        store.getSyncTombstones(entityType)
    }

    fun upsertSyncTombstone(record: SyncTombstoneRecord) = synchronized(lock) {
        store.upsertSyncTombstone(record)
    }

    fun upsertSyncTombstones(records: List<SyncTombstoneRecord>) = synchronized(lock) {
        store.upsertSyncTombstones(records)
    }

    fun deleteSyncTombstone(entityType: SyncEntityType, entityKey: String) = synchronized(lock) {
        store.deleteSyncTombstone(entityType, entityKey)
    }

    fun replaceSyncTombstones(records: List<SyncTombstoneRecord>) = synchronized(lock) {
        store.replaceSyncTombstones(records)
    }

    fun clearSyncTombstones() = synchronized(lock) {
        store.clearSyncTombstones()
    }

    fun clearAllSyncTombstones() = clearSyncTombstones()

    fun getSyncSnapshots(entityType: SyncEntityType? = null): List<SyncSnapshotRecord> = synchronized(lock) {
        store.getSyncSnapshots(entityType)
    }

    fun upsertSyncSnapshots(records: List<SyncSnapshotRecord>) = synchronized(lock) {
        store.upsertSyncSnapshots(records)
    }

    fun replaceSyncSnapshots(entityType: SyncEntityType, records: List<SyncSnapshotRecord>) = synchronized(lock) {
        store.replaceSyncSnapshots(entityType, records)
    }

    fun clearSyncMetadata() = synchronized(lock) {
        store.clearSyncMetadata()
    }

    fun clearAllSyncMetadata() = clearSyncMetadata()

    fun upsertDriveChapterBackup(record: DriveChapterBackupRecord) = synchronized(lock) {
        store.upsertDriveChapterBackup(record)
    }

    fun getDriveChapterBackup(chapterHash: String): DriveChapterBackupRecord? = synchronized(lock) {
        store.getDriveChapterBackup(chapterHash)
    }

    fun getAllDriveChapterBackups(): List<DriveChapterBackupRecord> = synchronized(lock) {
        store.getAllDriveChapterBackups()
    }

    fun deleteDriveChapterBackup(chapterHash: String) = synchronized(lock) {
        store.deleteDriveChapterBackup(chapterHash)
    }

    fun countDriveChapterBackups(): Int = synchronized(lock) {
        store.countDriveChapterBackups()
    }

    fun createDriveTrashIntent(
        intent: DriveTrashIntentRecord,
        items: List<DriveTrashIntentItemRecord>,
    ) = synchronized(lock) {
        store.createDriveTrashIntent(intent, items)
    }

    fun getDriveTrashIntent(intentId: String): DriveTrashIntentRecord? = synchronized(lock) {
        store.getDriveTrashIntent(intentId)
    }

    fun getDriveTrashIntentItems(intentId: String): List<DriveTrashIntentItemRecord> = synchronized(lock) {
        store.getDriveTrashIntentItems(intentId)
    }

    fun updateDriveTrashIntentItemStatus(
        intentId: String,
        driveFileId: String,
        status: String,
        errorMessage: String? = null,
    ) = synchronized(lock) {
        store.updateDriveTrashIntentItemStatus(intentId, driveFileId, status, errorMessage)
    }

    fun markTrashItemTrashedAndDeleteBackup(
        intentId: String,
        driveFileId: String,
        chapterHash: String,
        errorMessage: String? = null,
    ) = synchronized(lock) {
        store.markTrashItemTrashedAndDeleteBackup(intentId, driveFileId, chapterHash, errorMessage)
    }

    fun completeDriveTrashIntent(
        intentId: String,
        status: String,
        completedAt: Long = System.currentTimeMillis(),
    ) = synchronized(lock) {
        store.completeDriveTrashIntent(intentId, status, completedAt)
    }

    companion object {
        const val DATABASE_NAME = "meowmi_meta.db"
        const val DATABASE_VERSION = 5

        const val TRASH_INTENT_STATUS_PENDING = "PENDING"
        const val TRASH_INTENT_STATUS_COMPLETED = "COMPLETED"
        const val TRASH_INTENT_STATUS_PARTIAL = "PARTIAL"
        const val TRASH_INTENT_STATUS_DENIED = "DENIED"
        const val TRASH_INTENT_STATUS_FAILED = "FAILED"

        const val TRASH_ITEM_STATUS_PENDING = "PENDING"
        const val TRASH_ITEM_STATUS_TRASHED = "TRASHED"
        const val TRASH_ITEM_STATUS_DENIED = "DENIED"
        const val TRASH_ITEM_STATUS_FAILED = "FAILED"

        internal fun createInMemory(): MeowmiMetaDatabase = MeowmiMetaDatabase(InMemoryMeowmiMetaStore())
    }
}

private class SqliteMeowmiMetaStore(
    context: Context,
) : SQLiteOpenHelper(
    context,
    MeowmiMetaDatabase.DATABASE_NAME,
    null,
    MeowmiMetaDatabase.DATABASE_VERSION,
),
    MeowmiMetaStore {

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.enableWriteAheadLogging()
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS meowmi_shelf_category (
                category_id INTEGER PRIMARY KEY NOT NULL,
                shelf_kind TEXT NOT NULL,
                is_hidden_vault INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS meowmi_work (
                work_id INTEGER PRIMARY KEY AUTOINCREMENT,
                primary_manga_id INTEGER NOT NULL UNIQUE,
                download_mode TEXT NOT NULL DEFAULT 'WATERFALL_FAILOVER',
                check_all_sources INTEGER NOT NULL DEFAULT 0,
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS meowmi_work_source (
                work_id INTEGER NOT NULL,
                manga_id INTEGER NOT NULL UNIQUE,
                source_id INTEGER NOT NULL,
                priority INTEGER NOT NULL,
                PRIMARY KEY (work_id, manga_id),
                FOREIGN KEY (work_id) REFERENCES meowmi_work(work_id) ON DELETE CASCADE
            )
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE INDEX IF NOT EXISTS idx_meowmi_work_source_work_priority
            ON meowmi_work_source(work_id, priority)
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS meowmi_source_health (
                source_id INTEGER PRIMARY KEY NOT NULL,
                status TEXT NOT NULL,
                consecutive_failures INTEGER NOT NULL DEFAULT 0,
                last_error TEXT,
                avg_speed_kbps INTEGER NOT NULL DEFAULT 0,
                last_checked_at INTEGER NOT NULL DEFAULT 0,
                last_success_at INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS meowmi_panel_bookmark (
                bookmark_id INTEGER PRIMARY KEY AUTOINCREMENT,
                manga_id INTEGER NOT NULL,
                chapter_id INTEGER NOT NULL,
                page_index INTEGER NOT NULL,
                note TEXT,
                created_at INTEGER NOT NULL,
                snapshot_path TEXT,
                manga_title TEXT,
                chapter_title TEXT
            )
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE INDEX IF NOT EXISTS idx_meowmi_panel_bookmark_manga
            ON meowmi_panel_bookmark(manga_id, created_at)
            """.trimIndent(),
        )
        createSyncTablesV3(db)
        createDriveChapterBackupTableV4(db)
        createDriveTrashIntentTablesV5(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            addColumnIfMissing(db, "meowmi_panel_bookmark", "snapshot_path", "TEXT")
            addColumnIfMissing(db, "meowmi_panel_bookmark", "manga_title", "TEXT")
            addColumnIfMissing(db, "meowmi_panel_bookmark", "chapter_title", "TEXT")
        }
        if (oldVersion < 3) {
            createSyncTablesV3(db)
        }
        if (oldVersion < 4) {
            createDriveChapterBackupTableV4(db)
        }
        if (oldVersion < 5) {
            createDriveTrashIntentTablesV5(db)
        }
    }

    private fun createDriveTrashIntentTablesV5(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS drive_trash_intents (
                intent_id TEXT PRIMARY KEY,
                account_email TEXT NOT NULL,
                status TEXT NOT NULL,
                created_at INTEGER NOT NULL,
                completed_at INTEGER
            )
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS drive_trash_intent_items (
                intent_id TEXT NOT NULL,
                drive_file_id TEXT NOT NULL,
                chapter_hash TEXT NOT NULL,
                manga_key TEXT NOT NULL,
                status TEXT NOT NULL,
                error_message TEXT,
                PRIMARY KEY (intent_id, drive_file_id)
            )
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE INDEX IF NOT EXISTS idx_drive_trash_intent_items_intent_id
            ON drive_trash_intent_items(intent_id)
            """.trimIndent(),
        )
    }

    private fun createDriveChapterBackupTableV4(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS drive_chapter_backups (
                chapter_hash TEXT PRIMARY KEY,
                manga_key TEXT NOT NULL,
                chapter_url TEXT NOT NULL,
                drive_file_id TEXT NOT NULL,
                folder_id TEXT NOT NULL,
                file_name TEXT NOT NULL,
                size_bytes INTEGER NOT NULL,
                uploaded_at INTEGER NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE INDEX IF NOT EXISTS idx_drive_chapter_backups_manga_key
            ON drive_chapter_backups(manga_key)
            """.trimIndent(),
        )
    }

    private fun createSyncTablesV3(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS meowmi_sync_tombstone (
                entity_type TEXT NOT NULL,
                entity_key TEXT NOT NULL,
                deleted_at INTEGER NOT NULL,
                PRIMARY KEY (entity_type, entity_key)
            )
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS meowmi_sync_snapshot (
                entity_type TEXT NOT NULL,
                entity_key TEXT NOT NULL,
                updated_at INTEGER NOT NULL,
                PRIMARY KEY (entity_type, entity_key)
            )
            """.trimIndent(),
        )
    }

    private fun addColumnIfMissing(
        db: SQLiteDatabase,
        table: String,
        column: String,
        columnType: String,
    ) {
        val existingColumns = mutableSetOf<String>()
        db.rawQuery("PRAGMA table_info($table)", null).use { cursor ->
            val nameIndex = cursor.getColumnIndex("name")
            while (cursor.moveToNext()) {
                if (nameIndex >= 0) {
                    existingColumns.add(cursor.getString(nameIndex))
                }
            }
        }
        if (column !in existingColumns) {
            db.execSQL("ALTER TABLE $table ADD COLUMN $column $columnType")
        }
    }

    override fun getAllShelfCategoryMeta(): Map<Long, ShelfCategoryMeta> {
        val result = LinkedHashMap<Long, ShelfCategoryMeta>()
        readableDatabase.rawQuery(
            "SELECT category_id, shelf_kind, is_hidden_vault FROM meowmi_shelf_category",
            null,
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val categoryId = cursor.getLong(0)
                val shelfKind = parseShelfKind(cursor.getString(1))
                val isHidden = cursor.getInt(2) != 0
                result[categoryId] = ShelfCategoryMeta(
                    categoryId = categoryId,
                    shelfKind = shelfKind,
                    isHiddenVault = isHidden,
                )
            }
        }
        return result
    }

    override fun upsertShelfCategoryMeta(meta: ShelfCategoryMeta) {
        val values = ContentValues().apply {
            put("category_id", meta.categoryId)
            put("shelf_kind", meta.shelfKind.name)
            put("is_hidden_vault", if (meta.isHiddenVault) 1 else 0)
        }
        writableDatabase.insertWithOnConflict(
            "meowmi_shelf_category",
            null,
            values,
            SQLiteDatabase.CONFLICT_REPLACE,
        )
    }

    override fun deleteShelfCategoryMeta(categoryId: Long) {
        writableDatabase.delete(
            "meowmi_shelf_category",
            "category_id = ?",
            arrayOf(categoryId.toString()),
        )
    }

    override fun getAllWorks(): Map<Long, UnifiedWork> {
        val db = readableDatabase
        val linksByWorkId = LinkedHashMap<Long, MutableList<WorkSourceLink>>()
        db.rawQuery(
            "SELECT work_id, manga_id, source_id, priority FROM meowmi_work_source ORDER BY work_id ASC, priority ASC",
            null,
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val link = WorkSourceLink(
                    workId = cursor.getLong(0),
                    mangaId = cursor.getLong(1),
                    sourceId = cursor.getLong(2),
                    priority = cursor.getInt(3),
                )
                linksByWorkId.getOrPut(link.workId) { mutableListOf() }.add(link)
            }
        }

        val works = LinkedHashMap<Long, UnifiedWork>()
        db.rawQuery(
            "SELECT work_id, primary_manga_id, download_mode, check_all_sources FROM meowmi_work",
            null,
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val workId = cursor.getLong(0)
                works[workId] = UnifiedWork(
                    workId = workId,
                    primaryMangaId = cursor.getLong(1),
                    downloadMode = parseDownloadMode(cursor.getString(2)),
                    checkAllSources = cursor.getInt(3) != 0,
                    sources = linksByWorkId[workId].orEmpty(),
                )
            }
        }
        return works
    }

    override fun getWorkById(workId: Long): UnifiedWork? {
        val db = readableDatabase
        var primaryMangaId: Long? = null
        var downloadMode = DownloadMode.WATERFALL_FAILOVER
        var checkAllSources = false

        db.rawQuery(
            "SELECT primary_manga_id, download_mode, check_all_sources FROM meowmi_work WHERE work_id = ?",
            arrayOf(workId.toString()),
        ).use { cursor ->
            if (cursor.moveToFirst()) {
                primaryMangaId = cursor.getLong(0)
                downloadMode = parseDownloadMode(cursor.getString(1))
                checkAllSources = cursor.getInt(2) != 0
            }
        }

        val resolvedPrimary = primaryMangaId ?: return null
        val sources = mutableListOf<WorkSourceLink>()
        db.rawQuery(
            "SELECT manga_id, source_id, priority FROM meowmi_work_source WHERE work_id = ? ORDER BY priority ASC",
            arrayOf(workId.toString()),
        ).use { cursor ->
            while (cursor.moveToNext()) {
                sources.add(
                    WorkSourceLink(
                        workId = workId,
                        mangaId = cursor.getLong(0),
                        sourceId = cursor.getLong(1),
                        priority = cursor.getInt(2),
                    ),
                )
            }
        }

        return UnifiedWork(
            workId = workId,
            primaryMangaId = resolvedPrimary,
            downloadMode = downloadMode,
            checkAllSources = checkAllSources,
            sources = sources,
        )
    }

    override fun getWorkByMangaId(mangaId: Long): UnifiedWork? {
        var workId: Long? = null
        readableDatabase.rawQuery(
            "SELECT work_id FROM meowmi_work_source WHERE manga_id = ? LIMIT 1",
            arrayOf(mangaId.toString()),
        ).use { cursor ->
            if (cursor.moveToFirst()) {
                workId = cursor.getLong(0)
            }
        }
        val resolvedWorkId = workId ?: run {
            readableDatabase.rawQuery(
                "SELECT work_id FROM meowmi_work WHERE primary_manga_id = ? LIMIT 1",
                arrayOf(mangaId.toString()),
            ).use { cursor ->
                if (cursor.moveToFirst()) {
                    workId = cursor.getLong(0)
                }
            }
            workId
        } ?: return null

        return getWorkById(resolvedWorkId)
    }

    override fun createWork(
        primaryMangaId: Long,
        primarySourceId: Long,
        downloadMode: DownloadMode,
        checkAllSources: Boolean,
        now: Long,
    ): UnifiedWork {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val workValues = ContentValues().apply {
                put("primary_manga_id", primaryMangaId)
                put("download_mode", downloadMode.name)
                put("check_all_sources", if (checkAllSources) 1 else 0)
                put("created_at", now)
                put("updated_at", now)
            }
            val workId = db.insertOrThrow("meowmi_work", null, workValues)

            val linkValues = ContentValues().apply {
                put("work_id", workId)
                put("manga_id", primaryMangaId)
                put("source_id", primarySourceId)
                put("priority", 0)
            }
            db.insertWithOnConflict(
                "meowmi_work_source",
                null,
                linkValues,
                SQLiteDatabase.CONFLICT_REPLACE,
            )

            db.setTransactionSuccessful()
            return UnifiedWork(
                workId = workId,
                primaryMangaId = primaryMangaId,
                downloadMode = downloadMode,
                checkAllSources = checkAllSources,
                sources = listOf(
                    WorkSourceLink(
                        workId = workId,
                        mangaId = primaryMangaId,
                        sourceId = primarySourceId,
                        priority = 0,
                    ),
                ),
            )
        } finally {
            db.endTransaction()
        }
    }

    override fun upsertWorkSourceLink(link: WorkSourceLink) {
        val values = ContentValues().apply {
            put("work_id", link.workId)
            put("manga_id", link.mangaId)
            put("source_id", link.sourceId)
            put("priority", link.priority)
        }
        writableDatabase.insertWithOnConflict(
            "meowmi_work_source",
            null,
            values,
            SQLiteDatabase.CONFLICT_REPLACE,
        )
    }

    override fun deleteWorkSourceLink(workId: Long, mangaId: Long) {
        writableDatabase.delete(
            "meowmi_work_source",
            "work_id = ? AND manga_id = ?",
            arrayOf(workId.toString(), mangaId.toString()),
        )
    }

    override fun deleteWork(workId: Long) {
        writableDatabase.delete(
            "meowmi_work",
            "work_id = ?",
            arrayOf(workId.toString()),
        )
    }

    override fun updateWorkPrimaryAndPriorities(
        workId: Long,
        primaryMangaId: Long,
        orderedMangaIds: List<Long>,
        now: Long,
    ) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val workValues = ContentValues().apply {
                put("primary_manga_id", primaryMangaId)
                put("updated_at", now)
            }
            db.update(
                "meowmi_work",
                workValues,
                "work_id = ?",
                arrayOf(workId.toString()),
            )
            orderedMangaIds.forEachIndexed { index, mangaId ->
                val linkValues = ContentValues().apply {
                    put("priority", index)
                }
                db.update(
                    "meowmi_work_source",
                    linkValues,
                    "work_id = ? AND manga_id = ?",
                    arrayOf(workId.toString(), mangaId.toString()),
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    override fun updateWorkDownloadMode(workId: Long, mode: DownloadMode, now: Long) {
        val values = ContentValues().apply {
            put("download_mode", mode.name)
            put("updated_at", now)
        }
        writableDatabase.update(
            "meowmi_work",
            values,
            "work_id = ?",
            arrayOf(workId.toString()),
        )
    }

    override fun updateWorkCheckAllSources(workId: Long, enabled: Boolean, now: Long) {
        val values = ContentValues().apply {
            put("check_all_sources", if (enabled) 1 else 0)
            put("updated_at", now)
        }
        writableDatabase.update(
            "meowmi_work",
            values,
            "work_id = ?",
            arrayOf(workId.toString()),
        )
    }

    override fun touchWork(workId: Long, now: Long) {
        val values = ContentValues().apply {
            put("updated_at", now)
        }
        writableDatabase.update(
            "meowmi_work",
            values,
            "work_id = ?",
            arrayOf(workId.toString()),
        )
    }

    override fun getAllSourceHealth(): Map<Long, SourceHealthRecord> {
        val result = LinkedHashMap<Long, SourceHealthRecord>()
        readableDatabase.rawQuery(
            """
            SELECT source_id, status, consecutive_failures, last_error,
                   avg_speed_kbps, last_checked_at, last_success_at
            FROM meowmi_source_health
            """.trimIndent(),
            null,
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val sourceId = cursor.getLong(0)
                result[sourceId] = SourceHealthRecord(
                    sourceId = sourceId,
                    status = parseSourceHealthStatus(cursor.getString(1)),
                    consecutiveFailures = cursor.getInt(2),
                    lastError = if (cursor.isNull(3)) null else cursor.getString(3),
                    avgSpeedKbps = cursor.getInt(4),
                    lastCheckedAt = cursor.getLong(5),
                    lastSuccessAt = cursor.getLong(6),
                )
            }
        }
        return result
    }

    override fun upsertSourceHealth(record: SourceHealthRecord) {
        val values = ContentValues().apply {
            put("source_id", record.sourceId)
            put("status", record.status.name)
            put("consecutive_failures", record.consecutiveFailures)
            put("last_error", record.lastError)
            put("avg_speed_kbps", record.avgSpeedKbps)
            put("last_checked_at", record.lastCheckedAt)
            put("last_success_at", record.lastSuccessAt)
        }
        writableDatabase.insertWithOnConflict(
            "meowmi_source_health",
            null,
            values,
            SQLiteDatabase.CONFLICT_REPLACE,
        )
    }

    override fun getPanelBookmarks(mangaId: Long): List<PanelBookmarkRecord> {
        val result = mutableListOf<PanelBookmarkRecord>()
        readableDatabase.rawQuery(
            """
            SELECT bookmark_id, manga_id, chapter_id, page_index, note, created_at,
                   snapshot_path, manga_title, chapter_title
            FROM meowmi_panel_bookmark
            WHERE manga_id = ?
            ORDER BY created_at DESC, bookmark_id DESC
            """.trimIndent(),
            arrayOf(mangaId.toString()),
        ).use { cursor ->
            while (cursor.moveToNext()) {
                result.add(readPanelBookmark(cursor))
            }
        }
        return result
    }

    override fun getAllPanelBookmarks(): List<PanelBookmarkRecord> {
        val result = mutableListOf<PanelBookmarkRecord>()
        readableDatabase.rawQuery(
            """
            SELECT bookmark_id, manga_id, chapter_id, page_index, note, created_at,
                   snapshot_path, manga_title, chapter_title
            FROM meowmi_panel_bookmark
            ORDER BY created_at DESC, bookmark_id DESC
            """.trimIndent(),
            null,
        ).use { cursor ->
            while (cursor.moveToNext()) {
                result.add(readPanelBookmark(cursor))
            }
        }
        return result
    }

    private fun readPanelBookmark(cursor: android.database.Cursor): PanelBookmarkRecord {
        return PanelBookmarkRecord(
            bookmarkId = cursor.getLong(0),
            mangaId = cursor.getLong(1),
            chapterId = cursor.getLong(2),
            pageIndex = cursor.getInt(3),
            note = if (cursor.isNull(4)) null else cursor.getString(4),
            createdAt = cursor.getLong(5),
            snapshotPath = if (cursor.isNull(6)) null else cursor.getString(6),
            mangaTitle = if (cursor.isNull(7)) null else cursor.getString(7),
            chapterTitle = if (cursor.isNull(8)) null else cursor.getString(8),
        )
    }

    override fun insertPanelBookmark(
        mangaId: Long,
        chapterId: Long,
        pageIndex: Int,
        note: String?,
        createdAt: Long,
        snapshotPath: String?,
        mangaTitle: String?,
        chapterTitle: String?,
    ): Long {
        val values = ContentValues().apply {
            put("manga_id", mangaId)
            put("chapter_id", chapterId)
            put("page_index", pageIndex)
            put("note", note)
            put("created_at", createdAt)
            put("snapshot_path", snapshotPath)
            put("manga_title", mangaTitle)
            put("chapter_title", chapterTitle)
        }
        return writableDatabase.insertOrThrow("meowmi_panel_bookmark", null, values)
    }

    override fun updatePanelBookmarkSnapshotPath(bookmarkId: Long, snapshotPath: String) {
        val values = ContentValues().apply {
            put("snapshot_path", snapshotPath)
        }
        writableDatabase.update(
            "meowmi_panel_bookmark",
            values,
            "bookmark_id = ?",
            arrayOf(bookmarkId.toString()),
        )
    }

    override fun deletePanelBookmark(bookmarkId: Long) {
        writableDatabase.delete(
            "meowmi_panel_bookmark",
            "bookmark_id = ?",
            arrayOf(bookmarkId.toString()),
        )
    }

    override fun getWorkUpdatedAtMap(): Map<Long, Long> {
        val result = LinkedHashMap<Long, Long>()
        readableDatabase.rawQuery(
            "SELECT work_id, updated_at FROM meowmi_work",
            null,
        ).use { cursor ->
            while (cursor.moveToNext()) {
                result[cursor.getLong(0)] = cursor.getLong(1)
            }
        }
        return result
    }

    override fun getSyncTombstones(entityType: SyncEntityType?): List<SyncTombstoneRecord> {
        val result = mutableListOf<SyncTombstoneRecord>()
        val sql = if (entityType == null) {
            "SELECT entity_type, entity_key, deleted_at FROM meowmi_sync_tombstone"
        } else {
            "SELECT entity_type, entity_key, deleted_at FROM meowmi_sync_tombstone WHERE entity_type = ?"
        }
        val args = entityType?.let { arrayOf(it.name) }
        readableDatabase.rawQuery(sql, args).use { cursor ->
            while (cursor.moveToNext()) {
                val parsedType = parseSyncEntityType(cursor.getString(0)) ?: continue
                result.add(
                    SyncTombstoneRecord(
                        entityType = parsedType,
                        entityKey = cursor.getString(1),
                        deletedAt = cursor.getLong(2),
                    ),
                )
            }
        }
        return result
    }

    override fun upsertSyncTombstone(record: SyncTombstoneRecord) {
        val values = ContentValues().apply {
            put("entity_type", record.entityType.name)
            put("entity_key", record.entityKey)
            put("deleted_at", record.deletedAt)
        }
        writableDatabase.insertWithOnConflict(
            "meowmi_sync_tombstone",
            null,
            values,
            SQLiteDatabase.CONFLICT_REPLACE,
        )
    }

    override fun upsertSyncTombstones(records: List<SyncTombstoneRecord>) {
        if (records.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (record in records) {
                val values = ContentValues().apply {
                    put("entity_type", record.entityType.name)
                    put("entity_key", record.entityKey)
                    put("deleted_at", record.deletedAt)
                }
                db.insertWithOnConflict(
                    "meowmi_sync_tombstone",
                    null,
                    values,
                    SQLiteDatabase.CONFLICT_REPLACE,
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    override fun deleteSyncTombstone(entityType: SyncEntityType, entityKey: String) {
        writableDatabase.delete(
            "meowmi_sync_tombstone",
            "entity_type = ? AND entity_key = ?",
            arrayOf(entityType.name, entityKey),
        )
    }

    override fun replaceSyncTombstones(records: List<SyncTombstoneRecord>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("meowmi_sync_tombstone", null, null)
            for (record in records) {
                val values = ContentValues().apply {
                    put("entity_type", record.entityType.name)
                    put("entity_key", record.entityKey)
                    put("deleted_at", record.deletedAt)
                }
                db.insertWithOnConflict(
                    "meowmi_sync_tombstone",
                    null,
                    values,
                    SQLiteDatabase.CONFLICT_REPLACE,
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    override fun clearSyncTombstones() {
        writableDatabase.delete("meowmi_sync_tombstone", null, null)
    }

    override fun getSyncSnapshots(entityType: SyncEntityType?): List<SyncSnapshotRecord> {
        val result = mutableListOf<SyncSnapshotRecord>()
        val sql = if (entityType == null) {
            "SELECT entity_type, entity_key, updated_at FROM meowmi_sync_snapshot"
        } else {
            "SELECT entity_type, entity_key, updated_at FROM meowmi_sync_snapshot WHERE entity_type = ?"
        }
        val args = entityType?.let { arrayOf(it.name) }
        readableDatabase.rawQuery(sql, args).use { cursor ->
            while (cursor.moveToNext()) {
                val parsedType = parseSyncEntityType(cursor.getString(0)) ?: continue
                result.add(
                    SyncSnapshotRecord(
                        entityType = parsedType,
                        entityKey = cursor.getString(1),
                        updatedAt = cursor.getLong(2),
                    ),
                )
            }
        }
        return result
    }

    override fun upsertSyncSnapshots(records: List<SyncSnapshotRecord>) {
        if (records.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (record in records) {
                val values = ContentValues().apply {
                    put("entity_type", record.entityType.name)
                    put("entity_key", record.entityKey)
                    put("updated_at", record.updatedAt)
                }
                db.insertWithOnConflict(
                    "meowmi_sync_snapshot",
                    null,
                    values,
                    SQLiteDatabase.CONFLICT_REPLACE,
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    override fun replaceSyncSnapshots(entityType: SyncEntityType, records: List<SyncSnapshotRecord>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete(
                "meowmi_sync_snapshot",
                "entity_type = ?",
                arrayOf(entityType.name),
            )
            for (record in records) {
                val values = ContentValues().apply {
                    put("entity_type", entityType.name)
                    put("entity_key", record.entityKey)
                    put("updated_at", record.updatedAt)
                }
                db.insertWithOnConflict(
                    "meowmi_sync_snapshot",
                    null,
                    values,
                    SQLiteDatabase.CONFLICT_REPLACE,
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    override fun clearSyncMetadata() {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("meowmi_sync_tombstone", null, null)
            db.delete("meowmi_sync_snapshot", null, null)
            db.delete("drive_chapter_backups", null, null)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    override fun upsertDriveChapterBackup(record: DriveChapterBackupRecord) {
        val values = ContentValues().apply {
            put("chapter_hash", record.chapterHash)
            put("manga_key", record.mangaKey)
            put("chapter_url", record.chapterUrl)
            put("drive_file_id", record.driveFileId)
            put("folder_id", record.folderId)
            put("file_name", record.fileName)
            put("size_bytes", record.sizeBytes)
            put("uploaded_at", record.uploadedAt)
        }
        writableDatabase.insertWithOnConflict(
            "drive_chapter_backups",
            null,
            values,
            SQLiteDatabase.CONFLICT_REPLACE,
        )
    }

    override fun getDriveChapterBackup(chapterHash: String): DriveChapterBackupRecord? {
        readableDatabase.rawQuery(
            """
            SELECT chapter_hash, manga_key, chapter_url, drive_file_id,
                   folder_id, file_name, size_bytes, uploaded_at
            FROM drive_chapter_backups
            WHERE chapter_hash = ?
            LIMIT 1
            """.trimIndent(),
            arrayOf(chapterHash),
        ).use { cursor ->
            if (cursor.moveToFirst()) {
                return readDriveChapterBackup(cursor)
            }
        }
        return null
    }

    override fun getAllDriveChapterBackups(): List<DriveChapterBackupRecord> {
        val result = mutableListOf<DriveChapterBackupRecord>()
        readableDatabase.rawQuery(
            """
            SELECT chapter_hash, manga_key, chapter_url, drive_file_id,
                   folder_id, file_name, size_bytes, uploaded_at
            FROM drive_chapter_backups
            ORDER BY uploaded_at DESC
            """.trimIndent(),
            null,
        ).use { cursor ->
            while (cursor.moveToNext()) {
                result.add(readDriveChapterBackup(cursor))
            }
        }
        return result
    }

    override fun deleteDriveChapterBackup(chapterHash: String) {
        writableDatabase.delete(
            "drive_chapter_backups",
            "chapter_hash = ?",
            arrayOf(chapterHash),
        )
    }

    override fun countDriveChapterBackups(): Int {
        readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM drive_chapter_backups",
            null,
        ).use { cursor ->
            if (cursor.moveToFirst()) {
                return cursor.getInt(0)
            }
        }
        return 0
    }

    override fun createDriveTrashIntent(
        intent: DriveTrashIntentRecord,
        items: List<DriveTrashIntentItemRecord>,
    ) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val intentValues = ContentValues().apply {
                put("intent_id", intent.intentId)
                put("account_email", intent.accountEmail)
                put("status", intent.status)
                put("created_at", intent.createdAt)
                if (intent.completedAt != null) {
                    put("completed_at", intent.completedAt)
                } else {
                    putNull("completed_at")
                }
            }
            db.insertWithOnConflict(
                "drive_trash_intents",
                null,
                intentValues,
                SQLiteDatabase.CONFLICT_REPLACE,
            )
            for (item in items) {
                val itemValues = ContentValues().apply {
                    put("intent_id", item.intentId)
                    put("drive_file_id", item.driveFileId)
                    put("chapter_hash", item.chapterHash)
                    put("manga_key", item.mangaKey)
                    put("status", item.status)
                    if (item.errorMessage != null) {
                        put("error_message", item.errorMessage)
                    } else {
                        putNull("error_message")
                    }
                }
                db.insertWithOnConflict(
                    "drive_trash_intent_items",
                    null,
                    itemValues,
                    SQLiteDatabase.CONFLICT_REPLACE,
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    override fun getDriveTrashIntent(intentId: String): DriveTrashIntentRecord? {
        readableDatabase.rawQuery(
            """
            SELECT intent_id, account_email, status, created_at, completed_at
            FROM drive_trash_intents
            WHERE intent_id = ?
            LIMIT 1
            """.trimIndent(),
            arrayOf(intentId),
        ).use { cursor ->
            if (cursor.moveToFirst()) {
                return DriveTrashIntentRecord(
                    intentId = cursor.getString(0),
                    accountEmail = cursor.getString(1),
                    status = cursor.getString(2),
                    createdAt = cursor.getLong(3),
                    completedAt = if (cursor.isNull(4)) null else cursor.getLong(4),
                )
            }
        }
        return null
    }

    override fun getDriveTrashIntentItems(intentId: String): List<DriveTrashIntentItemRecord> {
        val result = mutableListOf<DriveTrashIntentItemRecord>()
        readableDatabase.rawQuery(
            """
            SELECT intent_id, drive_file_id, chapter_hash, manga_key, status, error_message
            FROM drive_trash_intent_items
            WHERE intent_id = ?
            ORDER BY drive_file_id ASC
            """.trimIndent(),
            arrayOf(intentId),
        ).use { cursor ->
            while (cursor.moveToNext()) {
                result.add(
                    DriveTrashIntentItemRecord(
                        intentId = cursor.getString(0),
                        driveFileId = cursor.getString(1),
                        chapterHash = cursor.getString(2),
                        mangaKey = cursor.getString(3),
                        status = cursor.getString(4),
                        errorMessage = if (cursor.isNull(5)) null else cursor.getString(5),
                    ),
                )
            }
        }
        return result
    }

    override fun updateDriveTrashIntentItemStatus(
        intentId: String,
        driveFileId: String,
        status: String,
        errorMessage: String?,
    ) {
        val values = ContentValues().apply {
            put("status", status)
            if (errorMessage != null) {
                put("error_message", errorMessage)
            } else {
                putNull("error_message")
            }
        }
        writableDatabase.update(
            "drive_trash_intent_items",
            values,
            "intent_id = ? AND drive_file_id = ?",
            arrayOf(intentId, driveFileId),
        )
    }

    override fun markTrashItemTrashedAndDeleteBackup(
        intentId: String,
        driveFileId: String,
        chapterHash: String,
        errorMessage: String?,
    ) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val values = ContentValues().apply {
                put("status", MeowmiMetaDatabase.TRASH_ITEM_STATUS_TRASHED)
                if (errorMessage != null) {
                    put("error_message", errorMessage)
                } else {
                    putNull("error_message")
                }
            }
            db.update(
                "drive_trash_intent_items",
                values,
                "intent_id = ? AND drive_file_id = ?",
                arrayOf(intentId, driveFileId),
            )
            // Delete local backup record ONLY if it still points at the trashed drive_file_id.
            db.delete(
                "drive_chapter_backups",
                "chapter_hash = ? AND drive_file_id = ?",
                arrayOf(chapterHash, driveFileId),
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    override fun completeDriveTrashIntent(
        intentId: String,
        status: String,
        completedAt: Long,
    ) {
        val values = ContentValues().apply {
            put("status", status)
            put("completed_at", completedAt)
        }
        writableDatabase.update(
            "drive_trash_intents",
            values,
            "intent_id = ?",
            arrayOf(intentId),
        )
    }

    private fun readDriveChapterBackup(cursor: android.database.Cursor): DriveChapterBackupRecord {
        return DriveChapterBackupRecord(
            chapterHash = cursor.getString(0),
            mangaKey = cursor.getString(1),
            chapterUrl = cursor.getString(2),
            driveFileId = cursor.getString(3),
            folderId = cursor.getString(4),
            fileName = cursor.getString(5),
            sizeBytes = cursor.getLong(6),
            uploadedAt = cursor.getLong(7),
        )
    }

    private fun parseSyncEntityType(raw: String): SyncEntityType? {
        return SyncEntityType.entries.firstOrNull { it.name == raw }
    }

    private fun parseShelfKind(raw: String): ShelfKind {
        return ShelfKind.entries.firstOrNull { it.name == raw } ?: ShelfKind.COLLECTION
    }

    private fun parseDownloadMode(raw: String): DownloadMode {
        return DownloadMode.entries.firstOrNull { it.name == raw } ?: DownloadMode.WATERFALL_FAILOVER
    }

    private fun parseSourceHealthStatus(raw: String): SourceHealthStatus {
        return SourceHealthStatus.entries.firstOrNull { it.name == raw } ?: SourceHealthStatus.HEALTHY
    }
}

private class InMemoryMeowmiMetaStore : MeowmiMetaStore {
    private val shelfMeta = LinkedHashMap<Long, ShelfCategoryMeta>()
    private val works = LinkedHashMap<Long, UnifiedWork>()
    private val workUpdatedAt = LinkedHashMap<Long, Long>()
    private val sourceHealth = LinkedHashMap<Long, SourceHealthRecord>()
    private val panelBookmarks = LinkedHashMap<Long, PanelBookmarkRecord>()
    private val syncTombstones = LinkedHashMap<Pair<SyncEntityType, String>, SyncTombstoneRecord>()
    private val syncSnapshots = LinkedHashMap<Pair<SyncEntityType, String>, SyncSnapshotRecord>()
    private val driveChapterBackups = LinkedHashMap<String, DriveChapterBackupRecord>()
    private val driveTrashIntents = LinkedHashMap<String, DriveTrashIntentRecord>()
    private val driveTrashIntentItems =
        LinkedHashMap<Pair<String, String>, DriveTrashIntentItemRecord>()
    private var nextWorkId = 1L
    private var nextBookmarkId = 1L

    override fun getAllShelfCategoryMeta(): Map<Long, ShelfCategoryMeta> = LinkedHashMap(shelfMeta)

    override fun upsertShelfCategoryMeta(meta: ShelfCategoryMeta) {
        shelfMeta[meta.categoryId] = meta
    }

    override fun deleteShelfCategoryMeta(categoryId: Long) {
        shelfMeta.remove(categoryId)
    }

    override fun getAllWorks(): Map<Long, UnifiedWork> = LinkedHashMap(works)

    override fun getWorkById(workId: Long): UnifiedWork? = works[workId]

    override fun getWorkByMangaId(mangaId: Long): UnifiedWork? {
        return works.values.firstOrNull { work ->
            work.primaryMangaId == mangaId || work.sources.any { it.mangaId == mangaId }
        }
    }

    override fun createWork(
        primaryMangaId: Long,
        primarySourceId: Long,
        downloadMode: DownloadMode,
        checkAllSources: Boolean,
        now: Long,
    ): UnifiedWork {
        val workId = nextWorkId++
        val work = UnifiedWork(
            workId = workId,
            primaryMangaId = primaryMangaId,
            downloadMode = downloadMode,
            checkAllSources = checkAllSources,
            sources = listOf(
                WorkSourceLink(
                    workId = workId,
                    mangaId = primaryMangaId,
                    sourceId = primarySourceId,
                    priority = 0,
                ),
            ),
        )
        works[workId] = work
        workUpdatedAt[workId] = now
        return work
    }

    override fun upsertWorkSourceLink(link: WorkSourceLink) {
        val existing = works[link.workId] ?: return
        val updatedSources = (existing.sources.filterNot { it.mangaId == link.mangaId } + link)
            .sortedBy { it.priority }
        works[link.workId] = existing.copy(sources = updatedSources)
    }

    override fun deleteWorkSourceLink(workId: Long, mangaId: Long) {
        val existing = works[workId] ?: return
        works[workId] = existing.copy(
            sources = existing.sources.filterNot { it.mangaId == mangaId },
        )
    }

    override fun deleteWork(workId: Long) {
        works.remove(workId)
        workUpdatedAt.remove(workId)
    }

    override fun updateWorkPrimaryAndPriorities(
        workId: Long,
        primaryMangaId: Long,
        orderedMangaIds: List<Long>,
        now: Long,
    ) {
        val existing = works[workId] ?: return
        val priorityByMangaId = orderedMangaIds.withIndex().associate { (idx, id) -> id to idx }
        val updatedSources = existing.sources
            .map { link ->
                val newPriority = priorityByMangaId[link.mangaId] ?: link.priority
                link.copy(priority = newPriority)
            }
            .sortedBy { it.priority }
        works[workId] = existing.copy(
            primaryMangaId = primaryMangaId,
            sources = updatedSources,
        )
        workUpdatedAt[workId] = now
    }

    override fun updateWorkDownloadMode(workId: Long, mode: DownloadMode, now: Long) {
        val existing = works[workId] ?: return
        works[workId] = existing.copy(downloadMode = mode)
        workUpdatedAt[workId] = now
    }

    override fun updateWorkCheckAllSources(workId: Long, enabled: Boolean, now: Long) {
        val existing = works[workId] ?: return
        works[workId] = existing.copy(checkAllSources = enabled)
        workUpdatedAt[workId] = now
    }

    override fun touchWork(workId: Long, now: Long) {
        if (workId in works) {
            workUpdatedAt[workId] = now
        }
    }

    override fun getAllSourceHealth(): Map<Long, SourceHealthRecord> = LinkedHashMap(sourceHealth)

    override fun upsertSourceHealth(record: SourceHealthRecord) {
        sourceHealth[record.sourceId] = record
    }

    override fun getPanelBookmarks(mangaId: Long): List<PanelBookmarkRecord> {
        return panelBookmarks.values
            .filter { it.mangaId == mangaId }
            .sortedWith(compareByDescending<PanelBookmarkRecord> { it.createdAt }.thenByDescending { it.bookmarkId })
    }

    override fun getAllPanelBookmarks(): List<PanelBookmarkRecord> {
        return panelBookmarks.values
            .sortedWith(compareByDescending<PanelBookmarkRecord> { it.createdAt }.thenByDescending { it.bookmarkId })
    }

    override fun insertPanelBookmark(
        mangaId: Long,
        chapterId: Long,
        pageIndex: Int,
        note: String?,
        createdAt: Long,
        snapshotPath: String?,
        mangaTitle: String?,
        chapterTitle: String?,
    ): Long {
        val id = nextBookmarkId++
        panelBookmarks[id] = PanelBookmarkRecord(
            bookmarkId = id,
            mangaId = mangaId,
            chapterId = chapterId,
            pageIndex = pageIndex,
            note = note,
            createdAt = createdAt,
            snapshotPath = snapshotPath,
            mangaTitle = mangaTitle,
            chapterTitle = chapterTitle,
        )
        return id
    }

    override fun updatePanelBookmarkSnapshotPath(bookmarkId: Long, snapshotPath: String) {
        val existing = panelBookmarks[bookmarkId] ?: return
        panelBookmarks[bookmarkId] = existing.copy(snapshotPath = snapshotPath)
    }

    override fun deletePanelBookmark(bookmarkId: Long) {
        panelBookmarks.remove(bookmarkId)
    }

    override fun getWorkUpdatedAtMap(): Map<Long, Long> = LinkedHashMap(workUpdatedAt)

    override fun getSyncTombstones(entityType: SyncEntityType?): List<SyncTombstoneRecord> {
        return if (entityType == null) {
            syncTombstones.values.toList()
        } else {
            syncTombstones.values.filter { it.entityType == entityType }
        }
    }

    override fun upsertSyncTombstone(record: SyncTombstoneRecord) {
        syncTombstones[record.entityType to record.entityKey] = record
    }

    override fun upsertSyncTombstones(records: List<SyncTombstoneRecord>) {
        for (record in records) {
            syncTombstones[record.entityType to record.entityKey] = record
        }
    }

    override fun deleteSyncTombstone(entityType: SyncEntityType, entityKey: String) {
        syncTombstones.remove(entityType to entityKey)
    }

    override fun replaceSyncTombstones(records: List<SyncTombstoneRecord>) {
        syncTombstones.clear()
        upsertSyncTombstones(records)
    }

    override fun clearSyncTombstones() {
        syncTombstones.clear()
    }

    override fun getSyncSnapshots(entityType: SyncEntityType?): List<SyncSnapshotRecord> {
        return if (entityType == null) {
            syncSnapshots.values.toList()
        } else {
            syncSnapshots.values.filter { it.entityType == entityType }
        }
    }

    override fun upsertSyncSnapshots(records: List<SyncSnapshotRecord>) {
        for (record in records) {
            syncSnapshots[record.entityType to record.entityKey] = record
        }
    }

    override fun replaceSyncSnapshots(entityType: SyncEntityType, records: List<SyncSnapshotRecord>) {
        syncSnapshots.entries.removeAll { it.key.first == entityType }
        for (record in records) {
            syncSnapshots[entityType to record.entityKey] = record.copy(entityType = entityType)
        }
    }

    override fun clearSyncMetadata() {
        syncTombstones.clear()
        syncSnapshots.clear()
        driveChapterBackups.clear()
    }

    override fun upsertDriveChapterBackup(record: DriveChapterBackupRecord) {
        driveChapterBackups[record.chapterHash] = record
    }

    override fun getDriveChapterBackup(chapterHash: String): DriveChapterBackupRecord? {
        return driveChapterBackups[chapterHash]
    }

    override fun getAllDriveChapterBackups(): List<DriveChapterBackupRecord> {
        return driveChapterBackups.values.sortedByDescending { it.uploadedAt }
    }

    override fun deleteDriveChapterBackup(chapterHash: String) {
        driveChapterBackups.remove(chapterHash)
    }

    override fun countDriveChapterBackups(): Int = driveChapterBackups.size

    override fun createDriveTrashIntent(
        intent: DriveTrashIntentRecord,
        items: List<DriveTrashIntentItemRecord>,
    ) {
        driveTrashIntents[intent.intentId] = intent
        for (item in items) {
            driveTrashIntentItems[item.intentId to item.driveFileId] = item
        }
    }

    override fun getDriveTrashIntent(intentId: String): DriveTrashIntentRecord? {
        return driveTrashIntents[intentId]
    }

    override fun getDriveTrashIntentItems(intentId: String): List<DriveTrashIntentItemRecord> {
        return driveTrashIntentItems.values
            .filter { it.intentId == intentId }
            .sortedBy { it.driveFileId }
    }

    override fun updateDriveTrashIntentItemStatus(
        intentId: String,
        driveFileId: String,
        status: String,
        errorMessage: String?,
    ) {
        val key = intentId to driveFileId
        val existing = driveTrashIntentItems[key] ?: return
        driveTrashIntentItems[key] = existing.copy(
            status = status,
            errorMessage = errorMessage,
        )
    }

    override fun markTrashItemTrashedAndDeleteBackup(
        intentId: String,
        driveFileId: String,
        chapterHash: String,
        errorMessage: String?,
    ) {
        val key = intentId to driveFileId
        val existing = driveTrashIntentItems[key]
        if (existing != null) {
            driveTrashIntentItems[key] = existing.copy(
                status = MeowmiMetaDatabase.TRASH_ITEM_STATUS_TRASHED,
                errorMessage = errorMessage,
            )
        }
        val currentBackup = driveChapterBackups[chapterHash]
        if (currentBackup != null && currentBackup.driveFileId == driveFileId) {
            driveChapterBackups.remove(chapterHash)
        }
    }

    override fun completeDriveTrashIntent(
        intentId: String,
        status: String,
        completedAt: Long,
    ) {
        val existing = driveTrashIntents[intentId] ?: return
        driveTrashIntents[intentId] = existing.copy(
            status = status,
            completedAt = completedAt,
        )
    }
}
