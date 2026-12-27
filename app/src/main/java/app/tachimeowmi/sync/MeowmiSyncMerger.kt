package app.tachimeowmi.sync

/**
 * Pure deterministic conflict-resolution and tombstone merge engine for `tachimeowmi_sync_v1.json.gz`.
 *
 * Implements the exact cross-platform rules shared with the Windows Suwayomi Sync Bridge:
 * - Tombstones beat older items (`deletedAt > updatedAt`); items with `updatedAt >= deletedAt` revive.
 * - Manga metadata/categories use `manga.updatedAt` independently from chapter read state so reading
 *   chapters never clobbers category edits and vice versa.
 * - Chapters merge by `lastModifiedAt` when distinct, or monotonically (`read ||`, `bookmark ||`,
 *   `max(lastPageRead)`) when both timestamps are `0L` or equal.
 * - Android-only nullable category fields (`shelfKind`, `isHiddenVault`) are never overwritten by `null`.
 */
object MeowmiSyncMerger {

    fun merge(
        local: SyncEnvelopeV1,
        remote: SyncEnvelopeV1,
        writerDeviceId: String = local.lastWriterDeviceId,
        writerPlatform: String = "android",
        now: Long = maxOf(local.updatedAt, remote.updatedAt),
    ): SyncEnvelopeV1 {
        val (mergedCategories, mergedDeletedCategories) = mergeCategories(
            localCategories = local.categories,
            remoteCategories = remote.categories,
            localTombstones = local.deletedCategories,
            remoteTombstones = remote.deletedCategories,
        )
        val (mergedManga, mergedDeletedManga) = mergeMangaList(
            localManga = local.manga,
            remoteManga = remote.manga,
            localTombstones = local.deletedManga,
            remoteTombstones = remote.deletedManga,
        )
        val (mergedWorks, mergedDeletedWorks) = mergeUnifiedWorks(
            localWorks = local.unifiedWorks,
            remoteWorks = remote.unifiedWorks,
            localTombstones = local.deletedUnifiedWorks,
            remoteTombstones = remote.deletedUnifiedWorks,
        )
        val (mergedBookmarks, mergedDeletedBookmarks) = mergePanelBookmarks(
            localBookmarks = local.panelBookmarks,
            remoteBookmarks = remote.panelBookmarks,
            localTombstones = local.deletedPanelBookmarks,
            remoteTombstones = remote.deletedPanelBookmarks,
        )
        val (mergedExtensionRepos, mergedDeletedExtensionRepos) = mergeExtensionRepos(
            localRepos = local.extensionRepos,
            remoteRepos = remote.extensionRepos,
            localTombstones = local.deletedExtensionRepos,
            remoteTombstones = remote.deletedExtensionRepos,
        )
        val (mergedExtensions, mergedDeletedExtensions) = mergeExtensions(
            localExtensions = local.extensions,
            remoteExtensions = remote.extensions,
            localTombstones = local.deletedExtensions,
            remoteTombstones = remote.deletedExtensions,
        )
        val (mergedStorePriority, mergedStorePriorityUpdatedAt) = mergeExtensionStorePriority(
            localPriority = local.extensionStorePriority,
            localUpdatedAt = local.extensionStorePriorityUpdatedAt,
            remotePriority = remote.extensionStorePriority,
            remoteUpdatedAt = remote.extensionStorePriorityUpdatedAt,
        )
        val mergedSources = mergeSources(
            localSources = local.sources,
            remoteSources = remote.sources,
        )

        return SyncEnvelopeV1(
            schemaVersion = 1,
            updatedAt = maxOf(now, local.updatedAt, remote.updatedAt),
            lastWriterDeviceId = writerDeviceId,
            lastWriterPlatform = writerPlatform,
            categories = mergedCategories,
            deletedCategories = mergedDeletedCategories,
            manga = mergedManga,
            deletedManga = mergedDeletedManga,
            unifiedWorks = mergedWorks,
            deletedUnifiedWorks = mergedDeletedWorks,
            panelBookmarks = mergedBookmarks,
            deletedPanelBookmarks = mergedDeletedBookmarks,
            extensionRepos = mergedExtensionRepos,
            deletedExtensionRepos = mergedDeletedExtensionRepos,
            extensions = mergedExtensions,
            deletedExtensions = mergedDeletedExtensions,
            extensionStorePriority = mergedStorePriority,
            extensionStorePriorityUpdatedAt = mergedStorePriorityUpdatedAt,
            sources = mergedSources,
        )
    }

