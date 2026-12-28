package app.tachimeowmi.sync

import app.tachimeowmi.data.MeowmiMetaDatabase
import app.tachimeowmi.data.SyncEntityType
import app.tachimeowmi.data.SyncSnapshotRecord
import app.tachimeowmi.data.SyncTombstoneRecord
import eu.kanade.tachiyomi.extension.model.Extension
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import mihon.domain.extension.model.ContentWarning
import mihon.domain.extension.model.ExtensionStore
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

    @Test
    fun `extension repos normalize URLs merge LWW with tie-breaks and honor tombstone delete and revival`() {
        val local = SyncEnvelopeV1(
            extensionRepos = listOf(
                SyncExtensionRepoV1(
                    indexUrl = "  https://repo.example.com/index.min.json/// ",
                    name = "Keiyoushi",
                    signingKey = "abc123",
                    isLegacy = false,
                    extensionListUrl = "https://repo.example.com/ext.json",
                    updatedAt = 2_000L,
                ),
                SyncExtensionRepoV1(
                    indexUrl = "https://tie.example.com/index.min.json",
                    name = "Local Tie",
                    signingKey = "local-key",
                    isLegacy = true,
                    extensionListUrl = null,
                    updatedAt = 1_000L,
                ),
                SyncExtensionRepoV1(
                    indexUrl = "https://removed.example.com/index.min.json/",
                    name = "Removed Repo",
                    updatedAt = 1_000L,
                ),
            ),
        )
        val remote = SyncEnvelopeV1(
            extensionRepos = listOf(
                SyncExtensionRepoV1(
                    indexUrl = "https://repo.example.com/index.min.json",
                    name = "Old Name",
                    signingKey = null,
                    isLegacy = null,
                    updatedAt = 1_500L,
                ),
                SyncExtensionRepoV1(
                    indexUrl = "https://tie.example.com/index.min.json/",
                    name = "Remote Tie",
                    signingKey = null,
                    isLegacy = null,
                    extensionListUrl = "https://tie.example.com/list.json",
                    updatedAt = 1_000L,
                ),
            ),
            deletedExtensionRepos = listOf(
                SyncExtensionRepoTombstoneV1(
                    indexUrl = "https://removed.example.com/index.min.json",
                    deletedAt = 1_500L,
                ),
            ),
        )

        val merged = MeowmiSyncMerger.merge(local = local, remote = remote)
        merged.extensionRepos.map { it.indexUrl } shouldContainExactly listOf(
            "https://repo.example.com/index.min.json",
            "https://tie.example.com/index.min.json",
        )
        merged.deletedExtensionRepos shouldContainExactly listOf(
            SyncExtensionRepoTombstoneV1(
                indexUrl = "https://removed.example.com/index.min.json",
                deletedAt = 1_500L,
            ),
        )

        val keiyoushi = merged.extensionRepos.first { it.indexUrl == "https://repo.example.com/index.min.json" }
        keiyoushi.name shouldBe "Keiyoushi"
        keiyoushi.signingKey shouldBe "abc123"
        keiyoushi.isLegacy shouldBe false
        keiyoushi.updatedAt shouldBe 2_000L

        val tieRepo = merged.extensionRepos.first { it.indexUrl == "https://tie.example.com/index.min.json" }
        tieRepo.name shouldBe "Local Tie"
        tieRepo.signingKey shouldBe "local-key"
        tieRepo.isLegacy shouldBe true
        tieRepo.extensionListUrl shouldBe "https://tie.example.com/list.json"

        // Revival when updatedAt == deletedAt clears tombstone
        val revived = MeowmiSyncMerger.merge(
            local = SyncEnvelopeV1(
                extensionRepos = listOf(
                    SyncExtensionRepoV1(
                        indexUrl = "https://removed.example.com/index.min.json/",
                        name = "Revived Repo",
                        updatedAt = 1_500L,
                    ),
                ),
            ),
            remote = merged,
        )
        revived.extensionRepos.any { it.indexUrl == "https://removed.example.com/index.min.json" } shouldBe true
        revived.deletedExtensionRepos.shouldBeEmpty()
    }

    @Test
    fun `installed extensions merge LWW tie-break by versionCode normalize repoUrl and honor tombstones`() {
        val local = SyncEnvelopeV1(
            extensions = listOf(
                SyncExtensionV1(
                    pkgName = " eu.kanade.tachiyomi.extension.en.mangadex ",
                    name = "MangaDex",
                    lang = "en",
                    repoUrl = "https://repo.example.com/index.min.json/",
                    versionCode = 140L,
                    updatedAt = 2_000L,
                ),
                SyncExtensionV1(
                    pkgName = "eu.kanade.tachiyomi.extension.en.removed",
                    name = "Removed",
                    lang = "en",
                    versionCode = 10L,
                    updatedAt = 1_000L,
                ),
            ),
        )
        val remote = SyncEnvelopeV1(
            extensions = listOf(
                SyncExtensionV1(
                    pkgName = "eu.kanade.tachiyomi.extension.en.mangadex",
                    name = "MangaDex",
                    lang = "en",
                    repoUrl = "https://repo.example.com/index.min.json",
                    versionCode = 155L,
                    updatedAt = 2_000L,
                ),
            ),
            deletedExtensions = listOf(
                SyncExtensionTombstoneV1(
                    pkgName = "eu.kanade.tachiyomi.extension.en.removed",
                    deletedAt = 1_200L,
                ),
            ),
        )

        val merged = MeowmiSyncMerger.merge(local = local, remote = remote)
        merged.extensions shouldHaveSize 1
        merged.extensions.single().apply {
            pkgName shouldBe "eu.kanade.tachiyomi.extension.en.mangadex"
            repoUrl shouldBe "https://repo.example.com/index.min.json"
            versionCode shouldBe 155L
        }
        merged.deletedExtensions shouldContainExactly listOf(
            SyncExtensionTombstoneV1(
                pkgName = "eu.kanade.tachiyomi.extension.en.removed",
                deletedAt = 1_200L,
            ),
        )

        // Revival with updatedAt > deletedAt
        val revived = MeowmiSyncMerger.merge(
            local = SyncEnvelopeV1(
                extensions = listOf(
                    SyncExtensionV1(
                        pkgName = "eu.kanade.tachiyomi.extension.en.removed",
                        name = "Removed Revived",
                        lang = "en",
                        versionCode = 12L,
                        updatedAt = 2_500L,
                    ),
                ),
            ),
            remote = merged,
        )
        revived.extensions.map { it.pkgName } shouldContainExactly listOf(
            "eu.kanade.tachiyomi.extension.en.mangadex",
            "eu.kanade.tachiyomi.extension.en.removed",
        )
        revived.deletedExtensions.shouldBeEmpty()
    }

    @Test
    fun `extensionStorePriority merges by updatedAt and prefers non-empty on ties`() {
        val localNewer = MeowmiSyncMerger.merge(
            local = SyncEnvelopeV1(
                extensionStorePriority = listOf("key-a", "key-b"),
                extensionStorePriorityUpdatedAt = 5_000L,
            ),
            remote = SyncEnvelopeV1(
                extensionStorePriority = listOf("key-b", "key-a"),
                extensionStorePriorityUpdatedAt = 4_000L,
            ),
        )
        localNewer.extensionStorePriority shouldContainExactly listOf("key-a", "key-b")
        localNewer.extensionStorePriorityUpdatedAt shouldBe 5_000L

        val tiePrefersNonEmpty = MeowmiSyncMerger.merge(
            local = SyncEnvelopeV1(
                extensionStorePriority = listOf("key-local"),
                extensionStorePriorityUpdatedAt = 3_000L,
            ),
            remote = SyncEnvelopeV1(
                extensionStorePriority = emptyList(),
                extensionStorePriorityUpdatedAt = 3_000L,
            ),
        )
        tiePrefersNonEmpty.extensionStorePriority shouldContainExactly listOf("key-local")

        val tiePrefersMinWhenBothNonEmpty = MeowmiSyncMerger.merge(
            local = SyncEnvelopeV1(
                extensionStorePriority = listOf("key-local"),
                extensionStorePriorityUpdatedAt = 3_000L,
            ),
            remote = SyncEnvelopeV1(
                extensionStorePriority = listOf("key-remote"),
                extensionStorePriorityUpdatedAt = 3_000L,
            ),
        )
        tiePrefersMinWhenBothNonEmpty.extensionStorePriority shouldContainExactly listOf("key-local")
    }

    @Test
    fun `first-sync timestamp helpers assign now for real state and preserve unchanged fingerprints`() {
        // Categories / repos / extensions assign now on first sync (prevUpdatedAt == null)
        MeowmiCloudSyncManager.resolveEntityUpdatedAt(
            prevUpdatedAt = null,
            prevHash = null,
            currentHash = "h1",
            now = 9_000L,
        ) shouldBe 9_000L
        MeowmiCloudSyncManager.resolveEntityUpdatedAt(
            prevUpdatedAt = 5_000L,
            prevHash = "h1",
            currentHash = "h1",
            now = 9_000L,
        ) shouldBe 5_000L
        MeowmiCloudSyncManager.resolveEntityUpdatedAt(
            prevUpdatedAt = 5_000L,
            prevHash = "h1",
            currentHash = "h2",
            now = 9_000L,
        ) shouldBe 9_000L

        // Chapters: first-sync with real progress gets now; untouched chapter gets 0L
        MeowmiCloudSyncManager.resolveChapterLastModifiedAt(
            prevFp = null,
            currentHash = "true|false|12",
            hasProgress = true,
            now = 9_000L,
        ) shouldBe 9_000L
        MeowmiCloudSyncManager.resolveChapterLastModifiedAt(
            prevFp = null,
            currentHash = "false|false|0",
            hasProgress = false,
            now = 9_000L,
        ) shouldBe 0L
        MeowmiCloudSyncManager.resolveChapterLastModifiedAt(
            prevFp = SyncStateFingerprint(hash = "true|false|12", modifiedAt = 4_000L),
            currentHash = "true|false|12",
            hasProgress = true,
            now = 9_000L,
        ) shouldBe 4_000L

        // Tracks: first-sync existing track gets now (not 0L)
        MeowmiCloudSyncManager.resolveTrackUpdatedAt(
            prevFp = null,
            currentHash = "t1",
            now = 9_000L,
        ) shouldBe 9_000L
        MeowmiCloudSyncManager.resolveTrackUpdatedAt(
            prevFp = SyncStateFingerprint(hash = "t1", modifiedAt = 3_000L),
            currentHash = "t1",
            now = 9_000L,
        ) shouldBe 3_000L
    }

    @Test
    fun `selectAvailableExtensionOffer prefers matching normalized repoUrl then store priority then versionCode`() {
        val storeA = ExtensionStore(
            indexUrl = "https://store-a.example/index.min.json/",
            name = "Store A",
            badgeLabel = "A",
            signingKey = "key-a",
            contact = ExtensionStore.Contact(website = "https://store-a.example", discord = null),
            isLegacy = false,
            extensionListUrl = null,
        )
        val storeB = ExtensionStore(
            indexUrl = "https://store-b.example/index.min.json",
            name = "Store B",
            badgeLabel = "B",
            signingKey = "key-b",
            contact = ExtensionStore.Contact(website = "https://store-b.example", discord = null),
            isLegacy = false,
            extensionListUrl = null,
        )
        val offerA = Extension.Available(
            name = "Sample",
            pkgName = "eu.kanade.tachiyomi.extension.en.sample",
            versionName = "1.4.10",
            versionCode = 10L,
            libVersion = 1.4,
            lang = "en",
            contentWarning = ContentWarning.SAFE,
            sources = emptyList(),
            apkUrl = "https://store-a.example/sample.apk",
            iconUrl = "",
            store = storeA,
        )
        val offerB = offerA.copy(
            versionName = "1.4.20",
            versionCode = 20L,
            apkUrl = "https://store-b.example/sample.apk",
            store = storeB,
        )

        val repoMatched = MeowmiCloudSyncManager.selectAvailableExtensionOffer(
            syncExt = SyncExtensionV1(
                pkgName = "eu.kanade.tachiyomi.extension.en.sample",
                repoUrl = "https://store-a.example/index.min.json",
            ),
            available = listOf(offerB, offerA),
            priorityOrder = listOf("key-b", "key-a"),
        )
        repoMatched shouldBe offerA

        val priorityMatched = MeowmiCloudSyncManager.selectAvailableExtensionOffer(
            syncExt = SyncExtensionV1(
                pkgName = "eu.kanade.tachiyomi.extension.en.sample",
                repoUrl = null,
            ),
            available = listOf(offerA, offerB),
            priorityOrder = listOf("key-a", "key-b"),
        )
        priorityMatched shouldBe offerA
    }

    @Test
    fun `in-memory MeowmiMetaDatabase supports extension entity types and panel bookmark snapshot update`() {
        val db = MeowmiMetaDatabase.createInMemory()
        db.upsertSyncSnapshots(
            listOf(
                SyncSnapshotRecord(SyncEntityType.EXTENSION_REPO, "https://repo.example/index.min.json", 1_000L),
                SyncSnapshotRecord(SyncEntityType.EXTENSION, "eu.kanade.tachiyomi.extension.en.sample", 2_000L),
            ),
        )
        db.getSyncSnapshots(SyncEntityType.EXTENSION_REPO) shouldHaveSize 1
        db.getSyncSnapshots(SyncEntityType.EXTENSION) shouldHaveSize 1

        val bmId = db.insertPanelBookmark(
            mangaId = 1L,
            chapterId = 2L,
            pageIndex = 3,
            note = null,
            createdAt = 5_000L,
            snapshotPath = null,
        )
        db.updatePanelBookmarkSnapshotPath(bmId, "/files/panel_1_2_3_5000.jpg")
        db.getAllPanelBookmarks().single().snapshotPath shouldBe "/files/panel_1_2_3_5000.jpg"

        db.clearAllSyncMetadata()
        db.getSyncSnapshots().shouldBeEmpty()
    }

    @Test
    fun `sources merge unions by sourceId prefers non-blank name then remote and sorts deterministically`() {
        val local = SyncEnvelopeV1(
            sources = listOf(
                SyncSourceV1(sourceId = 300L, name = ""),
                SyncSourceV1(sourceId = 100L, name = "Local Only Source"),
                SyncSourceV1(sourceId = 200L, name = "Local Name"),
            ),
        )
        val remote = SyncEnvelopeV1(
            sources = listOf(
                SyncSourceV1(sourceId = 300L, name = "Remote Resolved Name"),
                SyncSourceV1(sourceId = 200L, name = "Remote Name"),
                SyncSourceV1(sourceId = 400L, name = "Remote Only Source"),
                SyncSourceV1(sourceId = 100L, name = ""),
            ),
        )

        val merged = MeowmiSyncMerger.merge(local = local, remote = remote)
        merged.sources shouldContainExactly listOf(
            SyncSourceV1(sourceId = 100L, name = "Local Only Source"),
            SyncSourceV1(sourceId = 200L, name = "Local Name"),
            SyncSourceV1(sourceId = 300L, name = "Remote Resolved Name"),
            SyncSourceV1(sourceId = 400L, name = "Remote Only Source"),
        )
    }

    @Test
    fun `manga tachibk fidelity fields follow LWW winner and merge cleanly on timestamp ties`() {
        val local = SyncEnvelopeV1(
            manga = listOf(
                // Local newer -> local wins even if blank/empty
                SyncMangaV1(
                    source = 1L,
                    url = "/m/local-wins",
                    title = "Local Wins",
                    updatedAt = 3_000L,
                    notes = "Updated local note",
                    excludedScanlators = listOf("GroupA"),
                    updateStrategy = 1,
                    initialized = true,
                ),
                // Remote newer -> remote wins
                SyncMangaV1(
                    source = 1L,
                    url = "/m/remote-wins",
                    title = "Remote Wins",
                    updatedAt = 1_000L,
                    notes = "Stale local note",
                    excludedScanlators = listOf("OldGroup"),
                    updateStrategy = 0,
                    initialized = false,
                ),
                // Equal timestamp -> prefers non-blank notes, non-empty excludedScanlators, OR initialized
                SyncMangaV1(
                    source = 1L,
                    url = "/m/tie-local-filled",
                    title = "Tie Local",
                    updatedAt = 2_000L,
                    notes = "Keep local note",
                    excludedScanlators = listOf("ScanX", "ScanY"),
                    updateStrategy = 1,
                    initialized = true,
                ),
                // Equal timestamp with both populated -> remote wins on notes/scanlators/strategy, OR initialized
                SyncMangaV1(
                    source = 1L,
                    url = "/m/tie-both-filled",
                    title = "Tie Both",
                    updatedAt = 2_000L,
                    notes = "Local note",
                    excludedScanlators = listOf("LocalScan"),
                    updateStrategy = 0,
                    initialized = false,
                ),
            ),
        )
        val remote = SyncEnvelopeV1(
            manga = listOf(
                SyncMangaV1(
                    source = 1L,
                    url = "/m/local-wins",
                    title = "Local Wins",
                    updatedAt = 2_000L,
                    notes = "Older remote note",
                    excludedScanlators = listOf("GroupB"),
                    updateStrategy = 0,
                    initialized = false,
                ),
                SyncMangaV1(
                    source = 1L,
                    url = "/m/remote-wins",
                    title = "Remote Wins",
                    updatedAt = 4_000L,
                    notes = "Newer remote note",
                    excludedScanlators = listOf("NewGroup"),
                    updateStrategy = 1,
                    initialized = true,
                ),
                SyncMangaV1(
                    source = 1L,
                    url = "/m/tie-local-filled",
                    title = "Tie Local",
                    updatedAt = 2_000L,
                    notes = null,
                    excludedScanlators = emptyList(),
                    updateStrategy = 0,
                    initialized = false,
                ),
                SyncMangaV1(
                    source = 1L,
                    url = "/m/tie-both-filled",
                    title = "Tie Both",
                    updatedAt = 2_000L,
                    notes = "Remote note",
                    excludedScanlators = listOf("RemoteScan"),
                    updateStrategy = 1,
                    initialized = true,
                ),
            ),
        )

        val byUrl = MeowmiSyncMerger.merge(local = local, remote = remote).manga.associateBy { it.url }

        byUrl.getValue("/m/local-wins").apply {
            notes shouldBe "Updated local note"
            excludedScanlators shouldContainExactly listOf("GroupA")
            updateStrategy shouldBe 1
            initialized shouldBe true
        }
        byUrl.getValue("/m/remote-wins").apply {
            notes shouldBe "Newer remote note"
            excludedScanlators shouldContainExactly listOf("NewGroup")
            updateStrategy shouldBe 1
            initialized shouldBe true
        }
        byUrl.getValue("/m/tie-local-filled").apply {
            notes shouldBe "Keep local note"
            excludedScanlators shouldContainExactly listOf("ScanX", "ScanY")
            updateStrategy shouldBe 1
            initialized shouldBe true
        }
        byUrl.getValue("/m/tie-both-filled").apply {
            notes shouldBe "Local note"
            excludedScanlators shouldContainExactly listOf("LocalScan")
            updateStrategy shouldBe 1
            initialized shouldBe true
        }
    }

    @Test
    fun `clearAllSyncTombstones clears tombstones without clearing snapshots and backup revival uses now`() {
        val db = MeowmiMetaDatabase.createInMemory()
        db.upsertSyncTombstones(
            listOf(
                SyncTombstoneRecord(SyncEntityType.MANGA, "10|/m/deleted", 2_000L),
                SyncTombstoneRecord(SyncEntityType.CATEGORY, "DeletedShelf", 2_000L),
            ),
        )
        db.upsertSyncSnapshots(
            listOf(
                SyncSnapshotRecord(SyncEntityType.MANGA, "10|/m/existing", 1_000L),
            ),
        )

        db.clearAllSyncTombstones()
        db.getSyncTombstones().shouldBeEmpty()
        db.getSyncSnapshots(SyncEntityType.MANGA) shouldContainExactly listOf(
            SyncSnapshotRecord(SyncEntityType.MANGA, "10|/m/existing", 1_000L),
        )

        // Newly restored manga revives with now even if backup dateAdded is older than remote tombstone
        MeowmiCloudSyncManager.resolveMangaUpdatedAt(
            prevUpdatedAt = null,
            prevMetaHash = null,
            currentMetaHash = "h-restored",
            dateAddedMs = 500L,
            now = 5_000L,
            reviveRestoredEntries = true,
        ) shouldBe 5_000L

        // Existing unchanged manga keeps its previous updatedAt even during backup restore sync
        MeowmiCloudSyncManager.resolveMangaUpdatedAt(
            prevUpdatedAt = 1_000L,
            prevMetaHash = "h-same",
            currentMetaHash = "h-same",
            dateAddedMs = 500L,
            now = 5_000L,
            reviveRestoredEntries = true,
        ) shouldBe 1_000L

        // Normal first sync without backup restore keeps dateAddedMs
        MeowmiCloudSyncManager.resolveMangaUpdatedAt(
            prevUpdatedAt = null,
            prevMetaHash = null,
            currentMetaHash = "h-first",
            dateAddedMs = 500L,
            now = 5_000L,
            reviveRestoredEntries = false,
        ) shouldBe 500L
    }

    @Test
    fun `the translation group chosen last wins whichever device has the newer title details`() {
        fun title(detailsAt: Long, choice: String?, chosenAt: Long) = SyncEnvelopeV1(
            manga = listOf(
                SyncMangaV1(
                    source = 1L,
                    url = "/m/groups",
                    title = "Groups",
                    updatedAt = detailsAt,
                    chapterGroupChoice = choice,
                    chapterGroupChoiceUpdatedAt = chosenAt,
                ),
            ),
        )
        fun merged(local: SyncEnvelopeV1, remote: SyncEnvelopeV1) = MeowmiSyncMerger.merge(local, remote).manga.single()

        // The phone chose a group later, the desktop edited the title's details later still.
        val phone = title(detailsAt = 1_000L, choice = "Thunderscans", chosenAt = 5_000L)
        val desktop = title(detailsAt = 9_000L, choice = "__all__", chosenAt = 4_000L)
        for (result in listOf(merged(phone, desktop), merged(desktop, phone))) {
            result.updatedAt shouldBe 9_000L
            result.chapterGroupChoice shouldBe "Thunderscans"
            result.chapterGroupChoiceUpdatedAt shouldBe 5_000L
        }

        // A device that never chose does not clear another device's choice.
        val neverChose = title(detailsAt = 9_500L, choice = null, chosenAt = 0L)
        merged(neverChose, phone).chapterGroupChoice shouldBe "Thunderscans"
        merged(phone, neverChose).chapterGroupChoiceUpdatedAt shouldBe 5_000L

        // Going back to letting the app pick is a choice too, and wins when it is the later one.
        val cleared = title(detailsAt = 1_000L, choice = "", chosenAt = 6_000L)
        merged(phone, cleared).chapterGroupChoice shouldBe ""
        merged(cleared, phone).chapterGroupChoiceUpdatedAt shouldBe 6_000L

        // Chosen at the same moment: both devices settle on the same group.
        val sameMoment = title(detailsAt = 1_000L, choice = "Kappa", chosenAt = 5_000L)
        merged(phone, sameMoment).chapterGroupChoice shouldBe "Kappa"
        merged(sameMoment, phone).chapterGroupChoice shouldBe "Kappa"
    }

    @Test
    fun `a sync file written before group choices existed still reads and carries no choice`() {
        val older = """{"schemaVersion":1,"manga":[{"source":1,"url":"/m/old","title":"Old","updatedAt":5}]}"""
        val manga = MeowmiSyncCodec.decodeEnvelopeGzip(older.toByteArray()).manga.single()
        manga.chapterGroupChoice shouldBe null
        manga.chapterGroupChoiceUpdatedAt shouldBe 0L

        val chosen = SyncEnvelopeV1(
            manga = listOf(manga.copy(chapterGroupChoice = "tob", chapterGroupChoiceUpdatedAt = 7L)),
        )
        val roundTrip = MeowmiSyncCodec.decodeEnvelopeGzip(MeowmiSyncCodec.encodeEnvelopeGzip(chosen)).manga.single()
        roundTrip.chapterGroupChoice shouldBe "tob"
        roundTrip.chapterGroupChoiceUpdatedAt shouldBe 7L
    }
}
