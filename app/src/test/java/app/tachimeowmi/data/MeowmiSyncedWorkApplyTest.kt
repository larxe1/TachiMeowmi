package app.tachimeowmi.data

import eu.kanade.domain.manga.interactor.UpdateManga
import eu.kanade.tachiyomi.data.cache.CoverCache
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.longs.shouldBeGreaterThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.category.interactor.SetMangaCategories
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.chapter.interactor.UpdateChapter
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.model.ChapterUpdate
import tachiyomi.domain.history.interactor.GetHistory
import tachiyomi.domain.history.interactor.UpsertHistory
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.MangaUpdate
import tachiyomi.domain.track.interactor.GetTracks
import tachiyomi.domain.track.interactor.UpsertTrack
import kotlin.time.Instant

/**
 * Linked sources that arrive through sync: a link, an unlink, a promotion or an ending made on another
 * device must end up the same here, without ever looking like a newer local edit. Every source and
 * title name here is invented.
 */
@Execution(ExecutionMode.CONCURRENT)
class MeowmiSyncedWorkApplyTest {

    private companion object {
        const val LANTERNFISH = 11L
        const val QUILLPAPER = 12L
        const val SALTGLASS = 14L

        // The same title, "Clockwork Orchard", as three sources carry it.
        const val ON_LANTERNFISH = 100L
        const val ON_QUILLPAPER = 200L
        const val ON_SALTGLASS = 300L

        const val READING_SHELF = 7L
    }

    /** A phone holding the title in its library from Lanternfish, and bare entries for the other two. */
    private class Phone {
        val db = MeowmiMetaDatabase.createInMemory()
        val mangas = HashMap<Long, Manga>()
        val chapters = HashMap<Long, List<Chapter>>()
        val shelves = HashMap<Long, List<Long>>()
        val chapterUpdates = ArrayList<ChapterUpdate>()
        var unreachableMangaId: Long? = null

        private val getManga = mockk<GetManga>()
        private val updateManga = mockk<UpdateManga>()
        private val getChapters = mockk<GetChaptersByMangaId>()
        private val updateChapter = mockk<UpdateChapter>()
        private val getCategories = mockk<GetCategories>()
        private val setMangaCategories = mockk<SetMangaCategories>()
        private val getTracks = mockk<GetTracks>()
        private val getHistory = mockk<GetHistory>()

        val repo: MeowmiMultiSourceRepository

        init {
            mangas[ON_LANTERNFISH] = entry(ON_LANTERNFISH, LANTERNFISH, inLibrary = true)
            mangas[ON_QUILLPAPER] = entry(ON_QUILLPAPER, QUILLPAPER, inLibrary = false)
            mangas[ON_SALTGLASS] = entry(ON_SALTGLASS, SALTGLASS, inLibrary = false)
            shelves[ON_LANTERNFISH] = listOf(READING_SHELF)

            coEvery { getManga.await(any()) } answers { mangas[firstArg()] }
            coEvery { updateManga.await(any()) } answers {
                applyUpdate(firstArg())
                true
            }
            coEvery { updateManga.awaitAll(any()) } answers {
                firstArg<List<MangaUpdate>>().forEach { applyUpdate(it) }
                true
            }
            coEvery { getChapters.await(any(), any()) } answers {
                val mangaId = firstArg<Long>()
                check(mangaId != unreachableMangaId) { "chapters of $mangaId could not be read" }
                chapters[mangaId].orEmpty()
            }
            coEvery { updateChapter.awaitAll(any()) } answers {
                chapterUpdates.addAll(firstArg<List<ChapterUpdate>>())
            }
            coEvery { getCategories.await(any<Long>()) } answers {
                shelves[firstArg()].orEmpty().map { Category(id = it, name = "Shelf $it", order = it, flags = 0L) }
            }
            coEvery { setMangaCategories.await(any(), any()) } answers {
                shelves[firstArg()] = secondArg()
            }
            coEvery { getTracks.await(any()) } returns emptyList()
            coEvery { getHistory.await(any()) } returns emptyList()

            repo = MeowmiMultiSourceRepository(
                database = db,
                getManga = getManga,
                updateManga = updateManga,
                getChaptersByMangaId = getChapters,
                updateChapter = updateChapter,
                getCategories = getCategories,
                setMangaCategories = setMangaCategories,
                getTracks = getTracks,
                upsertTrack = mockk<UpsertTrack>(relaxed = true),
                getHistory = getHistory,
                upsertHistory = mockk<UpsertHistory>(relaxed = true),
                coverCache = mockk<CoverCache>(relaxed = true),
            )
        }