    private fun mergeCategories(
        localCategories: List<SyncCategoryV1>,
        remoteCategories: List<SyncCategoryV1>,
        localTombstones: List<SyncCategoryTombstoneV1>,
        remoteTombstones: List<SyncCategoryTombstoneV1>,
    ): Pair<List<SyncCategoryV1>, List<SyncCategoryTombstoneV1>> {
        val tombstones = LinkedHashMap<String, Long>()
        for (tomb in localTombstones + remoteTombstones) {
            val prev = tombstones[tomb.name]
            tombstones[tomb.name] = if (prev == null) tomb.deletedAt else maxOf(prev, tomb.deletedAt)
        }

        val localByName = localCategories.associateBy { it.name }
        val remoteByName = remoteCategories.associateBy { it.name }
        val allNames = (localByName.keys + remoteByName.keys)

        val surviving = mutableListOf<SyncCategoryV1>()
        for (name in allNames) {
            val a = localByName[name]
            val b = remoteByName[name]
            val merged = when {
                a != null && b != null -> mergeCategory(local = a, remote = b)
                a != null -> a
                else -> b!!
            }
            val deletedAt = tombstones[name]
            if (deletedAt != null && deletedAt > merged.updatedAt) {
                // Deleted after latest update; keep tombstone.
                continue
            }
            // Item survives (or was revived with updatedAt >= deletedAt).
            tombstones.remove(name)
            surviving.add(merged)
        }

        val sortedCategories = surviving.sortedWith(
            compareBy<SyncCategoryV1>({ it.order }, { it.name }),
        )
        val sortedTombstones = tombstones.entries
            .map { (name, deletedAt) -> SyncCategoryTombstoneV1(name = name, deletedAt = deletedAt) }
            .sortedBy { it.name }

        return sortedCategories to sortedTombstones
    }

    private fun mergeCategory(local: SyncCategoryV1, remote: SyncCategoryV1): SyncCategoryV1 {
        val (winner, fallback) = if (local.updatedAt > remote.updatedAt) {
            local to remote
        } else {
            remote to local
        }
        return SyncCategoryV1(
            name = winner.name,
            order = winner.order,
            flags = winner.flags,
            shelfKind = winner.shelfKind ?: fallback.shelfKind,
            isHiddenVault = winner.isHiddenVault ?: fallback.isHiddenVault,
            updatedAt = maxOf(local.updatedAt, remote.updatedAt),
        )
    }

    private fun mergeMangaList(
        localManga: List<SyncMangaV1>,
        remoteManga: List<SyncMangaV1>,
        localTombstones: List<SyncMangaTombstoneV1>,
        remoteTombstones: List<SyncMangaTombstoneV1>,
    ): Pair<List<SyncMangaV1>, List<SyncMangaTombstoneV1>> {
        val tombstones = LinkedHashMap<Pair<Long, String>, Long>()
        for (tomb in localTombstones + remoteTombstones) {
            val key = tomb.source to tomb.url
            val prev = tombstones[key]
            tombstones[key] = if (prev == null) tomb.deletedAt else maxOf(prev, tomb.deletedAt)
        }

        val localByKey = localManga.associateBy { it.source to it.url }
        val remoteByKey = remoteManga.associateBy { it.source to it.url }
        val allKeys = (localByKey.keys + remoteByKey.keys)

        val surviving = mutableListOf<SyncMangaV1>()
        for (key in allKeys) {
            val a = localByKey[key]
            val b = remoteByKey[key]
            val merged = when {
                a != null && b != null -> mergeManga(local = a, remote = b)
                a != null -> normalizeManga(a)
                else -> normalizeManga(b!!)
            }
            val deletedAt = tombstones[key]
            if (deletedAt != null && deletedAt > merged.updatedAt) {
                continue
            }
            tombstones.remove(key)
            surviving.add(merged)
        }

        val sortedManga = surviving.sortedWith(
            compareBy<SyncMangaV1>({ it.source }, { it.url }),
        )
        val sortedTombstones = tombstones.entries
            .map { (key, deletedAt) ->
                SyncMangaTombstoneV1(
                    source = key.first,
                    url = key.second,
                    deletedAt = deletedAt,
                )
            }
            .sortedWith(compareBy<SyncMangaTombstoneV1>({ it.source }, { it.url }))

        return sortedManga to sortedTombstones
    }

