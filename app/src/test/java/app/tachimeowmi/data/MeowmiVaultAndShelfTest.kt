package app.tachimeowmi.data

import app.tachimeowmi.ui.home.SmartShelfSort
import app.tachimeowmi.ui.home.sortSmartShelfItems
import eu.kanade.tachiyomi.source.model.UpdateStrategy
import eu.kanade.tachiyomi.ui.library.LibraryItem
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode
import tachiyomi.domain.category.interactor.CreateCategoryWithName
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.library.model.LibraryManga
import tachiyomi.domain.manga.model.Manga
import kotlin.time.Instant

@Execution(ExecutionMode.CONCURRENT)
class MeowmiVaultAndShelfTest {

    @Test
    fun `defaultShelfKindForName matches built-in shelves case-insensitively and defaults others to COLLECTION`() {
        MeowmiShelfRepository.defaultShelfKindForName("Reading") shouldBe ShelfKind.READING
        MeowmiShelfRepository.defaultShelfKindForName("  reading ") shouldBe ShelfKind.READING
        MeowmiShelfRepository.defaultShelfKindForName("PLAN TO READ") shouldBe ShelfKind.PLAN_TO_READ
        MeowmiShelfRepository.defaultShelfKindForName("Completed") shouldBe ShelfKind.COMPLETED
        MeowmiShelfRepository.defaultShelfKindForName("on hold") shouldBe ShelfKind.ON_HOLD
        MeowmiShelfRepository.defaultShelfKindForName("Favorites") shouldBe ShelfKind.COLLECTION
        MeowmiShelfRepository.defaultShelfKindForName("Private Vault") shouldBe ShelfKind.COLLECTION
    }

    @Test
    fun `ensureDefaultShelvesExist maps existing categories without recreating deleted shelves`() =
        runTest {
            val db = MeowmiMetaDatabase.createInMemory()
            val categories = mutableListOf(
                Category(id = 0L, name = "Default", order = 0L, flags = 0L),
                Category(id = 1L, name = "reading", order = 1L, flags = 0L),
                Category(id = 2L, name = "Completed", order = 2L, flags = 0L),
                Category(id = 3L, name = "Action", order = 3L, flags = 0L),
            )

            val getCategories = mockk<GetCategories>()
            coEvery { getCategories.await() } answers { categories.toList() }

            val createCategory = mockk<CreateCategoryWithName>()
            coEvery { createCategory.await(any()) } returns CreateCategoryWithName.Result.Success

            val repo = MeowmiShelfRepository(db, getCategories, createCategory)
            repo.ensureDefaultShelvesExist()

            coVerify(exactly = 0) { createCategory.await(any()) }

            repo.readingShelfCategoryIds() shouldContainExactlyInAnyOrder setOf(1L)
            repo.completedOrOnHoldCategoryIds() shouldContainExactlyInAnyOrder setOf(2L)
            repo.activeShelfCategoryIds() shouldContainExactlyInAnyOrder setOf(1L)
        }

    @Test
    fun `vault controller lock, unlock, secure screen, and effective hidden categories transitions`() = runTest {
        val db = MeowmiMetaDatabase.createInMemory()
        val getCategories = mockk<GetCategories>(relaxed = true)
        val createCategory = mockk<CreateCategoryWithName>(relaxed = true)
        val shelfRepo = MeowmiShelfRepository(db, getCategories, createCategory)
        val vault = MeowmiVaultController(shelfRepo)

        shelfRepo.setCategoryHiddenVault(categoryId = 7L, hidden = true)
        shelfRepo.setCategoryHiddenVault(categoryId = 9L, hidden = true)

        // Initially locked: vault categories hidden, secure screen not forced.
        vault.isUnlocked.value shouldBe false
        vault.requireSecureScreen.value shouldBe false
        vault.effectiveHiddenCategoryIds() shouldContainExactlyInAnyOrder setOf(7L, 9L)

        // Entering a vault surface while locked enables FLAG_SECURE and clears when leaving.
        vault.setViewingVaultSurface(true)
        vault.requireSecureScreen.value shouldBe true
        vault.setViewingVaultSurface(false)
        vault.requireSecureScreen.value shouldBe false

        // Unlocking reveals hidden categories and enforces secure screen.
        vault.unlock()
        vault.isUnlocked.value shouldBe true
        vault.requireSecureScreen.value shouldBe true
        vault.effectiveHiddenCategoryIds().shouldBeEmpty()

        // Viewing a vault surface while unlocked and then locking clears BOTH states.
        vault.setViewingVaultSurface(true)
        vault.lock()
        vault.isUnlocked.value shouldBe false
        vault.requireSecureScreen.value shouldBe false
        vault.effectiveHiddenCategoryIds() shouldContainExactlyInAnyOrder setOf(7L, 9L)
    }

