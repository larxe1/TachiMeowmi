package app.tachimeowmi.data

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

@Inject
@SingleIn(AppScope::class)
class MeowmiUpdateStateStore {

    private val _state = MutableStateFlow(UpdateRunState())
    val state: StateFlow<UpdateRunState> = _state.asStateFlow()

    fun startRun(scope: UpdateScope, total: Int) {
        _state.update { previous ->
            UpdateRunState(
                isRunning = true,
                scope = scope,
                completed = 0,
                total = total.coerceAtLeast(0),
                newChaptersFound = 0,
                skippedCount = 0,
                lastCompletedAt = previous.lastCompletedAt,
                failures = emptyList(),
            )
        }
    }

    fun recordProgress(
        completed: Int,
        newChaptersDelta: Int = 0,
        skippedDelta: Int = 0,
    ) {
        _state.update { current ->
            current.copy(
                completed = completed.coerceAtLeast(0),
                newChaptersFound = (current.newChaptersFound + newChaptersDelta).coerceAtLeast(0),
                skippedCount = (current.skippedCount + skippedDelta).coerceAtLeast(0),
            )
        }
    }

    fun recordFailure(failure: UpdateRunFailure) {
        _state.update { current ->
            current.copy(failures = current.failures + failure)
        }
    }

    fun finishRun(completedAt: Long = System.currentTimeMillis()) {
        _state.update { current ->
            current.copy(
                isRunning = false,
                lastCompletedAt = completedAt,
            )
        }
    }

    fun clearFailures() {
        _state.update { current ->
            current.copy(failures = emptyList())
        }
    }
}