    private fun normalizeManga(manga: SyncMangaV1): SyncMangaV1 {
        return manga.copy(
            chapters = manga.chapters.sortedWith(compareBy<SyncChapterV1>({ it.sourceOrder }, { it.url })),
            history = manga.history.sortedBy { it.chapterUrl },
            tracks = manga.tracks.sortedBy { it.trackerId },
        )
    }

    private fun mergeManga(local: SyncMangaV1, remote: SyncMangaV1): SyncMangaV1 {
        val mergedDateAdded = earliestPositive(local.dateAdded, remote.dateAdded)
        val mergedUpdatedAt = maxOf(local.updatedAt, remote.updatedAt)

        val title: String
        val artist: String?
        val author: String?
        val description: String?
        val genre: List<String>
        val status: Long
        val thumbnailUrl: String?
        val favorite: Boolean
        val viewerFlags: Long
        val chapterFlags: Long
        val categories: List<String>
        val notes: String?
        val excludedScanlators: List<String>
        val updateStrategy: Int
        val initialized: Boolean

        when {
            local.updatedAt > remote.updatedAt -> {
                title = local.title
                artist = local.artist
                author = local.author
                description = local.description
                genre = local.genre
                status = local.status
                thumbnailUrl = local.thumbnailUrl
                favorite = local.favorite
                viewerFlags = local.viewerFlags
                chapterFlags = local.chapterFlags
                categories = local.categories
                notes = local.notes
                excludedScanlators = local.excludedScanlators
                updateStrategy = local.updateStrategy
                initialized = local.initialized
            }
            remote.updatedAt > local.updatedAt -> {
                title = remote.title
                artist = remote.artist
                author = remote.author
                description = remote.description
                genre = remote.genre
                status = remote.status
                thumbnailUrl = remote.thumbnailUrl
                favorite = remote.favorite
                viewerFlags = remote.viewerFlags
                chapterFlags = remote.chapterFlags
                categories = remote.categories
                notes = remote.notes
                excludedScanlators = remote.excludedScanlators
                updateStrategy = remote.updateStrategy
                initialized = remote.initialized
            }
            else -> {
                title = preferNonBlankOrRemote(local.title, remote.title)
                artist = preferNonBlankNullableOrRemote(local.artist, remote.artist)
                author = preferNonBlankNullableOrRemote(local.author, remote.author)
                description = preferNonBlankNullableOrRemote(local.description, remote.description)
                genre = preferNonEmptyOrRemote(local.genre, remote.genre)
                status = if (remote.status != 0L) remote.status else local.status
                thumbnailUrl = preferNonBlankNullableOrRemote(local.thumbnailUrl, remote.thumbnailUrl)
                favorite = remote.favorite
                viewerFlags = if (remote.viewerFlags != 0L) remote.viewerFlags else local.viewerFlags
                chapterFlags = if (remote.chapterFlags != 0L) remote.chapterFlags else local.chapterFlags
                categories = preferNonEmptyOrRemote(local.categories, remote.categories)
                notes = preferNonBlankNullableOrRemote(local.notes, remote.notes)
                excludedScanlators = preferNonEmptyOrRemote(local.excludedScanlators, remote.excludedScanlators)
                updateStrategy = if (remote.updateStrategy != 0) remote.updateStrategy else local.updateStrategy
                initialized = local.initialized || remote.initialized
            }
        }

        return SyncMangaV1(
            source = local.source,
            url = local.url,
            title = title,
            artist = artist,
            author = author,
            description = description,
            genre = genre,
            status = status,
            thumbnailUrl = thumbnailUrl,
            favorite = favorite,
            dateAdded = mergedDateAdded,
            viewerFlags = viewerFlags,
            chapterFlags = chapterFlags,
            categories = categories,
            updatedAt = mergedUpdatedAt,
            chapters = mergeChapters(local.chapters, remote.chapters),
            history = mergeHistory(local.history, remote.history),
            tracks = mergeTracks(local.tracks, remote.tracks),
            notes = notes,
            excludedScanlators = excludedScanlators,
            updateStrategy = updateStrategy,
            initialized = initialized,
        )
    }

