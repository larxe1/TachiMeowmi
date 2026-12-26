package app.tachimeowmi.data

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.graphics.Typeface
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.domain.manga.interactor.UpdateManga
import eu.kanade.tachiyomi.data.cache.CoverCache
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.UpdateStrategy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import mihon.core.common.extensions.EMPTY
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.category.interactor.SetMangaCategories
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.repository.ChapterRepository
import tachiyomi.domain.history.interactor.RemoveHistory
import tachiyomi.domain.history.interactor.UpsertHistory
import tachiyomi.domain.history.model.HistoryUpdate
import tachiyomi.domain.manga.interactor.NetworkToLocalManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.MangaUpdate
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.source.local.LocalSource
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

internal enum class SampleCoverStyle {
    DUNGEON_MESHI,
    WITCH_HAT_ATELIER,
}

internal data class SampleMangaBlueprint(
    val url: String,
    val title: String,
    val author: String,
    val status: Long,
    val genres: List<String>,
    val description: String,
    val coverStyle: SampleCoverStyle,
    val totalChapters: Int,
    val readChapterNumbers: Set<Int>,
    val inProgressChapterNumber: Int?,
    val inProgressLastPageRead: Int,
    val historyChapterNumber: Int,
    val historyAgeMinutes: Long,
    val shelfKinds: List<ShelfKind>,
) {
    val unreadCount: Int
        get() = totalChapters - readChapterNumbers.size
}

