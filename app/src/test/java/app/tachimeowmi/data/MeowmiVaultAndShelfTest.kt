package app.tachimeowmi.data

import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode
import tachiyomi.domain.category.interactor.CreateCategoryWithName
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.category.model.Category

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
    fun `ensureDefaultShelvesExist maps existing categories without duplicating and creates missing shelves`() =
        runTest {
            val db = MeowmiMetaDatabase.createInMemory()
            val categories = mutableListOf(
                Category(id = 0L, name = "Default", order = 0L, flags = 0L),
                Category(id = 1L, name = "reading", order = 1L, flags = 0L),
                Category(id = 2L, name = "Completed", order = 2L, flags = 0L),
                Category(id = 3L, name = "Action", order = 3L, flags = 0L),
            )
            var nextId = 4L

            val getCategories = mockk<GetCategories>()
            coEvery { getCategories.await() } answers { categories.toList() }

            val createCategory = mockk<CreateCategoryWithName>()
            coEvery { createCategory.await(any()) } answers {
                val name = firstArg<String>()
                categories.add(Category(id = nextId++, name = name, order = nextId, flags = 0L))
                CreateCategoryWithName.Result.Success
            }

            val repo = MeowmiShelfRepository(db, getCategories, createCategory)
            repo.ensureDefaultShelvesExist()

            coVerify(exactly = 0) { createCategory.await("Reading") }
            coVerify(exactly = 0) { createCategory.await("Completed") }
            coVerify(exactly = 1) { createCategory.await("Plan to Read") }
            coVerify(exactly = 1) { createCategory.await("On Hold") }

            repo.readingShelfCategoryIds() shouldContainExactlyInAnyOrder setOf(1L)
            repo.completedOrOnHoldCategoryIds() shouldContainExactlyInAnyOrder setOf(2L, 5L)
            repo.activeShelfCategoryIds() shouldContainExactlyInAnyOrder setOf(1L, 4L)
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
}