    private fun mergeChapters(
        localChapters: List<SyncChapterV1>,
        remoteChapters: List<SyncChapterV1>,
    ): List<SyncChapterV1> {
        val localByUrl = localChapters.associateBy { it.url }
        val remoteByUrl = remoteChapters.associateBy { it.url }
        val allUrls = (localByUrl.keys + remoteByUrl.keys)

        return allUrls.map { url ->
            val a = localByUrl[url]
            val b = remoteByUrl[url]
            when {
                a != null && b != null -> mergeChapter(local = a, remote = b)
                a != null -> a
                else -> b!!
            }
        }.sortedWith(compareBy<SyncChapterV1>({ it.sourceOrder }, { it.url }))
    }

    private fun mergeChapter(local: SyncChapterV1, remote: SyncChapterV1): SyncChapterV1 {
        val read: Boolean
        val bookmark: Boolean
        val lastPageRead: Long
        val lastModifiedAt: Long

        when {
            local.lastModifiedAt != remote.lastModifiedAt -> {
                if (local.lastModifiedAt > remote.lastModifiedAt) {
                    read = local.read
                    bookmark = local.bookmark
                    lastPageRead = local.lastPageRead
                    lastModifiedAt = local.lastModifiedAt
                } else {
                    read = remote.read
                    bookmark = remote.bookmark
                    lastPageRead = remote.lastPageRead
                    lastModifiedAt = remote.lastModifiedAt
                }
            }
            else -> {
                // Both 0L or exact tie > 0L: monotonic progress merge.
                read = local.read || remote.read
                bookmark = local.bookmark || remote.bookmark
                lastPageRead = maxOf(local.lastPageRead, remote.lastPageRead)
                lastModifiedAt = local.lastModifiedAt
            }
        }

        val (preferred, other) = if (local.lastModifiedAt > remote.lastModifiedAt) {
            local to remote
        } else {
            remote to local
        }

        return SyncChapterV1(
            url = local.url,
            name = preferred.name.ifBlank { other.name },
            scanlator = preferred.scanlator?.takeIf { it.isNotBlank() }
                ?: other.scanlator?.takeIf { it.isNotBlank() },
            read = read,
            bookmark = bookmark,
            lastPageRead = lastPageRead,
            chapterNumber = if (preferred.chapterNumber >= 0.0) preferred.chapterNumber else other.chapterNumber,
            sourceOrder = if (preferred.sourceOrder != 0L) preferred.sourceOrder else other.sourceOrder,
            dateFetch = maxOf(local.dateFetch, remote.dateFetch),
            dateUpload = maxOf(local.dateUpload, remote.dateUpload),
            lastModifiedAt = lastModifiedAt,
        )
    }

    private fun mergeHistory(
        localHistory: List<SyncHistoryV1>,
        remoteHistory: List<SyncHistoryV1>,
    ): List<SyncHistoryV1> {
        val merged = LinkedHashMap<String, SyncHistoryV1>()
        for (entry in localHistory + remoteHistory) {
            val prev = merged[entry.chapterUrl]
            merged[entry.chapterUrl] = if (prev == null) {
                entry
            } else {
                SyncHistoryV1(
                    chapterUrl = entry.chapterUrl,
                    lastRead = maxOf(prev.lastRead, entry.lastRead),
                    readDuration = maxOf(prev.readDuration, entry.readDuration),
                )
            }
        }
        return merged.values.sortedBy { it.chapterUrl }
    }

    private fun mergeTracks(
        localTracks: List<SyncTrackV1>,
        remoteTracks: List<SyncTrackV1>,
    ): List<SyncTrackV1> {
        val localByTracker = localTracks.associateBy { it.trackerId }
        val remoteByTracker = remoteTracks.associateBy { it.trackerId }
        val allTrackerIds = (localByTracker.keys + remoteByTracker.keys)

        return allTrackerIds.map { trackerId ->
            val a = localByTracker[trackerId]
            val b = remoteByTracker[trackerId]
            when {
                a != null && b != null -> mergeTrack(local = a, remote = b)
                a != null -> a
                else -> b!!
            }
        }.sortedBy { it.trackerId }
    }

