package app.tachimeowmi.sync

import app.tachimeowmi.data.MeowmiMetaDatabase
import app.tachimeowmi.data.SyncEntityType
import app.tachimeowmi.data.SyncSnapshotRecord
import app.tachimeowmi.data.SyncTombstoneRecord
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode

@Execution(ExecutionMode.CONCURRENT)
class MeowmiSyncMergerTest {

    @Test
    fun `category edit on device A and chapter read on device B both survive merge`() {
        val deviceA = SyncEnvelopeV1(
            updatedAt = 2_000L,
            lastWriterDeviceId = "device-a",
            manga = listOf(
                SyncMangaV1(
                    source = 100L,
                    url = "/manga/dungeon-meshi",
                    title = "Dungeon Meshi",
                    dateAdded = 1_000L,
                    categories = listOf("Completed"),
                    updatedAt = 2_000L, // Category moved at t=2000
                    chapters = listOf(
                        SyncChapterV1(
                            url = "/ch/1",
                            name = "Ch. 1",
                            read = false,
                            lastPageRead = 0L,
                            lastModifiedAt = 1_000L,
                        ),
                    ),
                ),
            ),
        )
        val deviceB = SyncEnvelopeV1(
            updatedAt = 2_500L,
            lastWriterDeviceId = "device-b",
            manga = listOf(
                SyncMangaV1(
                    source = 100L,
                    url = "/manga/dungeon-meshi",
                    title = "Dungeon Meshi",
                    dateAdded = 900L,
                    categories = listOf("Reading"),
                    updatedAt = 1_000L, // Reading a chapter did NOT bump manga.updatedAt
                    chapters = listOf(
                        SyncChapterV1(
                            url = "/ch/1",
                            name = "Ch. 1",
                            read = true,
                            lastPageRead = 24L,
                            lastModifiedAt = 2_500L, // Read at t=2500
                        ),
                    ),
                ),
            ),
        )

        val merged = MeowmiSyncMerger.merge(
            local = deviceA,
            remote = deviceB,
            writerDeviceId = "device-a",
            now = 3_000L,
        )
        val manga = merged.manga.single()

        manga.dateAdded shouldBe 900L
        manga.categories shouldContainExactly listOf("Completed")
        manga.updatedAt shouldBe 2_000L
        val chapter = manga.chapters.single()
        chapter.read shouldBe true
        chapter.lastPageRead shouldBe 24L
        chapter.lastModifiedAt shouldBe 2_500L
    }

    @Test
    fun `manga tombstone deletes older item and revives when updatedAt is greater or equal`() {
        val mangaV1 = SyncMangaV1(
            source = 7L,
            url = "/m/1",
            title = "Series One",
            updatedAt = 1_000L,
        )
        val deletedEnvelope = SyncEnvelopeV1(
            deletedManga = listOf(
                SyncMangaTombstoneV1(source = 7L, url = "/m/1", deletedAt = 1_500L),
            ),
        )

        // Tombstone newer than item -> deleted
        val afterDelete = MeowmiSyncMerger.merge(
            local = SyncEnvelopeV1(manga = listOf(mangaV1)),
            remote = deletedEnvelope,
        )
        afterDelete.manga.shouldBeEmpty()
        afterDelete.deletedManga shouldContainExactly listOf(
            SyncMangaTombstoneV1(source = 7L, url = "/m/1", deletedAt = 1_500L),
        )

        // Exact equal updatedAt == deletedAt -> item revives and tombstone is cleared
        val revivedEqual = MeowmiSyncMerger.merge(
            local = SyncEnvelopeV1(manga = listOf(mangaV1.copy(updatedAt = 1_500L))),
            remote = deletedEnvelope,
        )
        revivedEqual.manga shouldHaveSize 1
        revivedEqual.deletedManga.shouldBeEmpty()

        // Newer updatedAt > deletedAt -> item revives and tombstone is cleared
        val revivedNewer = MeowmiSyncMerger.merge(
            local = SyncEnvelopeV1(manga = listOf(mangaV1.copy(updatedAt = 2_000L))),
            remote = deletedEnvelope,
        )
        revivedNewer.manga shouldHaveSize 1
        revivedNewer.deletedManga.shouldBeEmpty()
    }

