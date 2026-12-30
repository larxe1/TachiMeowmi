package eu.kanade.tachiyomi.ui.browse.source.globalsearch

import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode
import tachiyomi.domain.manga.model.Manga

@Execution(ExecutionMode.CONCURRENT)
class GlobalSearchPartitionTest {

    @Test
    fun `partitionGlobalSearchItems separates groups while preserving order`() {
        val sourceMatchedFirst = fakeSource(id = 1L, name = "Alpha")
        val sourceLoading = fakeSource(id = 2L, name = "Beta")
        val sourceErrorFirst = fakeSource(id = 3L, name = "Gamma")
        val sourceEmptyFirst = fakeSource(id = 4L, name = "Delta")
        val sourceMatchedSecond = fakeSource(id = 5L, name = "Epsilon")
        val sourceErrorSecond = fakeSource(id = 6L, name = "Zeta")
        val sourceEmptySecond = fakeSource(id = 7L, name = "Eta")

        val matchedFirstResult = SearchItemResult.Success(listOf(fakeManga(10L, "One")))
        val matchedSecondResult = SearchItemResult.Success(listOf(fakeManga(20L, "Two"), fakeManga(21L, "Three")))
        val errorFirstResult = SearchItemResult.Error(IllegalStateException("Timeout"))
        val errorSecondResult = SearchItemResult.Error(RuntimeException("503"))
        val emptyResult = SearchItemResult.Success(emptyList())

        val items = linkedMapOf<Source, SearchItemResult>(
            sourceMatchedFirst to matchedFirstResult,
            sourceLoading to SearchItemResult.Loading,
            sourceErrorFirst to errorFirstResult,
            sourceEmptyFirst to emptyResult,
            sourceMatchedSecond to matchedSecondResult,
            sourceErrorSecond to errorSecondResult,
            sourceEmptySecond to emptyResult,
        )

        val partition = partitionGlobalSearchItems(items)

        partition.matched.map { it.first } shouldContainExactly listOf(sourceMatchedFirst, sourceMatchedSecond)
        partition.matched.map { it.second } shouldContainExactly listOf(matchedFirstResult, matchedSecondResult)
        partition.errors.map { it.first } shouldContainExactly listOf(sourceErrorFirst, sourceErrorSecond)
        partition.errors.map { it.second } shouldContainExactly listOf(errorFirstResult, errorSecondResult)
        partition.empty.map { it.first } shouldContainExactly listOf(sourceEmptyFirst, sourceEmptySecond)
        partition.loadingCount shouldBe 1
        partition.totalCount shouldBe 7
        partition.completedCount shouldBe 6
        partition.otherSourcesCount shouldBe 4
        partition.shouldAutoExpandOtherDrawer shouldBe false
    }

    @Test
    fun `shouldAutoExpandOtherDrawer is false for empty input`() {
        val partition = partitionGlobalSearchItems(emptyMap())

        partition.matched.shouldBeEmpty()
        partition.errors.shouldBeEmpty()
        partition.empty.shouldBeEmpty()
        partition.loadingCount shouldBe 0
        partition.totalCount shouldBe 0
        partition.completedCount shouldBe 0
        partition.otherSourcesCount shouldBe 0
        partition.shouldAutoExpandOtherDrawer shouldBe false
    }

    @Test
    fun `shouldAutoExpandOtherDrawer is false while loading even with zero matches`() {
        val items = linkedMapOf<Source, SearchItemResult>(
            fakeSource(id = 1L, name = "LoadingSource") to SearchItemResult.Loading,
            fakeSource(id = 2L, name = "EmptySource") to SearchItemResult.Success(emptyList()),
            fakeSource(id = 3L, name = "ErrorSource") to SearchItemResult.Error(RuntimeException("boom")),
        )

        val partition = partitionGlobalSearchItems(items)

        partition.loadingCount shouldBe 1
        partition.totalCount shouldBe 3
        partition.completedCount shouldBe 2
        partition.otherSourcesCount shouldBe 2
        partition.shouldAutoExpandOtherDrawer shouldBe false
    }

    @Test
    fun `shouldAutoExpandOtherDrawer is false when finished with at least one match`() {
        val items = linkedMapOf<Source, SearchItemResult>(
            fakeSource(id = 1L, name = "Matched") to SearchItemResult.Success(listOf(fakeManga(1L, "Series"))),
            fakeSource(id = 2L, name = "Empty") to SearchItemResult.Success(emptyList()),
            fakeSource(id = 3L, name = "Error") to SearchItemResult.Error(RuntimeException("boom")),
        )

        val partition = partitionGlobalSearchItems(items)

        partition.loadingCount shouldBe 0
        partition.totalCount shouldBe 3
        partition.completedCount shouldBe 3
        partition.otherSourcesCount shouldBe 2
        partition.shouldAutoExpandOtherDrawer shouldBe false
    }

    @Test
    fun `shouldAutoExpandOtherDrawer is true when finished with zero matches and errors or empty exist`() {
        val onlyEmpty = partitionGlobalSearchItems(
            linkedMapOf(fakeSource(id = 1L, name = "Empty") to SearchItemResult.Success(emptyList())),
        )
        onlyEmpty.otherSourcesCount shouldBe 1
        onlyEmpty.shouldAutoExpandOtherDrawer shouldBe true

        val onlyErrors = partitionGlobalSearchItems(
            linkedMapOf(fakeSource(id = 2L, name = "Err") to SearchItemResult.Error(RuntimeException("fail"))),
        )
        onlyErrors.otherSourcesCount shouldBe 1
        onlyErrors.shouldAutoExpandOtherDrawer shouldBe true

        val mixed = partitionGlobalSearchItems(
            linkedMapOf(
                fakeSource(id = 3L, name = "Empty") to SearchItemResult.Success(emptyList()),
                fakeSource(id = 4L, name = "Err") to SearchItemResult.Error(RuntimeException("fail")),
            ),
        )
        mixed.completedCount shouldBe 2
        mixed.otherSourcesCount shouldBe 2
        mixed.shouldAutoExpandOtherDrawer shouldBe true
    }

    private fun fakeManga(id: Long, title: String): Manga {
        return Manga.create().copy(
            id = id,
            title = title,
            url = "/manga/$id",
        )
    }

    private fun fakeSource(id: Long, name: String, lang: String = "en"): Source {
        return object : Source {
            override val id: Long = id
            override val name: String = name
            override val lang: String = lang
            override val supportsLatest: Boolean = false

            override suspend fun getPopularManga(page: Int): MangasPage = throw UnsupportedOperationException()

            override suspend fun getLatestUpdates(page: Int): MangasPage = throw UnsupportedOperationException()

            override suspend fun getSearchManga(page: Int, query: String, filters: FilterList): MangasPage {
                throw UnsupportedOperationException()
            }

            override suspend fun getMangaUpdate(
                manga: SManga,
                chapters: List<SChapter>,
                fetchDetails: Boolean,
                fetchChapters: Boolean,
            ): SMangaUpdate = throw UnsupportedOperationException()

            override suspend fun getPageList(chapter: SChapter): List<Page> = throw UnsupportedOperationException()
        }
    }
}