        private fun entry(id: Long, source: Long, inLibrary: Boolean) = Manga.create().copy(
            id = id,
            source = source,
            url = "/$source/clockwork-orchard",
            title = "Clockwork Orchard",
            favoriteAt = if (inLibrary) Instant.fromEpochMilliseconds(1_000L) else null,
        )

        private fun applyUpdate(update: MangaUpdate) {
            val current = mangas.getValue(update.id)
            if (update.isSet(MangaUpdate::favoriteAt)) {
                mangas[update.id] = current.copy(favoriteAt = update.favoriteAt)
            }
        }

        fun inLibrary(mangaId: Long): Boolean = mangas.getValue(mangaId).favorite

        fun work(): UnifiedWork? = db.getAllWorks().values.singleOrNull()

        fun linkedIds(): List<Long> = work()?.sources.orEmpty().sortedBy { it.priority }.map { it.mangaId }

        fun changedAt(): Long? = work()?.let { db.getWorkUpdatedAtMap()[it.workId] }

        suspend fun sync(
            lead: Long,
            vararg backups: Long,
            at: Long,
            mode: DownloadMode = DownloadMode.WATERFALL_FAILOVER,
            checkAll: Boolean = false,
            keepLinked: suspend (WorkSourceLink) -> Boolean = { false },
        ): UnifiedWork? = repo.applySyncedWork(
            primary = source(lead),
            backups = backups.map { source(it) },
            downloadMode = mode,
            checkAllSources = checkAll,
            updatedAt = at,
            keepLinked = keepLinked,
        )

        private fun source(mangaId: Long) = SyncedWorkSource(mangaId, mangas.getValue(mangaId).source)
    }

    private fun chapter(id: Long, mangaId: Long, number: Double, read: Boolean) = Chapter.create().copy(
        id = id,
        mangaId = mangaId,
        chapterNumber = number,
        name = "Chapter $number",
        url = "/m/$mangaId/c/$id",
        read = read,
    )

    @Test
    fun `a link made on another device is applied and keeps the time it was made`() = runTest {
        val phone = Phone()

        val applied = phone.sync(
            ON_LANTERNFISH,
            ON_QUILLPAPER,
            at = 5_000L,
            mode = DownloadMode.SPREAD_ANTI_THROTTLE,
            checkAll = true,
        )

        applied shouldNotBe null
        phone.linkedIds() shouldContainExactly listOf(ON_LANTERNFISH, ON_QUILLPAPER)
        phone.work()?.primaryMangaId shouldBe ON_LANTERNFISH
        phone.work()?.downloadMode shouldBe DownloadMode.SPREAD_ANTI_THROTTLE
        phone.work()?.checkAllSources shouldBe true
        phone.changedAt() shouldBe 5_000L
        // The screens follow this flow, so the link shows up without reopening anything.
        phone.repo.getWorkForManga(ON_QUILLPAPER)?.primaryMangaId shouldBe ON_LANTERNFISH
        phone.inLibrary(ON_LANTERNFISH) shouldBe true
        phone.inLibrary(ON_QUILLPAPER) shouldBe false
    }

    @Test
    fun `applying the same links again never moves their time forward`() = runTest {
        val phone = Phone()
        phone.sync(ON_LANTERNFISH, ON_QUILLPAPER, at = 5_000L)
        val workId = phone.work()?.workId

        phone.sync(ON_LANTERNFISH, ON_QUILLPAPER, at = 5_000L)

        phone.work()?.workId shouldBe workId
        phone.linkedIds() shouldContainExactly listOf(ON_LANTERNFISH, ON_QUILLPAPER)
        phone.changedAt() shouldBe 5_000L
    }

