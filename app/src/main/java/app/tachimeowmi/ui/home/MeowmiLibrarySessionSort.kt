package app.tachimeowmi.ui.home

import androidx.compose.runtime.Immutable
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

@Immutable
data class LibrarySessionSortState(
    val sort: SmartShelfSort = SmartShelfSort.LAST_UPDATED,
    val ascending: Boolean = false,
)

/**
 * Holds the active library sort for the current Android app process session.
 * Fresh launches default to Last Updated (descending) and any chosen sort stays
 * constant across categories and navigation until the process is closed.
 */
@Inject
@SingleIn(AppScope::class)
class MeowmiLibrarySessionSort {
    private val _state = MutableStateFlow(LibrarySessionSortState())
    val state: StateFlow<LibrarySessionSortState> = _state.asStateFlow()

    fun selectSort(sort: SmartShelfSort) {
        _state.update { current ->
            if (current.sort == sort) {
                current.copy(ascending = !current.ascending)
            } else {
                LibrarySessionSortState(sort = sort, ascending = sort.defaultAscending)
            }
        }
    }

    fun setSort(sort: SmartShelfSort, ascending: Boolean) {
        _state.value = LibrarySessionSortState(sort = sort, ascending = ascending)
    }
}