    private fun mergeTrack(local: SyncTrackV1, remote: SyncTrackV1): SyncTrackV1 {
        return when {
            local.updatedAt > remote.updatedAt -> local
            remote.updatedAt > local.updatedAt -> remote
            local.lastChapterRead > remote.lastChapterRead -> local
            else -> remote
        }
    }

    private fun mergeUnifiedWorks(
        localWorks: List<SyncUnifiedWorkV1>,
        remoteWorks: List<SyncUnifiedWorkV1>,
        localTombstones: List<SyncWorkTombstoneV1>,
        remoteTombstones: List<SyncWorkTombstoneV1>,
    ): Pair<List<SyncUnifiedWorkV1>, List<SyncWorkTombstoneV1>> {
        val tombstones = LinkedHashMap<Pair<Long, String>, Long>()
        for (tomb in localTombstones + remoteTombstones) {
            val key = tomb.primarySource to tomb.primaryUrl
            val prev = tombstones[key]
            tombstones[key] = if (prev == null) tomb.deletedAt else maxOf(prev, tomb.deletedAt)
        }

        val localByKey = localWorks.associateBy { it.primarySource to it.primaryUrl }
        val remoteByKey = remoteWorks.associateBy { it.primarySource to it.primaryUrl }
        val allKeys = (localByKey.keys + remoteByKey.keys)

        val surviving = mutableListOf<SyncUnifiedWorkV1>()
        for (key in allKeys) {
            val a = localByKey[key]
            val b = remoteByKey[key]
            val merged = when {
                a != null && b != null -> {
                    val winner = when {
                        a.updatedAt > b.updatedAt -> a
                        b.updatedAt > a.updatedAt -> b
                        b.sources.isNotEmpty() -> b
                        else -> a
                    }
                    winner.copy(
                        updatedAt = maxOf(a.updatedAt, b.updatedAt),
                        sources = winner.sources.sortedWith(
                            compareBy<SyncWorkSourceV1>({ it.priority }, { it.source }, { it.url }),
                        ),
                    )
                }
                a != null -> a.copy(
                    sources = a.sources.sortedWith(
                        compareBy<SyncWorkSourceV1>({ it.priority }, { it.source }, { it.url }),
                    ),
                )
                else -> b!!.copy(
                    sources = b.sources.sortedWith(
                        compareBy<SyncWorkSourceV1>({ it.priority }, { it.source }, { it.url }),
                    ),
                )
            }
            val deletedAt = tombstones[key]
            if (deletedAt != null && deletedAt > merged.updatedAt) {
                continue
            }
            tombstones.remove(key)
            surviving.add(merged)
        }

        val sortedWorks = surviving.sortedWith(
            compareBy<SyncUnifiedWorkV1>({ it.primarySource }, { it.primaryUrl }),
        )
        val sortedTombstones = tombstones.entries
            .map { (key, deletedAt) ->
                SyncWorkTombstoneV1(
                    primarySource = key.first,
                    primaryUrl = key.second,
                    deletedAt = deletedAt,
                )
            }
            .sortedWith(compareBy<SyncWorkTombstoneV1>({ it.primarySource }, { it.primaryUrl }))

        return sortedWorks to sortedTombstones
    }

