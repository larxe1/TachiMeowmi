package app.tachimeowmi.sync

/**
 * Pure deterministic, commutative, associative, and idempotent N-way merge engine for
 * `tachimeowmi_sync_v1.json.gz` and `tachimeowmi_device_<installId>.json.gz`.
 *
 * Implements the exact cross-platform rules shared with the Windows Suwayomi Sync Bridge:
 * - Tombstones beat older items (`deletedAt > updatedAt`); items with `updatedAt >= deletedAt` revive.
 * - Manga metadata/categories use `manga.updatedAt` independently from chapter read state so reading
 *   chapters never clobbers category edits and vice versa.
 * - Chapters merge by `lastModifiedAt` when distinct, or monotonically (`read ||`, `bookmark ||`,
 *   `max(lastPageRead)`) when both timestamps are `0L` or equal.
 * - `SyncCategoryV1.isHiddenVault`: privacy wins ambiguity (`true` beats `null`/`false` on equal
 *   `updatedAt`, and `null` never clears `true` even with a newer `updatedAt`). Only explicit `false`
 *   with strictly newer `updatedAt` clears `true`.
 * - Equal-timestamp scalar tie-breaks are symmetric so N-way reduction converges identically in any order.
 */
object MeowmiSyncMerger {

    fun reduceEnvelopes(envelopes: List<SyncEnvelopeV1>): SyncEnvelopeV1 {
        if (envelopes.isEmpty()) return SyncEnvelopeV1()

        // Track exact per-category privacy and shelfKind timestamps across all inputs so
        // 3-way mixtures of true / false / null remain strictly associative.
        val maxTrueTs = LinkedHashMap<String, Long>()
        val maxFalseTs = LinkedHashMap<String, Long>()
        val bestShelf = LinkedHashMap<String, Pair<Long, String>>()
        for (env in envelopes) {
            for (cat in env.categories) {
                when (cat.isHiddenVault) {
                    true -> {
                        val prevT = maxTrueTs[cat.name]
                        if (prevT == null || cat.updatedAt > prevT) {
                            maxTrueTs[cat.name] = cat.updatedAt
                        }
                    }
                    false -> {
                        val prevF = maxFalseTs[cat.name]
                        if (prevF == null || cat.updatedAt > prevF) {
                            maxFalseTs[cat.name] = cat.updatedAt
                        }
                    }
                    null -> Unit
                }
                val cleanShelf = cat.shelfKind?.takeIf { it.isNotBlank() }
                if (cleanShelf != null) {
                    val prevSk = bestShelf[cat.name]
                    if (
                        prevSk == null ||
                        cat.updatedAt > prevSk.first ||
                        (cat.updatedAt == prevSk.first && cleanShelf < prevSk.second)
                    ) {
                        bestShelf[cat.name] = cat.updatedAt to cleanShelf
                    }
                }
            }
        }

        val first = envelopes.first()
        var acc = merge(
            local = first,
            remote = first,
            writerDeviceId = first.lastWriterDeviceId,
            writerPlatform = first.lastWriterPlatform,
            now = first.updatedAt,
        )
        for (index in 1 until envelopes.size) {
            val next = envelopes[index]
            val (writerDeviceId, writerPlatform) = when {
                next.updatedAt > acc.updatedAt -> next.lastWriterDeviceId to next.lastWriterPlatform
                acc.updatedAt > next.updatedAt -> acc.lastWriterDeviceId to acc.lastWriterPlatform
                else -> minOf(acc.lastWriterDeviceId, next.lastWriterDeviceId) to
                    minOf(acc.lastWriterPlatform, next.lastWriterPlatform)
            }
            acc = merge(
                local = acc,
                remote = next,
                writerDeviceId = writerDeviceId,
                writerPlatform = writerPlatform,
                now = maxOf(acc.updatedAt, next.updatedAt),
            )
        }

        val resolvedCategories = acc.categories.map { cat ->
            val tTs = maxTrueTs[cat.name]
            val fTs = maxFalseTs[cat.name]
            val resolvedHidden = when {
                tTs != null -> !(fTs != null && fTs > tTs)
                fTs != null -> false
                else -> null
            }
            cat.copy(
                isHiddenVault = resolvedHidden,
                shelfKind = bestShelf[cat.name]?.second,
            )
        }
        return acc.copy(categories = resolvedCategories)
    }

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
            schemaVersion = MeowmiSyncCodec.SUPPORTED_SCHEMA_VERSION,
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