@Inject
@SingleIn(AppScope::class)
class MeowmiSampleDataManager(
    private val preferenceStore: PreferenceStore,
    private val mangaRepository: MangaRepository,
    private val chapterRepository: ChapterRepository,
    private val networkToLocalManga: NetworkToLocalManga,
    private val updateManga: UpdateManga,
    private val setMangaCategories: SetMangaCategories,
    private val upsertHistory: UpsertHistory,
    private val removeHistory: RemoveHistory,
    private val coverCache: CoverCache,
    private val meowmiShelfRepository: MeowmiShelfRepository,
    private val getCategories: GetCategories,
) {
    private val mutex = Mutex()
    private val dismissedPreference = preferenceStore.getBoolean(PREF_SAMPLES_DISMISSED, false)

    suspend fun seedIfEmptyAndNotDismissed() {
        mutex.withLock {
            if (dismissedPreference.get()) return
            if (mangaRepository.getFavorites().isNotEmpty()) return
            seedSampleMangaInternal()
        }
    }

    suspend fun seedSampleManga() {
        mutex.withLock {
            dismissedPreference.set(false)
            seedSampleMangaInternal()
        }
    }

    suspend fun clearSampleManga() {
        mutex.withLock {
            val targetsById = LinkedHashMap<Long, Manga>()
            mangaRepository.getFavorites()
                .filter(::isSampleManga)
                .forEach { targetsById[it.id] = it }

            for (blueprint in SAMPLE_BLUEPRINTS) {
                val byUrl = mangaRepository.getMangaByUrlAndSourceId(blueprint.url, LocalSource.ID)
                if (byUrl != null && isSampleManga(byUrl)) {
                    targetsById[byUrl.id] = byUrl
                }
            }

            val now = Clock.System.now()
            for (manga in targetsById.values) {
                withContext(Dispatchers.IO) {
                    coverCache.deleteCustomCover(manga.id)
                }
                removeHistory.await(manga.id)
                setMangaCategories.await(manga.id, emptyList())
                val existingChapterIds = chapterRepository.getChapterByMangaId(manga.id).map { it.id }
                if (existingChapterIds.isNotEmpty()) {
                    chapterRepository.updateFromRemote(
                        removedIds = existingChapterIds,
                        added = emptyList(),
                        updated = emptyList(),
                    )
                }
                updateManga.await(
                    MangaUpdate(manga.id) {
                        favoriteAt = null
                        coverLastModified = now
                    },
                )
            }

            dismissedPreference.set(true)
        }
    }

    private suspend fun seedSampleMangaInternal() {
        val existingFavoritesByUrl = mangaRepository.getFavorites()
            .filter(::isSampleManga)
            .associateBy { it.url }

        if (existingFavoritesByUrl.size == SAMPLE_BLUEPRINTS.size) {
            return
        }

        meowmiShelfRepository.ensureDefaultShelvesExist()
        val categoryIdsByShelfKind = resolveShelfCategoryIds()
        val now = Clock.System.now()

        for (blueprint in SAMPLE_BLUEPRINTS) {
            if (blueprint.url in existingFavoritesByUrl) continue

            // Insert outside the library first so SQLDelight does not emit a favorite before its
            // cover PNG, chapters, categories, and history are completely written.
            val storedManga = networkToLocalManga(
                Manga(
                    id = -1L,
                    source = LocalSource.ID,
                    lastUpdate = now,
                    nextUpdate = null,
                    fetchInterval = 0,
                    favoriteAt = null,
                    viewerFlags = 0L,
                    chapterFlags = Manga.CHAPTER_SORTING_NUMBER or Manga.CHAPTER_SORT_DESC,
                    coverLastModified = null,
                    url = blueprint.url,
                    title = blueprint.title,
                    artist = blueprint.author,
                    author = blueprint.author,
                    description = blueprint.description,
                    genre = blueprint.genres,
                    status = blueprint.status,
                    thumbnailUrl = null,
                    updateStrategy = UpdateStrategy.ONLY_FETCH_ONCE,
                    initialized = true,
                    notes = "",
                    memo = JsonObject.EMPTY,
                ),
            )

            withContext(Dispatchers.IO) {
                val coverBytes = renderEditorialCoverPng(blueprint.coverStyle)
                coverCache.setCustomCoverToCache(storedManga, ByteArrayInputStream(coverBytes))
            }

            val categoryIds = blueprint.shelfKinds.mapNotNull { categoryIdsByShelfKind[it] }.distinct()
            if (categoryIds.isNotEmpty()) {
                setMangaCategories.await(storedManga.id, categoryIds)
            }

            val existingChapters = chapterRepository.getChapterByMangaId(storedManga.id)
            if (existingChapters.isNotEmpty()) {
                removeHistory.await(storedManga.id)
            }
            val chaptersToInsert = buildSampleChapters(
                mangaId = storedManga.id,
                blueprint = blueprint,
                now = now,
            )
            val insertedChapters = chapterRepository.updateFromRemote(
                removedIds = existingChapters.map { it.id },
                added = chaptersToInsert,
                updated = emptyList(),
            )
            val chaptersByNumber = insertedChapters.associateBy { it.chapterNumber.toInt() }
            val historyChapter = chaptersByNumber[blueprint.historyChapterNumber]
            if (historyChapter != null) {
                val readAt = if (blueprint.historyAgeMinutes == 0L) {
                    now
                } else {
                    now - blueprint.historyAgeMinutes.minutes
                }
                upsertHistory.await(
                    HistoryUpdate(
                        chapterId = historyChapter.id,
                        readAt = readAt,
                        sessionReadDuration = DEFAULT_HISTORY_DURATION_MS,
                    ),
                )
            }

            // Publish the sample into the library last with a fresh coverLastModified timestamp.
            val finalizedAt = Clock.System.now()
            updateManga.await(
                MangaUpdate(storedManga.id) {
                    favoriteAt = finalizedAt
                    lastUpdate = finalizedAt
                    coverLastModified = finalizedAt
                },
            )
        }
    }

    private suspend fun resolveShelfCategoryIds(): Map<ShelfKind, Long> {
        val categories = getCategories.await().filterNot { it.isSystemCategory }
        val meta = meowmiShelfRepository.shelfMetaFlow.value
        val result = LinkedHashMap<ShelfKind, Long>()
        for (category in categories) {
            val kind = meta[category.id]?.shelfKind
                ?: MeowmiShelfRepository.defaultShelfKindForName(category.name)
            if (kind != ShelfKind.COLLECTION && kind !in result) {
                result[kind] = category.id
            }
        }
        return result
    }

    private fun buildSampleChapters(
        mangaId: Long,
        blueprint: SampleMangaBlueprint,
        now: Instant,
    ): List<Chapter> {
        val baseOffset = if (blueprint.coverStyle == SampleCoverStyle.DUNGEON_MESHI) 0L else 10L
        return (1..blueprint.totalChapters).map { number ->
            val ageMinutes = baseOffset + ((blueprint.totalChapters - number) * 35L)
            val timestamp = now - ageMinutes.minutes
            val isRead = number in blueprint.readChapterNumbers
            val lastPageRead = if (number == blueprint.inProgressChapterNumber) {
                blueprint.inProgressLastPageRead
            } else {
                0
            }
            Chapter(
                id = -1L,
                mangaId = mangaId,
                read = isRead,
                bookmark = false,
                lastPageRead = lastPageRead,
                dateFetch = timestamp,
                sourceOrder = (blueprint.totalChapters - number).toLong(),
                url = "${blueprint.url}/ch-$number",
                name = "Ch. $number",
                dateUpload = timestamp,
                chapterNumber = number.toDouble(),
                scanlator = SAMPLE_SCANLATOR,
                memo = JsonObject.EMPTY,
            )
        }
    }

    private fun renderEditorialCoverPng(style: SampleCoverStyle): ByteArray {
        val bitmap = Bitmap.createBitmap(COVER_WIDTH, COVER_HEIGHT, Bitmap.Config.ARGB_8888)
        return try {
            val canvas = Canvas(bitmap)
            // Scale verbatim from the 200x300 SVG viewBox in docs/design-preview.html
            canvas.scale(COVER_WIDTH / 200f, COVER_HEIGHT / 300f)
            when (style) {
                SampleCoverStyle.DUNGEON_MESHI -> drawDungeonMeshiCover(canvas)
                SampleCoverStyle.WITCH_HAT_ATELIER -> drawWitchHatAtelierCover(canvas)
            }
            ByteArrayOutputStream().use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                out.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun drawDungeonMeshiCover(canvas: Canvas) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        // Background gradient
        paint.style = Paint.Style.FILL
        paint.shader = LinearGradient(
            0f,
            0f,
            0f,
            300f,
            intArrayOf(
                Color.parseColor("#1E2823"),
                Color.parseColor("#2E3D31"),
                Color.parseColor("#141815"),
            ),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawRect(0f, 0f, 200f, 300f, paint)
        paint.shader = null

        // Sun halo and warm sun disc
        paint.color = Color.argb(56, 0xE0, 0xA4, 0x58)
        canvas.drawCircle(100f, 108f, 64f, paint)
        paint.color = Color.parseColor("#E8C68E")
        canvas.drawCircle(100f, 108f, 46f, paint)

        // Stone arch outline
        val archPath = Path().apply {
            moveTo(16f, 300f)
            lineTo(16f, 188f)
            cubicTo(16f, 122f, 50f, 74f, 100f, 66f)
            cubicTo(150f, 74f, 184f, 122f, 184f, 188f)
            lineTo(184f, 300f)
            close()
        }
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 2f
        paint.color = Color.argb(82, 0xF5, 0xF0, 0xE6)
        canvas.drawPath(archPath, paint)

        // Foreground mountain range
        val mountains = Path().apply {
            moveTo(36f, 226f)
            lineTo(78f, 164f)
            lineTo(118f, 206f)
            lineTo(146f, 176f)
            lineTo(180f, 226f)
            lineTo(180f, 300f)
            lineTo(20f, 300f)
            lineTo(20f, 226f)
            close()
        }
        paint.style = Paint.Style.FILL
        paint.color = Color.parseColor("#18211B")
        canvas.drawPath(mountains, paint)

        // Center peak and amber portal
        val outerPeak = Path().apply {
            moveTo(58f, 196f)
            lineTo(100f, 112f)
            lineTo(142f, 196f)
            close()
        }
        paint.color = Color.parseColor("#2A3A2E")
        canvas.drawPath(outerPeak, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1.6f
        paint.color = Color.parseColor("#E0A458")
        canvas.drawPath(outerPeak, paint)

        val innerPeak = Path().apply {
            moveTo(84f, 196f)
            lineTo(100f, 144f)
            lineTo(116f, 196f)
            close()
        }
        paint.style = Paint.Style.FILL
        paint.color = Color.parseColor("#E0A458")
        canvas.drawPath(innerPeak, paint)

        // Editorial hairline frame
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1f
        paint.color = Color.argb(89, 0xE8, 0xC6, 0x8E)
        canvas.drawRect(14f, 14f, 186f, 286f, paint)

        // Title typography
        paint.style = Paint.Style.FILL
        paint.textAlign = Paint.Align.CENTER
        paint.typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD)
        paint.textSize = 22f
        paint.letterSpacing = 0.07f
        paint.color = Color.parseColor("#F5F0E6")
        canvas.drawText("DUNGEON", 100f, 252f, paint)

        paint.typeface = Typeface.create(Typeface.SERIF, Typeface.ITALIC)
        paint.textSize = 16f
        paint.letterSpacing = 0.18f
        paint.color = Color.parseColor("#E0A458")
        canvas.drawText("MESHI", 100f, 274f, paint)
    }

    private fun drawWitchHatAtelierCover(canvas: Canvas) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        // Background diagonal gradient
        paint.style = Paint.Style.FILL
        paint.shader = LinearGradient(
            0f,
            0f,
            200f,
            300f,
            intArrayOf(
                Color.parseColor("#1E2740"),
                Color.parseColor("#2D395A"),
                Color.parseColor("#121626"),
            ),
            floatArrayOf(0f, 0.6f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawRect(0f, 0f, 200f, 300f, paint)
        paint.shader = null

        // Outer dashed compass ring
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1.4f
        paint.color = Color.argb(153, 0xE0, 0xA4, 0x58)
        paint.pathEffect = DashPathEffect(floatArrayOf(4f, 4f), 0f)
        canvas.drawCircle(100f, 122f, 70f, paint)
        paint.pathEffect = null

        // Inner solid ring
        paint.strokeWidth = 1.5f
        paint.color = Color.argb(204, 0xFC, 0xE0, 0xB6)
        canvas.drawCircle(100f, 122f, 54f, paint)

        // Four-point golden compass star
        val star = Path().apply {
            moveTo(100f, 66f)
            lineTo(116f, 112f)
            lineTo(162f, 122f)
            lineTo(116f, 132f)
            lineTo(100f, 178f)
            lineTo(84f, 132f)
            lineTo(38f, 122f)
            lineTo(84f, 112f)
            close()
        }
        paint.style = Paint.Style.FILL
        paint.color = Color.argb(235, 0xE0, 0xA4, 0x58)
        canvas.drawPath(star, paint)

        // Center cutout and ivory core
        paint.color = Color.parseColor("#1E2740")
        canvas.drawCircle(100f, 122f, 14f, paint)
        paint.color = Color.parseColor("#F5F0E6")
        canvas.drawCircle(100f, 122f, 6f, paint)

        // Horizontal editorial rule
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1f
        paint.color = Color.argb(89, 0xF5, 0xF0, 0xE6)
        canvas.drawLine(40f, 202f, 160f, 202f, paint)

        // Title typography
        paint.style = Paint.Style.FILL
        paint.textAlign = Paint.Align.CENTER
        paint.typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD)
        paint.textSize = 18f
        paint.letterSpacing = 0.11f
        paint.color = Color.parseColor("#F5F0E6")
        canvas.drawText("WITCH HAT", 100f, 236f, paint)

        paint.typeface = Typeface.create(Typeface.SERIF, Typeface.NORMAL)
        paint.textSize = 15f
        paint.letterSpacing = 0.25f
        paint.color = Color.parseColor("#E0A458")
        canvas.drawText("ATELIER", 100f, 260f, paint)

        paint.typeface = Typeface.MONOSPACE
        paint.textSize = 9f
        paint.letterSpacing = 0.22f
        paint.color = Color.parseColor("#A5ABB8")
        canvas.drawText("VOL. 13", 100f, 282f, paint)
    }

    companion object {
        const val SAMPLE_URL_PREFIX = "/__tachimeowmi_sample__/"
        const val PREF_SAMPLES_DISMISSED = "meowmi_samples_dismissed"

        private const val SAMPLE_SCANLATOR = "Sample Preview"
        private const val COVER_WIDTH = 600
        private const val COVER_HEIGHT = 900
        private const val DEFAULT_HISTORY_DURATION_MS = 300_000L

        internal val SAMPLE_BLUEPRINTS: List<SampleMangaBlueprint> = listOf(
            SampleMangaBlueprint(
                url = "${SAMPLE_URL_PREFIX}dungeon-meshi",
                title = "Dungeon Meshi",
                author = "Ryoko Kui",
                status = SManga.COMPLETED.toLong(),
                genres = listOf("Adventure", "Fantasy", "Comedy", "Gourmet"),
                description = "When young adventurer Laios loses his sister to a red dragon deep inside a dungeon, " +
                    "his broke party decides the only way to survive the rescue mission is to cook and eat the " +
                    "monsters along the way.",
                coverStyle = SampleCoverStyle.DUNGEON_MESHI,
                totalChapters = 10,
                readChapterNumbers = setOf(1, 2, 3, 4, 5, 6),
                inProgressChapterNumber = 7,
                inProgressLastPageRead = 14,
                historyChapterNumber = 7,
                historyAgeMinutes = 0L,
                shelfKinds = listOf(ShelfKind.READING),
            ),
            SampleMangaBlueprint(
                url = "${SAMPLE_URL_PREFIX}witch-hat-atelier",
                title = "Witch Hat Atelier",
                author = "Kamome Shirahama",
                status = SManga.ONGOING.toLong(),
                genres = listOf("Fantasy", "Seinen", "Magic"),
                description = "Coco has always dreamed of casting spells, though magic is said to be reserved for " +
                    "those born with the gift. One careless copy of a forbidden glyph changes everything and leads " +
                    "her into a hidden atelier of drawn magic.",
                coverStyle = SampleCoverStyle.WITCH_HAT_ATELIER,
                totalChapters = 8,
                readChapterNumbers = setOf(1, 2, 3, 4, 5, 6),
                inProgressChapterNumber = null,
                inProgressLastPageRead = 0,
                historyChapterNumber = 6,
                historyAgeMinutes = 3.hours.inWholeMinutes,
                shelfKinds = listOf(ShelfKind.READING, ShelfKind.PLAN_TO_READ),
            ),
        )

        fun isSampleManga(manga: Manga): Boolean {
            return manga.source == LocalSource.ID && manga.url.startsWith(SAMPLE_URL_PREFIX)
        }
    }
}