    private fun mergePanelBookmarks(
        localBookmarks: List<SyncPanelBookmarkV1>,
        remoteBookmarks: List<SyncPanelBookmarkV1>,
        localTombstones: List<SyncBookmarkTombstoneV1>,
        remoteTombstones: List<SyncBookmarkTombstoneV1>,
    ): Pair<List<SyncPanelBookmarkV1>, List<SyncBookmarkTombstoneV1>> {
        val tombstones = LinkedHashMap<String, Long>()
        for (tomb in localTombstones + remoteTombstones) {
            val prev = tombstones[tomb.bookmarkKey]
            tombstones[tomb.bookmarkKey] = if (prev == null) tomb.deletedAt else maxOf(prev, tomb.deletedAt)
        }

        val localByKey = localBookmarks.associateBy { it.bookmarkKey }
        val remoteByKey = remoteBookmarks.associateBy { it.bookmarkKey }
        val allKeys = (localByKey.keys + remoteByKey.keys)

        val surviving = mutableListOf<SyncPanelBookmarkV1>()
        for (key in allKeys) {
            val a = localByKey[key]
            val b = remoteByKey[key]
            val merged = when {
                a != null && b != null -> SyncPanelBookmarkV1(
                    bookmarkKey = a.bookmarkKey,
                    source = a.source,
                    mangaUrl = a.mangaUrl,
                    chapterUrl = a.chapterUrl,
                    pageIndex = a.pageIndex,
                    note = preferNonBlankNullableOrRemote(a.note, b.note),
                    mangaTitle = preferNonBlankNullableOrRemote(a.mangaTitle, b.mangaTitle),
                    chapterTitle = preferNonBlankNullableOrRemote(a.chapterTitle, b.chapterTitle),
                    createdAt = maxOf(a.createdAt, b.createdAt),
                    snapshotFileName = preferNonBlankNullableOrRemote(a.snapshotFileName, b.snapshotFileName),
                    snapshotSha256 = preferNonBlankNullableOrRemote(a.snapshotSha256, b.snapshotSha256),
                )
                a != null -> a
                else -> b!!
            }
            val deletedAt = tombstones[key]
            if (deletedAt != null && deletedAt > merged.createdAt) {
                continue
            }
            tombstones.remove(key)
            surviving.add(merged)
        }

        val sortedBookmarks = surviving.sortedWith(
            compareByDescending<SyncPanelBookmarkV1> { it.createdAt }
                .thenBy { it.bookmarkKey },
        )
        val sortedTombstones = tombstones.entries
            .map { (key, deletedAt) -> SyncBookmarkTombstoneV1(bookmarkKey = key, deletedAt = deletedAt) }
            .sortedBy { it.bookmarkKey }

        return sortedBookmarks to sortedTombstones
    }

    private fun mergeExtensionRepos(
        localRepos: List<SyncExtensionRepoV1>,
        remoteRepos: List<SyncExtensionRepoV1>,
        localTombstones: List<SyncExtensionRepoTombstoneV1>,
        remoteTombstones: List<SyncExtensionRepoTombstoneV1>,
    ): Pair<List<SyncExtensionRepoV1>, List<SyncExtensionRepoTombstoneV1>> {
        val tombstones = LinkedHashMap<String, Long>()
        for (tomb in localTombstones + remoteTombstones) {
            val key = MeowmiSyncCodec.normalizeRepoUrl(tomb.indexUrl)
            if (key.isEmpty()) continue
            val prev = tombstones[key]
            tombstones[key] = if (prev == null) tomb.deletedAt else maxOf(prev, tomb.deletedAt)
        }

        val localByUrl = LinkedHashMap<String, SyncExtensionRepoV1>()
        for (repo in localRepos) {
            val key = MeowmiSyncCodec.normalizeRepoUrl(repo.indexUrl)
            if (key.isEmpty()) continue
            val normalized = normalizeExtensionRepo(repo, key)
            val prev = localByUrl[key]
            localByUrl[key] = if (prev == null) normalized else mergeExtensionRepo(prev, normalized)
        }

        val remoteByUrl = LinkedHashMap<String, SyncExtensionRepoV1>()
        for (repo in remoteRepos) {
            val key = MeowmiSyncCodec.normalizeRepoUrl(repo.indexUrl)
            if (key.isEmpty()) continue
            val normalized = normalizeExtensionRepo(repo, key)
            val prev = remoteByUrl[key]
            remoteByUrl[key] = if (prev == null) normalized else mergeExtensionRepo(prev, normalized)
        }

        val allUrls = (localByUrl.keys + remoteByUrl.keys)
        val surviving = mutableListOf<SyncExtensionRepoV1>()
        for (url in allUrls) {
            val a = localByUrl[url]
            val b = remoteByUrl[url]
            val merged = when {
                a != null && b != null -> mergeExtensionRepo(local = a, remote = b)
                a != null -> a
                else -> b!!
            }
            val deletedAt = tombstones[url]
            if (deletedAt != null && deletedAt > merged.updatedAt) {
                continue
            }
            tombstones.remove(url)
            surviving.add(merged)
        }

        val sortedRepos = surviving.sortedBy { it.indexUrl }
        val sortedTombstones = tombstones.entries
            .map { (url, deletedAt) -> SyncExtensionRepoTombstoneV1(indexUrl = url, deletedAt = deletedAt) }
            .sortedBy { it.indexUrl }

        return sortedRepos to sortedTombstones
    }