        val combined = LinkedHashMap<String, SyncCategoryV1>()
        for (cat in localCategories + remoteCategories) {
            val prev = combined[cat.name]
            combined[cat.name] = if (prev == null) cat else mergeCategory(prev, cat)
        }

        val surviving = mutableListOf<SyncCategoryV1>()
        for ((name, merged) in combined) {
            val deletedAt = tombstones[name]
            if (deletedAt != null && deletedAt > merged.updatedAt) {
                continue
            }
            tombstones.remove(name)
            surviving.add(merged)
        }

        val sortedCategories = surviving.sortedBy { it.name }
        val sortedTombstones = tombstones.entries
            .map { (name, deletedAt) -> SyncCategoryTombstoneV1(name = name, deletedAt = deletedAt) }
            .sortedBy { it.name }

        return sortedCategories to sortedTombstones
    }

    private fun mergeCategory(a: SyncCategoryV1, b: SyncCategoryV1): SyncCategoryV1 {
        val mergedOrder = when {
            a.updatedAt > b.updatedAt -> a.order
            b.updatedAt > a.updatedAt -> b.order
            else -> minOf(a.order, b.order)
        }
        val mergedFlags = when {
            a.updatedAt > b.updatedAt -> a.flags
            b.updatedAt > a.updatedAt -> b.flags
            else -> maxOf(a.flags, b.flags)
        }
        val aShelf = a.shelfKind?.takeIf { it.isNotBlank() }
        val bShelf = b.shelfKind?.takeIf { it.isNotBlank() }
        val mergedShelfKind = when {
            a.updatedAt > b.updatedAt -> aShelf ?: bShelf
            b.updatedAt > a.updatedAt -> bShelf ?: aShelf
            else -> preferNonBlankNullableMin(aShelf, bShelf)
        }
        val mergedHiddenVault = when {
            a.updatedAt > b.updatedAt -> a.isHiddenVault ?: b.isHiddenVault
            b.updatedAt > a.updatedAt -> b.isHiddenVault ?: a.isHiddenVault
            else -> when {
                a.isHiddenVault == true || b.isHiddenVault == true -> true
                a.isHiddenVault == false || b.isHiddenVault == false -> false
                else -> null
            }
        }
        return SyncCategoryV1(
            name = a.name,
            order = mergedOrder,
            flags = mergedFlags,
            shelfKind = mergedShelfKind,
            isHiddenVault = mergedHiddenVault,
            updatedAt = maxOf(a.updatedAt, b.updatedAt),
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

        val combined = LinkedHashMap<Pair<Long, String>, SyncMangaV1>()
        for (item in localManga + remoteManga) {
            val key = item.source to item.url
            val normalized = normalizeManga(item)
            val prev = combined[key]
            combined[key] = if (prev == null) normalized else mergeManga(prev, normalized)
        }

        val surviving = mutableListOf<SyncMangaV1>()
        for ((key, merged) in combined) {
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
            readingAnchor = MeowmiReadingAnchor.sanitizeRaw(manga.readingAnchor),
            activityV1 = MeowmiReadingActivity.mergeRaw(manga.activityV1, null),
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
                title = preferNonBlankMin(local.title, remote.title)
                artist = preferNonBlankNullableMin(local.artist, remote.artist)
                author = preferNonBlankNullableMin(local.author, remote.author)
                description = preferNonBlankNullableMin(local.description, remote.description)
                genre = preferNonEmptyMinList(local.genre, remote.genre)
                status = preferNonZeroMin(local.status, remote.status)
                thumbnailUrl = preferNonBlankNullableMin(local.thumbnailUrl, remote.thumbnailUrl)
                favorite = local.favorite || remote.favorite
                viewerFlags = preferNonZeroMin(local.viewerFlags, remote.viewerFlags)
                chapterFlags = preferNonZeroMin(local.chapterFlags, remote.chapterFlags)
                categories = preferNonEmptyMinList(
                    local.categories.distinct().sorted(),
                    remote.categories.distinct().sorted(),
                )
                notes = preferNonBlankNullableMin(local.notes, remote.notes)
                excludedScanlators = preferNonEmptyMinList(
                    local.excludedScanlators.distinct().sorted(),
                    remote.excludedScanlators.distinct().sorted(),
                )
                updateStrategy = preferNonZeroMin(local.updateStrategy.toLong(), remote.updateStrategy.toLong()).toInt()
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
            chapterGroupChoice = mergedChapterGroupChoice(local, remote),
            chapterGroupChoiceUpdatedAt = maxOf(local.chapterGroupChoiceUpdatedAt, remote.chapterGroupChoiceUpdatedAt),
            readingAnchor = MeowmiReadingAnchor.mergeRaw(local.readingAnchor, remote.readingAnchor),
            activityV1 = MeowmiReadingActivity.mergeRaw(local.activityV1, remote.activityV1),
        )
    }

    /**
     * The translation group chosen last wins, whichever device has the newer title details. Chosen at the
     * same moment, every device settles on the same one.
     */
    private fun mergedChapterGroupChoice(local: SyncMangaV1, remote: SyncMangaV1): String? {
        return when {
            local.chapterGroupChoiceUpdatedAt > remote.chapterGroupChoiceUpdatedAt -> local.chapterGroupChoice
            remote.chapterGroupChoiceUpdatedAt > local.chapterGroupChoiceUpdatedAt -> remote.chapterGroupChoice
            else -> preferNonBlankNullableMin(local.chapterGroupChoice, remote.chapterGroupChoice)
        }
    }

    private fun mergeChapters(
        localChapters: List<SyncChapterV1>,
        remoteChapters: List<SyncChapterV1>,
    ): List<SyncChapterV1> {
        val combined = LinkedHashMap<String, SyncChapterV1>()
        for (ch in localChapters + remoteChapters) {
            val prev = combined[ch.url]
            combined[ch.url] = if (prev == null) ch else mergeChapter(prev, ch)
        }
        return combined.values.sortedWith(compareBy<SyncChapterV1>({ it.sourceOrder }, { it.url }))
    }

    private fun mergeChapter(local: SyncChapterV1, remote: SyncChapterV1): SyncChapterV1 {
        val read: Boolean
        val bookmark: Boolean
        val lastPageRead: Long
        val lastModifiedAt: Long
        val name: String
        val scanlator: String?
        val chapterNumber: Double
        val sourceOrder: Long

        when {
            local.lastModifiedAt > remote.lastModifiedAt -> {
                read = local.read
                bookmark = local.bookmark
                lastPageRead = local.lastPageRead
                lastModifiedAt = local.lastModifiedAt
                name = local.name.ifBlank { remote.name }
                scanlator = local.scanlator?.takeIf { it.isNotBlank() }
                    ?: remote.scanlator?.takeIf { it.isNotBlank() }
                chapterNumber = if (local.chapterNumber >= 0.0) local.chapterNumber else remote.chapterNumber
                sourceOrder = if (local.sourceOrder != 0L) local.sourceOrder else remote.sourceOrder
            }
            remote.lastModifiedAt > local.lastModifiedAt -> {
                read = remote.read
                bookmark = remote.bookmark
                lastPageRead = remote.lastPageRead
                lastModifiedAt = remote.lastModifiedAt
                name = remote.name.ifBlank { local.name }
                scanlator = remote.scanlator?.takeIf { it.isNotBlank() }
                    ?: local.scanlator?.takeIf { it.isNotBlank() }
                chapterNumber = if (remote.chapterNumber >= 0.0) remote.chapterNumber else local.chapterNumber
                sourceOrder = if (remote.sourceOrder != 0L) remote.sourceOrder else local.sourceOrder
            }
            else -> {
                read = local.read || remote.read
                bookmark = local.bookmark || remote.bookmark
                lastPageRead = maxOf(local.lastPageRead, remote.lastPageRead)
                lastModifiedAt = local.lastModifiedAt
                name = preferNonBlankMin(local.name, remote.name)
                scanlator = preferNonBlankNullableMin(local.scanlator, remote.scanlator)
                chapterNumber = when {
                    local.chapterNumber >= 0.0 && remote.chapterNumber >= 0.0 ->
                        minOf(local.chapterNumber, remote.chapterNumber)
                    local.chapterNumber >= 0.0 -> local.chapterNumber
                    else -> remote.chapterNumber
                }
                sourceOrder = preferNonZeroMin(local.sourceOrder, remote.sourceOrder)
            }
        }

        return SyncChapterV1(
            url = local.url,
            name = name,
            scanlator = scanlator,
            read = read,
            bookmark = bookmark,
            lastPageRead = lastPageRead,
            chapterNumber = chapterNumber,
            sourceOrder = sourceOrder,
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
        val combined = LinkedHashMap<Long, SyncTrackV1>()
        for (tr in localTracks + remoteTracks) {
            val prev = combined[tr.trackerId]
            combined[tr.trackerId] = if (prev == null) tr else mergeTrack(prev, tr)
        }
        return combined.values.sortedBy { it.trackerId }
    }

    private fun mergeTrack(a: SyncTrackV1, b: SyncTrackV1): SyncTrackV1 {
        return when {
            a.updatedAt > b.updatedAt -> a
            b.updatedAt > a.updatedAt -> b
            a.lastChapterRead > b.lastChapterRead -> a
            b.lastChapterRead > a.lastChapterRead -> b
            compareTrackTieKey(a, b) <= 0 -> a
            else -> b
        }
    }

    private fun compareTrackTieKey(a: SyncTrackV1, b: SyncTrackV1): Int {
        var cmp = a.remoteId.compareTo(b.remoteId)
        if (cmp != 0) return cmp
        cmp = a.status.compareTo(b.status)
        if (cmp != 0) return cmp
        cmp = a.totalChapters.compareTo(b.totalChapters)
        if (cmp != 0) return cmp
        cmp = a.score.compareTo(b.score)
        if (cmp != 0) return cmp
        cmp = a.title.compareTo(b.title)
        if (cmp != 0) return cmp
        cmp = a.remoteUrl.compareTo(b.remoteUrl)
        if (cmp != 0) return cmp
        cmp = a.startDate.compareTo(b.startDate)
        if (cmp != 0) return cmp
        return a.finishDate.compareTo(b.finishDate)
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

        val combined = LinkedHashMap<Pair<Long, String>, SyncUnifiedWorkV1>()
        for (work in localWorks + remoteWorks) {
            val key = work.primarySource to work.primaryUrl
            val normalized = work.copy(
                sources = work.sources.sortedWith(
                    compareBy<SyncWorkSourceV1>({ it.priority }, { it.source }, { it.url }),
                ),
            )
            val prev = combined[key]
            combined[key] = if (prev == null) {
                normalized
            } else {
                mergeUnifiedWork(prev, normalized)
            }
        }

        val surviving = mutableListOf<SyncUnifiedWorkV1>()
        for ((key, merged) in combined) {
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

    private fun mergeUnifiedWork(
        local: SyncUnifiedWorkV1,
        remote: SyncUnifiedWorkV1,
    ): SyncUnifiedWorkV1 {
        if (local.updatedAt > remote.updatedAt) {
            return local.copy(
                sources = withMissingTitlesFrom(local.sources, remote.sources).sortedWith(
                    compareBy<SyncWorkSourceV1>({ it.priority }, { it.source }, { it.url }),
                ),
            )
        }
        if (remote.updatedAt > local.updatedAt) {
            return remote.copy(
                sources = withMissingTitlesFrom(remote.sources, local.sources).sortedWith(
                    compareBy<SyncWorkSourceV1>({ it.priority }, { it.source }, { it.url }),
                ),
            )
        }
        val srcMap = LinkedHashMap<Pair<Long, String>, SyncWorkSourceV1>()
        for (ws in local.sources + remote.sources) {
            val key = ws.source to ws.url
            val prev = srcMap[key]
            srcMap[key] = if (prev == null) {
                ws
            } else {
                SyncWorkSourceV1(
                    source = ws.source,
                    url = ws.url,
                    priority = minOf(prev.priority, ws.priority),
                    title = preferNonBlankNullableMin(prev.title, ws.title),
                )
            }
        }
        return SyncUnifiedWorkV1(
            primarySource = local.primarySource,
            primaryUrl = local.primaryUrl,
            downloadMode = preferNonBlankMin(local.downloadMode, remote.downloadMode),
            checkAllSources = local.checkAllSources || remote.checkAllSources,
            updatedAt = maxOf(local.updatedAt, remote.updatedAt),
            sources = srcMap.values.sortedWith(
                compareBy<SyncWorkSourceV1>({ it.priority }, { it.source }, { it.url }),
            ),
        )
    }

    /**
     * A linked title's name travels with the link so a device that never opened it can add it. The side
     * whose links win may not know a name the other side does; the links stay the winner's, and only a
     * missing name is filled in.
     */
    private fun withMissingTitlesFrom(
        winner: List<SyncWorkSourceV1>,
        other: List<SyncWorkSourceV1>,
    ): List<SyncWorkSourceV1> {
        if (winner.none { it.title.isNullOrBlank() }) return winner
        val known = other
            .filterNot { it.title.isNullOrBlank() }
            .associate { (it.source to it.url) to it.title }
        if (known.isEmpty()) return winner
        return winner.map { ws ->
            if (ws.title.isNullOrBlank()) ws.copy(title = known[ws.source to ws.url]) else ws
        }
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

        val combined = LinkedHashMap<String, SyncPanelBookmarkV1>()
        for (bm in localBookmarks + remoteBookmarks) {
            val prev = combined[bm.bookmarkKey]
            combined[bm.bookmarkKey] = if (prev == null) {
                bm
            } else {
                mergePanelBookmark(prev, bm)
            }
        }

        val surviving = mutableListOf<SyncPanelBookmarkV1>()
        for ((key, merged) in combined) {
            val deletedAt = tombstones[key]
            if (deletedAt != null && deletedAt > merged.createdAt) {
                continue
            }
            tombstones.remove(key)
            surviving.add(merged)
        }

        val sortedBookmarks = surviving.sortedBy { it.bookmarkKey }
        val sortedTombstones = tombstones.entries
            .map { (key, deletedAt) -> SyncBookmarkTombstoneV1(bookmarkKey = key, deletedAt = deletedAt) }
            .sortedBy { it.bookmarkKey }

        return sortedBookmarks to sortedTombstones
    }

    private fun mergePanelBookmark(
        local: SyncPanelBookmarkV1,
        remote: SyncPanelBookmarkV1,
    ): SyncPanelBookmarkV1 {
        if (local.createdAt != remote.createdAt) {
            val (winner, loser) = if (local.createdAt > remote.createdAt) local to remote else remote to local
            return SyncPanelBookmarkV1(
                bookmarkKey = winner.bookmarkKey,
                source = winner.source,
                mangaUrl = winner.mangaUrl,
                chapterUrl = winner.chapterUrl,
                pageIndex = winner.pageIndex,
                note = winner.note?.takeIf { it.isNotBlank() } ?: loser.note,
                mangaTitle = winner.mangaTitle?.takeIf { it.isNotBlank() } ?: loser.mangaTitle,
                chapterTitle = winner.chapterTitle?.takeIf { it.isNotBlank() } ?: loser.chapterTitle,
                createdAt = winner.createdAt,
                snapshotFileName = winner.snapshotFileName?.takeIf { it.isNotBlank() } ?: loser.snapshotFileName,
                snapshotSha256 = winner.snapshotSha256?.takeIf { it.isNotBlank() } ?: loser.snapshotSha256,
            )
        }
        return SyncPanelBookmarkV1(
            bookmarkKey = preferNonBlankMin(local.bookmarkKey, remote.bookmarkKey),
            source = minOf(local.source, remote.source),
            mangaUrl = preferNonBlankMin(local.mangaUrl, remote.mangaUrl),
            chapterUrl = preferNonBlankMin(local.chapterUrl, remote.chapterUrl),
            pageIndex = minOf(local.pageIndex, remote.pageIndex),
            note = preferNonBlankNullableMin(local.note, remote.note),
            mangaTitle = preferNonBlankNullableMin(local.mangaTitle, remote.mangaTitle),
            chapterTitle = preferNonBlankNullableMin(local.chapterTitle, remote.chapterTitle),
            createdAt = local.createdAt,
            snapshotFileName = preferNonBlankNullableMin(local.snapshotFileName, remote.snapshotFileName),
            snapshotSha256 = preferNonBlankNullableMin(local.snapshotSha256, remote.snapshotSha256),
        )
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

        val combined = LinkedHashMap<String, SyncExtensionRepoV1>()
        for (repo in localRepos + remoteRepos) {
            val key = MeowmiSyncCodec.normalizeRepoUrl(repo.indexUrl)
            if (key.isEmpty()) continue
            val normalized = normalizeExtensionRepo(repo, key)
            val prev = combined[key]
            combined[key] = if (prev == null) normalized else mergeExtensionRepo(prev, normalized)
        }

        val surviving = mutableListOf<SyncExtensionRepoV1>()
        for ((url, merged) in combined) {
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
        return when {
            local.updatedAt > remote.updatedAt -> SyncExtensionRepoV1(
                indexUrl = MeowmiSyncCodec.normalizeRepoUrl(local.indexUrl),
                name = local.name.ifBlank { remote.name },
                signingKey = local.signingKey?.takeIf { it.isNotBlank() }
                    ?: remote.signingKey?.takeIf { it.isNotBlank() },
                isLegacy = local.isLegacy ?: remote.isLegacy,
                extensionListUrl = local.extensionListUrl?.takeIf { it.isNotBlank() }
                    ?: remote.extensionListUrl?.takeIf { it.isNotBlank() },
                updatedAt = local.updatedAt,
            )
            remote.updatedAt > local.updatedAt -> SyncExtensionRepoV1(
                indexUrl = MeowmiSyncCodec.normalizeRepoUrl(remote.indexUrl),
                name = remote.name.ifBlank { local.name },
                signingKey = remote.signingKey?.takeIf { it.isNotBlank() }
                    ?: local.signingKey?.takeIf { it.isNotBlank() },
                isLegacy = remote.isLegacy ?: local.isLegacy,
                extensionListUrl = remote.extensionListUrl?.takeIf { it.isNotBlank() }
                    ?: local.extensionListUrl?.takeIf { it.isNotBlank() },
                updatedAt = remote.updatedAt,
            )
            else -> SyncExtensionRepoV1(
                indexUrl = MeowmiSyncCodec.normalizeRepoUrl(local.indexUrl),
                name = preferNonBlankMin(local.name, remote.name),
                signingKey = preferNonBlankNullableMin(local.signingKey, remote.signingKey),
                isLegacy = when {
                    local.isLegacy != null && remote.isLegacy != null -> local.isLegacy && remote.isLegacy
                    else -> local.isLegacy ?: remote.isLegacy
                },
                extensionListUrl = preferNonBlankNullableMin(local.extensionListUrl, remote.extensionListUrl),
                updatedAt = local.updatedAt,
            )
        }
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

        val combined = LinkedHashMap<String, SyncExtensionV1>()
        for (ext in localExtensions + remoteExtensions) {
            val key = MeowmiSyncCodec.normalizePkgName(ext.pkgName)
            if (key.isEmpty()) continue
            val normalized = normalizeExtension(ext, key)
            val prev = combined[key]
            combined[key] = if (prev == null) normalized else mergeExtension(prev, normalized)
        }

        val surviving = mutableListOf<SyncExtensionV1>()
        for ((pkg, merged) in combined) {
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
        val localRepo = local.repoUrl?.let(MeowmiSyncCodec::normalizeRepoUrl)?.takeIf { it.isNotBlank() }
        val remoteRepo = remote.repoUrl?.let(MeowmiSyncCodec::normalizeRepoUrl)?.takeIf { it.isNotBlank() }
        return when {
            local.updatedAt > remote.updatedAt -> SyncExtensionV1(
                pkgName = MeowmiSyncCodec.normalizePkgName(local.pkgName),
                name = local.name.ifBlank { remote.name },
                lang = local.lang.ifBlank { remote.lang },
                repoUrl = localRepo ?: remoteRepo,
                versionCode = if (local.versionCode > 0L) local.versionCode else remote.versionCode,
                updatedAt = local.updatedAt,
            )
            remote.updatedAt > local.updatedAt -> SyncExtensionV1(
                pkgName = MeowmiSyncCodec.normalizePkgName(remote.pkgName),
                name = remote.name.ifBlank { local.name },
                lang = remote.lang.ifBlank { local.lang },
                repoUrl = remoteRepo ?: localRepo,
                versionCode = if (remote.versionCode > 0L) remote.versionCode else local.versionCode,
                updatedAt = remote.updatedAt,
            )
            else -> SyncExtensionV1(
                pkgName = MeowmiSyncCodec.normalizePkgName(local.pkgName),
                name = preferNonBlankMin(local.name, remote.name),
                lang = preferNonBlankMin(local.lang, remote.lang),
                repoUrl = preferNonBlankNullableMin(localRepo, remoteRepo),
                versionCode = maxOf(local.versionCode, remote.versionCode),
                updatedAt = local.updatedAt,
            )
        }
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
            else -> preferNonEmptyMinList(localPriority, remotePriority)
        }
        return mergedPriority to mergedUpdatedAt
    }

    private fun mergeSources(
        localSources: List<SyncSourceV1>,
        remoteSources: List<SyncSourceV1>,
    ): List<SyncSourceV1> {
        val combined = LinkedHashMap<Long, SyncSourceV1>()
        for (src in localSources + remoteSources) {
            val prev = combined[src.sourceId]
            combined[src.sourceId] = if (prev == null) {
                src
            } else {
                SyncSourceV1(
                    sourceId = src.sourceId,
                    name = preferNonBlankMin(prev.name, src.name),
                )
            }
        }
        return combined.values.sortedBy { it.sourceId }
    }

    private fun earliestPositive(a: Long, b: Long): Long {
        return when {
            a > 0L && b > 0L -> minOf(a, b)
            a > 0L -> a
            else -> b
        }
    }

    private fun preferNonZeroMin(a: Long, b: Long): Long {
        return when {
            a != 0L && b != 0L -> minOf(a, b)
            a != 0L -> a
            else -> b
        }
    }

    private fun preferNonBlankMin(a: String, b: String): String {
        return when {
            a.isNotBlank() && b.isNotBlank() -> minOf(a, b)
            a.isNotBlank() -> a
            b.isNotBlank() -> b
            else -> minOf(a, b)
        }
    }

    private fun preferNonBlankNullableMin(a: String?, b: String?): String? {
        val aClean = a?.takeIf { it.isNotBlank() }
        val bClean = b?.takeIf { it.isNotBlank() }
        return when {
            aClean != null && bClean != null -> minOf(aClean, bClean)
            aClean != null -> aClean
            bClean != null -> bClean
            else -> a ?: b
        }
    }

    private fun preferNonEmptyMinList(a: List<String>, b: List<String>): List<String> {
        return when {
            a.isNotEmpty() && b.isNotEmpty() -> if (compareStringLists(a, b) <= 0) a else b
            a.isNotEmpty() -> a
            b.isNotEmpty() -> b
            else -> emptyList()
        }
    }

    private fun compareStringLists(a: List<String>, b: List<String>): Int {
        val minSize = minOf(a.size, b.size)
        for (i in 0 until minSize) {
            val cmp = a[i].compareTo(b[i])
            if (cmp != 0) return cmp
        }
        return a.size.compareTo(b.size)
    }
}
