package app.tachimeowmi.ui.migration

import android.content.Context
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.tachimeowmi.data.MeowmiMultiSourceRepository
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Assisted
import dev.zacsweers.metro.AssistedFactory
import dev.zacsweers.metro.AssistedInject
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metrox.viewmodel.ManualViewModelAssistedFactory
import dev.zacsweers.metrox.viewmodel.ManualViewModelAssistedFactoryKey
import eu.kanade.domain.chapter.interactor.SyncChaptersWithSource
import eu.kanade.domain.chapter.model.toSChapter
import eu.kanade.domain.manga.model.hasCustomCover
import eu.kanade.domain.manga.model.toSManga
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.data.cache.CoverCache
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.source.getNameForMangaInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import logcat.LogPriority
import mihon.domain.migration.models.MigrationFlag
import mihon.domain.migration.usecases.MigrateMangaUseCase
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.model.NoChaptersException
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.service.SourceManager

@AssistedInject
class MeowmiMigratePreviewViewModel(
    @Assisted private val currentMangaId: Long,
    @Assisted private val targetMangaId: Long,
    private val context: Context,
    private val getManga: GetManga,
    private val getChaptersByMangaId: GetChaptersByMangaId,
    private val sourceManager: SourceManager,
    private val syncChaptersWithSource: SyncChaptersWithSource,
    private val sourcePreferences: SourcePreferences,
    private val coverCache: CoverCache,
    private val downloadManager: DownloadManager,
    private val migrateManga: MigrateMangaUseCase,
    private val meowmiMultiSourceRepository: MeowmiMultiSourceRepository,
) : ViewModel() {

    @AssistedFactory
    @ManualViewModelAssistedFactoryKey
    @ContributesIntoMap(AppScope::class)
    interface Factory : ManualViewModelAssistedFactory {
        fun create(currentMangaId: Long, targetMangaId: Long): MeowmiMigratePreviewViewModel
    }

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private var fetchJob: Job? = null

    init {
        viewModelScope.launch(Dispatchers.IO) {
            val currentManga = getManga.await(currentMangaId)
            val targetManga = getManga.await(targetMangaId)

            val currentSourceName = currentManga?.let { resolveSourceName(it.source) }.orEmpty()
            val targetSourceName = targetManga?.let { resolveSourceName(it.source) }.orEmpty()

            val currentChapters = if (currentManga != null) {
                getChaptersByMangaId.await(currentManga.id)
            } else {
                emptyList()
            }
            val cachedTargetChapters = if (targetManga != null) {
                getChaptersByMangaId.await(targetManga.id)
            } else {
                emptyList()
            }

            val applicableFlags = if (currentManga != null) {
                computeApplicableMigrationFlags(
                    hasCustomCover = currentManga.hasCustomCover(coverCache),
                    hasNotes = currentManga.notes.isNotBlank(),
                    hasDownloads = downloadManager.getDownloadCount(currentManga) > 0,
                )
            } else {
                emptyList()
            }
            val selectedFlags = sourcePreferences.migrationFlags.get()

            _state.update { state ->
                state.copy(
                    currentManga = currentManga,
                    targetManga = targetManga,
                    currentSourceName = currentSourceName,
                    targetSourceName = targetSourceName,
                    currentChapterCount = currentChapters.size,
                    currentLatestChapter = latestRecognizedChapterNumber(currentChapters),
                    targetChapters = sortPreviewChapters(cachedTargetChapters, state.sortDescending),
                    targetLatestChapter = latestRecognizedChapterNumber(cachedTargetChapters),
                    isLoadingChapters = targetManga != null,
                    chapterLoadError = if (targetManga == null) {
                        context.getString(R.string.meowmi_migrate_preview_entry_not_found)
                    } else {
                        null
                    },
                    applicableFlags = applicableFlags,
                    selectedFlags = selectedFlags,
                )
            }

            if (targetManga != null) {
                startChapterFetch(targetManga)
            }
        }
    }

    fun retryFetchChapters() {
        val target = _state.value.targetManga ?: return
        startChapterFetch(target)
    }

    fun toggleSortOrder() {
        _state.update { current ->
            val nextDescending = !current.sortDescending
            current.copy(
                sortDescending = nextDescending,
                targetChapters = sortPreviewChapters(current.targetChapters, nextDescending),
            )
        }
    }

    fun toggleFlag(flag: MigrationFlag) {
        val updatedFlags = _state.value.selectedFlags.toMutableSet().apply {
            if (contains(flag)) remove(flag) else add(flag)
        }.toSet()
        sourcePreferences.migrationFlags.set(updatedFlags)
        _state.update { it.copy(selectedFlags = updatedFlags) }
    }

    fun clearActionError() {
        _state.update { it.copy(actionError = null) }
    }

    fun migrate(replace: Boolean, onSuccess: (Long) -> Unit) {
        val currentState = _state.value
        if (currentState.isWorking) return
        val current = currentState.currentManga
        val target = currentState.targetManga
        if (current == null || target == null) {
            _state.update {
                it.copy(actionError = context.getString(R.string.meowmi_migrate_preview_entry_not_found))
            }
            return
        }

        viewModelScope.launch(Dispatchers.IO) {
            _state.update { it.copy(isWorking = true, actionError = null) }
            try {
                sourcePreferences.migrationFlags.set(_state.value.selectedFlags)
                migrateManga(current, target, replace)
                _state.update { it.copy(isWorking = false) }
                withContext(Dispatchers.Main) {
                    onSuccess(target.id)
                }
            } catch (e: CancellationException) {
                _state.update { it.copy(isWorking = false) }
                throw e
            } catch (e: Exception) {
                logcat(LogPriority.ERROR, e) { "Migration failed current=${current.id} target=${target.id}" }
                _state.update {
                    it.copy(
                        isWorking = false,
                        actionError = e.message?.takeIf { msg -> msg.isNotBlank() }
                            ?: context.getString(R.string.meowmi_migrate_preview_migrate_failed),
                    )
                }
            }
        }
    }

    fun linkAsBackup(onSuccess: (Long) -> Unit) {
        val currentState = _state.value
        if (currentState.isWorking) return
        val current = currentState.currentManga
        val target = currentState.targetManga
        if (current == null || target == null) {
            _state.update {
                it.copy(actionError = context.getString(R.string.meowmi_migrate_preview_entry_not_found))
            }
            return
        }

        viewModelScope.launch(Dispatchers.IO) {
            _state.update { it.copy(isWorking = true, actionError = null) }
            try {
                meowmiMultiSourceRepository.linkSource(
                    primaryMangaId = current.id,
                    secondaryMangaId = target.id,
                    secondarySourceId = target.source,
                )
                _state.update { it.copy(isWorking = false) }
                withContext(Dispatchers.Main) {
                    onSuccess(current.id)
                }
            } catch (e: CancellationException) {
                _state.update { it.copy(isWorking = false) }
                throw e
            } catch (e: Exception) {
                logcat(LogPriority.ERROR, e) { "Link backup failed current=${current.id} target=${target.id}" }
                _state.update {
                    it.copy(
                        isWorking = false,
                        actionError = e.message?.takeIf { msg -> msg.isNotBlank() }
                            ?: context.getString(R.string.meowmi_migrate_preview_link_failed),
                    )
                }
            }
        }
    }

    private fun startChapterFetch(target: Manga) {
        fetchJob?.cancel()
        fetchJob = viewModelScope.launch(Dispatchers.IO) {
            _state.update { it.copy(isLoadingChapters = true, chapterLoadError = null) }
            val targetSource = sourceManager.get(target.source)
            if (targetSource == null) {
                _state.update {
                    it.copy(
                        isLoadingChapters = false,
                        chapterLoadError = context.getString(R.string.meowmi_migrate_preview_source_unavailable),
                    )
                }
                return@launch
            }

            try {
                val existingChapters = getChaptersByMangaId.await(target.id)
                    .sortedBy { it.sourceOrder }
                val update = targetSource.getMangaUpdate(
                    manga = target.toSManga(),
                    chapters = existingChapters.map(Chapter::toSChapter),
                    fetchDetails = false,
                    fetchChapters = true,
                )
                syncChaptersWithSource.await(
                    rawSourceChapters = update.chapters,
                    manga = target,
                    source = targetSource,
                    manualFetch = true,
                )
                val syncedChapters = getChaptersByMangaId.await(target.id)
                _state.update { current ->
                    current.copy(
                        targetChapters = sortPreviewChapters(syncedChapters, current.sortDescending),
                        targetLatestChapter = latestRecognizedChapterNumber(syncedChapters),
                        isLoadingChapters = false,
                        chapterLoadError = null,
                    )
                }
            } catch (_: NoChaptersException) {
                _state.update { current ->
                    current.copy(
                        targetChapters = emptyList(),
                        targetLatestChapter = null,
                        isLoadingChapters = false,
                        chapterLoadError = null,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logcat(LogPriority.ERROR, e) { "Failed to fetch preview chapters for manga=${target.id}" }
                _state.update { current ->
                    current.copy(
                        isLoadingChapters = false,
                        chapterLoadError = e.message?.takeIf { msg -> msg.isNotBlank() }
                            ?: context.getString(R.string.meowmi_migrate_preview_load_error_fallback),
                    )
                }
            }
        }
    }

    private suspend fun resolveSourceName(sourceId: Long): String {
        val source = sourceManager.getOrStub(sourceId)
        return source.getNameForMangaInfo().ifBlank { source.name.ifBlank { sourceId.toString() } }
    }

    @Immutable
    data class State(
        val currentManga: Manga? = null,
        val targetManga: Manga? = null,
        val currentSourceName: String = "",
        val targetSourceName: String = "",
        val currentChapterCount: Int = 0,
        val currentLatestChapter: Double? = null,
        val targetChapters: List<Chapter> = emptyList(),
        val targetLatestChapter: Double? = null,
        val sortDescending: Boolean = true,
        val isLoadingChapters: Boolean = true,
        val chapterLoadError: String? = null,
        val applicableFlags: List<MigrationFlag> = emptyList(),
        val selectedFlags: Set<MigrationFlag> = emptySet(),
        val isWorking: Boolean = false,
        val actionError: String? = null,
    )
}

internal fun sortPreviewChapters(
    chapters: List<Chapter>,
    descending: Boolean,
): List<Chapter> {
    if (chapters.size <= 1) return chapters
    val (recognized, unrecognized) = chapters.partition { it.isRecognizedNumber }
    val sortedRecognized = if (descending) {
        recognized.sortedWith(
            compareByDescending<Chapter> { it.chapterNumber }
                .thenBy { it.sourceOrder }
                .thenBy { it.id },
        )
    } else {
        recognized.sortedWith(
            compareBy<Chapter> { it.chapterNumber }
                .thenByDescending { it.sourceOrder }
                .thenBy { it.id },
        )
    }
    val sortedUnrecognized = if (descending) {
        unrecognized.sortedWith(compareBy<Chapter> { it.sourceOrder }.thenBy { it.id })
    } else {
        unrecognized.sortedWith(compareByDescending<Chapter> { it.sourceOrder }.thenBy { it.id })
    }
    return sortedRecognized + sortedUnrecognized
}

internal fun latestRecognizedChapterNumber(chapters: List<Chapter>): Double? {
    return chapters
        .asSequence()
        .filter { it.isRecognizedNumber }
        .maxOfOrNull { it.chapterNumber }
}

internal fun computeApplicableMigrationFlags(
    hasCustomCover: Boolean,
    hasNotes: Boolean,
    hasDownloads: Boolean,
): List<MigrationFlag> {
    return buildList {
        MigrationFlag.entries.forEach { flag ->
            val applicable = when (flag) {
                MigrationFlag.CHAPTER -> true
                MigrationFlag.CATEGORY -> true
                MigrationFlag.CUSTOM_COVER -> hasCustomCover
                MigrationFlag.NOTES -> hasNotes
                MigrationFlag.REMOVE_DOWNLOAD -> hasDownloads
            }
            if (applicable) add(flag)
        }
    }
}