    @Test
    fun `a link made here by hand is timed now so it is not mistaken for an old one`() = runTest {
        val phone = Phone()
        phone.sync(ON_LANTERNFISH, ON_QUILLPAPER, at = 5_000L)
        val before = System.currentTimeMillis()

        phone.repo.linkSource(ON_LANTERNFISH, ON_SALTGLASS, SALTGLASS)

        phone.linkedIds() shouldContainExactly listOf(ON_LANTERNFISH, ON_QUILLPAPER, ON_SALTGLASS)
        phone.changedAt()!! shouldBeGreaterThanOrEqual before

        // Control: linking what is already linked is no edit and leaves the time alone.
        phone.db.touchWork(phone.work()!!.workId, 6_000L)
        phone.repo.linkSource(ON_LANTERNFISH, ON_SALTGLASS, SALTGLASS)
        phone.changedAt() shouldBe 6_000L
    }

    @Test
    fun `a source unlinked on another device is unlinked here`() = runTest {
        val phone = Phone()
        phone.sync(ON_LANTERNFISH, ON_QUILLPAPER, ON_SALTGLASS, at = 5_000L)

        phone.sync(ON_LANTERNFISH, ON_SALTGLASS, at = 7_000L)

        phone.linkedIds() shouldContainExactly listOf(ON_LANTERNFISH, ON_SALTGLASS)
        phone.changedAt() shouldBe 7_000L
        phone.repo.getWorkForManga(ON_QUILLPAPER) shouldBe null
        phone.inLibrary(ON_LANTERNFISH) shouldBe true
    }

    @Test
    fun `a new order made on another device is taken over`() = runTest {
        val phone = Phone()
        phone.sync(ON_LANTERNFISH, ON_QUILLPAPER, ON_SALTGLASS, at = 5_000L)

        phone.sync(ON_LANTERNFISH, ON_SALTGLASS, ON_QUILLPAPER, at = 7_000L)

        phone.linkedIds() shouldContainExactly listOf(ON_LANTERNFISH, ON_SALTGLASS, ON_QUILLPAPER)
        phone.changedAt() shouldBe 7_000L
    }

    @Test
    fun `links edited here later are not overridden by an older change`() = runTest {
        val phone = Phone()
        phone.sync(ON_LANTERNFISH, ON_QUILLPAPER, at = 7_000L)

        val applied = phone.sync(ON_LANTERNFISH, ON_SALTGLASS, at = 5_000L)

        applied shouldBe null
        phone.linkedIds() shouldContainExactly listOf(ON_LANTERNFISH, ON_QUILLPAPER)
        phone.changedAt() shouldBe 7_000L
    }

    @Test
    fun `a source promoted on another device leads here too and the old lead stays linked`() = runTest {
        val phone = Phone()
        phone.sync(ON_LANTERNFISH, ON_QUILLPAPER, ON_SALTGLASS, at = 5_000L)
        val workId = phone.work()?.workId

        phone.sync(ON_QUILLPAPER, ON_LANTERNFISH, ON_SALTGLASS, at = 7_000L)

        // The same work is carried on, so nothing downloaded or read is orphaned.
        phone.work()?.workId shouldBe workId
        phone.work()?.primaryMangaId shouldBe ON_QUILLPAPER
        phone.linkedIds() shouldContainExactly listOf(ON_QUILLPAPER, ON_LANTERNFISH, ON_SALTGLASS)
        phone.changedAt() shouldBe 7_000L
        // The library entry moves with the lead, shelves included, and the title is listed only once.
        phone.inLibrary(ON_QUILLPAPER) shouldBe true
        phone.inLibrary(ON_LANTERNFISH) shouldBe false
        phone.inLibrary(ON_SALTGLASS) shouldBe false
        phone.shelves[ON_QUILLPAPER] shouldBe listOf(READING_SHELF)
    }

