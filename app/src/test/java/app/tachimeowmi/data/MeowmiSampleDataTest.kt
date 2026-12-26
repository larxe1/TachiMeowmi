package app.tachimeowmi.data

import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode
import tachiyomi.domain.manga.model.Manga
import tachiyomi.source.local.LocalSource

@Execution(ExecutionMode.CONCURRENT)
class MeowmiSampleDataTest {

    @Test
    fun `isSampleManga matches only LocalSource entries with strict sample URL prefix`() {
        val sampleDungeon = Manga.create().copy(
            source = LocalSource.ID,
            url = "${MeowmiSampleDataManager.SAMPLE_URL_PREFIX}dungeon-meshi",
        )
        val sampleAtelier = Manga.create().copy(
            source = LocalSource.ID,
            url = "${MeowmiSampleDataManager.SAMPLE_URL_PREFIX}witch-hat-atelier",
        )
        val realMangaDex = Manga.create().copy(
            source = 2499283573021220255L,
            url = "/manga/dungeon-meshi",
        )
        val realLocalManga = Manga.create().copy(
            source = LocalSource.ID,
            url = "Dungeon Meshi",
        )
        val spoofedNonLocalPrefix = Manga.create().copy(
            source = 12345L,
            url = "${MeowmiSampleDataManager.SAMPLE_URL_PREFIX}dungeon-meshi",
        )
        val emptyLocalUrl = Manga.create().copy(
            source = LocalSource.ID,
            url = "",
        )

        MeowmiSampleDataManager.isSampleManga(sampleDungeon) shouldBe true
        MeowmiSampleDataManager.isSampleManga(sampleAtelier) shouldBe true
        MeowmiSampleDataManager.isSampleManga(realMangaDex) shouldBe false
        MeowmiSampleDataManager.isSampleManga(realLocalManga) shouldBe false
        MeowmiSampleDataManager.isSampleManga(spoofedNonLocalPrefix) shouldBe false
        MeowmiSampleDataManager.isSampleManga(emptyLocalUrl) shouldBe false
    }

    @Test
    fun `sample blueprints provide two titles with expected unread counts and continue reading progress`() {
        val blueprints = MeowmiSampleDataManager.SAMPLE_BLUEPRINTS
        blueprints shouldHaveSize 2

        val dungeon = blueprints.first { it.url == "${MeowmiSampleDataManager.SAMPLE_URL_PREFIX}dungeon-meshi" }
        dungeon.title shouldBe "Dungeon Meshi"
        dungeon.author shouldBe "Ryoko Kui"
        dungeon.totalChapters shouldBe 10
        dungeon.unreadCount shouldBe 4
        dungeon.inProgressChapterNumber shouldBe 7
        dungeon.inProgressLastPageRead shouldBeGreaterThan 0
        dungeon.shelfKinds shouldBe listOf(ShelfKind.READING)
        dungeon.coverStyle shouldBe SampleCoverStyle.DUNGEON_MESHI

        val atelier = blueprints.first { it.url == "${MeowmiSampleDataManager.SAMPLE_URL_PREFIX}witch-hat-atelier" }
        atelier.title shouldBe "Witch Hat Atelier"
        atelier.author shouldBe "Kamome Shirahama"
        atelier.totalChapters shouldBe 8
        atelier.unreadCount shouldBe 2
        atelier.shelfKinds shouldBe listOf(ShelfKind.READING, ShelfKind.PLAN_TO_READ)
        atelier.coverStyle shouldBe SampleCoverStyle.WITCH_HAT_ATELIER

        blueprints.forEach { blueprint ->
            blueprint.url.startsWith(MeowmiSampleDataManager.SAMPLE_URL_PREFIX) shouldBe true
            blueprint.historyChapterNumber shouldBeGreaterThan 0
            blueprint.description.isNotBlank() shouldBe true
            blueprint.genres.isNotEmpty() shouldBe true
        }
    }
}
