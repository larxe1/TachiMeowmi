package app.tachimeowmi.data

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

@Inject
@SingleIn(AppScope::class)
class MeowmiVaultController(
    private val shelfRepository: MeowmiShelfRepository,
) {
    private val stateLock = Any()
    private var viewingVaultSurface: Boolean = false

    private val _isUnlocked = MutableStateFlow(false)
    val isUnlocked: StateFlow<Boolean> = _isUnlocked.asStateFlow()

    private val _requireSecureScreen = MutableStateFlow(false)
    val requireSecureScreen: StateFlow<Boolean> = _requireSecureScreen.asStateFlow()

    fun unlock() {
        synchronized(stateLock) {
            _isUnlocked.value = true
            _requireSecureScreen.value = true
        }
    }

    fun lock() {
        synchronized(stateLock) {
            _isUnlocked.value = false
            viewingVaultSurface = false
            _requireSecureScreen.value = false
        }
    }

    fun setViewingVaultSurface(active: Boolean) {
        synchronized(stateLock) {
            viewingVaultSurface = active
            _requireSecureScreen.value = _isUnlocked.value || viewingVaultSurface
        }
    }

    fun effectiveHiddenCategoryIds(): Set<Long> {
        return if (_isUnlocked.value) {
            emptySet()
        } else {
            shelfRepository.hiddenCategoryIds()
        }
    }
}
