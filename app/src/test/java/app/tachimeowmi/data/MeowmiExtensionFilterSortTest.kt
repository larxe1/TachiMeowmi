package app.tachimeowmi.data

import eu.kanade.tachiyomi.extension.model.Extension
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import eu.kanade.tachiyomi.ui.browse.extension.ExtensionContentFilter
import eu.kanade.tachiyomi.ui.browse.extension.InstalledExtensionSort
import eu.kanade.tachiyomi.ui.browse.extension.matchesContentFilter
import eu.kanade.tachiyomi.ui.browse.extension.sortInstalledExtensions
import io.kotest.matchers.shouldBe
import mihon.domain.extension.model.ContentWarning
import mihon.domain.extension.model.ExtensionStore
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode

@Execution(ExecutionMode.CONCURRENT)
class MeowmiExtensionFilterSortTest {

    private val testStore = ExtensionStore(
        indexUrl = "https://example.com/index.min.json",
        name = "Test Store",
        badgeLabel = "TEST",
        signingKey = "abc123",
        contact = ExtensionStore.Contact(
            website = "https://example.com",
            discord = null,
        ),
        isLegacy = false,
        extensionListUrl = null,
    )

    @Test
    fun `matchesContentFilter matches each ContentWarning accurately`() {
        val safeLoaded = loadedExt(name = "Safe", contentWarning = ContentWarning.SAFE)
        val mixedAvailable = availableExt(name = "Mixed", contentWarning = ContentWarning.MIXED)
        val nsfwNotLoaded = notLoadedExt(name = "Nsfw", contentWarning = ContentWarning.NSFW)

        matchesContentFilter(safeLoaded, ExtensionContentFilter.ALL) shouldBe true
        matchesContentFilter(mixedAvailable, ExtensionContentFilter.ALL) shouldBe true
        matchesContentFilter(nsfwNotLoaded, ExtensionContentFilter.ALL) shouldBe true

        matchesContentFilter(safeLoaded, ExtensionContentFilter.SFW) shouldBe true
        matchesContentFilter(mixedAvailable, ExtensionContentFilter.SFW) shouldBe false
        matchesContentFilter(nsfwNotLoaded, ExtensionContentFilter.SFW) shouldBe false

        matchesContentFilter(safeLoaded, ExtensionContentFilter.MIXED) shouldBe false
        matchesContentFilter(mixedAvailable, ExtensionContentFilter.MIXED) shouldBe true
        matchesContentFilter(nsfwNotLoaded, ExtensionContentFilter.MIXED) shouldBe false

        matchesContentFilter(safeLoaded, ExtensionContentFilter.NSFW) shouldBe false
        matchesContentFilter(mixedAvailable, ExtensionContentFilter.NSFW) shouldBe false
        matchesContentFilter(nsfwNotLoaded, ExtensionContentFilter.NSFW) shouldBe true
    }

    @Test
    fun `sortInstalledExtensions ALPHABETICAL puts obsolete first then sorts case-insensitively`() {
        val extensions = listOf(
            loadedExt(name = "zeta"),
            loadedExt(name = "Beta", isObsolete = true),
            loadedExt(name = "alpha"),
            loadedExt(name = "omega", isObsolete = true),
        )

        val sorted = sortInstalledExtensions(
            extensions = extensions,
            sort = InstalledExtensionSort.ALPHABETICAL,
            healthMap = emptyMap(),
            libraryCountBySourceId = emptyMap(),
        )

        sorted.map { it.name } shouldBe listOf("Beta", "omega", "alpha", "zeta")
    }

