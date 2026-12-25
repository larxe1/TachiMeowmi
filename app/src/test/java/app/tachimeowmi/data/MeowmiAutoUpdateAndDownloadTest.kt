package app.tachimeowmi.data

import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.maps.shouldBeEmpty
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.library.service.LibraryPreferences

@Execution(ExecutionMode.CONCURRENT)
class MeowmiAutoUpdateAndDownloadTest {

    @Test
    fun `WATERFALL_FAILOVER picks priority 1 when healthy`() {
        val chapter = unifiedChapter(
            number = 1.0,
            variants = listOf(
                variant(mangaId = 100L, sourceId = 1L, chapterId = 11L, number = 1.0, priority = 0),
                variant(mangaId = 200L, sourceId = 2L, chapterId = 21L, number = 1.0, priority = 1),
            ),
        )
        val health = mapOf(
            1L to SourceHealthRecord(sourceId = 1L, status = SourceHealthStatus.HEALTHY),
            2L to SourceHealthRecord(sourceId = 2L, status = SourceHealthStatus.HEALTHY),
        )

        val plan = planDownloadAssignments(listOf(chapter), health, DownloadMode.WATERFALL_FAILOVER)

        plan.keys shouldBe setOf(100L)
        plan[100L]?.map { it.first to it.second.id } shouldBe listOf(1L to 11L)
    }

    @Test
    fun `WATERFALL_FAILOVER skips throttled or dead primary to healthy secondary`() {
        val chapter = unifiedChapter(
            number = 2.0,
            variants = listOf(
                variant(mangaId = 100L, sourceId = 1L, chapterId = 12L, number = 2.0, priority = 0),
                variant(mangaId = 200L, sourceId = 2L, chapterId = 22L, number = 2.0, priority = 1),
            ),
        )

        val throttledPlan = planDownloadAssignments(
            chapters = listOf(chapter),
            healthMap = mapOf(
                1L to SourceHealthRecord(sourceId = 1L, status = SourceHealthStatus.THROTTLED),
                2L to SourceHealthRecord(sourceId = 2L, status = SourceHealthStatus.HEALTHY),
            ),
            mode = DownloadMode.WATERFALL_FAILOVER,
        )
        throttledPlan.keys shouldBe setOf(200L)
        throttledPlan[200L]?.map { it.first to it.second.id } shouldBe listOf(2L to 22L)

        val deadPlan = planDownloadAssignments(
            chapters = listOf(chapter),
            healthMap = mapOf(
                1L to SourceHealthRecord(sourceId = 1L, status = SourceHealthStatus.DEAD),
                2L to SourceHealthRecord(sourceId = 2L, status = SourceHealthStatus.HEALTHY),
            ),
            mode = DownloadMode.WATERFALL_FAILOVER,
        )
        deadPlan.keys shouldBe setOf(200L)
        deadPlan[200L]?.map { it.first to it.second.id } shouldBe listOf(2L to 22L)
    }

    @Test
    fun `WATERFALL_FAILOVER skips chapters already downloaded anywhere`() {
        val downloaded = unifiedChapter(
            number = 3.0,
            isDownloadedAnywhere = true,
            variants = listOf(
                variant(mangaId = 100L, sourceId = 1L, chapterId = 13L, number = 3.0, priority = 0),
            ),
        )

        val plan = planDownloadAssignments(listOf(downloaded), emptyMap(), DownloadMode.WATERFALL_FAILOVER)

        plan.shouldBeEmpty()
    }

    @Test
    fun `WATERFALL_FAILOVER falls back to highest priority variant when all sources are degraded`() {
        val chapter = unifiedChapter(
            number = 4.0,
            variants = listOf(
                variant(mangaId = 100L, sourceId = 1L, chapterId = 14L, number = 4.0, priority = 0),
                variant(mangaId = 200L, sourceId = 2L, chapterId = 24L, number = 4.0, priority = 1),
            ),
        )
        val health = mapOf(
            1L to SourceHealthRecord(sourceId = 1L, status = SourceHealthStatus.DEAD),
            2L to SourceHealthRecord(sourceId = 2L, status = SourceHealthStatus.DEAD),
        )

        val plan = planDownloadAssignments(listOf(chapter), health, DownloadMode.WATERFALL_FAILOVER)

        plan.keys shouldBe setOf(100L)
        plan[100L]?.map { it.first to it.second.id } shouldBe listOf(1L to 14L)
    }

    @Test
    fun `SPREAD_ANTI_THROTTLE distributes 6 chapters evenly across 3 healthy sources and avoids dead source`() {
        val chapters = (1..6).map { index ->
            unifiedChapter(
                number = index.toDouble(),
                variants = listOf(
                    variant(
                        mangaId = 100L,
                        sourceId = 1L,
                        chapterId = 100L + index,
                        number = index.toDouble(),
                        priority = 0,
                    ),
                    variant(
                        mangaId = 200L,
                        sourceId = 2L,
                        chapterId = 200L + index,
                        number = index.toDouble(),
                        priority = 1,
                    ),
                    variant(
                        mangaId = 300L,
                        sourceId = 3L,
                        chapterId = 300L + index,
                        number = index.toDouble(),
                        priority = 2,
                    ),
                    variant(
                        mangaId = 400L,
                        sourceId = 4L,
                        chapterId = 400L + index,
                        number = index.toDouble(),
                        priority = 3,
                    ),
                ),
            )
        }
        val health = mapOf(
            1L to SourceHealthRecord(sourceId = 1L, status = SourceHealthStatus.HEALTHY),
            2L to SourceHealthRecord(sourceId = 2L, status = SourceHealthStatus.HEALTHY),
            3L to SourceHealthRecord(sourceId = 3L, status = SourceHealthStatus.HEALTHY),
            4L to SourceHealthRecord(sourceId = 4L, status = SourceHealthStatus.DEAD),
        )

        val plan = planDownloadAssignments(chapters, health, DownloadMode.SPREAD_ANTI_THROTTLE)

        plan[100L]?.size shouldBe 2
        plan[200L]?.size shouldBe 2
        plan[300L]?.size shouldBe 2
        plan[400L].orEmpty().shouldBeEmpty()
    }