    @Test
    fun `a source promoted on another device before this one ever linked it still takes the lead`() = runTest {
        // Linked and promoted on the PC in one sitting: this phone only knows the old lead's work.
        val phone = Phone()
        phone.sync(ON_LANTERNFISH, ON_SALTGLASS, at = 5_000L)
        val workId = phone.work()?.workId

        phone.sync(ON_QUILLPAPER, ON_LANTERNFISH, ON_SALTGLASS, at = 7_000L)

        phone.work()?.workId shouldBe workId
        phone.linkedIds() shouldContainExactly listOf(ON_QUILLPAPER, ON_LANTERNFISH, ON_SALTGLASS)
        phone.inLibrary(ON_QUILLPAPER) shouldBe true
        phone.inLibrary(ON_LANTERNFISH) shouldBe false
    }

    @Test
    fun `links ended on another device are let go and the title stays in the library`() = runTest {
        val phone = Phone()
        phone.sync(ON_LANTERNFISH, ON_QUILLPAPER, ON_SALTGLASS, at = 5_000L)

        val dissolved = phone.repo.dissolveWork(ON_LANTERNFISH, deletedAt = 7_000L)

        dissolved shouldBe true
        phone.db.getAllWorks().values.shouldBeEmpty()
        phone.repo.getWorkForManga(ON_LANTERNFISH) shouldBe null
        // The title is not swapped for one of its former backups.
        phone.inLibrary(ON_LANTERNFISH) shouldBe true
        phone.inLibrary(ON_QUILLPAPER) shouldBe false
        phone.inLibrary(ON_SALTGLASS) shouldBe false
        phone.shelves[ON_LANTERNFISH] shouldBe listOf(READING_SHELF)
    }

    @Test
    fun `unlinking the lead by hand moves the library entry to the next source`() = runTest {
        // Right for a person who unlinks the first source, and the reason links ended through sync are
        // dissolved instead: unlinked one by one, lead first, the title was swapped for its backup.
        val phone = Phone()
        phone.sync(ON_LANTERNFISH, ON_QUILLPAPER, at = 5_000L)
        val workId = phone.work()!!.workId

        phone.repo.unlinkSource(workId, ON_LANTERNFISH)
        phone.repo.unlinkSource(workId, ON_QUILLPAPER)

        phone.db.getAllWorks().values.shouldBeEmpty()
        phone.inLibrary(ON_LANTERNFISH) shouldBe false
        phone.inLibrary(ON_QUILLPAPER) shouldBe true
    }

    @Test
    fun `an ending older than the links here, or for a mere backup, ends nothing`() = runTest {
        val phone = Phone()
        phone.sync(ON_LANTERNFISH, ON_QUILLPAPER, at = 5_000L)

        phone.repo.dissolveWork(ON_LANTERNFISH, deletedAt = 4_000L) shouldBe false
        // Quillpaper is linked to the title but does not lead it; an ending for it is another work's.
        phone.repo.dissolveWork(ON_QUILLPAPER, deletedAt = 9_000L) shouldBe false
        phone.repo.dissolveWork(ON_SALTGLASS, deletedAt = 9_000L) shouldBe false

        phone.linkedIds() shouldContainExactly listOf(ON_LANTERNFISH, ON_QUILLPAPER)
        phone.changedAt() shouldBe 5_000L
    }

    @Test
    fun `a title replaced on another device hands over to the new source`() = runTest {
        // Migrating on the PC ends the old lead's links and starts a work led by the new source.
        val phone = Phone()
        phone.sync(ON_LANTERNFISH, ON_SALTGLASS, at = 5_000L)

        phone.repo.dissolveWork(ON_LANTERNFISH, deletedAt = 7_000L) shouldBe true
        phone.sync(ON_QUILLPAPER, ON_SALTGLASS, at = 7_000L)

        phone.work()?.primaryMangaId shouldBe ON_QUILLPAPER
        phone.linkedIds() shouldContainExactly listOf(ON_QUILLPAPER, ON_SALTGLASS)
        phone.repo.getWorkForManga(ON_LANTERNFISH) shouldBe null
    }