    @Test
    fun `sortInstalledExtensions FASTEST sorts by max speed desc then health rank asc then name`() {
        val fast = loadedExt(name = "Fast", sourceIds = listOf(1L, 2L))
        val tieHealthy = loadedExt(name = "ZetaHealthy", sourceIds = listOf(3L))
        val tieCloudflare = loadedExt(name = "AlphaCloudflare", sourceIds = listOf(4L))
        val tieHealthyFirst = loadedExt(name = "AlphaHealthy", sourceIds = listOf(5L))
        val noSpeed = loadedExt(name = "NoSpeed", sourceIds = listOf(6L))

        val healthMap = mapOf(
            1L to SourceHealthRecord(sourceId = 1L, status = SourceHealthStatus.THROTTLED, avgSpeedKbps = 50),
            2L to SourceHealthRecord(sourceId = 2L, status = SourceHealthStatus.HEALTHY, avgSpeedKbps = 900),
            3L to SourceHealthRecord(sourceId = 3L, status = SourceHealthStatus.HEALTHY, avgSpeedKbps = 300),
            4L to SourceHealthRecord(sourceId = 4L, status = SourceHealthStatus.CLOUDFLARE, avgSpeedKbps = 300),
            5L to SourceHealthRecord(sourceId = 5L, status = SourceHealthStatus.HEALTHY, avgSpeedKbps = 300),
        )

        val sorted = sortInstalledExtensions(
            extensions = listOf(noSpeed, tieCloudflare, tieHealthy, fast, tieHealthyFirst),
            sort = InstalledExtensionSort.FASTEST,
            healthMap = healthMap,
            libraryCountBySourceId = emptyMap(),
        )

        sorted.map { it.name } shouldBe listOf(
            "Fast",
            "AlphaHealthy",
            "ZetaHealthy",
            "AlphaCloudflare",
            "NoSpeed",
        )
    }

    @Test
    fun `sortInstalledExtensions HEALTHIEST follows rank order with speed and name tie-breaks`() {
        val dead = loadedExt(name = "Dead", sourceIds = listOf(1L))
        val throttled = loadedExt(name = "Throttled", sourceIds = listOf(2L))
        val cloudflare = loadedExt(name = "Cloudflare", sourceIds = listOf(3L))
        val unchecked = loadedExt(name = "Unchecked", sourceIds = listOf(4L))
        val healthySlow = loadedExt(name = "HealthySlow", sourceIds = listOf(5L))
        val healthyFast = loadedExt(name = "HealthyFast", sourceIds = listOf(6L))
        val mixedHealthyAndDead = loadedExt(name = "MixedBest", sourceIds = listOf(7L, 8L))

        val healthMap = mapOf(
            1L to SourceHealthRecord(sourceId = 1L, status = SourceHealthStatus.DEAD, avgSpeedKbps = 999),
            2L to SourceHealthRecord(sourceId = 2L, status = SourceHealthStatus.THROTTLED, avgSpeedKbps = 100),
            3L to SourceHealthRecord(sourceId = 3L, status = SourceHealthStatus.CLOUDFLARE, avgSpeedKbps = 500),
            5L to SourceHealthRecord(sourceId = 5L, status = SourceHealthStatus.HEALTHY, avgSpeedKbps = 200),
            6L to SourceHealthRecord(sourceId = 6L, status = SourceHealthStatus.HEALTHY, avgSpeedKbps = 800),
            7L to SourceHealthRecord(sourceId = 7L, status = SourceHealthStatus.DEAD, avgSpeedKbps = 0),
            8L to SourceHealthRecord(sourceId = 8L, status = SourceHealthStatus.HEALTHY, avgSpeedKbps = 500),
        )

        val sorted = sortInstalledExtensions(
            extensions = listOf(dead, throttled, cloudflare, unchecked, healthySlow, mixedHealthyAndDead, healthyFast),
            sort = InstalledExtensionSort.HEALTHIEST,
            healthMap = healthMap,
            libraryCountBySourceId = emptyMap(),
        )

        sorted.map { it.name } shouldBe listOf(
            "HealthyFast",
            "MixedBest",
            "HealthySlow",
            "Unchecked",
            "Cloudflare",
            "Throttled",
            "Dead",
        )
    }

    @Test
    fun `sortInstalledExtensions MOST_IN_LIBRARY sums counts across sources descending then name`() {
        val multi = loadedExt(name = "Multi", sourceIds = listOf(10L, 11L))
        val singleBig = loadedExt(name = "SingleBig", sourceIds = listOf(12L))
        val tieB = loadedExt(name = "Beta", sourceIds = listOf(13L))
        val tieA = loadedExt(name = "alpha", sourceIds = listOf(14L))
        val empty = loadedExt(name = "Empty", sourceIds = listOf(15L))

        val counts = mapOf(
            10L to 4,
            11L to 6,
            12L to 7,
            13L to 2,
            14L to 2,
        )

        val sorted = sortInstalledExtensions(
            extensions = listOf(empty, tieB, singleBig, tieA, multi),
            sort = InstalledExtensionSort.MOST_IN_LIBRARY,
            healthMap = emptyMap(),
            libraryCountBySourceId = counts,
        )

        sorted.map { it.name } shouldBe listOf("Multi", "SingleBig", "alpha", "Beta", "Empty")
    }