    private fun normalizeExtensionRepo(repo: SyncExtensionRepoV1, normalizedUrl: String): SyncExtensionRepoV1 {
        return repo.copy(
            indexUrl = normalizedUrl,
            signingKey = repo.signingKey?.takeIf { it.isNotBlank() },
            extensionListUrl = repo.extensionListUrl?.takeIf { it.isNotBlank() },
        )
    }

    private fun mergeExtensionRepo(
        local: SyncExtensionRepoV1,
        remote: SyncExtensionRepoV1,
    ): SyncExtensionRepoV1 {
        val (winner, fallback) = if (local.updatedAt > remote.updatedAt) {
            local to remote
        } else {
            remote to local
        }
        return SyncExtensionRepoV1(
            indexUrl = MeowmiSyncCodec.normalizeRepoUrl(winner.indexUrl),
            name = winner.name.ifBlank { fallback.name },
            signingKey = winner.signingKey?.takeIf { it.isNotBlank() }
                ?: fallback.signingKey?.takeIf { it.isNotBlank() },
            isLegacy = winner.isLegacy ?: fallback.isLegacy,
            extensionListUrl = winner.extensionListUrl?.takeIf { it.isNotBlank() }
                ?: fallback.extensionListUrl?.takeIf { it.isNotBlank() },
            updatedAt = maxOf(local.updatedAt, remote.updatedAt),
        )
    }

    private fun mergeExtensions(
        localExtensions: List<SyncExtensionV1>,
        remoteExtensions: List<SyncExtensionV1>,
        localTombstones: List<SyncExtensionTombstoneV1>,
        remoteTombstones: List<SyncExtensionTombstoneV1>,
    ): Pair<List<SyncExtensionV1>, List<SyncExtensionTombstoneV1>> {
        val tombstones = LinkedHashMap<String, Long>()
        for (tomb in localTombstones + remoteTombstones) {
            val key = MeowmiSyncCodec.normalizePkgName(tomb.pkgName)
            if (key.isEmpty()) continue
            val prev = tombstones[key]
            tombstones[key] = if (prev == null) tomb.deletedAt else maxOf(prev, tomb.deletedAt)
        }

        val localByPkg = LinkedHashMap<String, SyncExtensionV1>()
        for (ext in localExtensions) {
            val key = MeowmiSyncCodec.normalizePkgName(ext.pkgName)
            if (key.isEmpty()) continue
            val normalized = normalizeExtension(ext, key)
            val prev = localByPkg[key]
            localByPkg[key] = if (prev == null) normalized else mergeExtension(prev, normalized)
        }

        val remoteByPkg = LinkedHashMap<String, SyncExtensionV1>()
        for (ext in remoteExtensions) {
            val key = MeowmiSyncCodec.normalizePkgName(ext.pkgName)
            if (key.isEmpty()) continue
            val normalized = normalizeExtension(ext, key)
            val prev = remoteByPkg[key]
            remoteByPkg[key] = if (prev == null) normalized else mergeExtension(prev, normalized)
        }

        val allPkgs = (localByPkg.keys + remoteByPkg.keys)
        val surviving = mutableListOf<SyncExtensionV1>()
        for (pkg in allPkgs) {
            val a = localByPkg[pkg]
            val b = remoteByPkg[pkg]
            val merged = when {
                a != null && b != null -> mergeExtension(local = a, remote = b)
                a != null -> a
                else -> b!!
            }
            val deletedAt = tombstones[pkg]
            if (deletedAt != null && deletedAt > merged.updatedAt) {
                continue
            }
            tombstones.remove(pkg)
            surviving.add(merged)
        }

        val sortedExtensions = surviving.sortedBy { it.pkgName }
        val sortedTombstones = tombstones.entries
            .map { (pkg, deletedAt) -> SyncExtensionTombstoneV1(pkgName = pkg, deletedAt = deletedAt) }
            .sortedBy { it.pkgName }

        return sortedExtensions to sortedTombstones
    }

    private fun normalizeExtension(ext: SyncExtensionV1, normalizedPkg: String): SyncExtensionV1 {
        return ext.copy(
            pkgName = normalizedPkg,
            repoUrl = ext.repoUrl?.let(MeowmiSyncCodec::normalizeRepoUrl)?.takeIf { it.isNotBlank() },
        )
    }