    @Test
    fun `a work led here by a title the synced work does not list is left alone`() = runTest {
        // Two devices disagree about who leads. Nothing is taken out of this library to settle it.
        val phone = Phone()
        phone.sync(ON_LANTERNFISH, ON_QUILLPAPER, at = 5_000L)

        val applied = phone.sync(ON_QUILLPAPER, ON_SALTGLASS, at = 7_000L)

        applied shouldBe null
        phone.work()?.primaryMangaId shouldBe ON_LANTERNFISH
        phone.linkedIds() shouldContainExactly listOf(ON_LANTERNFISH, ON_QUILLPAPER)
        phone.inLibrary(ON_LANTERNFISH) shouldBe true
        phone.changedAt() shouldBe 5_000L
    }

    @Test
    fun `a link the caller holds back is kept when the synced work does not list it`() = runTest {
        val phone = Phone()
        phone.sync(ON_LANTERNFISH, ON_QUILLPAPER, ON_SALTGLASS, at = 5_000L)

        phone.sync(ON_LANTERNFISH, ON_QUILLPAPER, at = 7_000L, keepLinked = { it.mangaId == ON_SALTGLASS })

        phone.linkedIds() shouldContainExactly listOf(ON_LANTERNFISH, ON_QUILLPAPER, ON_SALTGLASS)
    }

    @Test
    fun `a title sent with nothing linked ends the links here and is never linked to itself`() = runTest {
        val phone = Phone()

        // Nothing is linked here or there: no empty work is made.
        phone.sync(ON_LANTERNFISH, at = 5_000L) shouldBe null
        phone.db.getAllWorks().values.shouldBeEmpty()

        // Another phone unlinked its last source and kept the title.
        phone.sync(ON_LANTERNFISH, ON_QUILLPAPER, at = 5_000L)
        phone.sync(ON_LANTERNFISH, at = 7_000L)
        phone.linkedIds() shouldContainExactly listOf(ON_LANTERNFISH)
        phone.changedAt() shouldBe 7_000L
        phone.inLibrary(ON_LANTERNFISH) shouldBe true
    }

    @Test
    fun `an apply that is interrupted halfway is applied again on the next sync`() = runTest {
        val phone = Phone()
        phone.sync(ON_LANTERNFISH, ON_QUILLPAPER, at = 5_000L)
        phone.chapters[ON_LANTERNFISH] = listOf(chapter(1L, ON_LANTERNFISH, 1.0, read = true))

        phone.unreachableMangaId = ON_SALTGLASS
        shouldThrow<IllegalStateException> {
            phone.sync(ON_LANTERNFISH, ON_SALTGLASS, at = 7_000L)
        }
        // Half done, the work still carries its old time, so the newer change wins again next time.
        phone.changedAt() shouldBe 5_000L

        phone.unreachableMangaId = null
        phone.sync(ON_LANTERNFISH, ON_SALTGLASS, at = 7_000L)
        phone.linkedIds() shouldContainExactly listOf(ON_LANTERNFISH, ON_SALTGLASS)
        phone.changedAt() shouldBe 7_000L
    }

    @Test
    fun `chapters read on the title count as read on a linked source once it has chapters`() = runTest {
        val phone = Phone()
        phone.sync(ON_LANTERNFISH, ON_QUILLPAPER, at = 5_000L)
        phone.chapters[ON_LANTERNFISH] = listOf(
            chapter(1L, ON_LANTERNFISH, 1.0, read = true),
            chapter(2L, ON_LANTERNFISH, 2.0, read = false),
        )
        phone.chapters[ON_QUILLPAPER] = listOf(
            chapter(11L, ON_QUILLPAPER, 1.0, read = false),
            chapter(12L, ON_QUILLPAPER, 2.0, read = false),
        )

        phone.repo.mirrorProgressWithPrimary(ON_QUILLPAPER)

        phone.chapterUpdates.map { it.id to it.read } shouldContainExactly listOf(11L to true)

        // Control: asked for the title itself, or for an entry linked to nothing, it does nothing.
        phone.chapterUpdates.clear()
        phone.repo.mirrorProgressWithPrimary(ON_LANTERNFISH)
        phone.repo.mirrorProgressWithPrimary(ON_SALTGLASS)
        phone.chapterUpdates.shouldBeEmpty()
    }
}