    @Test
    fun `selectAutoUpdatableExtensions returns only private extensions with updates`() {
        val privateLoadedWithUpdate = loadedExt(name = "PrivateLoadedUpdate", hasUpdate = true, isShared = false)
        val sharedLoadedWithUpdate = loadedExt(name = "SharedLoadedUpdate", hasUpdate = true, isShared = true)
        val privateLoadedCurrent = loadedExt(name = "PrivateLoadedCurrent", hasUpdate = false, isShared = false)
        val privateNotLoadedWithUpdate = notLoadedExt(
            name = "PrivateNotLoadedUpdate",
            hasUpdate = true,
            isShared = false,
        )
        val sharedNotLoadedWithUpdate = notLoadedExt(
            name = "SharedNotLoadedUpdate",
            hasUpdate = true,
            isShared = true,
        )
        val privateNotLoadedCurrent = notLoadedExt(
            name = "PrivateNotLoadedCurrent",
            hasUpdate = false,
            isShared = false,
        )

        val result = selectAutoUpdatableExtensions(
            loaded = listOf(privateLoadedWithUpdate, sharedLoadedWithUpdate, privateLoadedCurrent),
            notLoaded = listOf(privateNotLoadedWithUpdate, sharedNotLoadedWithUpdate, privateNotLoadedCurrent),
        )

        result.map { it.name } shouldBe listOf("PrivateLoadedUpdate", "PrivateNotLoadedUpdate")
    }

    private fun loadedExt(
        name: String,
        sourceIds: List<Long> = listOf(name.hashCode().toLong()),
        contentWarning: ContentWarning = ContentWarning.SAFE,
        hasUpdate: Boolean = false,
        isObsolete: Boolean = false,
        isShared: Boolean = false,
    ): Extension.Loaded = Extension.Loaded(
        name = name,
        pkgName = "eu.kanade.tachiyomi.extension.${name.lowercase()}",
        versionName = "1.0",
        versionCode = 1L,
        libVersion = 1.5,
        lang = "en",
        contentWarning = contentWarning,
        isShared = isShared,
        signatures = listOf("abc123"),
        pkgFactory = null,
        sources = sourceIds.map { fakeSource(it, name) },
        hasUpdate = hasUpdate,
        isObsolete = isObsolete,
        store = testStore,
    )

    private fun notLoadedExt(
        name: String,
        contentWarning: ContentWarning = ContentWarning.SAFE,
        hasUpdate: Boolean = false,
        isShared: Boolean = false,
    ): Extension.NotLoaded = Extension.NotLoaded(
        name = name,
        pkgName = "eu.kanade.tachiyomi.extension.${name.lowercase()}",
        versionName = "1.0",
        versionCode = 1L,
        isShared = isShared,
        contentWarning = contentWarning,
        signatures = listOf("abc123"),
        hasUpdate = hasUpdate,
        store = testStore,
        reason = Extension.NotLoaded.Reason.Filtered,
    )

    private fun availableExt(
        name: String,
        contentWarning: ContentWarning = ContentWarning.SAFE,
    ): Extension.Available = Extension.Available(
        name = name,
        pkgName = "eu.kanade.tachiyomi.extension.${name.lowercase()}",
        versionName = "1.0",
        versionCode = 1L,
        libVersion = 1.5,
        lang = "en",
        contentWarning = contentWarning,
        sources = emptyList(),
        apkUrl = "https://example.com/ext.apk",
        iconUrl = "https://example.com/ext.png",
        store = testStore,
    )

    private fun fakeSource(id: Long, name: String): Source = object : Source {
        override val id: Long = id
        override val name: String = name
        override val supportsLatest: Boolean = false

        override suspend fun getPopularManga(page: Int): MangasPage = throw UnsupportedOperationException()
        override suspend fun getLatestUpdates(page: Int): MangasPage = throw UnsupportedOperationException()
        override suspend fun getSearchManga(page: Int, query: String, filters: FilterList): MangasPage =
            throw UnsupportedOperationException()
        override suspend fun getMangaUpdate(
            manga: SManga,
            chapters: List<SChapter>,
            fetchDetails: Boolean,
            fetchChapters: Boolean,
        ): SMangaUpdate = throw UnsupportedOperationException()
        override suspend fun getPageList(chapter: SChapter): List<Page> = throw UnsupportedOperationException()
    }
}