    private fun testLibraryItem(
        id: Long,
        title: String,
        downloadCount: Int = 0,
        isLocal: Boolean = false,
        latestUploadMs: Long? = null,
        lastUpdateMs: Long? = null,
    ): LibraryItem {
        val manga = Manga(
            id = id,
            source = 1L,
            lastUpdate = lastUpdateMs?.let(Instant::fromEpochMilliseconds),
            nextUpdate = null,
            fetchInterval = 0,
            favoriteAt = null,
            viewerFlags = 0L,
            chapterFlags = 0L,
            coverLastModified = null,
            url = "/manga/$id",
            title = title,
            artist = null,
            author = null,
            description = null,
            genre = null,
            status = 0L,
            thumbnailUrl = null,
            updateStrategy = UpdateStrategy.ALWAYS_UPDATE,
            initialized = true,
            notes = "",
            memo = JsonObject(emptyMap()),
        )
        val libraryManga = LibraryManga(
            manga = manga,
            categories = listOf(1L),
            totalChapters = 10L,
            readCount = 0L,
            bookmarkCount = 0L,
            latestUpload = latestUploadMs?.let(Instant::fromEpochMilliseconds),
            chapterFetchedAt = null,
            lastRead = null,
        )
        return LibraryItem(
            libraryManga = libraryManga,
            downloadCount = downloadCount,
            unreadCount = 10L,
            isLocal = isLocal,
            sourceName = "Test",
            sourceLanguage = "en",
            badges = LibraryItem.Badges(
                downloadCount = downloadCount,
                unreadCount = 10L,
                isLocal = isLocal,
                sourceLanguage = "en",
            ),
        )
    }

    @Test
    fun `SmartShelfSort PC_PARITY_ORDER matches exact 12-option contract`() {
        SmartShelfSort.PC_PARITY_ORDER shouldBe listOf(
            SmartShelfSort.LAST_UPDATED,
            SmartShelfSort.LAST_READ,
            SmartShelfSort.REVIEW_AVG,
            SmartShelfSort.REVIEW_ANILIST,
            SmartShelfSort.REVIEW_MAL,
            SmartShelfSort.REVIEW_MANGA_UPDATES,
            SmartShelfSort.REVIEW_MANGADEX,
            SmartShelfSort.ALPHABETICAL,
            SmartShelfSort.UNREAD_COUNT,
            SmartShelfSort.DATE_ADDED,
            SmartShelfSort.TOTAL_CHAPTERS,
            SmartShelfSort.DOWNLOADED,
        )
        SmartShelfSort.DOWNLOADED.defaultAscending shouldBe false
        SmartShelfSort.ALPHABETICAL.defaultAscending shouldBe true
        SmartShelfSort.LAST_UPDATED.defaultAscending shouldBe false
    }

    @Test
    fun `sortSmartShelfItems supports DOWNLOADED with local fallback and LAST_UPDATED fallback`() {
        val none = testLibraryItem(id = 1L, title = "Alpha", downloadCount = 0, isLocal = false, lastUpdateMs = 100L)
        val local = testLibraryItem(id = 2L, title = "Beta", downloadCount = 0, isLocal = true, lastUpdateMs = 500L)
        val many = testLibraryItem(
            id = 3L,
            title = "Gamma",
            downloadCount = 5,
            isLocal = false,
            latestUploadMs = 300L,
            lastUpdateMs = 50L,
        )

        sortSmartShelfItems(
            items = listOf(none, local, many),
            sort = SmartShelfSort.DOWNLOADED,
            ascending = false,
            scoresByMangaId = emptyMap(),
        ).map { it.id } shouldBe listOf(3L, 2L, 1L)

        sortSmartShelfItems(
            items = listOf(none, local, many),
            sort = SmartShelfSort.DOWNLOADED,
            ascending = true,
            scoresByMangaId = emptyMap(),
        ).map { it.id } shouldBe listOf(1L, 2L, 3L)

        sortSmartShelfItems(
            items = listOf(none, local, many),
            sort = SmartShelfSort.LAST_UPDATED,
            ascending = false,
            scoresByMangaId = emptyMap(),
        ).map { it.id } shouldBe listOf(2L, 3L, 1L)
    }
}