    private fun mergeExtension(
        local: SyncExtensionV1,
        remote: SyncExtensionV1,
    ): SyncExtensionV1 {
        val (winner, fallback) = when {
            local.updatedAt > remote.updatedAt -> local to remote
            remote.updatedAt > local.updatedAt -> remote to local
            local.versionCode > remote.versionCode -> local to remote
            else -> remote to local
        }
        val winnerRepo = winner.repoUrl?.let(MeowmiSyncCodec::normalizeRepoUrl)?.takeIf { it.isNotBlank() }
        val fallbackRepo = fallback.repoUrl?.let(MeowmiSyncCodec::normalizeRepoUrl)?.takeIf { it.isNotBlank() }
        val mergedVersionCode = if (local.updatedAt != remote.updatedAt) {
            if (winner.versionCode > 0L) winner.versionCode else fallback.versionCode
        } else {
            maxOf(local.versionCode, remote.versionCode)
        }
        return SyncExtensionV1(
            pkgName = MeowmiSyncCodec.normalizePkgName(winner.pkgName),
            name = winner.name.ifBlank { fallback.name },
            lang = winner.lang.ifBlank { fallback.lang },
            repoUrl = winnerRepo ?: fallbackRepo,
            versionCode = mergedVersionCode,
            updatedAt = maxOf(local.updatedAt, remote.updatedAt),
        )
    }

    private fun mergeExtensionStorePriority(
        localPriority: List<String>,
        localUpdatedAt: Long,
        remotePriority: List<String>,
        remoteUpdatedAt: Long,
    ): Pair<List<String>, Long> {
        val mergedUpdatedAt = maxOf(localUpdatedAt, remoteUpdatedAt)
        val mergedPriority = when {
            localUpdatedAt > remoteUpdatedAt -> localPriority
            remoteUpdatedAt > localUpdatedAt -> remotePriority
            else -> preferNonEmptyOrRemote(localPriority, remotePriority)
        }
        return mergedPriority to mergedUpdatedAt
    }

    private fun mergeSources(
        localSources: List<SyncSourceV1>,
        remoteSources: List<SyncSourceV1>,
    ): List<SyncSourceV1> {
        val localById = LinkedHashMap<Long, SyncSourceV1>()
        for (src in localSources) {
            val prev = localById[src.sourceId]
            localById[src.sourceId] = if (prev == null) {
                src
            } else {
                SyncSourceV1(
                    sourceId = src.sourceId,
                    name = preferNonBlankOrRemote(prev.name, src.name),
                )
            }
        }
        val remoteById = LinkedHashMap<Long, SyncSourceV1>()
        for (src in remoteSources) {
            val prev = remoteById[src.sourceId]
            remoteById[src.sourceId] = if (prev == null) {
                src
            } else {
                SyncSourceV1(
                    sourceId = src.sourceId,
                    name = preferNonBlankOrRemote(prev.name, src.name),
                )
            }
        }
        val allIds = localById.keys + remoteById.keys
        return allIds.map { sourceId ->
            val local = localById[sourceId]
            val remote = remoteById[sourceId]
            val name = when {
                local != null && remote != null -> preferNonBlankOrRemote(local.name, remote.name)
                local != null -> local.name
                else -> remote!!.name
            }
            SyncSourceV1(sourceId = sourceId, name = name)
        }.sortedBy { it.sourceId }
    }

    private fun earliestPositive(a: Long, b: Long): Long {
        return when {
            a > 0L && b > 0L -> minOf(a, b)
            a > 0L -> a
            else -> b
        }
    }

    private fun preferNonBlankOrRemote(local: String, remote: String): String {
        return when {
            remote.isNotBlank() -> remote
            local.isNotBlank() -> local
            else -> remote
        }
    }

    private fun preferNonBlankNullableOrRemote(local: String?, remote: String?): String? {
        return when {
            !remote.isNullOrBlank() -> remote
            !local.isNullOrBlank() -> local
            else -> remote ?: local
        }
    }

    private fun <T> preferNonEmptyOrRemote(local: List<T>, remote: List<T>): List<T> {
        return when {
            remote.isNotEmpty() -> remote
            local.isNotEmpty() -> local
            else -> remote
        }
    }
}