    @Test
    fun `LibraryPreferences defaults enable 12h auto update with only non-completed restriction`() {
        val prefs = LibraryPreferences(InMemoryPreferenceStore())

        prefs.autoUpdateInterval.defaultValue() shouldBe 12
        prefs.autoUpdateInterval.get() shouldBe 12

        val restrictions = prefs.autoUpdateMangaRestrictions.defaultValue()
        restrictions shouldBe setOf(LibraryPreferences.MANGA_NON_COMPLETED)
        restrictions shouldNotContain LibraryPreferences.MANGA_HAS_UNREAD
        restrictions shouldNotContain LibraryPreferences.MANGA_NON_READ
        restrictions shouldNotContain LibraryPreferences.MANGA_OUTSIDE_RELEASE_PERIOD

        prefs.autoUpdateOnOpenReading.defaultValue() shouldBe true
        prefs.autoUpdateOnOpenReading.key() shouldBe "meowmi_auto_update_on_open_reading"
        prefs.updateDefaultScope.defaultValue() shouldBe "READING"
        prefs.updateDefaultScope.key() shouldBe "meowmi_update_default_scope"
    }

    private fun variant(
        mangaId: Long,
        sourceId: Long,
        chapterId: Long,
        number: Double,
        priority: Int,
        isDownloaded: Boolean = false,
    ): ChapterVariant {
        val chapter = Chapter.create().copy(
            id = chapterId,
            mangaId = mangaId,
            chapterNumber = number,
            name = "Chapter $number",
            url = "/ch/$number",
        )
        return ChapterVariant(
            mangaId = mangaId,
            sourceId = sourceId,
            chapter = chapter,
            isDownloaded = isDownloaded,
            priority = priority,
        )
    }

    private fun unifiedChapter(
        number: Double,
        variants: List<ChapterVariant>,
        isDownloadedAnywhere: Boolean = false,
    ): UnifiedChapter {
        val primary = variants.first()
        return UnifiedChapter(
            key = number.toString(),
            chapterNumber = number,
            displayChapter = primary.chapter,
            activeSourceId = primary.sourceId,
            activeMangaId = primary.mangaId,
            isDownloadedAnywhere = isDownloadedAnywhere,
            downloadedMangaId = if (isDownloadedAnywhere) primary.mangaId else null,
            downloadedChapterId = if (isDownloadedAnywhere) primary.chapter.id else null,
            downloadedSourceId = if (isDownloadedAnywhere) primary.sourceId else null,
            variants = variants,
        )
    }

    private class InMemoryPreferenceStore : PreferenceStore {
        private val data = mutableMapOf<String, Any?>()

        override fun getString(key: String, defaultValue: String): Preference<String> =
            FakePreference(key, defaultValue, data)

        override fun getLong(key: String, defaultValue: Long): Preference<Long> =
            FakePreference(key, defaultValue, data)

        override fun getInt(key: String, defaultValue: Int): Preference<Int> =
            FakePreference(key, defaultValue, data)

        override fun getFloat(key: String, defaultValue: Float): Preference<Float> =
            FakePreference(key, defaultValue, data)

        override fun getBoolean(key: String, defaultValue: Boolean): Preference<Boolean> =
            FakePreference(key, defaultValue, data)

        override fun getStringSet(key: String, defaultValue: Set<String>): Preference<Set<String>> =
            FakePreference(key, defaultValue, data)

        override fun <T> getObjectFromString(
            key: String,
            defaultValue: T,
            serializer: (T) -> String,
            deserializer: (String) -> T,
        ): Preference<T> = FakePreference(key, defaultValue, data)

        override fun <T> getObjectFromInt(
            key: String,
            defaultValue: T,
            serializer: (T) -> Int,
            deserializer: (Int) -> T,
        ): Preference<T> = FakePreference(key, defaultValue, data)

        override fun <T> getObjectSetFromStringSet(
            key: String,
            defaultValue: Set<T>,
            serializer: (T) -> String,
            deserializer: (String) -> T?,
        ): Preference<Set<T>> = FakePreference(key, defaultValue, data)

        override fun getAll(): Map<String, *> = data.toMap()
    }

    private class FakePreference<T>(
        private val key: String,
        private val default: T,
        private val backing: MutableMap<String, Any?>,
    ) : Preference<T> {
        private val flow = MutableStateFlow(get())

        override fun key(): String = key

        @Suppress("UNCHECKED_CAST")
        override fun get(): T = if (backing.containsKey(key)) backing[key] as T else default

        override fun set(value: T) {
            backing[key] = value
            flow.value = value
        }

        override fun isSet(): Boolean = backing.containsKey(key)

        override fun delete() {
            backing.remove(key)
            flow.value = default
        }

        override fun defaultValue(): T = default

        override fun changes(): Flow<T> = flow

        override fun stateIn(scope: CoroutineScope): StateFlow<T> =
            flow.stateIn(scope, SharingStarted.Eagerly, get())
    }
}