    @Test
    fun `chapter merge handles monotonic fallback and newer timestamp override`() {
        val local = SyncEnvelopeV1(
            manga = listOf(
                SyncMangaV1(
                    source = 1L,
                    url = "/m/ch",
                    chapters = listOf(
                        // Both 0L -> monotonic OR / max
                        SyncChapterV1(
                            url = "/c1",
                            read = true,
                            bookmark = false,
                            lastPageRead = 5L,
                            lastModifiedAt = 0L,
                        ),
                        // Remote newer timestamp explicitly marks unread -> remote wins
                        SyncChapterV1(
                            url = "/c2",
                            read = true,
                            bookmark = true,
                            lastPageRead = 18L,
                            lastModifiedAt = 1_000L,
                        ),
                        // Equal positive timestamp -> monotonic OR / max
                        SyncChapterV1(
                            url = "/c3",
                            read = false,
                            bookmark = true,
                            lastPageRead = 9L,
                            lastModifiedAt = 2_000L,
                        ),
                    ),
                ),
            ),
        )
        val remote = SyncEnvelopeV1(
            manga = listOf(
                SyncMangaV1(
                    source = 1L,
                    url = "/m/ch",
                    chapters = listOf(
                        SyncChapterV1(
                            url = "/c1",
                            read = false,
                            bookmark = true,
                            lastPageRead = 12L,
                            lastModifiedAt = 0L,
                        ),
                        SyncChapterV1(
                            url = "/c2",
                            read = false,
                            bookmark = false,
                            lastPageRead = 0L,
                            lastModifiedAt = 3_000L,
                        ),
                        SyncChapterV1(
                            url = "/c3",
                            read = true,
                            bookmark = false,
                            lastPageRead = 4L,
                            lastModifiedAt = 2_000L,
                        ),
                    ),
                ),
            ),
        )

        val mergedChapters = MeowmiSyncMerger.merge(local, remote).manga.single().chapters.associateBy { it.url }

        mergedChapters.getValue("/c1").apply {
            read shouldBe true
            bookmark shouldBe true
            lastPageRead shouldBe 12L
            lastModifiedAt shouldBe 0L
        }
        mergedChapters.getValue("/c2").apply {
            read shouldBe false
            bookmark shouldBe false
            lastPageRead shouldBe 0L
            lastModifiedAt shouldBe 3_000L
        }
        mergedChapters.getValue("/c3").apply {
            read shouldBe true
            bookmark shouldBe true
            lastPageRead shouldBe 9L
            lastModifiedAt shouldBe 2_000L
        }
    }

    @Test
    fun `history merge takes max lastRead and readDuration and track merge honors updatedAt then progress`() {
        val local = SyncEnvelopeV1(
            manga = listOf(
                SyncMangaV1(
                    source = 2L,
                    url = "/m/ht",
                    history = listOf(
                        SyncHistoryV1(chapterUrl = "/c1", lastRead = 5_000L, readDuration = 120_000L),
                    ),
                    tracks = listOf(
                        SyncTrackV1(trackerId = 1L, lastChapterRead = 10.0, updatedAt = 2_000L),
                        SyncTrackV1(trackerId = 2L, lastChapterRead = 15.0, updatedAt = 1_000L),
                    ),
                ),
            ),
        )
        val remote = SyncEnvelopeV1(
            manga = listOf(
                SyncMangaV1(
                    source = 2L,
                    url = "/m/ht",
                    history = listOf(
                        SyncHistoryV1(chapterUrl = "/c1", lastRead = 8_000L, readDuration = 90_000L),
                        SyncHistoryV1(chapterUrl = "/c2", lastRead = 9_000L, readDuration = 45_000L),
                    ),
                    tracks = listOf(
                        // Newer updatedAt wins even with lower chapter count (user corrected tracker)
                        SyncTrackV1(trackerId = 1L, lastChapterRead = 8.0, updatedAt = 3_000L),
                        // Equal updatedAt -> higher lastChapterRead wins
                        SyncTrackV1(trackerId = 2L, lastChapterRead = 12.0, updatedAt = 1_000L),
                    ),
                ),
            ),
        )

        val manga = MeowmiSyncMerger.merge(local, remote).manga.single()
        val historyByUrl = manga.history.associateBy { it.chapterUrl }
        historyByUrl.getValue("/c1").lastRead shouldBe 8_000L
        historyByUrl.getValue("/c1").readDuration shouldBe 120_000L
        historyByUrl.getValue("/c2").lastRead shouldBe 9_000L

        val tracksById = manga.tracks.associateBy { it.trackerId }
        tracksById.getValue(1L).lastChapterRead shouldBe 8.0
        tracksById.getValue(2L).lastChapterRead shouldBe 15.0
    }

