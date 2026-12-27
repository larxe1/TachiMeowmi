package mihon.domain.extension.interactor

import dev.zacsweers.metro.Inject
import mihon.domain.extension.model.ExtensionStore
import mihon.domain.extension.repository.ExtensionStoreRepository

@Inject
class SaveExtensionStore(
    private val repository: ExtensionStoreRepository,
) {
    suspend operator fun invoke(store: ExtensionStore) {
        repository.upsert(store)
    }
}
