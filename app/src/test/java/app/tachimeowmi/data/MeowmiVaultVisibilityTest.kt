package app.tachimeowmi.data

import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.types.shouldBeSameInstanceAs
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode

@Execution(ExecutionMode.CONCURRENT)
class MeowmiVaultVisibilityTest {

    private data class Title(val id: Long, val categories: List<Long>)

    private val shelfMeta = listOf(
        ShelfCategoryMeta(categoryId = 1L, shelfKind = ShelfKind.READING, isHiddenVault = false),
        ShelfCategoryMeta(categoryId = 7L, shelfKind = ShelfKind.COLLECTION, isHiddenVault = true),
        ShelfCategoryMeta(categoryId = 9L, shelfKind = ShelfKind.COLLECTION, isHiddenVault = true),
    )

    private val titles = listOf(
        Title(id = 100L, categories = listOf(1L)),
        Title(id = 101L, categories = listOf(7L)),
        Title(id = 102L, categories = listOf(1L, 9L)),
        Title(id = 103L, categories = listOf(0L)),
    )

    @Test
    fun `vaultCategoryIds returns only categories marked as hidden`() {
        MeowmiVaultVisibility.vaultCategoryIds(shelfMeta) shouldContainExactlyInAnyOrder setOf(7L, 9L)
        MeowmiVaultVisibility.vaultCategoryIds(emptyList()).shouldBeEmpty()
    }

    @Test
    fun `locked Vault hides its categories and unlocked Vault hides nothing`() {
        val vaultIds = setOf(7L, 9L)

        MeowmiVaultVisibility.categoryIdsToHide(vaultIds, isVaultUnlocked = false) shouldContainExactlyInAnyOrder
            setOf(7L, 9L)
        MeowmiVaultVisibility.categoryIdsToHide(vaultIds, isVaultUnlocked = true).shouldBeEmpty()
    }

    @Test
    fun `locked Vault drops titles filed under any hidden category, even when also in a normal one`() {
        val toHide = MeowmiVaultVisibility.categoryIdsToHide(setOf(7L, 9L), isVaultUnlocked = false)

        val visible = MeowmiVaultVisibility.visibleItems(titles, toHide) { it.categories }

        visible.map { it.id } shouldContainExactly listOf(100L, 103L)
    }

    @Test
    fun `unlocked Vault keeps every title in its original order`() {
        val toHide = MeowmiVaultVisibility.categoryIdsToHide(setOf(7L, 9L), isVaultUnlocked = true)

        val visible = MeowmiVaultVisibility.visibleItems(titles, toHide) { it.categories }

        visible shouldBeSameInstanceAs titles
    }
}
