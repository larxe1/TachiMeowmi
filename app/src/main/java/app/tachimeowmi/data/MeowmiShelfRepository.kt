package app.tachimeowmi.data

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import tachiyomi.domain.category.interactor.CreateCategoryWithName
import tachiyomi.domain.category.interactor.GetCategories

@Inject
@SingleIn(AppScope::class)
class MeowmiShelfRepository(
    private val database: MeowmiMetaDatabase,
    private val getCategories: GetCategories,
    private val createCategoryWithName: CreateCategoryWithName,
) {
    private val ensureMutex = Mutex()

    private val _shelfMetaFlow = MutableStateFlow(database.getAllShelfCategoryMeta())
    val shelfMetaFlow: StateFlow<Map<Long, ShelfCategoryMeta>> = _shelfMetaFlow.asStateFlow()

    private val _hiddenCategoryIdsFlow = MutableStateFlow(extractHiddenIds(_shelfMetaFlow.value))
    val hiddenCategoryIdsFlow: StateFlow<Set<Long>> = _hiddenCategoryIdsFlow.asStateFlow()

    suspend fun ensureDefaultShelvesExist() {
        ensureMutex.withLock {
            val initialCategories = getCategories.await().filterNot { it.isSystemCategory }
            val currentMeta = database.getAllShelfCategoryMeta().toMutableMap()

            // First map any existing categories matching the 4 default shelf names (case-insensitive).
            for (category in initialCategories) {
                val matchedKind = defaultShelfKindForName(category.name)
                if (matchedKind != ShelfKind.COLLECTION && category.id !in currentMeta) {
                    val meta = ShelfCategoryMeta(
                        categoryId = category.id,
                        shelfKind = matchedKind,
                        isHiddenVault = false,
                    )
                    database.upsertShelfCategoryMeta(meta)
                    currentMeta[category.id] = meta
                }
            }

            // Create any missing default shelves without duplicating existing categories or kinds.
            var createdAny = false
            for ((defaultName, kind) in DEFAULT_SHELVES) {
                val hasCategoryByName = initialCategories.any {
                    it.name.trim().equals(defaultName, ignoreCase = true)
                }
                val hasCategoryByKind = initialCategories.any { cat ->
                    currentMeta[cat.id]?.shelfKind == kind
                }
                if (!hasCategoryByName && !hasCategoryByKind) {
                    val result = createCategoryWithName.await(defaultName)
                    if (result is CreateCategoryWithName.Result.Success) {
                        createdAny = true
                    }
                }
            }

            if (createdAny) {
                val refreshedCategories = getCategories.await().filterNot { it.isSystemCategory }
                for (category in refreshedCategories) {
                    val matchedKind = defaultShelfKindForName(category.name)
                    if (matchedKind != ShelfKind.COLLECTION && category.id !in currentMeta) {
                        val meta = ShelfCategoryMeta(
                            categoryId = category.id,
                            shelfKind = matchedKind,
                            isHiddenVault = false,
                        )
                        database.upsertShelfCategoryMeta(meta)
                        currentMeta[category.id] = meta
                    }
                }
            }

            refreshFromDatabase()
        }
    }

    suspend fun setShelfKind(categoryId: Long, kind: ShelfKind) {
        val current = _shelfMetaFlow.value[categoryId]
        database.upsertShelfCategoryMeta(
            ShelfCategoryMeta(
                categoryId = categoryId,
                shelfKind = kind,
                isHiddenVault = current?.isHiddenVault ?: false,
            ),
        )
        refreshFromDatabase()
    }

    suspend fun setCategoryHiddenVault(categoryId: Long, hidden: Boolean) {
        val current = _shelfMetaFlow.value[categoryId]
        database.upsertShelfCategoryMeta(
            ShelfCategoryMeta(
                categoryId = categoryId,
                shelfKind = current?.shelfKind ?: ShelfKind.COLLECTION,
                isHiddenVault = hidden,
            ),
        )
        refreshFromDatabase()
    }

    fun hiddenCategoryIds(): Set<Long> = _hiddenCategoryIdsFlow.value

    fun readingShelfCategoryIds(): Set<Long> {
        return _shelfMetaFlow.value.values
            .filter { it.shelfKind == ShelfKind.READING }
            .mapTo(LinkedHashSet()) { it.categoryId }
    }

    fun activeShelfCategoryIds(): Set<Long> {
        return _shelfMetaFlow.value.values
            .filter { it.shelfKind != ShelfKind.COMPLETED && it.shelfKind != ShelfKind.ON_HOLD }
            .mapTo(LinkedHashSet()) { it.categoryId }
    }

    fun completedOrOnHoldCategoryIds(): Set<Long> {
        return _shelfMetaFlow.value.values
            .filter { it.shelfKind == ShelfKind.COMPLETED || it.shelfKind == ShelfKind.ON_HOLD }
            .mapTo(LinkedHashSet()) { it.categoryId }
    }

    private fun refreshFromDatabase() {
        val latest = database.getAllShelfCategoryMeta()
        _shelfMetaFlow.value = latest
        _hiddenCategoryIdsFlow.value = extractHiddenIds(latest)
    }

    private fun extractHiddenIds(meta: Map<Long, ShelfCategoryMeta>): Set<Long> {
        return meta.values
            .filter { it.isHiddenVault }
            .mapTo(LinkedHashSet()) { it.categoryId }
    }

    companion object {
        val DEFAULT_SHELVES: List<Pair<String, ShelfKind>> = listOf(
            "Reading" to ShelfKind.READING,
            "Plan to Read" to ShelfKind.PLAN_TO_READ,
            "Completed" to ShelfKind.COMPLETED,
            "On Hold" to ShelfKind.ON_HOLD,
        )

        fun defaultShelfKindForName(name: String): ShelfKind {
            return when (name.trim().lowercase()) {
                "reading" -> ShelfKind.READING
                "plan to read" -> ShelfKind.PLAN_TO_READ
                "completed" -> ShelfKind.COMPLETED
                "on hold" -> ShelfKind.ON_HOLD
                else -> ShelfKind.COLLECTION
            }
        }
    }
}