    @Test
    fun `category merge preserves Android shelfKind and isHiddenVault when remote Windows has nulls`() {
        val androidLocal = SyncEnvelopeV1(
            categories = listOf(
                SyncCategoryV1(
                    name = "Secret Vault",
                    order = 3L,
                    flags = 0L,
                    shelfKind = "COLLECTION",
                    isHiddenVault = true,
                    updatedAt = 1_000L,
                ),
            ),
        )
        val windowsRemote = SyncEnvelopeV1(
            lastWriterPlatform = "windows",
            categories = listOf(
                SyncCategoryV1(
                    name = "Secret Vault",
                    order = 1L,
                    flags = 64L,
                    shelfKind = null,
                    isHiddenVault = null,
                    updatedAt = 2_000L,
                ),
            ),
        )

        val merged = MeowmiSyncMerger.merge(local = androidLocal, remote = windowsRemote)
        val cat = merged.categories.single()
        cat.order shouldBe 1L
        cat.flags shouldBe 64L
        cat.shelfKind shouldBe "COLLECTION"
        cat.isHiddenVault shouldBe true
        cat.updatedAt shouldBe 2_000L
    }

    @Test
    fun `unified work and panel bookmark merge and tombstone deletion work cleanly`() {
        val workA = SyncUnifiedWorkV1(
            primarySource = 10L,
            primaryUrl = "/m/primary",
            downloadMode = "WATERFALL_FAILOVER",
            checkAllSources = false,
            updatedAt = 1_000L,
            sources = listOf(SyncWorkSourceV1(source = 10L, url = "/m/primary", priority = 0)),
        )
        val workB = workA.copy(
            downloadMode = "SPREAD_ANTI_THROTTLE",
            checkAllSources = true,
            updatedAt = 2_000L,
            sources = listOf(
                SyncWorkSourceV1(source = 10L, url = "/m/primary", priority = 0),
                SyncWorkSourceV1(source = 20L, url = "/m/mirror", priority = 1),
            ),
        )
        val bmKey1 = MeowmiSyncCodec.bookmarkSyncKey(10L, "/m/primary", "/c/1", 4, 1_000L)
        val bmKey2 = MeowmiSyncCodec.bookmarkSyncKey(10L, "/m/primary", "/c/2", 8, 2_000L)

        val local = SyncEnvelopeV1(
            unifiedWorks = listOf(workA),
            panelBookmarks = listOf(
                SyncPanelBookmarkV1(
                    bookmarkKey = bmKey1,
                    source = 10L,
                    mangaUrl = "/m/primary",
                    chapterUrl = "/c/1",
                    pageIndex = 4,
                    note = "Nice spread",
                    createdAt = 1_000L,
                ),
                SyncPanelBookmarkV1(
                    bookmarkKey = bmKey2,
                    source = 10L,
                    mangaUrl = "/m/primary",
                    chapterUrl = "/c/2",
                    pageIndex = 8,
                    createdAt = 2_000L,
                ),
            ),
        )
        val remote = SyncEnvelopeV1(
            unifiedWorks = listOf(workB),
            deletedPanelBookmarks = listOf(
                SyncBookmarkTombstoneV1(bookmarkKey = bmKey1, deletedAt = 1_500L),
            ),
        )

        val merged = MeowmiSyncMerger.merge(local, remote)
        merged.unifiedWorks.single().downloadMode shouldBe "SPREAD_ANTI_THROTTLE"
        merged.unifiedWorks.single().sources shouldHaveSize 2
        merged.panelBookmarks.map { it.bookmarkKey } shouldContainExactly listOf(bmKey2)
        merged.deletedPanelBookmarks.map { it.bookmarkKey } shouldContainExactly listOf(bmKey1)

        // Delete the unified work with a newer tombstone
        val deletedWork = MeowmiSyncMerger.merge(
            local = merged,
            remote = SyncEnvelopeV1(
                deletedUnifiedWorks = listOf(
                    SyncWorkTombstoneV1(primarySource = 10L, primaryUrl = "/m/primary", deletedAt = 3_000L),
                ),
            ),
        )
        deletedWork.unifiedWorks.shouldBeEmpty()
        deletedWork.deletedUnifiedWorks shouldHaveSize 1
    }

    @Test
    fun `json and gzip codec round-trips payload and ignores unknown future keys`() {
        val jsonWithUnknownKeys = """
            {
              "schemaVersion": 1,
              "updatedAt": 123456,
              "lastWriterDeviceId": "win-bridge",
              "lastWriterPlatform": "windows",
              "futureTopLevelFlag": true,
              "categories": [
                {
                  "name": "Reading",
                  "order": 0,
                  "flags": 0,
                  "shelfKind": "READING",
                  "isHiddenVault": false,
                  "updatedAt": 123456,
                  "unknownCategoryField": "ignored"
                }
              ],
              "manga": [
                {
                  "source": 42,
                  "url": "/title/abc",
                  "title": "Witch Hat Atelier",
                  "updatedAt": 123456,
                  "extraNested": { "a": 1 }
                }
              ]
            }
        """.trimIndent()

        val compressed = MeowmiSyncCodec.gzipCompress(jsonWithUnknownKeys.toByteArray(Charsets.UTF_8))
        MeowmiSyncCodec.isGzip(compressed) shouldBe true

        val decoded = MeowmiSyncCodec.decodeEnvelopeGzip(compressed)
        decoded.schemaVersion shouldBe 1
        decoded.lastWriterPlatform shouldBe "windows"
        decoded.categories.single().shelfKind shouldBe "READING"
        decoded.manga.single().title shouldBe "Witch Hat Atelier"

        val reEncoded = MeowmiSyncCodec.encodeEnvelopeGzip(decoded)
        val roundTripped = MeowmiSyncCodec.decodeEnvelopeGzip(reEncoded)
        roundTripped shouldBe decoded
    }

    @Test
    fun `in-memory MeowmiMetaDatabase supports v3 tombstones and snapshots`() {
        val db = MeowmiMetaDatabase.createInMemory()

        db.upsertSyncTombstone(SyncTombstoneRecord(SyncEntityType.MANGA, "10|/m/1", 1_000L))
        db.upsertSyncTombstones(
            listOf(
                SyncTombstoneRecord(SyncEntityType.CATEGORY, "OldShelf", 2_000L),
                SyncTombstoneRecord(SyncEntityType.PANEL_BOOKMARK, "k1", 3_000L),
            ),
        )
        db.getSyncTombstones(SyncEntityType.MANGA) shouldContainExactly listOf(
            SyncTombstoneRecord(SyncEntityType.MANGA, "10|/m/1", 1_000L),
        )
        db.getSyncTombstones() shouldHaveSize 3

        db.deleteSyncTombstone(SyncEntityType.MANGA, "10|/m/1")
        db.getSyncTombstones(SyncEntityType.MANGA).shouldBeEmpty()

        db.upsertSyncSnapshots(
            listOf(
                SyncSnapshotRecord(SyncEntityType.MANGA, "10|/m/2", 5_000L),
                SyncSnapshotRecord(SyncEntityType.CATEGORY, "Reading", 4_000L),
            ),
        )
        db.replaceSyncSnapshots(
            SyncEntityType.MANGA,
            listOf(SyncSnapshotRecord(SyncEntityType.MANGA, "10|/m/3", 6_000L)),
        )
        db.getSyncSnapshots(SyncEntityType.MANGA) shouldContainExactly listOf(
            SyncSnapshotRecord(SyncEntityType.MANGA, "10|/m/3", 6_000L),
        )
        db.getSyncSnapshots(SyncEntityType.CATEGORY) shouldHaveSize 1

        db.clearSyncMetadata()
        db.getSyncTombstones().shouldBeEmpty()
        db.getSyncSnapshots().shouldBeEmpty()
    }
}
